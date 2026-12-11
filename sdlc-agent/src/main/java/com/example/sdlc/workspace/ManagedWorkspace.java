package com.example.sdlc.workspace;

import java.nio.file.Path;
import java.time.Instant;

/**
 * 一个受管沙箱：工作树 + 配额 + 状态机 + 审批凭证。
 *
 * 状态机存在的理由：审批绑的是某一版 diff。如果 PENDING 期间还能继续写文件，
 * 审批的就是过期的内容。所以 PENDING 一把锁，要改先驳回。
 */
public class ManagedWorkspace {

    /** 审批凭证。token 一次性，diffHash 绑定审批时看到的那版内容 */
    public record Approval(String token, String diffHash, Instant expiresAt) {
        /** 到点即失效：用 before 取反而不是 isAfter，避免 TTL=0 时因时钟精度判定为未过期 */
        public boolean expired() {
            return !Instant.now().isBefore(expiresAt);
        }
    }

    public enum State {
        /** 刚创建，可写 */
        CREATED,
        /** 有改动，可继续写 */
        DIRTY,
        /** 已冻结变更集，等审批，只读 */
        PENDING,
        /** 已审批，可提交 */
        APPROVED,
        /** 已提交 */
        COMMITTED
    }

    private final WorkspaceSandbox sandbox;
    private final SandboxPathGuard guard;
    private final SessionBudget budget;
    private final WriteProperties props;
    private final Runnable onUse;
    private final Instant createdAt = Instant.now();

    private volatile State state = State.CREATED;
    private volatile ChangeSet pending;
    private volatile Approval approval;
    private volatile boolean pushed;

    public ManagedWorkspace(WorkspaceSandbox sandbox, WriteProperties props) {
        this(sandbox, props, null);
    }

    /**
     * @param onUse 每次真正使用沙箱时触发（通常由注册表写活跃度标记）。
     *              放在这里而不是注册表的 get()，是为了覆盖"直接拿到 ManagedWorkspace 再操作"的旁路：
     *              否则只有 create/get/reattach 刷新标记，长时间写文件的会话反而会被当成僵尸回收。
     */
    public ManagedWorkspace(WorkspaceSandbox sandbox, WriteProperties props, Runnable onUse) {
        this.sandbox = sandbox;
        this.guard = new SandboxPathGuard(sandbox.dir(), props.getAllowedExtensions());
        this.budget = new SessionBudget(
                props.getMaxFilesPerSession(), props.getMaxLinesPerFile(), props.getMaxFileBytes());
        this.props = props;
        this.onUse = onUse;
    }

    /** 包内可见：状态机与写工具的每个入口都调一次。刷新标记失败不能让业务操作失败 */
    void used() {
        if (onUse == null) {
            return;
        }
        try {
            onUse.run();
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(ManagedWorkspace.class)
                    .warn("刷新沙箱活跃标记失败 {}: {}", sandbox.id(), e.getMessage());
        }
    }

    public RepositoryWriteTools tools() {
        used();
        return new RepositoryWriteTools(this);
    }

    /** 写操作前的状态检查：PENDING 之后必须驳回才能改 */
    public void ensureWritable() {
        used();
        if (state == State.PENDING) {
            throw WorkspaceException.rejected(
                    "变更集已冻结等待审批，此时不能再改文件。需要继续修改请先驳回（POST /reject）。");
        }
        if (state == State.COMMITTED) {
            throw WorkspaceException.rejected("已提交，不能再改。请新建沙箱。");
        }
    }

    /** 冻结变更集进入待审批 */
    public ChangeSet freeze() {
        used();
        ChangeSet cs = sandbox.collect();
        if (cs.isEmpty()) {
            throw WorkspaceException.rejected("没有任何改动，无法提交审批");
        }
        if (cs.fileCount() > props.getMaxFilesPerSession()) {
            throw WorkspaceException.rejected(
                    "改动文件数 " + cs.fileCount() + " 超过上限 " + props.getMaxFilesPerSession());
        }
        int diffLines = cs.diff().split("\n", -1).length;
        if (!cs.diffTruncated() && diffLines > props.getMaxDiffLines()) {
            throw WorkspaceException.rejected(
                    "diff 行数 " + diffLines + " 超过上限 " + props.getMaxDiffLines() + "，请缩小改动范围");
        }
        this.pending = cs;
        this.state = State.PENDING;
        this.approval = null;
        return cs;
    }

    /** 重新采集但不改状态，用于查看最新改动 */
    public ChangeSet peek() {
        used();
        return sandbox.collect();
    }

    public void reject() {
        used();
        if (state != State.PENDING && state != State.APPROVED) {
            throw WorkspaceException.rejected("当前状态 " + state + " 没有待审批的变更集");
        }
        this.state = State.DIRTY;
        this.pending = null;
        this.approval = null;
    }

    /** 审批：发放一次性 token，绑定当前 diff 指纹 */
    public Approval approve() {
        used();
        if (state != State.PENDING || pending == null) {
            throw WorkspaceException.rejected("没有待审批的变更集");
        }
        String token = java.util.UUID.randomUUID().toString();
        Instant expiresAt = Instant.now().plusSeconds(props.getGit().getApprovalTtlMinutes() * 60L);
        Approval a = new Approval(token, pending.diffHash(), expiresAt);
        this.approval = a;
        this.state = State.APPROVED;
        return a;
    }

    /** 提交前校验：token、有效期、diff 指纹是否还是审批时那一版 */
    public void verifyApproval(String token) {
        used();
        if (state != State.APPROVED || approval == null) {
            throw WorkspaceException.rejected("尚未审批，不能提交");
        }
        if (!approval.token().equals(token)) {
            throw WorkspaceException.rejected("审批凭证无效");
        }
        if (approval.expired()) {
            throw WorkspaceException.rejected("审批已过期，请重新审批");
        }
        ChangeSet now = sandbox.collect();
        if (!now.diffHash().equals(approval.diffHash())) {
            throw WorkspaceException.rejected(
                    "沙箱内容在审批后发生变化，原审批作废，请重新提交审批");
        }
    }

    public void markCommitted() {
        used();
        this.state = State.COMMITTED;
    }

    public void markPushed() {
        used();
        this.pushed = true;
    }

    public boolean isPushed() {
        used();
        return pushed;
    }

    public void destroy() {
        used();
        sandbox.destroy();
    }

    public WorkspaceSandbox sandbox() { return sandbox; }
    public SandboxPathGuard guard() { return guard; }
    public SessionBudget budget() { return budget; }
    public State state() { return state; }
    public ChangeSet pending() { return pending; }
    public Instant createdAt() { return createdAt; }
    public Path dir() { return sandbox.dir(); }
    public String id() { return sandbox.id(); }
}
