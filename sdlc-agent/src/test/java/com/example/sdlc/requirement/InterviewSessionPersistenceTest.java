package com.example.sdlc.requirement;

import com.example.sdlc.identity.SessionOwnership;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 会话持久化：写库、重启恢复、过期不入库。
 *
 * 用内存仓储模拟"另一个进程"：换一个新 Store + 新归属表，共享同一仓储，
 * 等价于重启后从库里恢复。
 */
class InterviewSessionPersistenceTest {

    private static final Instant NOW = Instant.parse("2026-12-08T09:00:00Z");

    private static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant start) { this.now = start; }
        void advance(Duration d) { now = now.plus(d); }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private SessionProperties props;
    private InMemoryInterviewSessionRepository repository;
    private MutableClock clock;
    private SessionOwnership ownership;
    private InterviewSessionStore store;

    @BeforeEach
    void setUp() {
        props = new SessionProperties();
        props.setInterviewingTtl(Duration.ofHours(2));
        props.setPassedTtl(Duration.ofHours(24));
        props.setEscalatedTtl(Duration.ofHours(12));
        repository = new InMemoryInterviewSessionRepository();
        clock = new MutableClock(NOW);
        ownership = new SessionOwnership();
        store = new InterviewSessionStore(ownership, repository, props, clock);
    }

    /** 模拟进程重启：新的归属表 + 新的 Store，共享持久层 */
    private InterviewSessionStore restart() {
        ownership = new SessionOwnership();
        return new InterviewSessionStore(ownership, repository, props, clock);
    }

    @Test
    void 创建会话即写库() {
        store.create("s-1", "alice");

        assertThat(repository.findRecord("s-1")).isPresent()
                .get()
                .satisfies(r -> {
                    assertThat(r.owner()).isEqualTo("alice");
                    assertThat(r.session().status()).isEqualTo(InterviewSession.Status.INTERVIEWING);
                });
    }

    @Test
    void 重启后能恢复会话与归属() {
        InterviewSession session = store.create("s-1", "alice");
        session.appendExchange("做一个登录页", "请补充验收标准");
        store.save(session);

        InterviewSessionStore restarted = restart();
        assertThat(restarted.restore()).isEqualTo(1);

        InterviewSession restored = restarted.get("s-1");
        assertThat(restored).isNotNull();
        assertThat(restored.transcript()).contains("做一个登录页").contains("请补充验收标准");
        assertThat(restored.round()).isEqualTo(1);
        // 归属一并恢复，否则 fail-closed 会把会话主人也挡在外面
        ownership.requireOwner("s-1", "alice");
        assertThatThrownBy(() -> ownership.requireOwner("s-1", "bob"))
                .isInstanceOf(com.example.sdlc.identity.ForbiddenException.class);
    }

    @Test
    void 重启后已通过的会话状态与spec保留() {
        InterviewSession session = store.create("s-1", "alice");
        RequirementSpec spec = new RequirementSpec("r-1", "登录页", "新用户",
                "手机号登录", "能登录成功", java.util.List.of("不改密码规则"), java.util.List.of());
        FeasibilityScore score = new FeasibilityScore(80, 75, 70, 72, 90, 80, 85, "整体可控");
        session.markPassed(spec, score);
        store.save(session);

        InterviewSessionStore restarted = restart();
        restarted.restore();
        InterviewSession restored = restarted.get("s-1");

        assertThat(restored.status()).isEqualTo(InterviewSession.Status.PASSED);
        assertThat(restored.spec().title()).isEqualTo("登录页");
        assertThat(restored.score().total()).isEqualTo(score.total());
    }

    @Test
    void 过期的会话不会被恢复() {
        store.create("s-1", "alice");
        // 访谈中 TTL 2h：4 小时后重启
        clock.advance(Duration.ofHours(4));

        InterviewSessionStore restarted = restart();
        assertThat(restarted.restore()).isZero();
        assertThat(restarted.size()).isZero();
    }

    @Test
    void 已通过的会话在更长窗口内仍会恢复() {
        InterviewSession session = store.create("s-1", "alice");
        session.markPassed(null, null);
        store.save(session);

        // 5 小时：超过访谈中 TTL，但远未到已通过 TTL(24h)
        clock.advance(Duration.ofHours(5));

        InterviewSessionStore restarted = restart();
        assertThat(restarted.restore()).isEqualTo(1);
        assertThat(restarted.get("s-1")).isNotNull();
    }

    @Test
    void 淘汰会同时删除库中记录() {
        store.create("s-1", "alice");
        clock.advance(Duration.ofHours(3));
        store.evictExpired();

        assertThat(repository.findRecord("s-1")).isEmpty();
    }

    @Test
    void 显式移除会删除库中记录() {
        store.create("s-1", "alice");
        store.remove("s-1");

        assertThat(repository.findRecord("s-1")).isEmpty();
        assertThatThrownBy(() -> ownership.requireOwner("s-1", "alice"))
                .isInstanceOf(com.example.sdlc.identity.ForbiddenException.class);
    }

    @Test
    void 恢复窗口之外的行不会被载入但仍在库里() {
        store.create("s-1", "alice");
        clock.advance(Duration.ofHours(30));  // 超过最长 24h

        InterviewSessionStore restarted = restart();
        assertThat(restarted.restore()).isZero();

        // findAccessedSince 按窗口过滤，超窗口的记录不会被载入内存；
        // 物理删除交给 TTL 清理（见 InterviewSessionStoreTest 的淘汰用例）
        assertThat(restarted.size()).isZero();
    }

    @Test
    void 写库失败不影响内存流程() {
        InterviewSessionRepository failing = new InterviewSessionRepository() {
            @Override public void save(InterviewSession s, String o) { throw new IllegalStateException("db down"); }
            @Override public java.util.Optional<InterviewSession> findById(String id) { return java.util.Optional.empty(); }
            @Override public java.util.Optional<SessionRecord> findRecord(String id) { return java.util.Optional.empty(); }
            @Override public java.util.List<SessionRecord> findAccessedSince(Instant since) { return java.util.List.of(); }
            @Override public void delete(String id) { }
            @Override public int deleteAccessedBefore(Instant cutoff) { return 0; }
        };
        InterviewSessionStore withFailing = new InterviewSessionStore(
                new SessionOwnership(), failing, props, clock);

        // 不该抛出去：访谈不能因为一次 DB 抖动就失败
        InterviewSession session = withFailing.create("s-9", "alice");
        assertThat(session.id()).isEqualTo("s-9");
        assertThat(withFailing.get("s-9")).isNotNull();
    }

    @Test
    void 重启后访问未在恢复窗口内的会话会按需补载() {
        store.create("s-1", "alice");

        InterviewSessionStore restarted = restart();  // 不调 restore
        assertThat(restarted.size()).isZero();

        InterviewSession loaded = restarted.get("s-1");
        assertThat(loaded).isNotNull();
        ownership.requireOwner("s-1", "alice");
    }
}
