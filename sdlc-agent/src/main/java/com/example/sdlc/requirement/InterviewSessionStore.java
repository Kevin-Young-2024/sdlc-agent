package com.example.sdlc.requirement;

import com.example.sdlc.identity.SessionOwnership;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 访谈会话的内存仓库。
 *
 * 三件事：
 * 1. <b>创建即绑定归属</b>——会话与 owner 在同一处建立，不存在"已入库但未绑定"的中间态；
 * 2. <b>访问即续期</b>——{@link #get} 命中后刷新 lastAccessAt，活跃会话不会被淘汰；
 * 3. <b>按状态分级 TTL</b>——见 {@link SessionProperties}，过期会话连同归属绑定一起移除。
 *
 * 淘汰是进程内的，重启后会话与归属一并丢失，这与 Session 本身的内存存储一致。
 */
@Component
public class InterviewSessionStore {

    private static final Logger log = LoggerFactory.getLogger(InterviewSessionStore.class);

    private final Map<String, InterviewSession> sessions = new ConcurrentHashMap<>();
    private final SessionOwnership ownership;
    private final SessionProperties props;
    private final Clock clock;

    // 两个构造器时必须显式标注，否则 Spring 不知道选哪个
    @Autowired
    public InterviewSessionStore(SessionOwnership ownership, SessionProperties props) {
        this(ownership, props, Clock.systemUTC());
    }

    /** 供测试注入固定时钟 */
    InterviewSessionStore(SessionOwnership ownership, SessionProperties props, Clock clock) {
        this.ownership = ownership;
        this.props = props;
        this.clock = clock;
    }

    /**
     * 创建会话并绑定归属。绑定失败时不会留下任何会话记录。
     * 顺序是有意的：先占用归属，再入库，避免出现无主会话。
     */
    public InterviewSession create(String sessionId, String owner) {
        ownership.bind(sessionId, owner);
        InterviewSession session = new InterviewSession(sessionId);
        sessions.put(sessionId, session);
        return session;
    }

    /**
     * 读取会话并续期。未找到返回 null（归属校验由调用方在此之前完成，
     * 这样"不存在"和"不归你"对外表现一致）。
     */
    public InterviewSession get(String sessionId) {
        InterviewSession session = sessions.get(sessionId);
        if (session != null) {
            // 与 isExpired 共用同一个时钟：否则测试时钟与系统时钟不一致时会互相打架
            session.touch(clock.instant());
        }
        return session;
    }

    /** 显式移除，会话结束/归档时调用 */
    public void remove(String sessionId) {
        sessions.remove(sessionId);
        ownership.release(sessionId);
    }

    public int size() {
        return sessions.size();
    }

    /**
     * 清理超时会话，返回处理条数。单次最多处理 {@code batchSize} 条，避免长停顿。
     * 超过上限时把剩余量记进日志，便于判断 TTL 是否配置得过于宽松。
     */
    public int evictExpired() {
        Instant now = clock.instant();
        List<String> expired = new ArrayList<>();
        int limit = Math.max(1, props.getBatchSize());

        for (InterviewSession session : sessions.values()) {
            if (expired.size() >= limit) {
                break;
            }
            if (isExpired(session, now)) {
                expired.add(session.id());
            }
        }

        for (String id : expired) {
            sessions.remove(id);
            ownership.release(id);
        }
        if (!expired.isEmpty()) {
            log.info("会话 TTL 淘汰 {} 个，剩余 {}", expired.size(), sessions.size());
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

    /** 仅供测试：清空仓库与归属 */
    void clear() {
        sessions.clear();
        ownership.clear();
    }
}
