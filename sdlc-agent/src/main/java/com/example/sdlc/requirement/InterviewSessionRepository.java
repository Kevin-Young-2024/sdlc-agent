package com.example.sdlc.requirement;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 访谈会话快照存储。JDBC 实现用于生产，内存实现用于测试与无库本地运行。
 *
 * 接口只关心"存/取/删"，TTL 判定与归属校验都在 {@link InterviewSessionStore}。
 */
public interface InterviewSessionRepository {

    /** 会话 + 归属人。归属与会话同存，避免"会话在、归属丢"。 */
    record SessionRecord(InterviewSession session, String owner) {
    }

    /** 幂等覆盖保存 */
    void save(InterviewSession session, String owner);

    Optional<InterviewSession> findById(String id);

    /** 取会话连同归属人：重启后补载与归属校验都要用 */
    Optional<SessionRecord> findRecord(String id);

    /** 启动恢复用：只取最近有访问的会话，避免把整库历史全部载入内存 */
    List<SessionRecord> findAccessedSince(Instant since);

    void delete(String id);

    /** 批量清理，返回删除条数 */
    int deleteAccessedBefore(Instant cutoff);
}
