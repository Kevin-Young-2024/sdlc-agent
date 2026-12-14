package com.example.sdlc.identity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 签发端点的 HTTP 层：开关、回环限制、响应不泄漏密钥、签出的头确实能过验签 */
@SpringBootTest(properties = {
        "OPENAI_API_KEY=test-key", "app.repository.root=.",
        "app.agent.write.auth.local-token-enabled=true",
        "app.agent.write.auth.signing-keys=k2=hmac-secret,k1=old-secret",
        "app.agent.write.auth.current-kid=k2",
        "app.agent.write.auth.signature-required=true"
})
@AutoConfigureMockMvc
class LocalIdentityTokenHttpTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private IdentitySignatureVerifier verifier;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void 回环地址可签发且响应不含密钥() throws Exception {
        String body = mvc.perform(post("/api/identity/local-token").param("userId", "admin-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.headers['X-User-Id']").value("admin-1"))
                .andExpect(jsonPath("$.headers['X-User-Timestamp']").isNotEmpty())
                .andExpect(jsonPath("$.headers['X-User-Signature']").isNotEmpty())
                .andExpect(jsonPath("$.headers['X-User-Kid']").value("k2"))
                .andExpect(jsonPath("$.mode").value("hmac"))
                .andExpect(jsonPath("$.algorithm").value("HmacSHA256"))
                .andExpect(jsonPath("$.expiresAt").isNotEmpty())
                .andExpect(jsonPath("$.warning").value(containsString("本机联调")))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("hmac-secret", "old-secret");
    }

    @Test
    void 签出的头能直接过验签() throws Exception {
        String body = mvc.perform(post("/api/identity/local-token").param("userId", "alice"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode headers = mapper.readTree(body).get("headers");

        verifier.verify(headers.get("X-User-Id").asText(),
                headers.get("X-User-Timestamp").asText(),
                headers.get("X-User-Signature").asText(),
                headers.get("X-User-Kid").asText());
    }

    @Test
    void 非回环地址被拒() throws Exception {
        mvc.perform(post("/api/identity/local-token").param("userId", "admin-1")
                        .with(request -> {
                            request.setRemoteAddr("10.0.0.5");
                            return request;
                        }))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(containsString("回环")));
    }

    @Test
    void userId非法给出400() throws Exception {
        mvc.perform(post("/api/identity/local-token").param("userId", "alice\n999"))
                .andExpect(status().isBadRequest());
    }
}
