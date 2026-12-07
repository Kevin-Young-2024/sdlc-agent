package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementAnalysisService;
import com.example.sdlc.requirement.RequirementSpec;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 打分节点：调用分析服务的打分逻辑，产出 FeasibilityScore */
@Component
public class ScoreNode implements NodeAction {

    private final RequirementAnalysisService analysisService;

    public ScoreNode(RequirementAnalysisService analysisService) {
        this.analysisService = analysisService;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) throws Exception {
        RequirementSpec spec = (RequirementSpec) state.value("spec")
                .orElseThrow(() -> new IllegalStateException("状态中缺少 spec"));

        FeasibilityScore score = analysisService.score(spec);

        return Map.of(
                "score", score,
                "total", score.total(),
                "passed", score.passed()
        );
    }
}
