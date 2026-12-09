package com.example.sdlc.graph;

import com.example.sdlc.identity.SessionOwnership;
import com.example.sdlc.workspace.WriteProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 僵尸审批回收：真实 H2 + 真实表。
 *
 * 重点不是"能删"，而是"删之前先把归属放出来"——只删库不清内存，
 * fail-closed 会留下一个永远访问不了的绑定残留。
 */
@SpringBootTest(properties = {
        "OPENAI_API_KEY=test-key",
        "app.repository.root=.",
        // ApprovalThreadRepository 只在写工具开启时注册，而本测试要的是真实的表与 SQL
        "app.agent.write.enabled=true",
        "app.agent.write.workspace-dir=./target/test-workspaces",
        // 关掉定时任务，避免后台调度与手动 sweepNow() 互相干扰
        "app.agent.write.approval-sweep-initial-delay-ms=3600000",
        "app.session.cleanup-initial-delay-ms=3600000"
})
class ApprovalSweeperTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ApprovalThreadRepository repository;

    private final List<String> threads = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        threads.forEach(repository::delete);
    }

    private String register(String threadId, Instant createdAt) {
        threads.add(threadId);
        jdbcTemplate.update("""
                        MERGE INTO approval_thread (thread_id, owner, workspace_id, changes_json, created_at)
                        KEY (thread_id) VALUES (?, ?, ?, ?, ?)
                        """,
                threadId, "alice", "ws-1", "{}", Timestamp.from(createdAt));
        return threadId;
    }

    private static WriteProperties propsWithTtl(int minutes) {
        WriteProperties props = new WriteProperties();
        props.getGit().setApprovalTtlMinutes(minutes);
        return props;
    }

    @Test
    void 超过有效期的断点被回收且归属同步释放() {
        Instant now = Instant.parse("2026-12-09T10:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        String stale = register("t-stale-" + java.util.UUID.randomUUID(), now.minus(Duration.ofHours(2)));

        ApprovalOwnership ownership = new ApprovalOwnership();
        ownership.bind(stale, "alice");

        ApprovalSweeper sweeper = new ApprovalSweeper(repository, ownership, propsWithTtl(30), clock);
        int cleaned = sweeper.sweepNow();

        assertThat(cleaned).isGreaterThanOrEqualTo(1);
        assertThat(repository.find(stale)).isEmpty();
        // 关键断言：库里没了，内存里也不能还留着"绑着但查不到"的残影
        assertThatThrownBy(() -> ownership.requireOwner(stale, "alice"))
                .isInstanceOf(com.example.sdlc.identity.ForbiddenException.class);
    }

    @Test
    void 还在有效期内的断点不动() {
        Instant now = Instant.parse("2026-12-09T10:00:00Z");
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        String fresh = register("t-fresh-" + java.util.UUID.randomUUID(), now.minus(Duration.ofMinutes(5)));

        ApprovalSweeper sweeper = new ApprovalSweeper(repository, ownershipOf(fresh), propsWithTtl(30), clock);
        sweeper.sweepNow();

        assertThat(repository.find(fresh)).isPresent();
    }

    @Test
    void 有效期为0时用30分钟兜底() {
        // 配置成 0 时若直接按 0 分钟算，会把刚挂起的断点当场清掉——比不清理更危险
        ApprovalSweeper sweeper = new ApprovalSweeper(
                repository, new ApprovalOwnership(), propsWithTtl(0), Clock.systemUTC());

        assertThat(sweeper.ttl()).isEqualTo(Duration.ofMinutes(30));
    }

    @Test
    void 没有待回收记录时不报错() {
        Instant now = Instant.parse("2026-12-09T10:00:00Z");
        ApprovalSweeper sweeper = new ApprovalSweeper(
                repository, new ApprovalOwnership(), propsWithTtl(1), Clock.fixed(now, ZoneOffset.UTC));

        assertThat(sweeper.sweepNow()).isNotNegative();
    }

    private static ApprovalOwnership ownershipOf(String threadId) {
        ApprovalOwnership ownership = new ApprovalOwnership();
        ownership.bind(threadId, "alice");
        return ownership;
    }
}
