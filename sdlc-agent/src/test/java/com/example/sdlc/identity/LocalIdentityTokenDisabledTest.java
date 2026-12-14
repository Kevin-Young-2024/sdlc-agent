package com.example.sdlc.identity;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 安全默认值：不显式开启时，签发端点根本不存在 */
@SpringBootTest(properties = {"OPENAI_API_KEY=test-key", "app.repository.root=."})
@AutoConfigureMockMvc
class LocalIdentityTokenDisabledTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ApplicationContext context;

    @Test
    void 默认不注册签发端点() throws Exception {
        assertThat(context.getBeanNamesForType(LocalIdentityTokenController.class)).isEmpty();
        mvc.perform(post("/api/identity/local-token").param("userId", "admin-1"))
                .andExpect(status().isNotFound());
    }
}
