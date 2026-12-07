package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 回炉节点：门禁未通过时，记录低分维度与轮次。
 * 真正的"补需求"需要人参与，Graph 只负责把问题结构化抛出，不做自动编造。
 */
@Component
public class RefineNode implements NodeAction {

    public static final int MAX_REFINEMENT_ROUNDS = 2;

    @Override
    public Map<String, Object> apply(OverAllState state) throws Exception {
        int round = state.value("refineRound", 0);
        FeasibilityScore score = (FeasibilityScore) state.value("score")
                .orElseThrow(() -> new IllegalStateException("状态中缺少 score"));
        RequirementSpec spec = (RequirementSpec) state.value("spec")
                .orElseThrow(() -> new IllegalStateException("状态中缺少 spec"));

        int nextRound = round + 1;
        boolean escalated = nextRound >= MAX_REFINEMENT_ROUNDS;

        String feedback = buildFeedback(score, spec);

        return Map.of(
                "refineRound", nextRound,
                "escalated", escalated,
                "feedback", feedback
        );
    }

    /** 把低分维度转成可操作的补充要求 */
    private String buildFeedback(FeasibilityScore s, RequirementSpec spec) {
        StringBuilder sb = new StringBuilder("需求未通过门禁，需在以下方面补充：\n");
        if (s.clarity() < 60) sb.append("- 需求清晰度不足：").append(spec.openQuestions()).append('\n');
        if (s.repoMatch() < 60) sb.append("- 与现有项目匹配度低，需确认是否选错仓库或调整需求范围\n");
        if (s.changeScope() < 60) sb.append("- 改动范围过大，需垂直切片拆分为可独立交付的小需求\n");
        if (s.complexity() < 60) sb.append("- 技术复杂度偏高，需简化方案或引入外部能力\n");
        if (s.externalDeps() < 60) sb.append("- 外部依赖过多，需确认依赖可用性\n");
        if (s.risk() < 60) sb.append("- 风险等级偏高，需补充安全与合规约束\n");
        if (s.deliveryForm() < 60) sb.append("- 交付形态不清晰，需明确可验证的验收方式\n");
        if (s.reasoning() != null) sb.append("\n评分理由：").append(s.reasoning());
        return sb.toString();
    }
}
