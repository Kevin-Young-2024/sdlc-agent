package com.example.sdlc.identity;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 非对称验签与 JWKS：RSA/EC 通过、篡改拒绝、公钥可发布、私钥不外泄 */
class IdentityPublicKeyRingTest {

    private static String publicBase64(KeyPair pair) {
        return Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
    }

    private static String sign(String algorithm, KeyPair pair, String payload) throws Exception {
        Signature signer = Signature.getInstance(algorithm);
        signer.initSign(pair.getPrivate());
        signer.update(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(signer.sign());
    }

    @Test
    void RSA公钥验签通过() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        IdentityPublicKeyRing ring = IdentityPublicKeyRing.of(Map.of("rsa-1", publicBase64(pair)));

        String payload = "alice\n1765000000";
        ring.verify("rsa-1", payload, sign("SHA256withRSA", pair, payload));
    }

    @Test
    void EC公钥验签通过() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        KeyPair pair = generator.generateKeyPair();
        IdentityPublicKeyRing ring = IdentityPublicKeyRing.of(Map.of("ec-1", publicBase64(pair)));

        String payload = "bob\n1765000001";
        ring.verify("ec-1", payload, sign("SHA256withECDSA", pair, payload));
    }

    @Test
    void 签名被篡改时拒绝() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        IdentityPublicKeyRing ring = IdentityPublicKeyRing.of(Map.of("rsa-1", publicBase64(pair)));

        String signature = sign("SHA256withRSA", pair, "alice\n1765000000");
        assertThatThrownBy(() -> ring.verify("rsa-1", "mallory\n1765000000", signature))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("签名无效");
    }

    @Test
    void 未知kid拒绝_不回退遍历() {
        IdentityPublicKeyRing ring = IdentityPublicKeyRing.of(Map.of());
        assertThatThrownBy(() -> ring.verify("k9", "x", "00"))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("未知");
    }

    @Test
    void JWKS只含公钥字段_不含私钥或HMAC密钥() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair rsa = generator.generateKeyPair();
        IdentityPublicKeyRing ring = IdentityPublicKeyRing.of(Map.of("rsa-1", publicBase64(rsa)));

        Map<String, Object> jwk = ring.jwks().get(0);
        assertThat(jwk).containsEntry("kid", "rsa-1")
                .containsEntry("kty", "RSA")
                .containsEntry("alg", "RS256")
                .containsKeys("n", "e");
        // 只断言不含私钥字段名；base64 字符串里出现 d/p/q 字母是正常的
        assertThat(jwk).doesNotContainKeys("d", "p", "q", "dp", "dq", "qi", "kty-private");
    }

    @Test
    void EC公钥的JWKS含P256坐标() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        KeyPair pair = generator.generateKeyPair();
        IdentityPublicKeyRing ring = IdentityPublicKeyRing.of(Map.of("ec-1", publicBase64(pair)));

        Map<String, Object> jwk = ring.jwks().get(0);
        assertThat(jwk).containsEntry("kty", "EC")
                .containsEntry("crv", "P-256")
                .containsKeys("x", "y");
    }

    @Test
    void 非法公钥配置直接报错而不是静默忽略() {
        assertThatThrownBy(() -> IdentityPublicKeyRing.of(Map.of("bad", "not-base64!!!")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法解析");
    }
}
