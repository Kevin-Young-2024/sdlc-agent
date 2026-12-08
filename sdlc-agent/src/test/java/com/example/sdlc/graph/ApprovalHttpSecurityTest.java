package com.example.sdlc.graph;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 真实 HTTP 层：请求头解析、403 映射、越权不泄漏状态 */
@SpringBootTest(properties = "app.agent.write.enabled=true")
@AutoConfigureMockMvc
class ApprovalHttpSecurityTest {

    @Autowired
    private MockMvc mvc;
    @Autowired
    private ApprovalOwnership ownership;

    @AfterEach
    void cleanUp() {
        ownership.clear();
    }

    @Test
    void 越权查询返回403且不泄漏变更集() throws Exception {
        ownership.bind("t-http-alice", "alice");

        mvc.perform(get("/api/workflow/approvals/t-http-alice").header("X-User-Id", "bob"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(containsString("无权访问")))
                .andExpect(jsonPath("$.workspaceId").doesNotExist())
                .andExpect(jsonPath("$.changes").doesNotExist());
    }

    @Test
    void 归属人本人可以查询() throws Exception {
        ownership.bind("t-http-owner", "alice");

        mvc.perform(get("/api/workflow/approvals/t-http-owner").header("X-User-Id", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.waiting").value(false));
    }

    @Test
    void 缺失身份头按anonymous处理_单用户兼容() throws Exception {
        ownership.bind("t-http-anon", "anonymous");

        mvc.perform(get("/api/workflow/approvals/t-http-anon"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.waiting").value(false));

        mvc.perform(get("/api/workflow/approvals/t-http-anon").header("X-User-Id", "bob"))
                .andExpect(status().isForbidden());
    }
}
