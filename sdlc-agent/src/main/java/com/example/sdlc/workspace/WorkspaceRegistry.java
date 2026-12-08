package com.example.sdlc.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 沙箱注册表。内存持有活跃沙箱，启动时清理上次异常退出留下的孤儿 worktree。
 */
@Component
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class WorkspaceRegistry {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceRegistry.class);

    private final Map<String, ManagedWorkspace> workspaces = new ConcurrentHashMap<>();
    private final WriteProperties props;
    private final Path mainRepo;

    public WorkspaceRegistry(WriteProperties props,
                             @Value("${app.repository.root:${user.dir}}") String repositoryRoot) {
        this.props = props;
        this.mainRepo = Paths.get(repositoryRoot).toAbsolutePath().normalize();
    }

    public ManagedWorkspace create() {
        WorkspaceSandbox sandbox = WorkspaceSandbox.create(mainRepo, props);
        ManagedWorkspace ws = new ManagedWorkspace(sandbox, props);
        workspaces.put(ws.id(), ws);
        return ws;
    }

    public ManagedWorkspace get(String id) {
        ManagedWorkspace ws = workspaces.get(id);
        if (ws == null) {
            throw new WorkspaceException("沙箱不存在: " + id, true);
        }
        return ws;
    }

    public void remove(String id) {
        ManagedWorkspace ws = get(id);
        ws.destroy();
        workspaces.remove(id);
    }

    public int activeCount() {
        return workspaces.size();
    }

    /**
     * 启动清理孤儿沙箱。
     *
     * 注意：不能无差别删除——目录可能属于一个即将被恢复的审批断点。
     * 这里只清"创建超过 7 天"的目录，给恢复留足窗口；
     * 真正用完的沙箱由用户显式丢弃（DELETE /api/agent/workspaces/{id}）。
     */
    @PostConstruct
    void cleanupOrphans() {
        Path root = Paths.get(props.getWorkspaceDir()).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> dirs = Files.list(root)) {
            java.time.Instant cutoff = java.time.Instant.now().minus(java.time.Duration.ofDays(7));
            dirs.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith("ws-"))
                    .filter(p -> isOlderThan(p, cutoff))
                    .forEach(p -> {
                        GitCommand.Result r = GitCommand.run(
                                mainRepo, "worktree", "remove", "--force", p.toString());
                        if (r.ok()) {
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

    private boolean isOlderThan(Path dir, java.time.Instant cutoff) {
        try {
            return Files.getLastModifiedTime(dir).toInstant().isBefore(cutoff);
        } catch (IOException e) {
            return false;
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
        ManagedWorkspace ws = new ManagedWorkspace(sandbox, props);
        workspaces.put(id, ws);
        return ws;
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
