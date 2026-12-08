package com.example.sdlc.graph;

import com.example.sdlc.identity.ForbiddenException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApprovalOwnershipTest {

    private ApprovalOwnership ownership;

    @BeforeEach
    void setUp() {
        ownership = new ApprovalOwnership();
    }

    @Test
    void 归属人本人可以通过校验() {
        ownership.bind("t-1", "alice");
        ownership.requireOwner("t-1", "alice");
    }

    @Test
    void 他人访问被拒绝且报错不含线程归属人() {
        ownership.bind("t-1", "alice");
        assertThatThrownBy(() -> ownership.requireOwner("t-1", "bob"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问")
                .hasMessageNotContaining("alice");
    }

    @Test
    void 同一threadId即使同一归属人也不可复用() {
        ownership.bind("t-1", "alice");
        assertThatThrownBy(() -> ownership.bind("t-1", "alice"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("不能复用");
    }

    @Test
    void 他人抢占threadId被拒绝() {
        ownership.bind("t-1", "alice");
        assertThatThrownBy(() -> ownership.bind("t-1", "bob"))
                .isInstanceOf(ForbiddenException.class);
        // 原绑定未被覆盖
        ownership.requireOwner("t-1", "alice");
    }

    @Test
    void 未绑定线程一律拒绝_与SessionOwnership一致() {
        assertThatThrownBy(() -> ownership.requireOwner("unknown", "bob"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权访问");
    }

    @Test
    void 空threadId或空归属人被拒绝() {
        assertThatThrownBy(() -> ownership.bind("", "alice"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ownership.bind("t-1", ""))
                .isInstanceOf(ForbiddenException.class);
    }
}
