package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.state.StateSnapshot;
import com.example.sdlc.GlobalExceptionHandler;
import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.identity.IdentityProperties;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.identity.SessionOwnership;
import com.example.sdlc.requirement.RequirementAnalysisService;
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
    private WorkflowApprovalController controller;

    @BeforeEach
    void setUp() {
        props = new IdentityProperties();
        ownership = new ApprovalOwnership();
        sessionOwnership = new SessionOwnership();
        controller = new WorkflowApprovalController(
                graph, registry, analysisService, new RequestIdentity(props), ownership, sessionOwnership);
    }

    @Test
    void 他人查询状态被拒绝且不访问图() {
        ownership.bind("t-1", "alice");

        assertThatThrownBy(() -> controller.status("t-1", "bob"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问");
        verifyNoInteractions(graph);
    }

    @Test
    void 他人提交决策被拒绝且不写检查点() throws Exception {
        ownership.bind("t-1", "alice");

        assertThatThrownBy(() -> controller.decide(
                "t-1", new WorkflowApprovalController.DecideRequest("approved", null), "bob"))
                .isInstanceOf(ForbiddenException.class);
        verify(graph, never()).updateState(any(RunnableConfig.class), anyMap());
    }

    @Test
    void 他人抢占threadId启动被拒绝且不跑图() {
        ownership.bind("t-1", "alice");

        assertThatThrownBy(() -> controller.start(specRequest("t-1"), "bob"))
                .isInstanceOf(ForbiddenException.class);
        verify(graph, never()).invokeAndGetOutput(anyMap(), any(RunnableConfig.class));
    }

    @Test
    void 他人用sessionId启动编码被拒绝且不读会话() throws Exception {
        sessionOwnership.bind("s-alice", "alice");
        WorkflowApprovalController.StartRequest req =
                new WorkflowApprovalController.StartRequest("s-alice", null, null);

        assertThatThrownBy(() -> controller.start(req, "bob"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问会话");
        verifyNoInteractions(analysisService, graph);
    }

    @Test
    void 强制模式缺失身份头时启动被拒绝() {
        props.setRequireIdentity(true);

        assertThatThrownBy(() -> controller.start(specRequest(null), null))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("X-User-Id");
        verifyNoInteractions(graph);
    }

    @Test
    void 归属人本人启动后绑定生效() throws Exception {
        when(graph.invokeAndGetOutput(anyMap(), any(RunnableConfig.class))).thenReturn(Optional.empty());
        when(graph.getState(any(RunnableConfig.class))).thenReturn(snapshot);
        when(snapshot.state()).thenReturn(state);
        when(state.value(any(String.class), org.mockito.ArgumentMatchers.eq(String.class)))
                .thenReturn(Optional.empty());
        when(state.value("changes")).thenReturn(Optional.empty());

        Map<String, Object> out = controller.start(specRequest("t-new"), "alice");

        assertThat(out).containsEntry("threadId", "t-new");
        ownership.requireOwner("t-new", "alice");
        assertThatThrownBy(() -> ownership.requireOwner("t-new", "bob"))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 越权异常映射为403且不泄漏状态() {
        ResponseEntity<?> response = new GlobalExceptionHandler()
                .forbidden(new ForbiddenException("无权访问审批线程 t-1"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(response.getBody().toString()).doesNotContain("workspaceId", "approvalToken", "diffHash");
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
