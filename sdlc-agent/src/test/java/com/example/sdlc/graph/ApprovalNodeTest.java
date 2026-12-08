package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import com.alibaba.cloud.ai.graph.checkpoint.config.SaverConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static com.alibaba.cloud.ai.graph.StateGraph.END;
import static com.alibaba.cloud.ai.graph.StateGraph.START;
import static com.alibaba.cloud.ai.graph.action.AsyncNodeAction.node_async;
import static org.assertj.core.api.Assertions.assertThat;

/** 验证 Alibaba Graph 的挂起/恢复闭环真的可用，而不只是接口能编译 */
class ApprovalNodeTest {

    private CompiledGraph graph() throws Exception {
        StateGraph g = new StateGraph(SdlcWorkflowConfig.keyStrategies());
        g.addEdge(START, "prepare");
        g.addNode("prepare", node_async(state -> Map.of("workspaceId", "ws-test")));
        g.addNode("approval", new ApprovalNode());
        g.addEdge("prepare", "approval");
        g.addEdge("approval", END);
        SaverConfig saver = SaverConfig.builder().register(MemorySaver.builder().build()).build();
        return g.compile(CompileConfig.builder().saverConfig(saver).build());
    }

    @Test
    void 暂停后可用决策恢复() throws Exception {
        CompiledGraph graph = graph();
        RunnableConfig thread = RunnableConfig.builder().threadId("t-approve").build();

        Object output = graph.invokeAndGetOutput(
                Map.of("pauseForApproval", true, "reviewPassed", true), thread).orElseThrow();

        assertThat(output).isInstanceOf(InterruptionMetadata.class);
        assertThat(graph.stateOf(thread)).isPresent();

        Map<String, Object> update = Map.of("approvalDecision", "approved");
        RunnableConfig resumed = graph.updateState(thread, update).withResume();
        OverAllState state = graph.invoke(Map.of(), resumed).orElseThrow();

        assertThat(state.value("approvalStatus", String.class)).contains("APPROVED");
        assertThat(graph.getPendingInterruption(thread)).isEmpty();
    }

    @Test
    void 拒绝也走完流程但标记需人工跟进() throws Exception {
        CompiledGraph graph = graph();
        RunnableConfig thread = RunnableConfig.builder().threadId("t-reject").build();

        Object output = graph.invokeAndGetOutput(Map.of("pauseForApproval", true), thread).orElseThrow();
        assertThat(output).isInstanceOf(InterruptionMetadata.class);

        OverAllState state = graph.invoke(Map.of(),
                graph.updateState(thread, Map.of("approvalDecision", "rejected")).withResume()).orElseThrow();

        assertThat(state.value("approvalStatus", String.class)).contains("REJECTED");
        assertThat(state.value("needHumanReview", Boolean.class)).contains(true);
    }

    @Test
    void 不传暂停参数时节点直通() throws Exception {
        CompiledGraph graph = graph();
        RunnableConfig thread = RunnableConfig.builder().threadId("t-skip").build();

        OverAllState state = graph.invoke(Map.of(), thread).orElseThrow();

        assertThat(graph.getPendingInterruption(thread)).isEmpty();
        assertThat(state.value("approvalStatus", String.class)).contains("SKIPPED");
    }

    @Test
    void 已有决策时不会二次中断() throws Exception {
        Map<String, Object> data = new HashMap<>();
        data.put("pauseForApproval", true);
        data.put("approvalDecision", "approved");
        OverAllState state = new OverAllState(data);

        assertThat(new ApprovalNode().interrupt("approval", state,
                RunnableConfig.builder().threadId("t-direct").build())).isEmpty();
    }
}
