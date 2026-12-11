package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.action.AsyncNodeActionWithConfig;
import com.alibaba.cloud.ai.graph.action.InterruptableAction;
import com.alibaba.cloud.ai.graph.action.InterruptionMetadata;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * 图内人工审批断点。
 *
 * 只有调用方显式传 pauseForApproval=true 时才挂起——老入口 /api/workflow/implement/*
 * 不传这个键，节点直接放行，行为完全不变。
 *
 * 恢复方式沿用 Alibaba Graph 的标准做法：
 *   graph.updateState(thread, Map.of("approvalDecision", "approved")) → config.withResume()
 * 决策写进状态后 interrupt() 看到 approvalDecision 已存在，不再中断。
 *
 * 本节点只判定"批准/驳回"，不发放凭证、也不碰 git。冻结变更集与审批 token 由
 * Controller 在恢复后复用既有的 WorkspaceRegistry 流程完成，避免把一次性凭证
 * 写进可被读取的图状态。
 */
@Component
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class ApprovalNode implements AsyncNodeActionWithConfig, InterruptableAction {

    @Override
    public Optional<InterruptionMetadata> interrupt(String nodeId, OverAllState state, RunnableConfig config) {
        Boolean pause = state.value("pauseForApproval", false);
        if (!Boolean.TRUE.equals(pause)) {
            return Optional.empty();
        }
        if (state.value("approvalDecision").isPresent()) {
            return Optional.empty();
        }
        return Optional.of(InterruptionMetadata.builder(nodeId, state).build());
    }

    @Override
    public CompletableFuture<Map<String, Object>> apply(OverAllState state, RunnableConfig config) {
        com.example.sdlc.workspace.LeaseGuard.ensureHeld();
        String decision = state.value("approvalDecision", String.class).orElse("SKIPPED");
        if ("approved".equalsIgnoreCase(decision)) {
            return CompletableFuture.completedFuture(Map.of(
                    "approvalStatus", "APPROVED",
                    "needHumanReview", false));
        }
        if ("rejected".equalsIgnoreCase(decision)) {
            return CompletableFuture.completedFuture(Map.of(
                    "approvalStatus", "REJECTED",
                    "needHumanReview", true));
        }
        return CompletableFuture.completedFuture(Map.of(
                "approvalStatus", "SKIPPED",
                "needHumanReview", false));
    }
}
