package com.example.sdlc.requirement;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 会话快照的内存实现：app.session.store=memory 时启用，测试默认走这里。
 *
 * 与 JDBC 实现行为一致（幂等覆盖、按访问时间过滤），只是不跨重启。
 * 注意它保存的仍是快照副本，不共享 {@link InterviewSession} 实例。
 */
@Repository
@ConditionalOnProperty(name = "app.session.store", havingValue = "memory")
public class InMemoryInterviewSessionRepository implements InterviewSessionRepository {

    private final Map<String, SessionRecord> rows = new ConcurrentHashMap<>();

    @Override
    public void save(InterviewSession session, String owner) {
        rows.put(session.id(), new SessionRecord(copyOf(session), owner));
    }

    @Override
    public Optional<InterviewSession> findById(String id) {
        SessionRecord record = rows.get(id);
        return record == null ? Optional.empty() : Optional.of(copyOf(record.session()));
    }

    @Override
    public Optional<SessionRecord> findRecord(String id) {
        SessionRecord record = rows.get(id);
        return record == null
                ? Optional.empty()
                : Optional.of(new SessionRecord(copyOf(record.session()), record.owner()));
    }

    @Override
    public List<SessionRecord> findAccessedSince(Instant since) {
        return rows.values().stream()
                .filter(r -> !r.session().lastAccessAt().isBefore(since))
                .sorted(Comparator.comparing((SessionRecord r) -> r.session().lastAccessAt()).reversed())
                .map(r -> new SessionRecord(copyOf(r.session()), r.owner()))
                .toList();
    }

    @Override
    public void delete(String id) {
        rows.remove(id);
    }

    @Override
    public int deleteAccessedBefore(Instant cutoff) {
        List<String> stale = rows.values().stream()
                .filter(r -> r.session().lastAccessAt().isBefore(cutoff))
                .map(r -> r.session().id())
                .toList();
        stale.forEach(rows::remove);
        return stale.size();
    }

    /** 深拷贝：避免调用方拿到内部实例后绕过 Store 直接改状态 */
    private static InterviewSession copyOf(InterviewSession source) {
        InterviewSession copy = new InterviewSession(source.id(), source.createdAt());
        copy.restore(source.status(), source.round(), source.transcript(),
                source.spec(), source.score(), source.lastAccessAt());
        return copy;
    }
}
