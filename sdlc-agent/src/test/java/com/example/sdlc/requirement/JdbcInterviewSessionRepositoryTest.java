package com.example.sdlc.requirement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * JDBC 会话仓储集成测试：真实 H2 + 真实 schema。
 *
 * 验证 JSON 往返（transcript/spec/score）、归属同存、幂等覆盖、按访问时间过滤。
 * 用随机 sessionId，避免与其他测试的数据互相干扰。
 */
@SpringBootTest(properties = {
        "OPENAI_API_KEY=test-key",
        "app.repository.root=.",
        "app.session.store=jdbc"
})
class JdbcInterviewSessionRepositoryTest {

    @Autowired
    private InterviewSessionRepository repository;

    private final List<String> created = new java.util.ArrayList<>();

    private String newId() {
        String id = "s-" + UUID.randomUUID();
        created.add(id);
        return id;
    }

    @AfterEach
    void cleanUp() {
        created.forEach(repository::delete);
    }

    private RequirementSpec spec() {
        return new RequirementSpec("r-1", "登录页", "新用户", "手机号登录",
                "能登录成功", List.of("不改密码规则"), List.of("验证码有效期待定"));
    }

    @Test
    void 会话与归属一起往返() {
        String id = newId();
        InterviewSession session = new InterviewSession(id, Instant.parse("2026-12-08T01:00:00Z"));
        session.appendExchange("做一个登录页", "请补充验收标准");
        repository.save(session, "alice");

        var record = repository.findRecord(id).orElseThrow();
        assertThat(record.owner()).isEqualTo("alice");
        assertThat(record.session().id()).isEqualTo(id);
        assertThat(record.session().transcript()).contains("做一个登录页");
        assertThat(record.session().round()).isEqualTo(1);
        assertThat(record.session().createdAt()).isEqualTo(Instant.parse("2026-12-08T01:00:00Z"));
    }

    @Test
    void spec与score的JSON往返不丢字段() {
        String id = newId();
        InterviewSession session = new InterviewSession(id);
        FeasibilityScore score = new FeasibilityScore(81, 76, 70, 73, 90, 82, 85, "整体可控，注意验证码");
        session.markPassed(spec(), score);
        repository.save(session, "alice");

        InterviewSession restored = repository.findById(id).orElseThrow();
        assertThat(restored.status()).isEqualTo(InterviewSession.Status.PASSED);
        assertThat(restored.spec().title()).isEqualTo("登录页");
        assertThat(restored.spec().outOfScope()).containsExactly("不改密码规则");
        assertThat(restored.spec().openQuestions()).containsExactly("验证码有效期待定");
        assertThat(restored.score().reasoning()).isEqualTo("整体可控，注意验证码");
        assertThat(restored.score().total()).isEqualTo(score.total());
    }

    @Test
    void 同一会话重复保存是覆盖而非新增() {
        String id = newId();
        InterviewSession session = new InterviewSession(id);
        repository.save(session, "alice");

        session.appendExchange("第一轮", "回复一");
        repository.save(session, "alice");
        session.appendExchange("第二轮", "回复二");
        repository.save(session, "alice");

        InterviewSession restored = repository.findById(id).orElseThrow();
        assertThat(restored.round()).isEqualTo(2);
        assertThat(restored.transcript()).contains("第一轮").contains("第二轮");
        // 覆盖而不是追加行：按 id 查仍然只有一条
        assertThat(repository.findAccessedSince(Instant.EPOCH).stream()
                .filter(r -> r.session().id().equals(id)).count()).isEqualTo(1);
    }

    @Test
    void 未归档的会话不会被findAccessedSince带上() {
        String id = newId();
        InterviewSession old = new InterviewSession(id, Instant.parse("2020-01-01T00:00:00Z"));
        old.restore(InterviewSession.Status.INTERVIEWING, 0, "", null, null,
                Instant.parse("2020-01-01T00:00:00Z"));
        repository.save(old, "alice");

        assertThat(repository.findAccessedSince(Instant.parse("2026-01-01T00:00:00Z")))
                .noneMatch(r -> r.session().id().equals(id));
        assertThat(repository.findAccessedSince(Instant.parse("2019-01-01T00:00:00Z")))
                .anyMatch(r -> r.session().id().equals(id));
    }

    @Test
    void 删除后查不到() {
        String id = newId();
        repository.save(new InterviewSession(id), "alice");
        repository.delete(id);

        assertThat(repository.findRecord(id)).isEmpty();
    }
}
