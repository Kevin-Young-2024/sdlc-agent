package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 检索核心单测：检查点 A/B/C */
class RequirementSearchServiceTest {

    private InMemoryArchiveRepository repository;
    private RequirementArchiveService archiveService;
    private RequirementSearchService searchService;

    @BeforeEach
    void setUp() {
        repository = new InMemoryArchiveRepository();
        archiveService = new RequirementArchiveService(repository, "default");
        searchService = new RequirementSearchService(repository);
    }

    private FeasibilityScore passedScore() {
        return new FeasibilityScore(80, 85, 75, 70, 80, 75, 80, "test");
    }

    private RequirementSpec spec(String id, String title, String rule) {
        return new RequirementSpec(id, title, "用户", rule, "可验证的验收标准", List.of(), List.of());
    }

    @Test
    void 检查点A_归档后能取回且项目隔离() {
        archiveService.archive(spec("r1", "用户注册", "邮箱验证"), passedScore(), "p1");
        archiveService.archive(spec("r2", "订单查询", "分页"), passedScore(), "p2");

        assertTrue(repository.findById("r1", "p1").isPresent());
        assertTrue(repository.findById("r1", "p2").isEmpty(), "不同项目不应读到");
        assertEquals(1, repository.findByProject("p1").size());
        assertEquals(1, repository.findByProject("p2").size());
    }

    @Test
    void 检查点A_重复归档同一id幂等覆盖() {
        archiveService.archive(spec("r1", "旧标题", "旧规则"), passedScore());
        archiveService.archive(spec("r1", "新标题", "新规则"), passedScore());

        assertEquals(1, repository.findByProject("default").size());
        assertEquals("新标题", repository.findById("r1", "default").orElseThrow().title());
    }

    @Test
    void 检查点B_未过门禁拒绝归档() {
        FeasibilityScore failed = new FeasibilityScore(30, 30, 30, 30, 30, 30, 30, "low");
        assertThrows(IllegalArgumentException.class,
                () -> archiveService.archive(spec("r1", "x", "y"), failed));
        assertTrue(repository.findByProject("default").isEmpty());
    }

    @Test
    void 检查点C_命中且按相似度降序() {
        archiveService.archive(spec("r1", "用户注册登录", "邮箱验证后注册账号"), passedScore());
        archiveService.archive(spec("r2", "订单分页查询", "按时间倒序分页"), passedScore());

        var hits = searchService.search("用户注册 邮箱验证", "default", 10);
        assertFalse(hits.isEmpty());
        assertEquals("r1", hits.get(0).archive().id(), "最相关的应排第一");
        assertTrue(hits.get(0).similarity() > 0);
    }

    @Test
    void 检查点C_结果上限十条() {
        for (int i = 0; i < 20; i++) {
            archiveService.archive(spec("r" + i, "用户注册登录功能" + i, "邮箱验证"), passedScore());
        }
        var hits = searchService.search("用户注册", "default", 100);
        assertEquals(RequirementSearchService.MAX_RESULTS, hits.size(), "limit 超过上限应截断到 10");
    }

    @Test
    void 检查点C_无匹配返回空列表不抛异常() {
        archiveService.archive(spec("r1", "用户注册", "邮箱验证"), passedScore());
        var hits = searchService.search("完全不相关的量子计算", "default", 10);
        assertTrue(hits.isEmpty());
    }

    @Test
    void 空查询返回空列表() {
        assertTrue(searchService.search("", "default", 10).isEmpty());
        assertTrue(searchService.search(null, "default", 10).isEmpty());
    }

    @Test
    void 项目间搜索隔离() {
        archiveService.archive(spec("r1", "用户注册", "邮箱验证"), passedScore(), "p1");
        assertTrue(searchService.search("用户注册", "p1", 10).size() == 1);
        assertTrue(searchService.search("用户注册", "p2", 10).isEmpty());
    }
}
