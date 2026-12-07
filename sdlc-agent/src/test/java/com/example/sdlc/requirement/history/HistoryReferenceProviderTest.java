package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** 历史参考注入测试：验证截断、条数上限、降级旁路、不污染标注 */
class HistoryReferenceProviderTest {

    private RequirementSearchService searchService;
    private HistoryReferenceProvider provider;

    private final FeasibilityScore score =
            new FeasibilityScore(80, 85, 75, 70, 80, 75, 80, "ok");

    private RequirementArchive hit(String id, String title, String longRule) {
        RequirementSpec spec = new RequirementSpec(id, title, "C端用户",
                longRule, "能注册能登录", List.of(), List.of());
        return RequirementArchive.from(spec, score, "default");
    }

    @BeforeEach
    void setUp() {
        searchService = mock(RequirementSearchService.class);
        provider = new HistoryReferenceProvider(searchService, "default", true, 3, 40);
    }

    @Test
    void 无匹配返回空串() {
        when(searchService.search(anyString(), anyString(), anyInt())).thenReturn(List.of());
        assertEquals("", provider.render("某个需求"));
    }

    @Test
    void 有匹配时生成带防污染标注的参考段落() {
        when(searchService.search(anyString(), anyString(), anyInt()))
                .thenReturn(List.of(new RequirementSearchService.HistoryHit(
                        hit("h1", "用户注册", "邮箱验证"), 0.5)));

        String result = provider.render("我要做注册");
        assertTrue(result.contains("<历史参考>"));
        assertTrue(result.contains("只是参考案例"));
        assertTrue(result.contains("以用户表述为准"));
        assertTrue(result.contains("[参考 1] 标题：用户注册"));
    }

    @Test
    void 长字段按字符上限截断控制token() {
        String veryLong = "这是一段非常非常长的业务规则".repeat(10);
        when(searchService.search(anyString(), anyString(), anyInt()))
                .thenReturn(List.of(new RequirementSearchService.HistoryHit(
                        hit("h1", "标题", veryLong), 0.5)));

        String result = provider.render("需求");
        assertTrue(result.contains("…"), "超长字段应以省略号截断");
        assertFalse(result.contains(veryLong), "不应把完整长文本原样注入");
        // 业务规则字段应被截到 maxChars(40) 附近：提取该行验证长度受控
        String ruleLine = result.lines()
                .filter(line -> line.contains("业务规则："))
                .findFirst().orElseThrow();
        assertTrue(ruleLine.length() <= 40 + 20, "业务规则字段应按字符上限截断，实际长度=" + ruleLine.length());
    }

    @Test
    void 条数上限由search的limit参数控制() {
        when(searchService.search(anyString(), anyString(), anyInt())).thenReturn(List.of());
        new HistoryReferenceProvider(searchService, "default", true, 3, 160)
                .render("需求");
        verify(searchService).search("需求", "default", 3);
    }

    @Test
    void 关闭开关时完全不检索() {
        HistoryReferenceProvider disabled =
                new HistoryReferenceProvider(searchService, "default", false, 3, 160);
        assertEquals("", disabled.render("需求"));
        verifyNoInteractions(searchService);
    }

    @Test
    void 检索抛异常时降级为空串不影响主流程() {
        when(searchService.search(anyString(), anyString(), anyInt()))
                .thenThrow(new RuntimeException("DB down"));
        assertEquals("", provider.render("需求"),
                "检索失败必须降级为空串，绝不能中断访谈");
    }

    @Test
    void 空需求直接返回空串() {
        assertEquals("", provider.render(""));
        assertEquals("", provider.render(null));
        verifyNoInteractions(searchService);
    }
}
