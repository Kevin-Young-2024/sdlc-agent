package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;

import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * 写工具开启时才注册的全流程图。
 *
 *   START → score → [门禁] → design → code → selfReview → [自审门禁]
 *                                    ↑                      ├─ passed → END
 *                                    └────── retry ──────────┴─ escalated → END
 *
 * 与需求→设计图分开注册有两个原因：
 * 1. CodeNode 依赖的 CodeService / WorkspaceRegistry 在写工具关闭时不存在，
 *    直接注入会让默认配置连设计流程都启动失败；
 * 2. 人工审批是异步的，不进 Graph。图结束于"自审通过 + 变更集就绪"，
 *    后续 submit/approve/commit/push/PR 仍由 AgentWriteController 驱动。
 */
@Configuration
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class CodeWorkflowConfig {

    @Bean
    public CompiledGraph requirementToCodeGraph(
            ScoreNode scoreNode,
            DesignNode designNode,
            RefineNode refineNode,
            CodeNode codeNode,
            SelfReviewNode selfReviewNode) throws Exception {

        StateGraph graph = new StateGraph(SdlcWorkflowConfig.keyStrategies());
        SdlcWorkflowConfig.addFrontHalf(graph, scoreNode, designNode, refineNode);

        graph.addNode("code", node_async(codeNode));
        graph.addNode("selfReview", node_async(selfReviewNode));

        graph.addEdge("design", "code");
        graph.addEdge("code", "selfReview");

        graph.addConditionalEdges(
                "selfReview",
                edge_async(state -> {
                    Boolean passed = state.value("reviewPassed", false);
                    if (passed) return "finish";
                    Boolean escalated = state.value("reviewEscalated", false);
                    return escalated ? "finish" : "retry";
                }),
                Map.of(
                        "finish", StateGraph.END,
                        "retry", "code"
                )
        );

        return graph.compile(CompileConfig.builder().build());
    }
}
