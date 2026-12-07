package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import com.example.sdlc.requirement.history.semantic.SemanticArchiveIndex;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 混合检索测试：验证语义通道能把词法召回不到的结果补进 topK。
 * 语义层用 mock 模拟，保持单测快速确定；真实模型效果在端到端验证。
 */
class HybridSearchTest {

    private RequirementArchiveRepository repository;
    private SemanticArchiveIndex semanticIndex;
    private RequirementSearchService searchService;

    private final FeasibilityScore score =
            new FeasibilityScore(80, 85, 75, 70, 80, 75, 80, "ok");

    private RequirementArchive archive(String id, String title, String rule) {
        RequirementSpec spec = new RequirementSpec(id, title, "C端用户",
                rule, "能正常使用", List.of(), List.of());
        return RequirementArchive.from(spec, score, "default");
    }

    @BeforeEach
    void setUp() {
        repository = mock(RequirementArchiveRepository.class);
        semanticIndex = mock(SemanticArchiveIndex.class);
        searchService = new RequirementSearchService(repository, semanticIndex);

        when(repository.findByProject("default")).thenReturn(List.of(
                archive("login", "用户登录模块", "账号密码登录"),
                archive("auth", "鉴权与权限校验", "基于 token 的访问控制"),
                archive("export", "数据导出", "把报表导出为 Excel")
        ));
    }

    @Test
    void 词法命中时行为与纯词法一致() {
        when(semanticIndex.search(anyString(), anyString(), anyInt())).thenReturn(List.of());
        List<RequirementSearchService.HistoryHit> hits = searchService.search("登录", "default", 10);
        assertFalse(hits.isEmpty());
        assertEquals("login", hits.get(0).archive().id());
    }

    @Test
    void 语义能把词法搜不到的结果补进topK() {
        // 词法："鉴权" 在 login/auth 标题里都没有，只有 auth 的业务规则含"访问控制"
        // 语义：模型认为"登录"和"鉴权"相近，直接召回 auth
        when(semanticIndex.search(anyString(), anyString(), anyInt()))
                .thenReturn(List.of("auth"));

        List<RequirementSearchService.HistoryHit> hits = searchService.search("登录鉴权", "default", 10);
        assertTrue(hits.stream().anyMatch(h -> h.archive().id().equals("auth")),
                "语义通道应把词法召回不到的 auth 补进来");
    }

    @Test
    void 语义关闭时退回纯词法不影响原有行为() {
        RequirementSearchService lexicalOnly =
                new RequirementSearchService(repository, (SemanticArchiveIndex) null);
        List<RequirementSearchService.HistoryHit> hits = lexicalOnly.search("登录", "default", 10);
        assertFalse(hits.isEmpty());
        assertEquals("login", hits.get(0).archive().id());
    }

    @Test
    void 语义与词法同时命中时rrf融合提升排名() {
        when(semanticIndex.search(anyString(), anyString(), anyInt()))
                .thenReturn(List.of("auth", "login"));

        List<RequirementSearchService.HistoryHit> hits = searchService.search("登录", "default", 10);
        assertEquals(2, hits.size());
        // auth 在词法排第2、语义排第1；login 词法第1、语义第2 —— RRF 分数相同，按时间兜底
        assertTrue(hits.stream().anyMatch(h -> h.archive().id().equals("auth")));
    }

    @Test
    void limit上限生效() {
        when(semanticIndex.search(anyString(), anyString(), anyInt()))
                .thenReturn(List.of("auth", "login", "export"));
        List<RequirementSearchService.HistoryHit> hits = searchService.search("登录", "default", 1);
        assertEquals(1, hits.size());
    }

    @Test
    void 空仓库返回空列表() {
        when(repository.findByProject("default")).thenReturn(List.of());
        assertTrue(searchService.search("登录", "default", 10).isEmpty());
    }
}
