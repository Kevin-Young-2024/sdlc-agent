package com.example.sdlc.identity;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 真实 HTTP 层：签名模式下「猜到别人的 ID」也冒充不了。
 *
 * 用访谈接口验证，因为它是最短的路径：intake → snapshot。
 * 模型调用全部被 RequestIdentity 的失败拦在前面，不会触网。
 */
@SpringBootTest(properties = {
        "app.agent.write.auth.signature-required=true",
        "app.agent.write.auth.signing-secret-env=SDLC_HTTP_TEST_SIGNING_SECRET"
})
@AutoConfigureMockMvc
class IdentitySignatureHttpTest {

    @Autowired
    private MockMvc mvc;

    @Test
    void 未带签名的自报身份被拒绝() throws Exception {
        // 客户端直接声称自己是 alice —— 签名模式下不被采信
        mvc.perform(post("/api/requirements/intake")
                        .header("X-User-Id", "alice")
                        .contentType("application/json")
                        .content("{\"requirement\":\"随便一个需求\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(containsString("签名")));
    }

    @Test
    void 签名无效被拒绝() throws Exception {
        mvc.perform(post("/api/requirements/intake")
                        .header("X-User-Id", "alice")
                        .header("X-User-Timestamp", String.valueOf(Instant.now().getEpochSecond()))
                        .header("X-User-Signature", "deadbeef")
                        .contentType("application/json")
                        .content("{\"requirement\":\"随便一个需求\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void 缺失身份头被拒绝且不泄漏其他信息() throws Exception {
        mvc.perform(post("/api/requirements/intake")
                        .contentType("application/json")
                        .content("{\"requirement\":\"随便一个需求\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.sessionId").doesNotExist())
                .andExpect(jsonPath("$.transcript").doesNotExist());
    }

    @Test
    void 密钥缺失时全部拒绝_配置疏漏不会静默放行() throws Exception {
        // 该测试类没有设置密钥环境变量，服务端取不到密钥，
        // 即便伪造时间戳与签名也必须拒绝
        long ts = Instant.now().getEpochSecond();
        String forged = IdentitySignatureVerifier.sign("whatever-secret".getBytes(StandardCharsets.UTF_8), "alice", ts);

        mvc.perform(post("/api/requirements/intake")
                        .header("X-User-Id", "alice")
                        .header("X-User-Timestamp", String.valueOf(ts))
                        .header("X-User-Signature", forged)
                        .contentType("application/json")
                        .content("{\"requirement\":\"随便一个需求\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(containsString("签名密钥")));
    }
}
