package com.example.sdlc.identity;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 签名密钥轮换：新旧密钥同时有效，改密钥不停机。
 *
 * 这组用例的核心不是"能验签"，而是轮换的三个安全性质：
 * 1. 切到新 kid 后旧 kid 仍可用（切换窗口内不能有人被踢出去）；
 * 2. 未知 kid 直接拒绝，不遍历所有密钥去撞；
 * 3. 轮换完成后，不带 kid 的旧协议请求只能用当前密钥——旧密钥自然退役，
 *    不需要额外的开关，也不会出现"忘了下线旧密钥"的长期隐患。
 */
class IdentitySecretRingTest {

    private static final Instant NOW = Instant.parse("2026-12-09T09:00:00Z");
    private static final String OLD_SECRET = "old-secret-2026-11";
    private static final String NEW_SECRET = "new-secret-2026-12";

    private IdentityProperties props;

    @BeforeEach
    void setUp() {
        props = new IdentityProperties();
        props.setSignatureRequired(true);
        props.setSigningSecretEnv("SDLC_TEST_NEVER_SET_SECRET");
    }

    private IdentitySignatureVerifier verifier(String currentKid) {
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("k1", OLD_SECRET);
        keys.put("k2", NEW_SECRET);
        return new IdentitySignatureVerifier(props, Clock.fixed(NOW, ZoneOffset.UTC),
                IdentitySecretRing.of(keys, currentKid));
    }

    private static String signWith(String secret, String userId) {
        return IdentitySignatureVerifier.sign(secret.getBytes(StandardCharsets.UTF_8),
                userId, NOW.getEpochSecond());
    }

    @Test
    void 当前kid与历史kid同时可用() {
        IdentitySignatureVerifier v = verifier("k2");
        long ts = NOW.getEpochSecond();

        // 切换窗口：网关还在用 k1 签，服务已经认识 k2 —— 两边都必须放行
        assertThatCode(() -> v.verify("alice", String.valueOf(ts), signWith(NEW_SECRET, "alice"), "k2"))
                .doesNotThrowAnyException();
        assertThatCode(() -> v.verify("alice", String.valueOf(ts), signWith(OLD_SECRET, "alice"), "k1"))
                .doesNotThrowAnyException();
    }

    @Test
    void kid对不上密钥时拒绝() {
        IdentitySignatureVerifier v = verifier("k2");
        long ts = NOW.getEpochSecond();

        // 用 k2 的密钥签、却声称是 k1：签名必须是"该 kid 对应密钥"算出来的
        assertThatThrownBy(() -> v.verify("alice", String.valueOf(ts), signWith(NEW_SECRET, "alice"), "k1"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("签名无效");
    }

    @Test
    void 未知kid直接拒绝且不遍历密钥() {
        IdentitySignatureVerifier v = verifier("k2");
        long ts = NOW.getEpochSecond();

        assertThatThrownBy(() -> v.verify("alice", String.valueOf(ts), signWith(OLD_SECRET, "alice"), "k9"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("未知的签名密钥标识");
    }

    @Test
    void 不带kid的旧协议只认当前密钥() {
        IdentitySignatureVerifier v = verifier("k2");
        long ts = NOW.getEpochSecond();

        assertThatCode(() -> v.verify("alice", String.valueOf(ts), signWith(NEW_SECRET, "alice")))
                .doesNotThrowAnyException();
        // 旧密钥不带 kid 已经不能用了：这正是"删旧密钥后自动退役"的依据
        assertThatThrownBy(() -> v.verify("alice", String.valueOf(ts), signWith(OLD_SECRET, "alice")))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("签名无效");
    }

    @Test
    void 轮换模式暴露当前kid与已知kid供网关对齐() {
        IdentitySignatureVerifier v = verifier("k2");

        assertThat(v.currentKid()).isEqualTo("k2");
        assertThat(v.knownKids()).containsExactly("k1", "k2");
    }

    @Test
    void 单密钥模式的协议里不带kid() {
        IdentitySignatureVerifier v = new IdentitySignatureVerifier(
                props, Clock.fixed(NOW, ZoneOffset.UTC), IdentitySecretRing.ofSingle(OLD_SECRET));
        long ts = NOW.getEpochSecond();

        assertThat(v.currentKid()).isNull();
        assertThat(v.knownKids()).isEmpty();
        assertThatCode(() -> v.verify("alice", String.valueOf(ts), signWith(OLD_SECRET, "alice")))
                .doesNotThrowAnyException();
        // 单密钥模式不接受任何 kid：带了就是配置不一致，宁可拒绝也不要含糊
        assertThatThrownBy(() -> v.verify("alice", String.valueOf(ts), signWith(OLD_SECRET, "alice"), "k1"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("未知的签名密钥标识");
    }

    @Test
    void 未指定current_kid却配了密钥表时配置报错() {
        props.setSigningKeys("k1=" + OLD_SECRET + ",k2=" + NEW_SECRET);
        props.setCurrentKid("");

        assertThatThrownBy(() -> IdentitySecretRing.resolve(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("current-kid");
    }

    @Test
    void current_kid不在密钥表里时配置报错() {
        props.setSigningKeys("k1=" + OLD_SECRET);
        props.setCurrentKid("k9");

        assertThatThrownBy(() -> IdentitySecretRing.resolve(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不在 signing-keys 中");
    }

    @Test
    void 条目格式错误时配置报错且不回显密钥() {
        props.setSigningKeys("k1" + OLD_SECRET);
        props.setCurrentKid("k1");

        assertThatThrownBy(() -> IdentitySecretRing.resolve(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("kid=密钥");
    }

    @Test
    void 密钥表可以从环境变量整串读取() {
        // 用系统里必然存在的变量名做"变量不存在"的负向验证；
        // 正向路径在单元层无法设置进程环境变量，改由配置解析的逗号分支覆盖
        props.setSigningKeys("ENV:SDLC_TEST_DEFINITELY_MISSING_KEYS");
        props.setCurrentKid("k1");

        assertThatThrownBy(() -> IdentitySecretRing.resolve(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("该变量为空");
    }

    @Test
    void 配置缺失时fail_closed不降级放行() {
        IdentitySignatureVerifier v = new IdentitySignatureVerifier(props, Clock.fixed(NOW, ZoneOffset.UTC), (IdentitySecretRing) null);
        long ts = NOW.getEpochSecond();

        // 密钥没配好必须全拒；一旦降级成"放行"，配置疏漏就变成静默鉴权失效
        assertThatThrownBy(() -> v.verify("alice", String.valueOf(ts), "deadbeef", "k1"))
                .isInstanceOf(ForbiddenException.class);
    }
}
