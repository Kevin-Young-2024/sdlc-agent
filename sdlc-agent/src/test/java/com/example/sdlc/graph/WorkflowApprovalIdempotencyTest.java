package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.state.StateSnapshot;
import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.identity.IdentityProperties;
import com.example.sdlc.identity.IdentitySignatureVerifier;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.identity.SessionOwnership;
import com.example.sdlc.requirement.RequirementAnalysisService;
import com.example.sdlc.workspace.ManagedWorkspace;
import com.example.sdlc.workspace.WorkflowLease;
import com.example.sdlc.workspace.WorkflowLease.LeaseSession;
import com.example.sdlc.workspace.WorkspaceRegistry;
import com.example.sdlc.workspace.WriteProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 决策重放不得二次恢复图，也不得签发第二个 token */
@ExtendWith(MockitoExtension.class)
class WorkflowApprovalIdempotencyTest {

    @Mock
    private CompiledGraph graph;
    @Mock
    private WorkspaceRegistry registry;
    @Mock
    private RequirementAnalysisService analysisService;
    @Mock
    private ApprovalThreadRepository pendingRepository;
    @Mock
    private WorkflowLease lease;
    @Mock
    private StateSnapshot snapshot;
    @Mock
    private OverAllState state;
    @Mock
    private ManagedWorkspace workspace;

    private ApprovalOwnership ownership;
    private FakeDecisionStore store;
    private WorkflowApprovalController controller;

    @BeforeEach
    void setUp() throws Exception {
        IdentityProperties props = new IdentityProperties();
        props.setSignatureRequired(false);
        ownership = new ApprovalOwnership();
        ownership.bind("t-1", "alice");
        store = new FakeDecisionStore();
        controller = new WorkflowApprovalController(
                graph, registry, analysisService,
                new RequestIdentity(props, new IdentitySignatureVerifier(props)),
                ownership, new SessionOwnership(), pendingRepository, store, lease, new WriteProperties());

        lenient().when(lease.tryAcquire(any(), any()))
                .thenReturn(Optional.of(new WorkflowLease.Handle("k", "alice", Duration.ofMinutes(1), "token")));
        lenient().when(lease.heartbeat(any())).thenReturn(LeaseSession.noop());
        lenient().when(pendingRepository.find("t-1"))
                .thenReturn(Optional.of(new ApprovalThreadRepository.PendingApproval(
                        "t-1", "alice", "ws-1", Map.of())));
        RunnableConfig config = RunnableConfig.builder().threadId("t-1").build();
        lenient().when(graph.updateState(any(RunnableConfig.class), anyMap())).thenReturn(config);
        lenient().when(graph.invoke(anyMap(), any(RunnableConfig.class))).thenReturn(Optional.of(state));
        lenient().when(state.value("approvalStatus", String.class)).thenReturn(Optional.of("APPROVED"));
        lenient().when(state.value("workspaceId", String.class)).thenReturn(Optional.of("ws-1"));
        lenient().when(registry.existsOnDisk("ws-1")).thenReturn(false);
        lenient().when(registry.get("ws-1")).thenReturn(workspace);
        lenient().when(workspace.state()).thenReturn(ManagedWorkspace.State.PENDING);
        lenient().when(workspace.approve()).thenReturn(new ManagedWorkspace.Approval(
                "tok-1", "hash", Instant.now().plus(Duration.ofMinutes(30))));
    }

    @Test
    void 同键同载荷重放返回首次token且不二次跑图() throws Exception {
        WorkflowApprovalController.DecideRequest req =
                new WorkflowApprovalController.DecideRequest("approved", "ok");

        Map<String, Object> first = controller.decide("t-1", req, "alice", null, null, null, null);
        Map<String, Object> replay = controller.decide("t-1", req, "alice", null, null, null, null);

        assertThat(first).containsEntry("approvalToken", "tok-1").doesNotContainKey("replay");
        assertThat(replay).containsEntry("approvalToken", "tok-1").containsEntry("replay", true);
        verify(graph, times(1)).updateState(any(RunnableConfig.class), anyMap());
        verify(graph, times(1)).invoke(anyMap(), any(RunnableConfig.class));
    }

