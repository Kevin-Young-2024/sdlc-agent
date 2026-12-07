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

    /** 启动清理：worktree 目录已存在但注册表是空的，说明上次进程异常退出 */
    @PostConstruct
    void cleanupOrphans() {
        Path root = Paths.get(props.getWorkspaceDir()).toAbsolutePath().normalize();
        if (!Files.isDirectory(root)) {
            return;
        }
        try (Stream<Path> dirs = Files.list(root)) {
            dirs.filter(Files::isDirectory)
                    .filter(p -> p.getFileName().toString().startsWith("ws-"))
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

    @PreDestroy
    void shutdown() {
        workspaces.keySet().forEach(id -> {
            try {
                workspaces.get(id).destroy();
            } catch (RuntimeException e) {
                log.warn("关闭时清理沙箱 {} 失败: {}", id, e.getMessage());
            }
        });
        workspaces.clear();
    }
}
