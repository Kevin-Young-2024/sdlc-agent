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
