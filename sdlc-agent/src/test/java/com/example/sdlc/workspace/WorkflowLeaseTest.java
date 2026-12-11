package com.example.sdlc.workspace;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 租约互斥：真实 H2 + 真实表。这里刻意不用 mock——
 * 并发语义的关键恰恰是"数据库主键仲裁 + 到期抢占"这两个 SQL 行为，
 * 用内存假实现测出来的通过没有意义。
 */
@SpringBootTest(properties = {
        "OPENAI_API_KEY=test-key",
        "app.repository.root=."
})
class WorkflowLeaseTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<String> keys = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        keys.forEach(k -> jdbcTemplate.update("DELETE FROM workflow_lease WHERE lease_key = ?", k));
    }

    private String newKey() {
        String key = "test:" + java.util.UUID.randomUUID();
        keys.add(key);
        return key;
    }

    /** 可手动推进的时钟，用来模拟租约到期 */
    private static final class MutableClock extends Clock {
        private Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void 同一线程第二个请求抢不到租约() {
        WorkflowLease lease = new WorkflowLease(jdbcTemplate,
                Clock.fixed(Instant.parse("2026-12-09T00:00:00Z"), ZoneOffset.UTC),
                Duration.ofMinutes(5));
        String key = newKey();

        Optional<WorkflowLease.Handle> first = lease.tryAcquire(key, "alice");
        Optional<WorkflowLease.Handle> second = lease.tryAcquire(key, "alice");

        assertThat(first).isPresent();
        // 同一身份也不能重入：重复推进的风险与换个人来点一样大
        assertThat(second).isEmpty();
        assertThat(lease.holder(key)).contains("alice");
    }

    @Test
    void 释放后可以再次抢到() {
        WorkflowLease lease = new WorkflowLease(jdbcTemplate,
                Clock.fixed(Instant.parse("2026-12-09T00:00:00Z"), ZoneOffset.UTC),
                Duration.ofMinutes(5));
        String key = newKey();

        WorkflowLease.Handle handle = lease.tryAcquire(key, "alice").orElseThrow();
        lease.release(handle);

        assertThat(lease.tryAcquire(key, "alice")).isPresent();
    }

    @Test
    void 未释放也能被释放_重复释放无害() {
        WorkflowLease lease = new WorkflowLease(jdbcTemplate,
                Clock.fixed(Instant.parse("2026-12-09T00:00:00Z"), ZoneOffset.UTC),
                Duration.ofMinutes(5));
        String key = newKey();
        WorkflowLease.Handle handle = lease.tryAcquire(key, "alice").orElseThrow();

        lease.release(handle);
        lease.release(handle);

        assertThat(lease.holder(key)).isEmpty();
        // 释放别人的租约不应该生效
        assertThat(lease.tryAcquire(key, "bob")).isPresent();
    }

    @Test
    void 进程被kill后租约到期可被抢占() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-09T00:00:00Z"));
        WorkflowLease lease = new WorkflowLease(jdbcTemplate, clock, Duration.ofMinutes(5));
        String key = newKey();

        lease.tryAcquire(key, "alice").orElseThrow();
        // 还没到期：另一个实例只能等着
        assertThat(lease.tryAcquire(key, "bob")).isEmpty();

        // 模拟持有者被 kill 且没有释放：到点后必须能被接走，否则线程永久卡死
        clock.advance(Duration.ofMinutes(6));
        assertThat(lease.tryAcquire(key, "bob")).isPresent();
        assertThat(lease.holder(key)).contains("bob");
    }

    @Test
    void 别人的租约不能被续期() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-09T00:00:00Z"));
        WorkflowLease lease = new WorkflowLease(jdbcTemplate, clock, Duration.ofMinutes(5));
        String key = newKey();

        WorkflowLease.Handle mine = lease.tryAcquire(key, "alice").orElseThrow();
        assertThat(lease.renew(mine)).isTrue();

        // 伪造一个持有者不同的凭证：续期语句带 owner 条件，不能改动 alice 那一行
        assertThat(lease.renew(new WorkflowLease.Handle(key, "bob", Duration.ofMinutes(5)))).isFalse();
        assertThat(lease.holder(key)).contains("alice");
    }

    @Test
    void 旧凭证不能续期或释放同一个人刚抢到的新租约() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-09T00:00:00Z"));
        WorkflowLease lease = new WorkflowLease(jdbcTemplate, clock, Duration.ofMinutes(5));
        String key = newKey();

        WorkflowLease.Handle old = lease.tryAcquire(key, "alice").orElseThrow();
        lease.release(old);
        WorkflowLease.Handle fresh = lease.tryAcquire(key, "alice").orElseThrow();

        // 只认 owner 的话这两个断言都会失败：同一个人重试时旧请求的迟续期/迟释放
        // 会作用到新租约上，互斥静默失效。fencing token 就是为了挡这个。
        assertThat(lease.renew(old)).isFalse();
        lease.release(old);
        assertThat(lease.holder(key)).contains("alice");
        assertThat(lease.renew(fresh)).isTrue();
    }

    @Test
    void 过期租约即使owner相同也不能被续期() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-09T00:00:00Z"));
        WorkflowLease lease = new WorkflowLease(jdbcTemplate, clock, Duration.ofMinutes(5));
        String key = newKey();

        WorkflowLease.Handle stale = lease.tryAcquire(key, "alice").orElseThrow();
        clock.advance(Duration.ofMinutes(6));
        // 过期即失去持有权，不能靠心跳把自己"续活"
        assertThat(lease.renew(stale)).isFalse();
        assertThat(lease.tryAcquire(key, "alice")).isPresent();
    }

    @Test
    void 心跳让短租约在慢恢复期间不失效() throws Exception {
        WorkflowLease lease = new WorkflowLease(jdbcTemplate, Clock.systemUTC(), Duration.ofMillis(700));
        String key = newKey();
        WorkflowLease.Handle handle = lease.tryAcquire(key, "alice").orElseThrow();

        try (WorkflowLease.LeaseSession session = lease.heartbeat(handle)) {
            Thread.sleep(1_800);
            session.ensureHeld();
            assertThat(session.isLost()).isFalse();
            assertThat(lease.holder(key)).contains("alice");
            assertThat(lease.expiresAt(key)).isPresent()
                    .hasValueSatisfying(t -> assertThat(t).isAfter(Instant.now()));
        }

        assertThat(lease.holder(key)).isEmpty();
    }

    @Test
    void 租约被抢占后心跳停止且不续新持有者的租约() throws Exception {
        WorkflowLease lease = new WorkflowLease(jdbcTemplate, Clock.systemUTC(), Duration.ofMillis(600));
        String key = newKey();
        WorkflowLease.Handle old = lease.tryAcquire(key, "alice").orElseThrow();
        WorkflowLease.LeaseSession oldSession = lease.heartbeat(old);
        Instant before = lease.expiresAt(key).orElseThrow();

        // 模拟旧请求还没结束、新请求已经接手（owner 相同也必须被 fencing 隔开）
        lease.release(old);
        WorkflowLease.Handle fresh = lease.tryAcquire(key, "alice").orElseThrow();
        Instant freshExpiry = lease.expiresAt(key).orElseThrow();
        Thread.sleep(900);

        assertThat(oldSession.isLost()).isTrue();
        assertThat(lease.expiresAt(key)).contains(freshExpiry);
        oldSession.close();
        // 旧会话的迟到释放不能删掉新租约
        // 新租约即使已到点，行也应还在——旧会话的迟到释放不能把它删掉
        assertThat(lease.expiresAt(key)).contains(freshExpiry);
        lease.release(fresh);
        assertThat(before).isBeforeOrEqualTo(freshExpiry);
    }

    @Test
    void 空键与空身份被拒绝_这是编程错误不能静默() {
        WorkflowLease lease = new WorkflowLease(jdbcTemplate);

        assertThatThrownBy(() -> lease.tryAcquire("", "alice"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("租约键");
        assertThatThrownBy(() -> lease.tryAcquire("k", " "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("持有者");
    }
}
