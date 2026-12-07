package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * JDBC 归档仓储集成测试：验证 app.archive.store=jdbc 时切到真实 JDBC 实现。
 * 检查点：JSON 数组往返、七维评分往返、幂等覆盖、项目隔离、换实例仍可读（重启不丢）。
 */
@SpringBootTest(properties = {
        "OPENAI_API_KEY=test-key",
        "app.repository.root=.",
        "app.archive.store=jdbc"
})
class JdbcArchiveRepositoryTest {

    @Autowired
    private RequirementArchiveRepository repository;

    @Autowired
    private RequirementArchiveService archiveService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JsonMapper jsonMapper;

    private RequirementSpec spec(String id, String title) {
        return new RequirementSpec(id, title, "C端用户",
                "邮箱验证后注册，按角色跳转", "能注册、能登录、能重置密码",
                List.of("不做跨项目检索"), List.of("邮箱有效期待定"));
    }

    private FeasibilityScore score() {
        return new FeasibilityScore(80, 85, 75, 70, 80, 75, 80, "理由：匹配现有 Spring AI 项目");
    }

    @Test
    void 切到jdbc后注入的是Jdbc实现() {
        assertInstanceOf(JdbcArchiveRepository.class, repository,
                "app.archive.store=jdbc 时应注入 JDBC 实现而非内存实现");
    }

    @Test
    void 归档后能读回且JSON数组与七维评分完整往返() {
        String id = "jdbc-roundtrip-1";
        RequirementArchive saved = archiveService.archive(spec(id, "用户注册登录"), score(), "p1");

        Optional<RequirementArchive> found = repository.findById(id, "p1");
        assertTrue(found.isPresent());
        RequirementArchive a = found.get();
        assertEquals("用户注册登录", a.title());
        assertEquals(List.of("不做跨项目检索"), a.outOfScope());
        assertEquals(List.of("邮箱有效期待定"), a.openQuestions());
        assertEquals(80, a.score().clarity());
        assertEquals(85, a.score().repoMatch());
        assertEquals("理由：匹配现有 Spring AI 项目", a.score().reasoning());
        assertEquals(saved.score().total(), a.score().total());
        assertEquals(saved.passedAt(), a.passedAt());
        assertEquals("p1", a.projectKey());
    }

    @Test
    void 同键重复归档幂等覆盖而非新增() {
        String id = "jdbc-idempotent";
        archiveService.archive(spec(id, "旧标题"), score(), "p2");
        archiveService.archive(spec(id, "新标题"), score(), "p2");

        List<RequirementArchive> all = repository.findByProject("p2");
        long count = all.stream().filter(a -> a.id().equals(id)).count();
        assertEquals(1, count, "同一 (projectKey,id) 应只有一条记录");
        assertEquals("新标题", repository.findById(id, "p2").orElseThrow().title());
    }

    @Test
    void 项目键隔离() {
        String id = "jdbc-isolation";
        archiveService.archive(spec(id, "项目A的需求"), score(), "proj-a");
        archiveService.archive(spec(id, "项目B的需求"), score(), "proj-b");

        assertEquals("项目A的需求", repository.findById(id, "proj-a").orElseThrow().title());
        assertEquals("项目B的需求", repository.findById(id, "proj-b").orElseThrow().title());
        assertTrue(repository.findById(id, "proj-c").isEmpty());
    }

    @Test
    void 换新仓储实例仍能读到数据相当于重启不丢() {
        String id = "jdbc-restart";
        archiveService.archive(spec(id, "重启验证"), score(), "p3");

        // 新建一个仓储实例，模拟应用重启后重新注入的场景
        JdbcArchiveRepository restarted = new JdbcArchiveRepository(jdbcTemplate, jsonMapper);
        assertTrue(restarted.findById(id, "p3").isPresent(),
                "H2 DB_CLOSE_DELAY=-1 下，新实例应能读到已归档数据");
    }

    @Test
    void 归档服务仍拒绝未通过门禁的需求() {
        FeasibilityScore low = new FeasibilityScore(10, 10, 10, 10, 10, 10, 10, "不合格");
        assertThrows(IllegalArgumentException.class,
                () -> archiveService.archive(spec("jdbc-reject", "低分"), low, "p4"));
    }
}
