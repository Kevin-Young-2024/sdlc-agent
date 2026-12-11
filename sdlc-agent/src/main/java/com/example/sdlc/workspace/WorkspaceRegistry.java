package com.example.sdlc.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * 沙箱注册表。内存持有活跃沙箱，启动时清理上次异常退出留下的孤儿 worktree。
 *
 * bean 由 {@link WorkspaceGovernanceConfig} 声明（需要额外注入"待审批沙箱"查询）。
 */
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class WorkspaceRegistry {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceRegistry.class);

    private final Map<String, ManagedWorkspace> workspaces = new ConcurrentHashMap<>();
    private final WriteProperties props;
    private final Path mainRepo;
    /** 待审批断点查询，可为 null（不启用写工具审批时） */
    private final Supplier<Set<String>> pendingLookup;
    private static final String ALL = "\u0000all";
    /**
     * 活跃度标记存放目录名，与 ws-* 沙箱同级。
     * 不能把标记写进 worktree 根目录：collect() 会 git add -A，
     * 标记文件会被当成交付内容，还会破坏审批绑定的 diff 指纹。
     */
    static final String ACTIVITY_DIR = ".activity";

    public WorkspaceRegistry(WriteProperties props,
                             @Value("${app.repository.root:${user.dir}}") String repositoryRoot) {
        this(props, repositoryRoot, null);
    }

    /** 供测试注入"哪些沙箱还在等审批"，避免为它引入对 graph 包的反向依赖 */
    WorkspaceRegistry(WriteProperties props, String repositoryRoot, Supplier<Set<String>> pendingLookup) {
        this.props = props;
        this.mainRepo = Paths.get(repositoryRoot).toAbsolutePath().normalize();
        this.pendingLookup = pendingLookup;
    }

    public ManagedWorkspace create() {
        WorkspaceSandbox sandbox = WorkspaceSandbox.create(mainRepo, props);
        ManagedWorkspace ws = new ManagedWorkspace(sandbox, props, () -> touch(sandbox.dir()));
        workspaces.put(ws.id(), ws);
        touch(ws.dir());
        return ws;
    }

    public ManagedWorkspace get(String id) {
        ManagedWorkspace ws = workspaces.get(id);
        if (ws == null) {
            throw new WorkspaceException("沙箱不存在: " + id, true);
        }
        touch(ws.dir());
        return ws;
    }

    public void remove(String id) {
        ManagedWorkspace ws = get(id);
        ws.destroy();
        workspaces.remove(id);
        try {
            Files.deleteIfExists(activityFile(id));
        } catch (IOException e) {
            log.warn("删除沙箱活跃标记失败 {}: {}", id, e.getMessage());
        }
    }

    public int activeCount() {
        return workspaces.size();
    }

    /**
     * 清理孤儿沙箱。
     *
     * 注意：不能无差别删除——目录可能属于一个即将被恢复的审批断点。
     * 原实现只按"创建超过 7 天"判断，后果是异常中断产生的目录最长残留一周，
     * 而真正的活跃断点也只靠"7 天"这一条粗糙的线来保护。
     *
     * 现在改为按**活跃度**判断，三个条件同时满足才回收：
     * 1. 不在内存注册表里（本进程没在用）；
     * 2. 没有对应的待审批断点（库里 approval_thread 还等着人决策）；
     * 3. 目录超过静默期未被触碰（{@code workspace-orphan-grace-minutes}，默认 2 小时）。
     *
     * 活跃度用显式的 {@code .last-used} 标记文件，而不是目录 mtime：
     * 备份/同步工具会批量刷新目录 mtime，让一个几天没动过的僵尸目录看起来"刚刚还在用"，
     * 从而一直逃过回收。标记文件只有本服务在真正触碰沙箱时写入，可信度高得多。
     * 老目录没有标记文件时退回目录 mtime，保持升级兼容。
     */
    @PostConstruct
    void cleanupOrphans() {
        Path root = Paths.get(props.getWorkspaceDir()).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return;
        }
        Set<String> pending = pendingWorkspaceIds();
        try (Stream<Path> dirs = Files.list(root)) {
            Instant cutoff = Instant.now().minus(Duration.ofMinutes(
                    Math.max(1, props.getWorkspaceOrphanGraceMinutes())));
            dirs.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith("ws-"))
                    .filter(p -> !isActive(p.getFileName().toString(), pending))
                    .filter(p -> isOlderThan(p, cutoff))
                    .forEach(p -> {
                        GitCommand.Result r = GitCommand.run(
                                mainRepo, "worktree", "remove", "--force", p.toString());
                        if (r.ok()) {
                            try {
                                Files.deleteIfExists(activityFile(p.getFileName().toString()));
                            } catch (IOException ignored) {
                                // 沙箱已删，遗留一个标记文件不影响正确性
                            }
                            log.info("清理孤儿沙箱: {}", p.getFileName());
                        } else {
                            log.warn("孤儿沙箱清理失败: {} - {}", p.getFileName(), r.output().trim());
                        }
                    });
            GitCommand.run(mainRepo, "worktree", "prune");
        } catch (IOException e) {
            log.warn("扫描沙箱目录失败: {}", e.getMessage());
        }
    }

    /** 本进程持有或仍有待审批断点的沙箱，一律不回收 */
    private boolean isActive(String id, Set<String> pendingWorkspaceIds) {
        return workspaces.containsKey(id)
                || pendingWorkspaceIds.contains(id)
                || pendingWorkspaceIds.contains(ALL);
    }

    /**
     * 库里还有哪些沙箱在等审批。
     *
     * 查询失败时返回"全部视为活跃"——宁可不清理（占点磁盘），也不能把
     * 别人的断点删掉（不可恢复）。这是清理类逻辑应有的保守方向。
     */
    private Set<String> pendingWorkspaceIds() {
        if (pendingLookup == null) {
            return Set.of();
        }
        try {
            return pendingLookup.get();
        } catch (RuntimeException e) {
            log.warn("查询待审批断点失败，本轮不清理任何沙箱: {}", e.getMessage());
            // 查询失败 → 返回一个必然包含所有 id 的哨兵集合，让 isActive 恒为真
            return Set.of(ALL);
        }
    }

    private boolean isOlderThan(Path dir, Instant cutoff) {
        Instant lastUsed = lastUsed(dir);
        return lastUsed != null && lastUsed.isBefore(cutoff);
    }

    /** 沙箱最后一次被本服务使用的时刻：优先标记文件，老目录退回 mtime */
    private Instant lastUsed(Path dir) {
        Path marker = activityFile(dir.getFileName().toString());
        if (Files.isRegularFile(marker)) {
            try {
                String value = Files.readString(marker, java.nio.charset.StandardCharsets.UTF_8).trim();
                return Instant.parse(value);
            } catch (IOException | RuntimeException e) {
                // 标记损坏时保守处理：当成刚用过，不删除
                log.warn("沙箱活跃标记损坏，本轮保留 {}: {}", dir.getFileName(), e.getMessage());
                return Instant.now();
            }
        }
        try {
            return Files.getLastModifiedTime(dir).toInstant();
        } catch (IOException e) {
            return null;
        }
    }

    private Path activityFile(String id) {
        return Paths.get(props.getWorkspaceDir()).toAbsolutePath().normalize()
                .resolve(ACTIVITY_DIR).resolve(id);
    }

    /** 每次真正使用沙箱时刷新标记。失败只记日志：标记写不进去不该让业务操作失败 */
    private void touch(Path dir) {
        if (dir == null) {
            return;
        }
        try {
            Path marker = activityFile(dir.getFileName().toString());
            Files.createDirectories(marker.getParent());
            Files.writeString(marker, Instant.now().toString(),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            log.warn("刷新沙箱活跃标记失败 {}: {}", dir.getFileName(), e.getMessage());
        }
    }

    /**
     * 重新挂载已存在的沙箱。审批断点可以持久化，但沙箱是进程内对象，
     * 重启后必须按 id 把它重新接回注册表，否则断点恢复时会报"沙箱不存在"。
     *
     * @param id      workspaceId，同时是分支名后缀与目录名
     * @param baseRef base 引用名，用于漂移检测
     */
    public ManagedWorkspace reattach(String id, String baseRef) {
        ManagedWorkspace existing = workspaces.get(id);
        if (existing != null) {
            return existing;
        }
        String branch = props.getGit().getBranchPrefix() + id;
        WorkspaceSandbox sandbox = WorkspaceSandbox.reattach(mainRepo, props, id, branch, baseRef);
        ManagedWorkspace ws = new ManagedWorkspace(sandbox, props, () -> touch(sandbox.dir()));
        workspaces.put(id, ws);
        touch(ws.dir());
        return ws;
    }

    /** 仅本进程持有的沙箱（供孤儿回收之外的地方判断"是否在用"） */
    public boolean isLoaded(String id) {
        return workspaces.containsKey(id);
    }

    /** 目录是否还在（重新挂载前的预检） */
    public boolean existsOnDisk(String id) {
        return Files.isDirectory(Paths.get(props.getWorkspaceDir()).toAbsolutePath().normalize().resolve(id));
    }

    /**
     * 关闭时不销毁沙箱。
     *
     * 早期实现会在停机时 destroy 所有 worktree——那会让"重启后恢复审批断点"
     * 永远失败：检查点还在，沙箱里的变更集却已被删。
     * 现在由 {@link #cleanupOrphans()} 在启动时统一回收确实没人用的孤儿目录。
     */
    @PreDestroy
    void shutdown() {
        log.info("应用停止，保留 {} 个沙箱工作区以便重启后恢复", workspaces.size());
        workspaces.clear();
    }
}
