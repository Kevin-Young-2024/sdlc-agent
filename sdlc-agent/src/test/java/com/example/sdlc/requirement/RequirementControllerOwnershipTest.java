package com.example.sdlc.requirement;

import com.example.sdlc.GlobalExceptionHandler;
import com.example.sdlc.identity.SessionOwnership;
import com.example.sdlc.identity.IdentityProperties;
import com.example.sdlc.identity.IdentitySignatureVerifier;
import com.example.sdlc.identity.RequestIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 访谈会话的 HTTP 层归属拦截 */
class RequirementControllerOwnershipTest {

    private RequirementAnalysisService service;
    private SessionOwnership ownership;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        service = mock(RequirementAnalysisService.class);
        ownership = new SessionOwnership();
        IdentityProperties props = new IdentityProperties();
        props.setSignatureRequired(false);
        RequestIdentity identity = new RequestIdentity(props, new IdentitySignatureVerifier(props));
        mvc = MockMvcBuilders
                .standaloneSetup(new RequirementController(service, identity, ownership))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        when(service.start("一个需求", "alice")).thenReturn(new RequirementAnalysisService.InterviewResult(
                "s-1", "请补充验收标准", InterviewSession.Status.INTERVIEWING, null, null));
        when(service.getSession(anyString(), anyString())).thenReturn(new InterviewSession("s-1"));
    }

    @Test
    void 创建访谈时绑定身份归属() throws Exception {
        mvc.perform(post("/api/requirements/intake")
                        .header("X-User-Id", "alice")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requirement\":\"一个需求\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sessionId").value("s-1"));

        // 身份必须透传到 Service：绑定由 Service 在创建时完成，Controller 不再自己 bind
        verify(service).start("一个需求", "alice");
    }

    @Test
    void 他人查询会话被拒绝且不泄漏访谈内容() throws Exception {
        ownership.bind("s-1", "alice");

        mvc.perform(get("/api/requirements/s-1").header("X-User-Id", "bob"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value(containsString("无权访问")))
                .andExpect(jsonPath("$.transcript").doesNotExist())
                .andExpect(jsonPath("$.spec").doesNotExist());
    }

    @Test
    void 他人推进访谈被拒绝且不调用服务() throws Exception {
        ownership.bind("s-1", "alice");

        mvc.perform(post("/api/requirements/s-1/answer")
                        .header("X-User-Id", "bob")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"answer\":\"补充信息\"}"))
                .andExpect(status().isForbidden());
        verify(service, never()).answer(anyString(), anyString(), anyString());
    }

    @Test
    void 归属人本人可以查询() throws Exception {
        ownership.bind("s-1", "alice");

        mvc.perform(get("/api/requirements/s-1").header("X-User-Id", "alice"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("s-1"))
                .andExpect(jsonPath("$.status").value("INTERVIEWING"));
    }

    @Test
    void 缺失身份头按anonymous处理_单用户兼容() throws Exception {
        ownership.bind("s-1", "anonymous");

        mvc.perform(get("/api/requirements/s-1"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/requirements/s-1").header("X-User-Id", "bob"))
                .andExpect(status().isForbidden());
    }
}
