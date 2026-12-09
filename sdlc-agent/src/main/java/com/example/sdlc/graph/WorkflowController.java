package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.example.sdlc.identity.IdentityHeaders;
import com.example.sdlc.identity.IdentitySignatureVerifier;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.identity.SessionOwnership;
import com.example.sdlc.requirement.InterviewSession;
import com.example.sdlc.requirement.RequirementAnalysisService;
import com.example.sdlc.requirement.RequirementSpec;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** 编排流程的 REST 入口：访谈结束后触发需求→设计流程 */
@RestController
@RequestMapping("/api/workflow")
public class WorkflowController {

    private final CompiledGraph graph;
    private final RequirementAnalysisService analysisService;
    private final RequestIdentity identity;
    private final SessionOwnership sessionOwnership;

    public WorkflowController(@Qualifier("requirementToDesignGraph") CompiledGraph requirementToDesignGraph,
                              RequirementAnalysisService analysisService,
                              RequestIdentity identity,
                              SessionOwnership sessionOwnership) {
        this.graph = requirementToDesignGraph;
        this.analysisService = analysisService;
        this.identity = identity;
        this.sessionOwnership = sessionOwnership;
    }

    /**
     * 从已通过的访谈会话触发设计流程。
     * 要求会话状态为 PASSED（即需求门已通过）。
     */
    @PostMapping("/design/{sessionId}")
    public Object runDesign(@PathVariable String sessionId,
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
                    "需求未通过门禁，不能进入设计。当前状态: " + session.status()
                            + "，得分: " + (session.score() == null ? "N/A" : session.score().total()));
        }
        return runGraph(session.spec());
    }

    /** 直接用工装好的 Spec 跑流程，便于测试 */
    @PostMapping("/design/from-spec")
    public Object runFromSpec(@RequestBody Map<String, Object> body) throws Exception {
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
        OverAllState state = graph.invoke(Map.of("spec", spec, "refineRound", 0))
                .orElseThrow(() -> new IllegalStateException("流程无输出"));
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
