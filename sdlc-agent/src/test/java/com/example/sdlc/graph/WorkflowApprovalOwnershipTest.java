package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.state.StateSnapshot;
import com.example.sdlc.GlobalExceptionHandler;
import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.identity.IdentitySignatureVerifier;
import com.example.sdlc.identity.IdentityProperties;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.identity.SessionOwnership;
import com.example.sdlc.requirement.RequirementAnalysisService;
import com.example.sdlc.workspace.WorkflowLease;
import com.example.sdlc.workspace.WorkspaceRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Controller 层的归属拦截：越权请求不得触碰图状态、检查点或模型 */
@ExtendWith(MockitoExtension.class)
class WorkflowApprovalOwnershipTest {

    @Mock
    private CompiledGraph graph;
    @Mock
    private WorkspaceRegistry registry;
    @Mock
    private RequirementAnalysisService analysisService;
    @Mock
    private StateSnapshot snapshot;
    @Mock
    private OverAllState state;

    private IdentityProperties props;
    private ApprovalOwnership ownership;
    private SessionOwnership sessionOwnership;
    @Mock
    private ApprovalThreadRepository pendingRepository;
    @Mock
    private WorkflowLease lease;
    @Mock
    private ApprovalDecisionStore decisionStore;
    private WorkflowApprovalController controller;

    @BeforeEach
    void setUp() {
        props = new IdentityProperties();
        props.setSignatureRequired(false);
        ownership = new ApprovalOwnership();
        sessionOwnership = new SessionOwnership();
        // 本组用例只关心归属拦截，租约默认总是抢到；租约本身的并发语义见 WorkflowLeaseTest
        lenient().when(lease.tryAcquire(any(), any()))
                .thenReturn(Optional.of(new WorkflowLease.Handle("k", "o", java.time.Duration.ofMinutes(1))));
        lenient().when(lease.heartbeat(any())).thenReturn(WorkflowLease.LeaseSession.noop());
        controller = new WorkflowApprovalController(
                graph, registry, analysisService,
                new RequestIdentity(props, new IdentitySignatureVerifier(props)),
                ownership, sessionOwnership, pendingRepository, decisionStore, lease, writeProps());
    }

    @Test
    void 他人查询状态被拒绝且不访问图() {
        ownership.bind("t-1", "alice");

        assertThatThrownBy(() -> controller.status("t-1", null, null, "bob", null))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问");
        verifyNoInteractions(graph);
    }

    @Test
    void 他人提交决策被拒绝且不写检查点() throws Exception {
        ownership.bind("t-1", "alice");

        assertThatThrownBy(() -> controller.decide(
                "t-1", new WorkflowApprovalController.DecideRequest("approved", null), null, null, "bob", null, null))
                .isInstanceOf(ForbiddenException.class);
        verify(graph, never()).updateState(any(RunnableConfig.class), anyMap());
    }

    @Test
    void 他人抢占threadId启动被拒绝且不跑图() {
        ownership.bind("t-1", "alice");

        assertThatThrownBy(() -> controller.start(specRequest("t-1"), null, null, "bob", null))
                .isInstanceOf(ForbiddenException.class);
        verify(graph, never()).invokeAndGetOutput(anyMap(), any(RunnableConfig.class));
    }

    @Test
    void 他人用sessionId启动编码被拒绝且不读会话() throws Exception {
        sessionOwnership.bind("s-alice", "alice");
        WorkflowApprovalController.StartRequest req =
                new WorkflowApprovalController.StartRequest("s-alice", null, null);

        assertThatThrownBy(() -> controller.start(req, null, null, "bob", null))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问会话");
        verifyNoInteractions(analysisService, graph);
    }

    @Test
    void 强制模式缺失身份头时启动被拒绝() {
        props.setRequireIdentity(true);

        assertThatThrownBy(() -> controller.start(specRequest(null), null, null, null, null))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("X-User-Id");
        verifyNoInteractions(graph);
    }

    @Test
    void 未挂起的同步流程结束后释放归属() throws Exception {
        // 无断点 → 直接完成 → 释放归属：此时任何身份访问都应 403（fail-closed），
        // 而不是留下一个永远无法访问的"已绑定"线程
        when(graph.invokeAndGetOutput(anyMap(), any(RunnableConfig.class))).thenReturn(Optional.empty());
        when(graph.getState(any(RunnableConfig.class))).thenReturn(snapshot);
        when(snapshot.state()).thenReturn(state);
        when(state.value(any(String.class), org.mockito.ArgumentMatchers.eq(String.class)))
                .thenReturn(Optional.empty());
        when(state.value("changes")).thenReturn(Optional.empty());

        Map<String, Object> out = controller.start(specRequest("t-new"), null, null, "alice", null);

        assertThat(out).containsEntry("threadId", "t-new");
        assertThatThrownBy(() -> ownership.requireOwner("t-new", "alice"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问");
    }

    @Test
    void 越权异常映射为403且不泄漏状态() {
        ResponseEntity<?> response = new GlobalExceptionHandler()
                .forbidden(new ForbiddenException("无权访问审批线程 t-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getBody().toString()).doesNotContain("workspaceId", "approvalToken", "diffHash");
    }

    private static com.example.sdlc.workspace.WriteProperties writeProps() {
        return new com.example.sdlc.workspace.WriteProperties();
    }

    private static WorkflowApprovalController.StartRequest specRequest(String threadId) {
        return new WorkflowApprovalController.StartRequest(null, Map.of(
                "id", "r-1",
                "title", "测试需求",
                "targetUser", "开发者",
                "businessRule", "只改 README.md",
                "acceptanceCriteria", "README.md 有变更",
                "outOfScope", java.util.List.of(),
                "openQuestions", java.util.List.of()
        ), threadId);
    }
}
