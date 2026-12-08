package com.example.sdlc.graph;

import com.example.sdlc.identity.IdentityProperties;
import com.example.sdlc.identity.RequestIdentity;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RequestIdentityTest {

    private RequestIdentity identity(boolean require) {
        IdentityProperties props = new IdentityProperties();
        props.setRequireIdentity(require);
        return new RequestIdentity(props);
    }

    @Test
    void 缺失身份头默认落为anonymous() {
        assertThat(identity(false).resolve(null)).isEqualTo("anonymous");
        assertThat(identity(false).resolve("  ")).isEqualTo("anonymous");
    }

    @Test
    void 身份头会被去除首尾空白() {
        assertThat(identity(false).resolve("  alice  ")).isEqualTo("alice");
    }

    @Test
    void 强制模式缺失身份头直接拒绝() {
        assertThatThrownBy(() -> identity(true).resolve(null))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("X-User-Id");
    }

    @Test
    void 空白身份头在强制模式下同样拒绝() {
        assertThatThrownBy(() -> identity(true).resolve("   "))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 超长身份头被拒绝() {
        String tooLong = "a".repeat(129);
        assertThatThrownBy(() -> identity(false).resolve(tooLong))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("128");
    }

    @Test
    void 匿名用户名可自定义() {
        IdentityProperties props = new IdentityProperties();
        props.setAnonymousUser("local-dev");
        assertThat(new RequestIdentity(props).resolve(null)).isEqualTo("local-dev");
    }
}
