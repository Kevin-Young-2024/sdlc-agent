package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.FeasibilityScore;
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
 * JDBC 归档实现：重启后数据不丢失。
 *
 * 通过 app.archive.store=jdbc 启用，默认仍用内存实现。
 * 幂等用 H2 的 MERGE INTO ... KEY，同一 (project_key, id) 覆盖而非新增。
 * outOfScope / openQuestions 以 JSON 数组文本存入 CLOB。
 */
@Repository
@ConditionalOnProperty(name = "app.archive.store", havingValue = "jdbc")
public class JdbcArchiveRepository implements RequirementArchiveRepository {

    private static final String MERGE_SQL = """
            MERGE INTO requirement_archive
              (project_key, id, title, target_user, business_rule, acceptance_criteria,
               out_of_scope, open_questions, clarity, repo_match, change_scope, complexity,
               external_deps, risk, delivery_form, total_score, reasoning, passed_at)
            KEY (project_key, id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private static final String FIND_BY_ID_SQL =
            "SELECT * FROM requirement_archive WHERE project_key = ? AND id = ?";
    private static final String FIND_BY_PROJECT_SQL =
            "SELECT * FROM requirement_archive WHERE project_key = ? ORDER BY passed_at DESC";
    private static final String FIND_ALL_SQL =
            "SELECT * FROM requirement_archive ORDER BY passed_at DESC";

    private final JdbcTemplate jdbcTemplate;
    // Spring Boot 4 默认注入 Jackson 3 的 JsonMapper（不是 Jackson 2 的 com.fasterxml）
    private final JsonMapper jsonMapper;

    public JdbcArchiveRepository(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void save(RequirementArchive archive) {
        FeasibilityScore score = archive.score();
        jdbcTemplate.update(MERGE_SQL,
                archive.projectKey(),
                archive.id(),
                archive.title(),
                archive.targetUser(),
                archive.businessRule(),
                archive.acceptanceCriteria(),
                toJson(archive.outOfScope()),
                toJson(archive.openQuestions()),
                score.clarity(),
                score.repoMatch(),
                score.changeScope(),
                score.complexity(),
                score.externalDeps(),
                score.risk(),
                score.deliveryForm(),
                score.total(),
                score.reasoning(),
                Timestamp.from(archive.passedAt())
        );
    }

    @Override
    public Optional<RequirementArchive> findById(String id, String projectKey) {
        return jdbcTemplate.query(FIND_BY_ID_SQL, this::mapRow, projectKey, id)
                .stream().findFirst();
    }

    @Override
    public List<RequirementArchive> findByProject(String projectKey) {
        return jdbcTemplate.query(FIND_BY_PROJECT_SQL, this::mapRow, projectKey);
    }

    @Override
    public List<RequirementArchive> findAll() {
        return jdbcTemplate.query(FIND_ALL_SQL, this::mapRow);
    }

    private RequirementArchive mapRow(ResultSet rs, int rowNum) throws SQLException {
        FeasibilityScore score = new FeasibilityScore(
                rs.getInt("clarity"),
                rs.getInt("repo_match"),
                rs.getInt("change_scope"),
                rs.getInt("complexity"),
                rs.getInt("external_deps"),
                rs.getInt("risk"),
                rs.getInt("delivery_form"),
                rs.getString("reasoning")
        );
        return new RequirementArchive(
                rs.getString("id"),
                rs.getString("title"),
                rs.getString("target_user"),
                rs.getString("business_rule"),
                rs.getString("acceptance_criteria"),
                fromJson(rs.getString("out_of_scope")),
                fromJson(rs.getString("open_questions")),
                score,
                rs.getTimestamp("passed_at").toInstant(),
                rs.getString("project_key")
        );
    }

    private String toJson(List<String> values) {
        return jsonMapper.writeValueAsString(values == null ? List.of() : values);
    }

    private List<String> fromJson(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            String[] values = jsonMapper.readValue(json, String[].class);
            return values == null ? List.of() : List.of(values);
        } catch (RuntimeException e) {
            throw new IllegalStateException("归档 JSON 反序列化失败: " + json, e);
        }
    }
}
