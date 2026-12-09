package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.example.sdlc.identity.IdentityHeaders;
import com.example.sdlc.identity.IdentitySignatureVerifier;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.identity.SessionOwnership;
import com.example.sdlc.requirement.InterviewSession;
import com.example.sdlc.requirement.RequirementAnalysisService;
import com.example.sdlc.requirement.RequirementSpec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 全流程图（含编码 + 自审）的 REST 入口。写工具关闭时整类不注册。
 *
 * 图只跑到"自审通过 + 变更集就绪"。审批、提交、推送、建 PR 仍是图外的人工步骤，
 * 走 /api/agent/workspaces/{id}/... 端点。
 */
@RestController
@RequestMapping("/api/workflow")
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class WorkflowCodeController {

    private final CompiledGraph graph;
    private final RequirementAnalysisService analysisService;
    private final RequestIdentity identity;
    private final SessionOwnership sessionOwnership;

    public WorkflowCodeController(@Qualifier("requirementToCodeGraph") CompiledGraph graph,
                                  RequirementAnalysisService analysisService,
                                  RequestIdentity identity,
                                  SessionOwnership sessionOwnership) {
        this.graph = graph;
        this.analysisService = analysisService;
        this.identity = identity;
        this.sessionOwnership = sessionOwnership;
    }

    /** 从已通过需求门的访谈会话触发：需求 → 设计 → 编码 → 自审 */
    @PostMapping("/implement/{sessionId}")
    public Object implement(@PathVariable String sessionId,
                            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
                            @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
                            @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
                            @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid)
            throws Exception {
        String owner = IdentityHeaders.of(userId, timestamp, signature, kid).resolve(identity);
        sessionOwnership.requireOwner(sessionId, owner);
        InterviewSession session = analysisService.getSession(sessionId, owner);
        if (session.status() != InterviewSession.Status.PASSED) {
            throw new IllegalStateException(
                    "需求未通过门禁，不能进入编码。当前状态: " + session.status());
        }
        return runGraph(session.spec());
    }

    /** 直接用工装好的 Spec 跑全流程，便于测试 */
    @PostMapping("/implement/from-spec")
    public Object implementFromSpec(@RequestBody Map<String, Object> body) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> specMap = (Map<String, Object>) body.get("spec");
        if (specMap == null) {
            throw new IllegalArgumentException("spec 不能为空");
        }
        RequirementSpec spec = new RequirementSpec(
                str(specMap, "id"), str(specMap, "title"), str(specMap, "targetUser"),
                str(specMap, "businessRule"), str(specMap, "acceptanceCriteria"),
                strList(specMap.get("outOfScope")), strList(specMap.get("openQuestions"))
        );
        return runGraph(spec);
    }

    private Map<String, Object> runGraph(RequirementSpec spec) throws Exception {
        // 图带检查点保存器，每次同步运行用独立 threadId，避免与其他会话串线
        RunnableConfig config = RunnableConfig.builder()
                .threadId("sync-" + java.util.UUID.randomUUID()).build();
        OverAllState state = graph.invoke(
                Map.of("spec", spec, "refineRound", 0, "reviewRound", 0, "pauseForApproval", false),
                config).orElseThrow(() -> new IllegalStateException("流程无输出"));
        return state.data();
    }

    private static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : v.toString();
    }

    @SuppressWarnings("unchecked")
    private static java.util.List<String> strList(Object v) {
        if (v instanceof java.util.List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return java.util.List.of();
    }
}
