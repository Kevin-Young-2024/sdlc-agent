package com.example.sdlc.requirement;

import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.identity.SessionOwnership;
import com.example.sdlc.requirement.history.HistoryReferenceProvider;
import com.example.sdlc.requirement.history.RequirementArchiveService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 归属强制点在 Service 层：即使调用方绕过 Controller（新入口、批处理、未来 MQ），
 * 未绑定或非归属人也拿不到会话。模型调用全部 mock，不触网。
 */
class RequirementAnalysisServiceOwnershipTest {

    private SessionOwnership ownership;
    private RequirementAnalysisService service;

    @BeforeEach
    void setUp() {
        ownership = new SessionOwnership();

        ChatClient client = mock(ChatClient.class);
        ChatClient.ChatClientRequestSpec request = mock(ChatClient.ChatClientRequestSpec.class);
        ChatClient.CallResponseSpec response = mock(ChatClient.CallResponseSpec.class);
        when(client.prompt()).thenReturn(request);
        when(request.system(anyString())).thenReturn(request);
        when(request.user(anyString())).thenReturn(request);
        when(request.call()).thenReturn(response);
        when(response.content()).thenReturn("请补充验收标准");

        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.build()).thenReturn(client);

        HistoryReferenceProvider history = mock(HistoryReferenceProvider.class);
        when(history.render(anyString())).thenReturn("");

        SessionProperties sessionProps = new SessionProperties();
        InterviewSessionStore store = new InterviewSessionStore(
                ownership, new InMemoryInterviewSessionRepository(), sessionProps);
        service = new RequirementAnalysisService(
                builder, mock(RepositoryReadTools.class), mock(RequirementArchiveService.class),
                history, ownership, store);
    }

    @Test
    void 创建会话时自动绑定归属() {
        String sessionId = service.start("做一个登录页", "alice").sessionId();

        ownership.requireOwner(sessionId, "alice");
        assertThatThrownBy(() -> ownership.requireOwner(sessionId, "bob"))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 归属人可以读取自己创建的会话() {
        String sessionId = service.start("做一个登录页", "alice").sessionId();

        assertThat(service.getSession(sessionId, "alice").id()).isEqualTo(sessionId);
    }

    @Test
    void 他人绕过Controller直接读会话仍被拒绝() {
        String sessionId = service.start("做一个登录页", "alice").sessionId();

        assertThatThrownBy(() -> service.getSession(sessionId, "bob"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问");
    }

    @Test
    void 未绑定会话读取被拒绝() {
        assertThatThrownBy(() -> service.getSession("no-such-session", "alice"))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 他人推进访谈在进模型前就被拦下() {
        String sessionId = service.start("做一个登录页", "alice").sessionId();

        assertThatThrownBy(() -> service.answer(sessionId, "补充验收标准", "bob"))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 空身份不能创建会话且不产生会话() {
        assertThatThrownBy(() -> service.start("做一个登录页", ""))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("归属人为空");
    }
}
