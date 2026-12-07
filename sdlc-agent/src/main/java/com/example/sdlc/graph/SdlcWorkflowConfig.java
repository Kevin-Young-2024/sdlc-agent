package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.KeyStrategyFactory;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.state.strategy.ReplaceStrategy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;

import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * 需求 → 设计流程编排。
 *
 * 图结构：
 *   START → score → [门禁条件边]
 *                    ├─ passed → design → END
 *                    ├─ refine → score（回炉，带轮次上限）
 *                    └─ escalate → END（转人工）
 *
 * 访谈阶段（多轮人机交互）不在此图内，它在 RequirementAnalysisService 中完成。
 * 本图的输入是访谈固化的 RequirementSpec。
 */
@Configuration
public class SdlcWorkflowConfig {

    @Bean
    public CompiledGraph requirementToDesignGraph(
            ScoreNode scoreNode,
            DesignNode designNode,
            RefineNode refineNode) throws Exception {

        KeyStrategyFactory keyStrategyFactory = () -> {
            HashMap<String, KeyStrategy> strategies = new HashMap<>();
            strategies.put("spec", new ReplaceStrategy());
            strategies.put("score", new ReplaceStrategy());
            strategies.put("total", new ReplaceStrategy());
            strategies.put("passed", new ReplaceStrategy());
            strategies.put("design", new ReplaceStrategy());
            strategies.put("refineRound", new ReplaceStrategy());
            strategies.put("escalated", new ReplaceStrategy());
            strategies.put("feedback", new ReplaceStrategy());
            strategies.put("needHumanReview", new ReplaceStrategy());
            return strategies;
        };

        StateGraph graph = new StateGraph(keyStrategyFactory);

        graph.addNode("score", node_async(scoreNode));
        graph.addNode("refine", node_async(refineNode));
        graph.addNode("design", node_async(designNode));

        graph.addEdge(StateGraph.START, "score");

        // 门禁条件路由：通过→设计，未通过且可回炉→refine，已达上限→结束转人工
        graph.addConditionalEdges(
                "score",
                edge_async(state -> {
                    Boolean passed = state.value("passed", false);
                    if (passed) return "to_design";
                    int round = state.value("refineRound", 0);
                    return round >= RefineNode.MAX_REFINEMENT_ROUNDS - 1 ? "escalate" : "refine";
                }),
                java.util.Map.of(
                        "to_design", "design",
                        "refine", "refine",
                        "escalate", StateGraph.END
                )
        );

        // 回炉后重新打分（补需求由人完成，图只重新评估）
        graph.addEdge("refine", "score");
        graph.addEdge("design", StateGraph.END);

        return graph.compile(CompileConfig.builder().build());
    }
}
