package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.example.sdlc.requirement.InterviewSession;
import com.example.sdlc.requirement.RequirementAnalysisService;
import com.example.sdlc.requirement.RequirementSpec;
import com.example.sdlc.workspace.ChangeSet;
import com.example.sdlc.workspace.ManagedWorkspace;
import com.example.sdlc.workspace.WorkspaceRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 图内审批断点的 REST 入口。
 *
 * start → 图跑到 approval 节点挂起，返回 threadId
 * status → 查询挂起状态与待审批变更集
 * decide → 把决策写进检查点，withResume 继续跑；批准后复用既有 freeze/approve 发放 token
 *
 * threadId 是恢复凭证。本项目没有用户认证，因此只做存在性校验，不校验归属；
 * 多用户场景必须补上身份绑定，否则可越权恢复他人会话。
 */
@RestController
@RequestMapping("/api/workflow/approvals")
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class WorkflowApprovalController {

    private final CompiledGraph graph;
    private final WorkspaceRegistry registry;
    private final RequirementAnalysisService analysisService;

    /**
     * 中断索引。Graph 的 invoke 会把 InterruptionMetadata 作为输出返回，但不会在
     * getPendingInterruption 里留下可跨请求查询的标记，因此这里显式登记。
     * MemorySaver 本身也是进程内的，二者生命周期一致。
     */
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    public WorkflowApprovalController(@Qualifier("requirementToCodeGraph") CompiledGraph graph,
                                      WorkspaceRegistry registry,
                                      RequirementAnalysisService analysisService) {
        this.graph = graph;
        this.registry = registry;
        this.analysisService = analysisService;
    }

    /** 启动一次带审批断点的新流程 */
    @PostMapping("/start")
    public Map<String, Object> start(@RequestBody StartRequest req) throws Exception {
        RequirementSpec spec = resolveSpec(req);
        String threadId = (req.threadId() == null || req.threadId().isBlank())
                ? "approval-" + UUID.randomUUID() : req.threadId();
        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();

        Map<String, Object> input = new HashMap<>();
        input.put("spec", spec);
        input.put("refineRound", 0);
        input.put("reviewRound", 0);
        input.put("pauseForApproval", true);

        Object output = graph.invokeAndGetOutput(input, config).orElse(null);
        OverAllState state = graph.getState(config).state();
        String workspaceId = state.value("workspaceId", String.class).orElse("");
        Map<String, Object> changes = summary(state);

        boolean waiting = output instanceof InterruptionMetadata;
        if (waiting) {
            pending.put(threadId, new Pending(workspaceId, changes));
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
    public Map<String, Object> status(@PathVariable String threadId) {
        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
        Pending waiting = pending.get(threadId);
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

    /** 提交决策并恢复流程 */
    @PostMapping("/{threadId}/decide")
    public Map<String, Object> decide(@PathVariable String threadId,
                                      @RequestBody DecideRequest req) throws Exception {
        RunnableConfig config = RunnableConfig.builder().threadId(threadId).build();
        Pending waiting = pending.get(threadId);
        if (waiting == null) {
            throw new IllegalStateException("线程 " + threadId + " 没有待处理的审批断点");
        }
        String decision = req.decision() == null ? "" : req.decision().trim().toLowerCase();
        if (!decision.equals("approved") && !decision.equals("rejected")) {
            throw new IllegalArgumentException("decision 只能是 approved 或 rejected");
        }

        Map<String, Object> update = new HashMap<>();
        update.put("approvalDecision", decision);
        if (req.note() != null) {
            update.put("approvalNote", req.note());
        }
        RunnableConfig updated = graph.updateState(config, update);
        OverAllState state = graph.invoke(Map.of(), updated.withResume())
                .orElseThrow(() -> new IllegalStateException("恢复后流程无输出"));
        pending.remove(threadId);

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
        ManagedWorkspace ws = registry.get(id);
        if (ws.state() == ManagedWorkspace.State.PENDING) {
            return ws.approve().token();
        }
        ws.freeze();
        return ws.approve().token();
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

    private RequirementSpec resolveSpec(StartRequest req) {
        if (req.sessionId() != null && !req.sessionId().isBlank()) {
            InterviewSession session = analysisService.getSession(req.sessionId());
            if (session == null) {
                throw new IllegalArgumentException("会话不存在: " + req.sessionId());
            }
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

    private record Pending(String workspaceId, Map<String, Object> changes) {}

    public record StartRequest(String sessionId, Map<String, Object> spec, String threadId) {}

    public record DecideRequest(String decision, String note) {}
}
