package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 接口层测试：检查点 D/E/F */
@SpringBootTest(properties = {
        "OPENAI_API_KEY=test-key",
        "app.repository.root=."
})
@AutoConfigureMockMvc
class RequirementHistoryControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RequirementArchiveService archiveService;

    @BeforeEach
    void setUp() {
        FeasibilityScore score = new FeasibilityScore(80, 85, 75, 70, 80, 75, 80, "test");
        RequirementSpec spec = new RequirementSpec(
                "test-req-1", "用户注册登录", "C端用户",
                "邮箱验证后注册", "能注册并登录", List.of(), List.of()
        );
        archiveService.archive(spec, score);
    }

    @Test
    void 检查点D_检索命中() throws Exception {
        mockMvc.perform(get("/api/requirements/history/search").param("q", "用户注册"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.items[0].id").value("test-req-1"))
                .andExpect(jsonPath("$.items[0].totalScore").value(78));
    }

    @Test
    void 检查点D_无匹配返回空列表而非报错() throws Exception {
        mockMvc.perform(get("/api/requirements/history/search").param("q", "量子计算"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(0))
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    void 检查点D_q为空返回400() throws Exception {
        mockMvc.perform(get("/api/requirements/history/search").param("q", ""))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void 检查点E_详情返回当时评分不被重算() throws Exception {
        mockMvc.perform(get("/api/requirements/history/test-req-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("test-req-1"))
                .andExpect(jsonPath("$.score.clarity").value(80))
                .andExpect(jsonPath("$.score.total").value(78))
                .andExpect(jsonPath("$.score.passed").value(true));
    }

    @Test
    void 检查点E_不存在返回404() throws Exception {
        mockMvc.perform(get("/api/requirements/history/no-such-id"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void 检查点F_归档端点可调用() throws Exception {
        String body = """
                {
                  "spec": {"id":"archive-test","title":"历史检索","targetUser":"pm",
                           "businessRule":"按关键字检索","acceptanceCriteria":"返回结果",
                           "outOfScope":[],"openQuestions":[]},
                  "score": {"clarity":80,"repoMatch":80,"changeScope":70,"complexity":70,
                            "externalDeps":70,"risk":70,"deliveryForm":70,"reasoning":"ok"},
                  "projectKey": "default"
                }
                """;
        mockMvc.perform(post("/api/requirements/history/archive")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.archived").value(true));
    }
}
