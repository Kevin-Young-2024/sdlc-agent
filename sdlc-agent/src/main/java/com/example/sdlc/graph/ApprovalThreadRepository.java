package com.example.sdlc.graph;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * 待审批线程索引的持久化。
 *
 * Graph 检查点由 H2Saver 落库，但"该线程正在等审批 + 变更集摘要"这张索引
 * 原本只在 Controller 的 ConcurrentHashMap 里；不落库的话，重启后检查点还在、
 * 审批却查不到，等于断点白存。
 */
@Repository
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class ApprovalThreadRepository {

    private static final String MERGE_SQL = """
            MERGE INTO approval_thread (thread_id, owner, workspace_id, changes_json, created_at)
            KEY (thread_id)
            VALUES (?, ?, ?, ?, ?)
            """;
    private static final String FIND_SQL =
            "SELECT * FROM approval_thread WHERE thread_id = ?";
    private static final String DELETE_SQL =
            "DELETE FROM approval_thread WHERE thread_id = ?";
    private static final String DELETE_EXPIRED_SQL =
            "DELETE FROM approval_thread WHERE created_at < ?";
    private static final String FIND_SINCE_SQL =
            "SELECT * FROM approval_thread WHERE created_at >= ?";
    private static final String FIND_BEFORE_SQL =
            "SELECT * FROM approval_thread WHERE created_at < ?";

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;

    public ApprovalThreadRepository(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
    }

    /** 挂起时登记；同 threadId 覆盖 */
    public void save(String threadId, String owner, String workspaceId, Map<String, Object> changes) {
        jdbcTemplate.update(MERGE_SQL,
                threadId, owner, workspaceId,
                changes == null ? null : jsonMapper.writeValueAsString(changes),
                Timestamp.from(Instant.now()));
    }

    public Optional<PendingApproval> find(String threadId) {
        return jdbcTemplate.query(FIND_SQL,
                (rs, rowNum) -> new PendingApproval(
                        rs.getString("thread_id"),
                        rs.getString("owner"),
                        rs.getString("workspace_id"),
                        readChanges(rs.getString("changes_json"))),
                threadId).stream().findFirst();
    }

    /** 决策完成后移除；返回是否真的删了一行，便于发现重复提交 */
    public boolean delete(String threadId) {
        return jdbcTemplate.update(DELETE_SQL, threadId) > 0;
    }

    /** 重启恢复用：取仍在有效期内的待审批记录 */
    public java.util.List<PendingApproval> findCreatedSince(Instant since) {
        return jdbcTemplate.query(FIND_SINCE_SQL,
                (rs, rowNum) -> new PendingApproval(
                        rs.getString("thread_id"),
                        rs.getString("owner"),
                        rs.getString("workspace_id"),
                        readChanges(rs.getString("changes_json"))),
                Timestamp.from(since));
    }

    /** 清理僵尸审批：进程被杀后残留的待审批记录 */
    public int deleteOlderThan(Instant cutoff) {
        return jdbcTemplate.update(DELETE_EXPIRED_SQL, Timestamp.from(cutoff));
    }

    /**
     * 早于某时刻创建的待审批记录。
     * 清扫要在删除之前拿到 threadId 列表——删完就查不到了，归属绑定会残留。
     */
    public java.util.List<PendingApproval> findCreatedBefore(Instant cutoff) {
        return jdbcTemplate.query(FIND_BEFORE_SQL,
                (rs, rowNum) -> new PendingApproval(
                        rs.getString("thread_id"),
                        rs.getString("owner"),
                        rs.getString("workspace_id"),
                        readChanges(rs.getString("changes_json"))),
                Timestamp.from(cutoff));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readChanges(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return jsonMapper.readValue(json, Map.class);
        } catch (RuntimeException e) {
            throw new IllegalStateException("审批变更集反序列化失败", e);
        }
    }

    /** 待审批记录 */
    public record PendingApproval(String threadId, String owner,
                                  String workspaceId, Map<String, Object> changes) {
    }
}
