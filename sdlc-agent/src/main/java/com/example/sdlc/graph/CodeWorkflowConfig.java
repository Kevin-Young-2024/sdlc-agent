package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.checkpoint.BaseCheckpointSaver;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.h2.CreateOption;
import com.alibaba.cloud.ai.graph.checkpoint.savers.h2.H2Saver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

import java.util.Map;

import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;

/**
 * 写工具开启时才注册的全流程图。
 *
 *   START → score → [门禁] → design → code → selfReview → [自审门禁]
 *                                    ↑                      ├─ passed → approval → END
 *                                    └────── retry ──────────┴─ escalated → END
 *
 * approval 节点默认直通；只有 pauseForApproval=true 时才挂起等人工决策。
 * 检查点默认落 H2（H2Saver），进程重启后未决审批仍可恢复；
 * app.session.store=memory 时退回 MemorySaver。
 * 恢复后的冻结变更集、token 发放仍走既有 WorkspaceRegistry，图内不放一次性凭证。
 *
 * 与需求→设计图分开注册有两个原因：
 * 1. CodeNode 依赖的 CodeService / WorkspaceRegistry 在写工具关闭时不存在，
 *    直接注入会让默认配置连设计流程都启动失败；
 * 2. 原图不加载检查点保存器，保持需求→设计流程的轻量与行为不变。
 */
@Configuration
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class CodeWorkflowConfig {

    /** 便捷重载：不需要自定义审批节点时使用，也兼容原有拓扑单测 */
    CompiledGraph requirementToCodeGraph(
            ScoreNode scoreNode,
            DesignNode designNode,
            RefineNode refineNode,
            CodeNode codeNode,
            SelfReviewNode selfReviewNode) throws Exception {
        // 拓扑单测只要图结构，不给检查点持久化
        return requirementToCodeGraph(scoreNode, designNode, refineNode, codeNode,
                selfReviewNode, new ApprovalNode(), null, "memory");
    }

    @Bean
    public CompiledGraph requirementToCodeGraph(
            ScoreNode scoreNode,
            DesignNode designNode,
            RefineNode refineNode,
            CodeNode codeNode,
            SelfReviewNode selfReviewNode,
            ApprovalNode approvalNode,
            DataSource dataSource,
            @Value("${app.session.store:jdbc}") String sessionStore) throws Exception {

        StateGraph graph = new StateGraph(SdlcWorkflowConfig.keyStrategies());
        SdlcWorkflowConfig.addFrontHalf(graph, scoreNode, designNode, refineNode);

        graph.addNode("code", node_async(codeNode));
        graph.addNode("selfReview", node_async(selfReviewNode));
        graph.addNode("approval", approvalNode);

        graph.addEdge("design", "code");
        graph.addEdge("code", "selfReview");
        graph.addEdge("approval", StateGraph.END);

        graph.addConditionalEdges(
                "selfReview",
                edge_async(state -> {
                    Boolean passed = state.value("reviewPassed", false);
                    if (passed) return "approve";
                    Boolean escalated = state.value("reviewEscalated", false);
                    return escalated ? "escalate" : "retry";
                }),
                Map.of(
                        "approve", "approval",
                        "escalate", StateGraph.END,
                        "retry", "code"
                )
        );

        SaverConfig saver = SaverConfig.builder()
                .register(checkpointSaver(dataSource, sessionStore))
                .build();
        return graph.compile(CompileConfig.builder().saverConfig(saver).build());
    }

    /**
     * 检查点保存器：jdbc 会话存储时用 H2Saver 持久化，否则用内存实现。
     * 检查点表由 H2Saver 自己建（CREATE_IF_NOT_EXISTS），不需要写进 schema.sql。
     */
    private static BaseCheckpointSaver checkpointSaver(DataSource dataSource, String sessionStore) {
        if ("memory".equalsIgnoreCase(sessionStore) || dataSource == null) {
            return MemorySaver.builder().build();
        }
        return H2Saver.builder()
                .dataSource(dataSource)
                .createOption(CreateOption.CREATE_IF_NOT_EXISTS)
                .build();
    }
}
