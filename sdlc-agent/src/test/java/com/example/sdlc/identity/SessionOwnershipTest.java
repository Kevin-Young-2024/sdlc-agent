package com.example.sdlc.identity;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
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
    void 未绑定会话一律拒绝_不再放行() {
        assertThatThrownBy(() -> ownership.requireOwner("unknown", "bob"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问");
        assertThatThrownBy(() -> ownership.requireOwner(null, "bob"))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 同一归属人重复绑定幂等() {
        ownership.bind("s-1", "alice");
        assertThatCode(() -> ownership.bind("s-1", "alice")).doesNotThrowAnyException();
        ownership.requireOwner("s-1", "alice");
    }

    @Test
    void 已被他人占用的会话不能被改归属() {
        ownership.bind("s-1", "alice");

        assertThatThrownBy(() -> ownership.bind("s-1", "bob"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问");
        // 原归属不受影响
        ownership.requireOwner("s-1", "alice");
        assertThatThrownBy(() -> ownership.requireOwner("s-1", "bob"))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 释放后原归属人也不能再访问() {
        ownership.bind("s-1", "alice");
        ownership.release("s-1");

        assertThatThrownBy(() -> ownership.requireOwner("s-1", "alice"))
                .isInstanceOf(ForbiddenException.class);
        assertThatCode(() -> ownership.release("not-exist")).doesNotThrowAnyException();
    }

    @Test
    void 空sessionId或空归属人被拒绝() {
        assertThatThrownBy(() -> ownership.bind("", "alice"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ownership.bind("s-1", ""))
                .isInstanceOf(ForbiddenException.class);
    }
}
