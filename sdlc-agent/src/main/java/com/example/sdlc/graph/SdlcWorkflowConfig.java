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
 * 需求 → 设计流程编排（写工具关闭时使用的原图，行为保持不变）。
 *
 * 图结构：
 *   START → score → [门禁条件边]
 *                    ├─ passed → design → END
 *                    ├─ refine → score（回炉，带轮次上限）
 *                    └─ escalate → END（转人工）
 *
 * 访谈阶段（多轮人机交互）不在此图内，它在 RequirementAnalysisService 中完成。
 * 本图的输入是访谈固化的 RequirementSpec。
 *
 * 写工具开启时，CodeWorkflowConfig 另外注册一张全流程图，复用这里的公共前半段。
 */
@Configuration
public class SdlcWorkflowConfig {

    /** 两张图共用的状态键。新增键只影响写入，不改动原图拓扑 */
    static KeyStrategyFactory keyStrategies() {
        return () -> {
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
            strategies.put("workspaceId", new ReplaceStrategy());
            strategies.put("codeResult", new ReplaceStrategy());
            strategies.put("changes", new ReplaceStrategy());
            strategies.put("reviewPassed", new ReplaceStrategy());
            strategies.put("reviewRound", new ReplaceStrategy());
            strategies.put("reviewEscalated", new ReplaceStrategy());
            strategies.put("reviewFeedback", new ReplaceStrategy());
            strategies.put("reviewIssues", new ReplaceStrategy());
            // 编译校验与图内审批断点。暂停参数由调用方显式给，默认不暂停
            strategies.put("compileCheck", new ReplaceStrategy());
            strategies.put("workspacePath", new ReplaceStrategy());
            strategies.put("pauseForApproval", new ReplaceStrategy());
            strategies.put("approvalDecision", new ReplaceStrategy());
            strategies.put("approvalNote", new ReplaceStrategy());
            strategies.put("approvalStatus", new ReplaceStrategy());
            return strategies;
        };
    }

    /** 公共前半段：START → score → 门禁 → design（design 的出口由各图自己接） */
    static void addFrontHalf(StateGraph graph, ScoreNode scoreNode, DesignNode designNode,
                             RefineNode refineNode) throws Exception {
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
    }

    @Bean
    public CompiledGraph requirementToDesignGraph(
            ScoreNode scoreNode,
            DesignNode designNode,
            RefineNode refineNode) throws Exception {

        StateGraph graph = new StateGraph(keyStrategies());
        addFrontHalf(graph, scoreNode, designNode, refineNode);
        graph.addEdge("design", StateGraph.END);

        return graph.compile(CompileConfig.builder().build());
    }
}
