package com.example.sdlc.identity;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 网关身份签名校验：防篡改、防重放、缺密钥时 fail-closed */
class IdentitySignatureVerifierTest {

    private static final String SECRET = "test-signing-secret-please-change";
    private static final Instant NOW = Instant.parse("2026-12-08T09:00:00Z");

    private IdentityProperties props;

    @BeforeEach
    void setUp() {
        props = new IdentityProperties();
        props.setSignatureRequired(true);
        props.setSigningSecretEnv("SDLC_TEST_SIGNING_SECRET");
        props.setSignatureTolerance(Duration.ofMinutes(5));
    }

    private IdentitySignatureVerifier verifier() {
        return new IdentitySignatureVerifier(props, Clock.fixed(NOW, ZoneOffset.UTC), SECRET);
    }

    private static String sign(String userId, long ts) {
        return IdentitySignatureVerifier.sign(SECRET.getBytes(StandardCharsets.UTF_8), userId, ts);
    }

    @Test
    void 正确签名通过校验() {
        long ts = NOW.getEpochSecond();
        assertThatCode(() -> verifier().verify("alice", String.valueOf(ts), sign("alice", ts)))
                .doesNotThrowAnyException();
    }

    @Test
    void 签名大小写不敏感() {
        long ts = NOW.getEpochSecond();
        assertThatCode(() -> verifier().verify("alice", String.valueOf(ts), sign("alice", ts).toUpperCase()))
                .doesNotThrowAnyException();
    }

    @Test
    void 篡改用户名导致签名失效() {
        long ts = NOW.getEpochSecond();
        String signatureForAlice = sign("alice", ts);

        // 攻击者拿到 alice 的合法签名，换成自己的 ID 重放
        assertThatThrownBy(() -> verifier().verify("bob", String.valueOf(ts), signatureForAlice))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("签名无效");
    }

    @Test
    void 篡改时间戳导致签名失效() {
        long ts = NOW.getEpochSecond();

        assertThatThrownBy(() -> verifier().verify("alice", String.valueOf(ts + 1), sign("alice", ts)))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("签名无效");
    }

    @Test
    void 过期签名被拒绝_防重放() {
        long old = NOW.minus(Duration.ofMinutes(10)).getEpochSecond();

        assertThatThrownBy(() -> verifier().verify("alice", String.valueOf(old), sign("alice", old)))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("已过期");
    }

    @Test
    void 时间超前过多被拒绝() {
        long future = NOW.plus(Duration.ofMinutes(30)).getEpochSecond();

        assertThatThrownBy(() -> verifier().verify("alice", String.valueOf(future), sign("alice", future)))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("已过期");
    }

    @Test
    void 容差边界附近仍可用() {
        long nearEdge = NOW.minus(Duration.ofMinutes(4)).getEpochSecond();

        assertThatCode(() -> verifier().verify("alice", String.valueOf(nearEdge), sign("alice", nearEdge)))
                .doesNotThrowAnyException();
    }

    @Test
    void 缺失时间戳与签名分别报明确的错() {
        IdentitySignatureVerifier v = verifier();

        assertThatThrownBy(() -> v.verify("alice", null, "abc"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining(IdentitySignatureVerifier.TIMESTAMP_HEADER);
        assertThatThrownBy(() -> v.verify("alice", String.valueOf(NOW.getEpochSecond()), ""))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining(IdentitySignatureVerifier.SIGNATURE_HEADER);
    }

    @Test
    void 时间戳格式非法被拒绝() {
        assertThatThrownBy(() -> verifier().verify("alice", "not-a-number", "abc"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("格式非法");
    }

    @Test
    void 未配置密钥时fail_closed() {
        props.setSigningSecretEnv("SDLC_TEST_DEFINITELY_MISSING_SECRET");
        IdentitySignatureVerifier v = new IdentitySignatureVerifier(props, Clock.fixed(NOW, ZoneOffset.UTC), (IdentitySecretRing) null);
        long ts = NOW.getEpochSecond();

        // 密钥缺失不能退化成"放行"，否则一次配置疏漏就变成静默失效
        assertThatThrownBy(() -> v.verify("alice", String.valueOf(ts), "whatever"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("未配置身份签名密钥");
    }

    @Test
    void 签名模式下身份为空直接拒绝() {
        IdentityProperties p = new IdentityProperties();
        p.setSignatureRequired(true);
        RequestIdentity identity = new RequestIdentity(p,
                new IdentitySignatureVerifier(p, Clock.fixed(NOW, ZoneOffset.UTC), SECRET));

        assertThatThrownBy(() -> identity.resolve(null, String.valueOf(NOW.getEpochSecond()), "abc"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining(RequestIdentity.HEADER);
    }

    @Test
    void 签名模式下客户端自报身份不通过() {
        IdentityProperties p = new IdentityProperties();
        p.setSignatureRequired(true);
        RequestIdentity identity = new RequestIdentity(p,
                new IdentitySignatureVerifier(p, Clock.fixed(NOW, ZoneOffset.UTC), SECRET));

        // 猜到别人的 ID、却没有网关签名 —— 这正是「防猜 ID」要挡的场景
        assertThatThrownBy(() -> identity.resolve("alice", null, null))
                .isInstanceOf(ForbiddenException.class);
        assertThatThrownBy(() -> identity.resolve("alice", String.valueOf(NOW.getEpochSecond()), "deadbeef"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("签名无效");
    }

    @Test
    void 签名模式下网关签名可通过并解析出身份() {
        IdentityProperties p = new IdentityProperties();
        p.setSignatureRequired(true);
        RequestIdentity identity = new RequestIdentity(p,
                new IdentitySignatureVerifier(p, Clock.fixed(NOW, ZoneOffset.UTC), SECRET));
        long ts = NOW.getEpochSecond();

        assertThatCode(() -> identity.resolve("alice", String.valueOf(ts), sign("alice", ts)))
                .doesNotThrowAnyException();
        assertThat(identity.resolve("alice", String.valueOf(ts), sign("alice", ts))).isEqualTo("alice");
    }
}
