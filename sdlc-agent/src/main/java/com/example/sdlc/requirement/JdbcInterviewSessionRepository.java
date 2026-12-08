package com.example.sdlc.requirement;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;

/**
 * 访谈会话的 JDBC 快照存储。
 *
 * 只负责"把内存会话序列化成一行、再还原回来"，不做业务判断——
 * TTL、归属校验仍在 {@link InterviewSessionStore} 里。
 *
 * 幂等用 H2 的 MERGE INTO ... KEY(id)，同一会话反复覆盖。
 * spec / score 用 JSON 存 CLOB：它们是与模型交互的契约对象，字段会随需求演进，
 * 拆成固定列反而要频繁改表。
 */
@Repository
@ConditionalOnProperty(name = "app.session.store", havingValue = "jdbc", matchIfMissing = true)
public class JdbcInterviewSessionRepository implements InterviewSessionRepository {

    private static final String MERGE_SQL = """
            MERGE INTO interview_session
              (id, owner, status, round, transcript, spec_json, score_json, last_access_at, created_at)
            KEY (id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String FIND_SQL = "SELECT * FROM interview_session WHERE id = ?";
    private static final String FIND_ALL_SQL =
            "SELECT * FROM interview_session WHERE last_access_at >= ? ORDER BY last_access_at DESC";
    private static final String DELETE_SQL = "DELETE FROM interview_session WHERE id = ?";
    private static final String DELETE_EXPIRED_SQL =
            "DELETE FROM interview_session WHERE last_access_at < ?";

    private final JdbcTemplate jdbcTemplate;
    // Spring Boot 4 默认注入 Jackson 3 的 JsonMapper
    private final JsonMapper jsonMapper;

    public JdbcInterviewSessionRepository(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void save(InterviewSession session, String owner) {
        jdbcTemplate.update(MERGE_SQL,
                session.id(),
                owner,
                session.status().name(),
                session.round(),
                session.transcript(),
                toJson(session.spec()),
                toJson(session.score()),
                Timestamp.from(session.lastAccessAt()),
                Timestamp.from(session.createdAt()));
    }

    @Override
    public Optional<InterviewSession> findById(String id) {
        return jdbcTemplate.query(FIND_SQL, this::mapRow, id).stream().findFirst();
    }

    @Override
    public Optional<SessionRecord> findRecord(String id) {
        return jdbcTemplate.query(FIND_SQL,
                (rs, rowNum) -> new SessionRecord(mapRow(rs, rowNum), rs.getString("owner")),
                id).stream().findFirst();
    }

    @Override
    public List<SessionRecord> findAccessedSince(java.time.Instant since) {
        return jdbcTemplate.query(FIND_ALL_SQL,
                (rs, rowNum) -> new SessionRecord(mapRow(rs, rowNum), rs.getString("owner")),
                Timestamp.from(since));
    }

    @Override
    public void delete(String id) {
        jdbcTemplate.update(DELETE_SQL, id);
    }

    @Override
    public int deleteAccessedBefore(java.time.Instant cutoff) {
        return jdbcTemplate.update(DELETE_EXPIRED_SQL, Timestamp.from(cutoff));
    }

    private InterviewSession mapRow(ResultSet rs, int rowNum) throws SQLException {
        InterviewSession session = new InterviewSession(
                rs.getString("id"),
                rs.getTimestamp("created_at").toInstant());
        session.restore(
                InterviewSession.Status.valueOf(rs.getString("status")),
                rs.getInt("round"),
                rs.getString("transcript"),
                fromJson(rs.getString("spec_json"), RequirementSpec.class),
                fromJson(rs.getString("score_json"), FeasibilityScore.class),
                rs.getTimestamp("last_access_at").toInstant());
        return session;
    }

    private String toJson(Object value) {
        return value == null ? null : jsonMapper.writeValueAsString(value);
    }

    private <T> T fromJson(String json, Class<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readValue(json, type);
        } catch (RuntimeException e) {
            // 契约对象演进后旧行可能反序列化失败：不吞异常，但要让调用方知道是哪条会话
            throw new IllegalStateException("会话快照反序列化失败: " + type.getSimpleName(), e);
        }
    }
}
