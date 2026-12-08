package com.example.sdlc.graph;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionOwnershipTest {

    private SessionOwnership ownership;

    @BeforeEach
    void setUp() {
        ownership = new SessionOwnership();
    }

    @Test
    void 创建人本人可以通过校验() {
        ownership.bind("s-1", "alice");
        ownership.requireOwner("s-1", "alice");
    }

    @Test
    void 他人访问被拒绝且报错不泄漏归属人() {
        ownership.bind("s-1", "alice");
        assertThatThrownBy(() -> ownership.requireOwner("s-1", "bob"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问")
                .hasMessageNotContaining("alice");
    }

    @Test
    void 同一sessionId重新绑定会更新归属() {
        ownership.bind("s-1", "alice");
        ownership.bind("s-1", "bob");
        ownership.requireOwner("s-1", "bob");
        assertThatThrownBy(() -> ownership.requireOwner("s-1", "alice"))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 未绑定会话交给调用方原有逻辑处理() {
        ownership.requireOwner("unknown", "bob");
    }

    @Test
    void 空sessionId或空归属人被拒绝() {
        assertThatThrownBy(() -> ownership.bind("", "alice"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ownership.bind("s-1", ""))
                .isInstanceOf(ForbiddenException.class);
    }
}
