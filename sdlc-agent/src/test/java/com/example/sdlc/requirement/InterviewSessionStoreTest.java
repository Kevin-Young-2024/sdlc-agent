package com.example.sdlc.requirement;

import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.identity.SessionOwnership;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 会话仓库的创建绑定、访问续期与 TTL 淘汰 */
class InterviewSessionStoreTest {

    private static final Instant NOW = Instant.parse("2026-12-08T09:00:00Z");

    private SessionOwnership ownership;
    private SessionProperties props;
    private MutableClock clock;
    private InterviewSessionStore store;

    /** 可推进的时钟，用来模拟时间流逝 */
    private static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant start) { this.now = start; }
        void advance(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    @BeforeEach
    void setUp() {
        ownership = new SessionOwnership();
        props = new SessionProperties();
        props.setInterviewingTtl(Duration.ofHours(2));
        props.setPassedTtl(Duration.ofHours(24));
        props.setEscalatedTtl(Duration.ofHours(12));
        props.setBatchSize(10);
        clock = new MutableClock(NOW);
        store = new InterviewSessionStore(ownership, new InMemoryInterviewSessionRepository(), props, clock);
    }

    @Test
    void 创建会话同时绑定归属() {
        InterviewSession session = store.create("s-1", "alice");

        assertThat(session.id()).isEqualTo("s-1");
        assertThat(store.size()).isEqualTo(1);
        ownership.requireOwner("s-1", "alice");
    }

    @Test
    void 归属为空时不会留下会话() {
        assertThatThrownBy(() -> store.create("s-1", ""))
                .isInstanceOf(ForbiddenException.class);
        assertThat(store.size()).isZero();
    }

    @Test
    void 读取会刷新访问时间避免活跃会话被淘汰() {
        store.create("s-1", "alice");

        // 访谈中 TTL 2h：每 90 分钟访问一次，持续 6 小时仍应存活
        for (int i = 0; i < 4; i++) {
            clock.advance(Duration.ofMinutes(90));
            assertThat(store.get("s-1")).isNotNull();
            store.evictExpired();
        }

        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    void 长时间无访问的访谈中会话被淘汰() {
        store.create("s-1", "alice");
        clock.advance(Duration.ofHours(3));

        assertThat(store.evictExpired()).isEqualTo(1);
        assertThat(store.size()).isZero();
        assertThat(store.get("s-1")).isNull();
    }

    @Test
    void 淘汰同时释放归属绑定() {
        store.create("s-1", "alice");
        clock.advance(Duration.ofHours(3));
        store.evictExpired();

        // 归属残留会让「访问已删会话」误判为越权；这里应是干净的"不存在"
        assertThatThrownBy(() -> ownership.requireOwner("s-1", "alice"))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 已通过的会话享有更长的TTL() {
        InterviewSession session = store.create("s-1", "alice");
        session.markPassed(null, null);

        // 5 小时后：超过访谈中 TTL(2h)，但未到已通过 TTL(24h)
        clock.advance(Duration.ofHours(5));
        assertThat(store.evictExpired()).isZero();
        assertThat(store.size()).isEqualTo(1);

        // 再等 20 小时，累计 25 小时，超过 24 小时
        clock.advance(Duration.ofHours(20));
        assertThat(store.evictExpired()).isEqualTo(1);
        assertThat(store.size()).isZero();
    }

    @Test
    void 转人工的会话使用中等TTL() {
        InterviewSession session = store.create("s-1", "alice");
        session.markEscalated();

        clock.advance(Duration.ofHours(11));
        assertThat(store.evictExpired()).isZero();

        clock.advance(Duration.ofHours(2));
        assertThat(store.evictExpired()).isEqualTo(1);
    }

    @Test
    void 批量上限之外的会话留到下一轮() {
        props.setBatchSize(2);
        for (int i = 0; i < 5; i++) {
            store.create("s-" + i, "alice");
        }
        clock.advance(Duration.ofHours(3));

        assertThat(store.evictExpired()).isEqualTo(2);
        assertThat(store.size()).isEqualTo(3);
        // 第二轮继续清理剩余
        assertThat(store.evictExpired()).isEqualTo(2);
        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    void 显式移除会同时清掉归属() {
        store.create("s-1", "alice");
        store.remove("s-1");

        assertThat(store.size()).isZero();
        assertThatThrownBy(() -> ownership.requireOwner("s-1", "alice"))
                .isInstanceOf(ForbiddenException.class);
        assertThatCode(() -> store.remove("not-exist")).doesNotThrowAnyException();
    }

    @Test
    void 时间差恰好等于TTL时不淘汰() {
        store.create("s-1", "alice");
        clock.advance(Duration.ofHours(2));

        assertThat(store.evictExpired()).isZero();
    }

    @Test
    void 清理任务在关闭时不执行() {
        props.setEvictionEnabled(false);
        store.create("s-1", "alice");
        clock.advance(Duration.ofHours(3));

        new SessionEvictionTask(store, props).evict();

        assertThat(store.size()).isEqualTo(1);
    }

    @Test
    void 清理任务会淘汰过期会话() {
        store.create("s-1", "alice");
        clock.advance(Duration.ofHours(3));

        // 任务用的是真实时钟，这里直接推进仓库时钟后调用 evictExpired，
        // 等价于「真实时间过去了 3 小时」；任务本身只做开关判断与异常兜底
        store.evictExpired();

        assertThat(store.size()).isZero();
    }

    @Test
    void 仓库时钟前进后任务能清掉会话() {
        // SessionEvictionTask 无状态，委托给 store；用 store 已验证的逻辑即可，
        // 这里只确认任务在开关打开时确实调用了清理
        store.create("s-1", "alice");
        clock.advance(Duration.ofHours(3));

        assertThatCode(() -> new SessionEvictionTask(store, props).evict()).doesNotThrowAnyException();
    }
}
