package com.example.sdlc.graph;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 决策幂等记录的 SQL 语义：真实 H2，不用假实现 */
@SpringBootTest(properties = {
        "OPENAI_API_KEY=test-key",
        "app.repository.root=."
})
class ApprovalDecisionStoreTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<String> threadIds = new ArrayList<>();
    private ApprovalDecisionStore store;

    @AfterEach
    void cleanUp() {
        threadIds.forEach(id -> jdbcTemplate.update("DELETE FROM approval_decision WHERE thread_id = ?", id));
    }

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        store = new ApprovalDecisionStore(jdbcTemplate, JsonMapper.builder().build());
    }

    private String newThreadId() {
        String id = "decision-" + UUID.randomUUID();
        threadIds.add(id);
        return id;
    }

    @Test
    void 首次占位后写回完整响应_重放可原样取回token() {
        String thread = newThreadId();
        String key = ApprovalDecisionStore.normalizeKey(thread, null);
        String hash = ApprovalDecisionStore.payloadHash("approved", "ok");

        assertThat(store.reserve(thread, key, "alice", "approved", hash, Instant.now())).isTrue();
        Optional<ApprovalDecisionStore.DecisionRecord> inProgress = store.find(thread, key);
        assertThat(inProgress).isPresent();
        assertThat(inProgress.get().done()).isFalse();

        Map<String, Object> response = Map.of(
                "threadId", thread,
                "status", "COMPLETED",
                "approvalStatus", "APPROVED",
                "workspaceId", "ws-1",
                "approvalToken", "tok-1");
        store.complete(thread, key, response, Instant.now());

        Optional<ApprovalDecisionStore.DecisionRecord> done = store.find(thread, key);
        assertThat(done).isPresent();
        assertThat(done.get().done()).isTrue();
        assertThat(done.get().response())
                .containsEntry("approvalToken", "tok-1")
                .containsEntry("workspaceId", "ws-1");
        assertThat(store.findAnyForThread(thread)).contains(done.get());
    }

    @Test
    void 开启加密时token密文落库_读取时还原() {
        String thread = newThreadId();
        String key = "k-enc";
        DecisionTokenCipher cipher = new DecisionTokenCipher("test-seed");
        store = new ApprovalDecisionStore(jdbcTemplate, JsonMapper.builder().build(), cipher);

        store.reserve(thread, key, "alice", "approved", "h", Instant.now());
        store.complete(thread, key, Map.of("approvalToken", "tok-secret-xyz"), Instant.now());

        String stored = jdbcTemplate.queryForObject(
                "SELECT response_json FROM approval_decision WHERE thread_id = ? AND idem_key = ?",
                String.class, thread, key);
        assertThat(stored).startsWith(DecisionTokenCipher.PREFIX);
        assertThat(stored).doesNotContain("tok-secret-xyz");
        assertThat(store.find(thread, key).orElseThrow().response())
                .containsEntry("approvalToken", "tok-secret-xyz");
    }

    @Test
    void 同一幂等键不能重复占位() {
        String thread = newThreadId();
        String key = "k-retry";

        assertThat(store.reserve(thread, key, "alice", "approved", "h1", Instant.now())).isTrue();
        assertThat(store.reserve(thread, key, "alice", "approved", "h1", Instant.now())).isFalse();
    }

    @Test
    void 载荷不同会产生不同指纹() {
        String a = ApprovalDecisionStore.payloadHash("approved", "ok");
        String b = ApprovalDecisionStore.payloadHash("approved", "changed");
        String normalized = ApprovalDecisionStore.payloadHash("  APPROVED ", "ok");

        assertThat(a).isNotEqualTo(b).hasSize(64);
        assertThat(a).isEqualTo(normalized);
    }

    @Test
    void 撤销占位后可以用同一把键重试() {
        String thread = newThreadId();
        String key = "k-abandon";
        store.reserve(thread, key, "alice", "rejected", "h1", Instant.now());

        store.abandon(thread, key);

        assertThat(store.find(thread, key)).isEmpty();
        assertThat(store.reserve(thread, key, "alice", "rejected", "h1", Instant.now())).isTrue();
    }

    @Test
    void 过期记录可被清扫_未过期的保留() {
        String oldThread = newThreadId();
        String freshThread = newThreadId();
        Instant now = Instant.now();
        store.reserve(oldThread, "k", "alice", "approved", "h", now.minusSeconds(3600));
        store.reserve(freshThread, "k", "alice", "approved", "h", now);

        int removed = store.deleteOlderThan(now.minusSeconds(60));

        assertThat(removed).isEqualTo(1);
        assertThat(store.find(oldThread, "k")).isEmpty();
        assertThat(store.find(freshThread, "k")).isPresent();
    }
}
