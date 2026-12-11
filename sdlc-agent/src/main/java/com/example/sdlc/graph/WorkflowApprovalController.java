package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.identity.IdentityHeaders;
import com.example.sdlc.identity.IdentitySignatureVerifier;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.identity.SessionOwnership;
import com.example.sdlc.requirement.InterviewSession;
import com.example.sdlc.requirement.RequirementAnalysisService;
import com.example.sdlc.requirement.RequirementSpec;
import com.example.sdlc.workspace.ChangeSet;
import com.example.sdlc.workspace.LeaseConflictException;
import com.example.sdlc.workspace.LeaseGuard;
import com.example.sdlc.workspace.ManagedWorkspace;
import com.example.sdlc.workspace.WorkflowLease;
import com.example.sdlc.workspace.WorkflowLease.LeaseSession;
import com.example.sdlc.workspace.WorkspaceException;
import com.example.sdlc.workspace.WorkspaceRegistry;
import com.example.sdlc.workspace.WriteProperties;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 图内审批断点的 REST 入口。
 *
 * start → 图跑到 approval 节点挂起，返回 threadId
 * status → 查询挂起状态与待审批变更集
 * decide → 把决策写进检查点，withResume 继续跑；批准后复用既有 freeze/approve 发放 token
 *
 * threadId 是恢复凭证，必须与请求头 X-User-Id 归属绑定：
 * start 时登记归属，status / decide 先校验归属再访问图状态，越权一律 403 且不泄漏变更集。
 * 身份头缺失时默认落为 anonymous（单用户兼容）；生产环境应打开
 * app.agent.write.auth.require-identity，并让可信网关覆盖客户端传入的同名头。
 */
