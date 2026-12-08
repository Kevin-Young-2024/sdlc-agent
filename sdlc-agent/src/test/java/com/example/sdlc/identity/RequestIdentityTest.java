package com.example.sdlc.identity;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 裸请求头模式（signature-required=false）下的身份解析规则 */
class RequestIdentityTest {

    private RequestIdentity identity(boolean require) {
        IdentityProperties props = new IdentityProperties();
        props.setSignatureRequired(false);
        props.setRequireIdentity(require);
        return new RequestIdentity(props, new IdentitySignatureVerifier(props));
    }

    @Test
    void 缺失身份头默认落为anonymous() {
        assertThat(identity(false).resolve(null, null, null)).isEqualTo("anonymous");
        assertThat(identity(false).resolve("  ", null, null)).isEqualTo("anonymous");
    }

    @Test
    void 身份头会被去除首尾空白() {
        assertThat(identity(false).resolve("  alice  ", null, null)).isEqualTo("alice");
    }

    @Test
    void 强制模式缺失身份头直接拒绝() {
        assertThatThrownBy(() -> identity(true).resolve(null, null, null))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("X-User-Id");
    }

    @Test
    void 空白身份头在强制模式下同样拒绝() {
        assertThatThrownBy(() -> identity(true).resolve("   ", null, null))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 超长身份头被拒绝() {
        String tooLong = "a".repeat(129);
        assertThatThrownBy(() -> identity(false).resolve(tooLong, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("128");
    }

    @Test
    void 匿名用户名可自定义() {
        IdentityProperties props = new IdentityProperties();
        props.setSignatureRequired(false);
        props.setAnonymousUser("local-dev");
        assertThat(new RequestIdentity(props, new IdentitySignatureVerifier(props))
                .resolve(null, null, null)).isEqualTo("local-dev");
    }

    @Test
    void 签名模式默认开启() {
        assertThat(new IdentityProperties().isSignatureRequired()).isTrue();
    }
}
