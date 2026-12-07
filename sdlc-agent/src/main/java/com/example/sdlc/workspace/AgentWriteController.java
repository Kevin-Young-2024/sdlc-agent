package com.example.sdlc.workspace;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 沙箱与审批接口。
 *
 * 整类被开关控制：app.agent.write.enabled=false 时端点不存在（404），
 * 生产环境不暴露任何写入入口。
 */
@RestController
@RequestMapping("/api/agent/workspaces")
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class AgentWriteController {

    private final WorkspaceRegistry registry;
    private final DeliveryService delivery;
    private final CodeService codeService;
    private final WriteProperties props;

    public AgentWriteController(WorkspaceRegistry registry, DeliveryService delivery,
                                CodeService codeService, WriteProperties props) {
        this.registry = registry;
        this.delivery = delivery;
        this.codeService = codeService;
        this.props = props;
    }

    public record CommitRequest(String token, String message) {
    }

    public record PullRequestRequest(String title, String body) {
    }

    public record ImplementRequest(String instruction) {
    }

    @PostMapping
    public Map<String, Object> create() {
        ManagedWorkspace ws = registry.create();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("workspaceId", ws.id());
        resp.put("branch", ws.sandbox().branch());
        resp.put("baseCommit", ws.sandbox().baseCommit());
        resp.put("state", ws.state());
        resp.put("limits", Map.of(
                "maxFiles", props.getMaxFilesPerSession(),
                "maxLinesPerFile", props.getMaxLinesPerFile(),
                "maxDiffLines", props.getMaxDiffLines()
        ));
        return resp;
    }

    @GetMapping("/{id}")
    public Map<String, Object> status(@PathVariable String id) {
        ManagedWorkspace ws = registry.get(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("workspaceId", ws.id());
        resp.put("branch", ws.sandbox().branch());
        resp.put("state", ws.state());
        resp.put("filesTouched", ws.budget().touchedCount());
        resp.put("dirty", ws.sandbox().isDirty());
        resp.put("pushed", ws.isPushed());
        if (ws.pending() != null) {
            resp.put("pending", Map.of(
                    "fileCount", ws.pending().fileCount(),
                    "diffHash", ws.pending().diffHash(),
                    "summary", ws.pending().summary()
            ));
        }
        return resp;
    }

    /** 只读查看当前改动，不改变状态 */
    @GetMapping("/{id}/changes")
    public ChangeSet changes(@PathVariable String id) {
        return registry.get(id).peek();
    }

    /** 让模型在这个沙箱里按自然语言指令改代码 */
    @PostMapping("/{id}/implement")
    public CodeService.CodeResult implement(@PathVariable String id, @RequestBody ImplementRequest req) {
        if (req.instruction() == null || req.instruction().isBlank()) {
            throw WorkspaceException.rejected("instruction 不能为空");
        }
        return codeService.implementIn(registry.get(id), req.instruction());
    }

    /** 冻结变更集，进入待审批 */
    @PostMapping("/{id}/submit")
    public ChangeSet submit(@PathVariable String id) {
        return delivery.submit(id);
    }

    @PostMapping("/{id}/approve")
    public Map<String, Object> approve(@PathVariable String id) {
        ManagedWorkspace.Approval a = delivery.approve(id);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("token", a.token());
        resp.put("diffHash", a.diffHash());
        resp.put("expiresAt", a.expiresAt());
        resp.put("next", "POST /api/agent/workspaces/" + id + "/commit {token, message}");
        return resp;
    }

    @PostMapping("/{id}/reject")
    public Map<String, Object> reject(@PathVariable String id) {
        delivery.reject(id);
        return Map.of("workspaceId", id, "state", ManagedWorkspace.State.DIRTY);
    }

    @PostMapping("/{id}/commit")
    public DeliveryService.CommitResult commit(@PathVariable String id, @RequestBody CommitRequest req) {
        return delivery.commit(id, req.token(), req.message());
    }

    @PostMapping("/{id}/push")
    public Map<String, Object> push(@PathVariable String id) {
        return delivery.push(id);
    }

    @PostMapping("/{id}/pull-request")
    public Map<String, Object> pullRequest(@PathVariable String id,
                                           @RequestBody(required = false) PullRequestRequest req) {
        GitHubClient.PullRequest pr = delivery.openPullRequest(
                id, req == null ? null : req.title(), req == null ? null : req.body());
        return Map.of("url", pr.url(), "number", pr.number(), "head", pr.head());
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> discard(@PathVariable String id) {
        delivery.discard(id);
        return ResponseEntity.ok(Map.of("workspaceId", id, "state", "DESTROYED"));
    }
}