@RestController
@RequestMapping("/api/workflow/approvals")
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class WorkflowApprovalController {

    private final CompiledGraph graph;
    private final WorkspaceRegistry registry;
    private final RequirementAnalysisService analysisService;
    private final RequestIdentity identity;
    private final ApprovalOwnership ownership;
    private final SessionOwnership sessionOwnership;
    private final ApprovalThreadRepository pendingRepository;
    private final ApprovalDecisionStore decisionStore;
    private final WorkflowLease lease;
    private final WriteProperties props;

    public WorkflowApprovalController(@Qualifier("requirementToCodeGraph") CompiledGraph graph,
                                      WorkspaceRegistry registry,
                                      RequirementAnalysisService analysisService,
                                      RequestIdentity identity,
                                      ApprovalOwnership ownership,
                                      SessionOwnership sessionOwnership,
                                      ApprovalThreadRepository pendingRepository,
                                      ApprovalDecisionStore decisionStore,
                                      WorkflowLease lease,
                                      WriteProperties props) {
        this.graph = graph;
        this.registry = registry;
        this.analysisService = analysisService;
        this.identity = identity;
        this.ownership = ownership;
        this.sessionOwnership = sessionOwnership;
        this.pendingRepository = pendingRepository;
        this.decisionStore = decisionStore;
        this.lease = lease;
        this.props = props;
    }

    /** 启动一次带审批断点的新流程 */
    @PostMapping("/start")
    public Map<String, Object> start(@RequestBody StartRequest req,
                                     @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
                                     @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
                                     @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
                                     @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid)
            throws Exception {
        String owner = IdentityHeaders.of(userId, timestamp, signature, kid).resolve(identity);
        RequirementSpec spec = resolveSpec(req, owner);
        String threadId = (req.threadId() == null || req.threadId().isBlank())
                ? "approval-" + UUID.randomUUID() : req.threadId();
        // 必须先绑定归属再跑图：threadId 冲突时不能覆盖他人检查点，也不能白烧模型调用
        ownership.bind(threadId, owner);
        // 一个 threadId 可能被两个客户端同时 start（重试、双击）：没有租约时
        // 两边都会跑到 approval 节点，各自登记一份挂起索引，后完成的把前面的覆盖掉。
        WorkflowLease.Handle handle = lease.tryAcquire(
                        LeaseConflictException.approvalKey(threadId), owner)
                .orElseThrow(() -> LeaseConflictException.forThread(threadId));
        // 图执行可能很慢，心跳持续续期；close() 负责停心跳并释放租约
        try (LeaseSession session = lease.heartbeat(handle)) {
            session.ensureHeld();
            // 节点在异步线程里执行，ThreadLocal 把当前租约传进去，
            // 让 CodeNode / SelfReviewNode 在不可逆动作前也能停手
            return LeaseGuard.run(session, () -> doStart(threadId, owner, spec, session));
        }
    }

    private Map<String, Object> doStart(String threadId, String owner, RequirementSpec spec,
                                        LeaseSession session) throws Exception {
        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();

        Map<String, Object> input = new HashMap<>();
        input.put("spec", spec);
        input.put("refineRound", 0);
        input.put("reviewRound", 0);
        input.put("pauseForApproval", true);

        session.ensureHeld();
        Object output = graph.invokeAndGetOutput(input, config).orElse(null);
        OverAllState state = graph.getState(config).state();
        String workspaceId = state.value("workspaceId", String.class).orElse("");
        Map<String, Object> changes = summary(state);

        boolean waiting = output instanceof InterruptionMetadata;
        if (waiting) {
            // 索引与检查点一起落库：重启后 status/decide 仍能找到这个断点
            pendingRepository.save(threadId, owner, workspaceId, changes);
        } else {
            // 未挂起说明流程已同步跑完，不会再有 status/decide；释放归属，
            // 避免 fail-closed 下把已完成线程的查询误判成越权
            ownership.release(threadId);
        }

        Map<String, Object> out = new HashMap<>();
        out.put("threadId", threadId);
        out.put("status", waiting ? "WAITING_APPROVAL" : "COMPLETED");
        out.put("approvalStatus", state.value("approvalStatus", String.class).orElse("PENDING"));
        out.put("workspaceId", workspaceId);
        out.put("changes", changes);
        return out;
    }

    /** 查询挂起中的审批；不返回图状态里的敏感信息 */
    @GetMapping("/{threadId}")
    public Map<String, Object> status(@PathVariable String threadId,
                                      @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
                                     @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
                                     @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
                                     @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid) {
        String owner = IdentityHeaders.of(userId, timestamp, signature, kid).resolve(identity);

        // 已决策线程的内存归属在重启后不会重建（P11 记录的 403 语义）。
        // 现在决策记录本身落库，原主人凭它仍可查询到结果；别人依旧 403，不泄漏任何状态。
        Optional<ApprovalDecisionStore.DecisionRecord> decided = decisionStore.findAnyForThread(threadId);
        if (decided.isPresent()) {
            ApprovalDecisionStore.DecisionRecord record = decided.get();
            if (!record.owner().equals(owner)) {
                throw new ForbiddenException("无权访问审批线程 " + threadId);
            }
            Map<String, Object> out = new HashMap<>();
            out.put("threadId", threadId);
            out.put("exists", true);
            out.put("waiting", false);
            out.put("status", record.done() ? "COMPLETED" : "DECIDING");
            if (record.done()) {
                out.put("approvalStatus", record.response().get("approvalStatus"));
                out.put("workspaceId", record.response().get("workspaceId"));
            }
            return out;
        }

        ownership.requireOwner(threadId, owner);
        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
        ApprovalThreadRepository.PendingApproval waiting = pendingRepository.find(threadId).orElse(null);
        Map<String, Object> out = new HashMap<>();
        out.put("threadId", threadId);
        out.put("exists", graph.stateOf(config).isPresent() || waiting != null);
        out.put("waiting", waiting != null);
        if (waiting != null) {
            out.put("node", "approval");
            out.put("approvalStatus", "PENDING");
            out.put("workspaceId", waiting.workspaceId());
            out.put("changes", waiting.changes());
        }
        return out;
    }

    /**
     * 提交决策并恢复流程。
     *
     * 幂等键通过 {@code X-Idempotency-Key} 传入，缺省就是 threadId——一个线程只允许一次决策。
     * 网络超时重试时，同一把键会命中首次的完整响应（含同一 token），不会二次恢复图。
     */
    @PostMapping("/{threadId}/decide")
    public Map<String, Object> decide(@PathVariable String threadId,
                                      @RequestBody DecideRequest req,
                                      @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
                                     @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
                                     @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
                                     @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid,
                                     @RequestHeader(value = ApprovalDecisionStore.IDEMPOTENCY_HEADER, required = false) String idempotencyKey)
            throws Exception {
        String owner = IdentityHeaders.of(userId, timestamp, signature, kid).resolve(identity);
        String key = ApprovalDecisionStore.normalizeKey(threadId, idempotencyKey);

        // 先查落库的决策记录：它比进程内归属更持久，重启后的重放也要能命中。
        Optional<ApprovalDecisionStore.DecisionRecord> prior = decisionStore.find(threadId, key);
        if (prior.isPresent()) {
            return replay(prior.get(), owner, req);
        }
        Optional<ApprovalDecisionStore.DecisionRecord> any = decisionStore.findAnyForThread(threadId);
        if (any.isPresent()) {
            if (!any.get().owner().equals(owner)) {
                throw new ForbiddenException("无权访问审批线程 " + threadId);
            }
            throw new IdempotencyConflictException(
                    "线程 " + threadId + " 已有决策记录，请携带原幂等键重放，或省略该请求头");
        }

        // 归属校验必须在读取 pending 之前，否则越权者能借错误信息探测他人线程是否存在
        ownership.requireOwner(threadId, owner);
        String decision = normalizeDecision(req.decision());
        if (pendingRepository.find(threadId).isEmpty()) {
            throw new IllegalStateException("线程 " + threadId + " 没有待处理的审批断点");
        }

        // 恢复流程不可回滚：更新检查点 → 跑图 → 写库 → 发 token 这四步无法放进一个事务。
        // 并发或双实例下两个请求都会恢复成功，然后后完成的把 pending 删掉，
        // 表现为「两个 200、token 多签一次」而不是报错。这里前置一道租约把它挡成 409。
        WorkflowLease.Handle handle = lease.tryAcquire(
                        LeaseConflictException.approvalKey(threadId), owner)
                .orElseThrow(() -> LeaseConflictException.forThread(threadId));
        try (LeaseSession session = lease.heartbeat(handle)) {
            return LeaseGuard.run(session, () -> {
                String hash = ApprovalDecisionStore.payloadHash(req.decision(), req.note());
                boolean[] mutationStarted = {false};
                try {
                    Map<String, Object> out = doDecide(threadId, decision, req.note(), owner, session, () -> {
                        if (!decisionStore.reserve(threadId, key, owner, decision, hash, Instant.now())) {
                            throw new IdempotencyConflictException("幂等键 " + key + " 已被占用，请重试");
                        }
                        mutationStarted[0] = true;
                    });
                    decisionStore.complete(threadId, key, out, Instant.now());
                    return out;
                } catch (Exception | Error e) {
                    // 还没动图状态就失败：撤销占位，客户端可以原样重试。
                    // 已经开始恢复则保留 IN_PROGRESS，宁可让重试拿到 409 也不能二次推进。
                    if (!mutationStarted[0]) {
                        decisionStore.abandon(threadId, key);
                    }
                    throw e;
                }
            });
        }
    }

    /** 同一幂等键的重放：校验归属与载荷，原样返回首次响应 */
    private Map<String, Object> replay(ApprovalDecisionStore.DecisionRecord record,
                                       String owner, DecideRequest req) {
        if (!record.owner().equals(owner)) {
            throw new ForbiddenException("无权访问审批线程 " + record.threadId() + " 的决策结果");
        }
        normalizeDecision(req.decision());
        String hash = ApprovalDecisionStore.payloadHash(req.decision(), req.note());
        if (!record.payloadHash().equals(hash)) {
            throw new IdempotencyConflictException(
                    "幂等键 " + record.idemKey() + " 已用于不同的决策，拒绝重放");
        }
        if (!record.done()) {
            throw new LeaseConflictException(
                    "线程 " + record.threadId() + " 的决策正在处理中，请稍后重试");
        }
        Map<String, Object> out = new HashMap<>(record.response());
        out.put("replay", true);
        return out;
    }

    private static String normalizeDecision(String value) {
        String decision = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        if (!decision.equals("approved") && !decision.equals("rejected")) {
            throw new IllegalArgumentException("decision 只能是 approved 或 rejected");
        }
        return decision;
    }

    /**
     * beforeMutation 在图状态被改动之前调用：先写决策占位，
     * 这样进程在恢复途中被 kill 时，重试不会二次推进。
     */
    private Map<String, Object> doDecide(String threadId, String decision, String note, String owner,
                                         LeaseSession session, Runnable beforeMutation)
            throws Exception {
        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
        ApprovalThreadRepository.PendingApproval waiting = pendingRepository.find(threadId).orElse(null);
        if (waiting == null) {
            throw new IllegalStateException("线程 " + threadId + " 没有待处理的审批断点");
        }
        // 拿到租约后再复核归属：等待期间管理端可能已把这条断点清掉或转给别人
        ownership.requireOwner(threadId, owner);

        Map<String, Object> update = new HashMap<>();
        update.put("approvalDecision", decision);
        if (note != null) {
            update.put("approvalNote", note);
        }
        session.ensureHeld();
        beforeMutation.run();
        RunnableConfig updated = graph.updateState(config, update);
        OverAllState state = graph.invoke(Map.of(), updated.withResume())
                .orElseThrow(() -> new IllegalStateException("恢复后流程无输出"));
        session.ensureHeld();
        // 决策落定后再删索引：这里在租约内，不会被另一个请求插进来同时删
        pendingRepository.delete(threadId);

        Map<String, Object> out = new HashMap<>();
        out.put("threadId", threadId);
        out.put("status", "COMPLETED");
        out.put("approvalStatus", state.value("approvalStatus", String.class).orElse(""));
        out.put("workspaceId", state.value("workspaceId", String.class).orElse(""));

        if (decision.equals("approved")) {
            out.put("approvalToken", issueApproval(state));
        }
        return out;
    }

    /** 复用图外的冻结 + 审批流程，token 只通过本次响应返回 */
    private String issueApproval(OverAllState state) {
        String id = state.value("workspaceId", String.class).orElse("");
        if (id.isBlank()) {
            throw new IllegalStateException("审批通过但状态中缺少 workspaceId");
        }
        ManagedWorkspace ws = registryFor(id);
        if (ws.state() == ManagedWorkspace.State.PENDING) {
            return ws.approve().token();
        }
        ws.freeze();
        return ws.approve().token();
    }

    /**
     * 取沙箱；进程重启后注册表是空的，按 id 重新挂载磁盘上的 worktree。
     *
     * 这一步是"断点能真正恢复"的最后一块：图状态和挂起索引都已落库，
     * 但沙箱是进程内对象，不重新挂载就会报"沙箱不存在"。
     */
    private ManagedWorkspace registryFor(String workspaceId) {
        if (registry.existsOnDisk(workspaceId)) {
            try {
                return registry.reattach(workspaceId, props.getGit().getBaseBranch());
            } catch (RuntimeException e) {
                // 目录在但挂不回来（例如被手工删了 .git 文件）：退回原逻辑给出明确报错
                throw new WorkspaceException("沙箱 " + workspaceId + " 重新挂载失败: " + e.getMessage(), true);
            }
        }
        return registry.get(workspaceId);
    }

    private Map<String, Object> summary(OverAllState state) {
        Object value = state.value("changes").orElse(null);
        if (!(value instanceof ChangeSet cs)) {
            return Map.of();
        }
        return Map.of(
                "fileCount", cs.fileCount(),
                "files", cs.files().stream().map(f -> f.path()).toList(),
                "summary", cs.summary(),
                "diffHash", cs.diffHash()
        );
    }

    private RequirementSpec resolveSpec(StartRequest req, String owner) {
        if (req.sessionId() != null && !req.sessionId().isBlank()) {
            sessionOwnership.requireOwner(req.sessionId(), owner);
            InterviewSession session = analysisService.getSession(req.sessionId(), owner);
            if (session.status() != InterviewSession.Status.PASSED) {
                throw new IllegalStateException("需求未通过门禁，不能进入编码");
            }
            return session.spec();
        }
        if (req.spec() == null || req.spec().isEmpty()) {
            throw new IllegalArgumentException("spec 或 sessionId 至少填一个");
        }
        Map<String, Object> m = req.spec();
        return new RequirementSpec(
                str(m, "id"), str(m, "title"), str(m, "targetUser"),
                str(m, "businessRule"), str(m, "acceptanceCriteria"),
                strList(m.get("outOfScope")), strList(m.get("openQuestions"))
        );
    }

    private static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : v.toString();
    }

    @SuppressWarnings("unchecked")
    private static List<String> strList(Object v) {
        if (v instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }

    public record StartRequest(String sessionId, Map<String, Object> spec, String threadId) {}

    public record DecideRequest(String decision, String note) {}
}