    @Test
    void 同键不同载荷被拒绝且不跑图() throws Exception {
        controller.decide("t-1", new WorkflowApprovalController.DecideRequest("approved", "ok"),
                "alice", null, null, null, "k-1");

        assertThatThrownBy(() -> controller.decide("t-1",
                new WorkflowApprovalController.DecideRequest("approved", "changed"),
                "alice", null, null, null, "k-1"))
                .isInstanceOf(IdempotencyConflictException.class)
                .hasMessageContaining("不同的决策");
        verify(graph, times(1)).updateState(any(RunnableConfig.class), anyMap());
    }

    @Test
    void 同一线程换幂等键再次决策被拒绝() throws Exception {
        controller.decide("t-1", new WorkflowApprovalController.DecideRequest("rejected", null),
                "alice", null, null, null, "k-1");

        assertThatThrownBy(() -> controller.decide("t-1",
                new WorkflowApprovalController.DecideRequest("approved", null),
                "alice", null, null, null, "k-2"))
                .isInstanceOf(IdempotencyConflictException.class)
                .hasMessageContaining("已有决策记录");
        verify(graph, times(1)).updateState(any(RunnableConfig.class), anyMap());
    }

    @Test
    void 他人重放决策被拒绝且不泄漏token() throws Exception {
        controller.decide("t-1", new WorkflowApprovalController.DecideRequest("approved", null),
                "alice", null, null, null, null);

        assertThatThrownBy(() -> controller.decide("t-1",
                new WorkflowApprovalController.DecideRequest("approved", null),
                "bob", null, null, null, null))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 重启后内存归属丢失_原主人仍凭落库决策查到结果() throws Exception {
        controller.decide("t-1", new WorkflowApprovalController.DecideRequest("approved", null),
                "alice", null, null, null, null);
        ownership.release("t-1"); // 模拟重启：进程内绑定不恢复

        Map<String, Object> status = controller.status("t-1", "alice", null, null, null);

        assertThat(status)
                .containsEntry("status", "COMPLETED")
                .containsEntry("workspaceId", "ws-1")
                .containsEntry("waiting", false);
    }

    /** 内存替身：只锁 Controller 的重放编排，SQL 语义由 ApprovalDecisionStoreTest 覆盖 */
    private static final class FakeDecisionStore extends ApprovalDecisionStore {

        private final Map<String, DecisionRecord> records = new LinkedHashMap<>();

        FakeDecisionStore() {
            super(null, null);
        }

        private static String key(String threadId, String idemKey) {
            return threadId + "|" + idemKey;
        }

        @Override
        public Optional<DecisionRecord> find(String threadId, String idemKey) {
            return Optional.ofNullable(records.get(key(threadId, idemKey)));
        }

        @Override
        public Optional<DecisionRecord> findAnyForThread(String threadId) {
            return records.values().stream().filter(r -> r.threadId().equals(threadId)).findFirst();
        }

        @Override
        public boolean reserve(String threadId, String idemKey, String owner,
                               String decision, String payloadHash, Instant now) {
            String k = key(threadId, idemKey);
            if (records.containsKey(k)) {
                return false;
            }
            records.put(k, new DecisionRecord(threadId, idemKey, owner, decision,
                    payloadHash, "IN_PROGRESS", null, now));
            return true;
        }

        @Override
        public void complete(String threadId, String idemKey, Map<String, Object> response, Instant now) {
            DecisionRecord old = records.get(key(threadId, idemKey));
            records.put(key(threadId, idemKey), new DecisionRecord(
                    old.threadId(), old.idemKey(), old.owner(), old.decision(), old.payloadHash(),
                    "DONE", response, old.createdAt()));
        }

        @Override
        public void abandon(String threadId, String idemKey) {
            records.remove(key(threadId, idemKey));
        }
    }
}
