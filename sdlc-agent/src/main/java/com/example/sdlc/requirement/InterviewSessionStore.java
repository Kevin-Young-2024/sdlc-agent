package com.example.sdlc.requirement;

import com.example.sdlc.identity.SessionOwnership;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 访谈会话仓库：内存为主、数据库为持久层。
 *
 * 1. <b>创建即绑定归属并落库</b>——会话与 owner 同时写入，重启后归属不丢；
 * 2. <b>访问即续期</b>——{@link #get} 命中后刷新 lastAccessAt，活跃会话不会被淘汰；
 * 3. <b>变更即同步写库</b>——状态推进后立刻 MERGE，进程被 kill 也不丢最后一次变更；
 * 4. <b>按状态分级 TTL</b>，过期时内存与库一起清。
 *
 * 写库失败不阻断业务（访谈不该因为一次 DB 抖动就失败），但会记 ERROR——
 * 半路丢失持久化必须留下可查痕迹，不能静默。
 */
@Component
public class InterviewSessionStore {

    private static final Logger log = LoggerFactory.getLogger(InterviewSessionStore.class);

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();
    private final SessionOwnership ownership;
    private final InterviewSessionRepository repository;
    private final SessionProperties props;
    private final Clock clock;

    /** 内存条目：会话本体 + 归属人。归属一并缓存，避免每次写库都回查 */
    private record Entry(InterviewSession session, String owner) {
    }

    @Autowired
    public InterviewSessionStore(SessionOwnership ownership,
                                 InterviewSessionRepository repository,
                                 SessionProperties props) {
        this(ownership, repository, props, Clock.systemUTC());
    }

    /** 供测试注入固定时钟 */
    InterviewSessionStore(SessionOwnership ownership, InterviewSessionRepository repository,
                          SessionProperties props, Clock clock) {
        this.ownership = ownership;
        this.repository = repository;
        this.props = props;
        this.clock = clock;
    }

    /**
     * 创建会话并绑定归属，同时落库。绑定失败时不产生任何会话记录。
     */
    public InterviewSession create(String sessionId, String owner) {
        ownership.bind(sessionId, owner);
        InterviewSession session = new InterviewSession(sessionId, clock.instant());
        entries.put(sessionId, new Entry(session, owner));
        persist(session, owner);
        return session;
    }

    /**
     * 读取会话并续期。未找到返回 null——调用方应在之前完成归属校验，
     * 这样"不存在"和"不归你"对外表现一致。
     */
    public InterviewSession get(String sessionId) {
        Entry entry = entries.get(sessionId);
        if (entry == null && repository != null) {
            entry = loadFromStorage(sessionId);
        }
        if (entry == null) {
            return null;
        }
        // 与 isExpired 共用同一个时钟，否则会误判活跃会话
        entry.session().touch(clock.instant());
        return entry.session();
    }

    /** 状态推进后调用：按注入时钟续期，再把最新快照写回 */
    public void save(InterviewSession session) {
        Entry entry = entries.get(session.id());
        if (entry == null) {
            // 不在仓库里说明是外部直接构造的会话，不猜归属
            log.warn("会话 {} 不在仓库内，跳过持久化", session.id());
            return;
        }
        // 状态变更也算一次访问，统一在这里续期，避免模型层各自取系统时钟
        session.touch(clock.instant());
        persist(session, entry.owner());
    }

    /** 显式移除，会话结束/归档时调用 */
    public void remove(String sessionId) {
        Entry removed = entries.remove(sessionId);
        ownership.release(sessionId);
        if (removed != null) {
            deleteFromStorage(sessionId);
        }
    }

    public int size() {
        return entries.size();
    }

    /**
     * 启动恢复：载入最近访问过的会话及其归属，已过期的顺带清掉。
     * 恢复期间不写库，避免重启即产生大量无用写入。
     */
    public int restore() {
        if (repository == null) {
            return 0;
        }
        // 只载入最长 TTL 窗口内的记录；更早的一定已过期
        Duration maxTtl = maxTtl();
        Instant now = clock.instant();
        List<InterviewSessionRepository.SessionRecord> records =
                repository.findAccessedSince(now.minus(maxTtl));

        int restored = 0;
        for (InterviewSessionRepository.SessionRecord record : records) {
            InterviewSession session = record.session();
            if (isExpired(session, now)) {
                deleteFromStorage(session.id());
                continue;
            }
            // 归属先于会话恢复：恢复出的会话必须立刻可被正确的人访问
            ownership.bind(session.id(), record.owner());
            entries.put(session.id(), new Entry(session, record.owner()));
            restored++;
        }
        if (restored > 0) {
            log.info("从存储恢复 {} 个访谈会话（窗口 {}）", restored, maxTtl);
        }
        return restored;
    }

    /**
     * 清理超时会话，返回处理条数。内存与存储同步清。
     */
    public int evictExpired() {
        Instant now = clock.instant();
        int limit = Math.max(1, props.getBatchSize());

        List<String> expired = entries.values().stream()
                .filter(e -> isExpired(e.session(), now))
                .limit(limit)
                .map(e -> e.session().id())
                .toList();

        for (String id : expired) {
            entries.remove(id);
            ownership.release(id);
            deleteFromStorage(id);
        }
        if (!expired.isEmpty()) {
            log.info("会话 TTL 淘汰 {} 个，剩余 {}", expired.size(), entries.size());
        }
        return expired.size();
    }

    boolean isExpired(InterviewSession session, Instant now) {
        Duration ttl = ttlOf(session.status());
        Duration idle = Duration.between(session.lastAccessAt(), now);
        return idle.compareTo(ttl) > 0;
    }

    Duration ttlOf(InterviewSession.Status status) {
        return switch (status) {
            case INTERVIEWING, REFINING -> props.getInterviewingTtl();
            case PASSED -> props.getPassedTtl();
            case ESCALATED -> props.getEscalatedTtl();
        };
    }

    private Duration maxTtl() {
        Duration a = props.getInterviewingTtl();
        Duration b = props.getPassedTtl();
        Duration c = props.getEscalatedTtl();
        return a.compareTo(b) >= 0 ? (a.compareTo(c) >= 0 ? a : c) : (b.compareTo(c) >= 0 ? b : c);
    }

    private Entry loadFromStorage(String sessionId) {
        return repository.findRecord(sessionId)
                .map(record -> {
                    // 按需补载：库里还有、内存里没有（restore 窗口之外或刚被淘汰）
                    // 归属必须一起恢复，否则 fail-closed 会把会话主人也挡在外面
                    ownership.bind(record.session().id(), record.owner());
                    Entry loaded = new Entry(record.session(), record.owner());
                    entries.put(sessionId, loaded);
                    return loaded;
                })
                .orElse(null);
    }

    private void persist(InterviewSession session, String owner) {
        if (repository == null) {
            return;
        }
        try {
            repository.save(session, owner);
        } catch (RuntimeException e) {
            // 不让一次 DB 抖动拖垮访谈，但必须留 ERROR 痕迹
            log.error("会话 {} 持久化失败，仅内存生效", session.id(), e);
        }
    }

    private void deleteFromStorage(String sessionId) {
        if (repository == null) {
            return;
        }
        try {
            repository.delete(sessionId);
        } catch (RuntimeException e) {
            log.warn("删除会话 {} 的持久化记录失败", sessionId, e);
        }
    }

    /** 仅供测试：清空仓库与归属 */
    void clear() {
        entries.clear();
        ownership.clear();
    }
}
