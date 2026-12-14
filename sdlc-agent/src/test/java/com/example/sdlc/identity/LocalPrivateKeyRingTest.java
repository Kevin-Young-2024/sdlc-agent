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

/** 本地私钥派生公钥：配置即生效，不能留"预留未接入"的静默无效项 */
class LocalPrivateKeyRingTest {

    private static KeyPair rsa() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static String base64(java.security.Key key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    private static String sign(KeyPair pair, String payload) throws Exception {
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(pair.getPrivate());
        signer.update(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(signer.sign());
    }

    private static IdentityProperties propsWith(String privateKey, String kid) {
        IdentityProperties props = new IdentityProperties();
        props.setLocalPrivateKey(privateKey);
        if (kid != null) {
            props.setLocalPrivateKid(kid);
        }
        return props;
    }

    @Test
    void 本地私钥派生的公钥能验签且发布到JWKS() throws Exception {
        KeyPair pair = rsa();
        IdentityPublicKeyRing ring = IdentityPublicKeyRing.resolve(
                propsWith(base64(pair.getPrivate()), "local-1"));

        assertThat(ring.has("local-1")).isTrue();
        assertThat(ring.knownKids()).containsExactly("local-1");
        String payload = "alice\n1765000000";
        ring.verify("local-1", payload, sign(pair, payload));

        Map<String, Object> jwk = ring.jwks().get(0);
        assertThat(jwk).containsEntry("kid", "local-1")
                .containsEntry("kty", "RSA")
                .containsEntry("alg", "RS256")
                .containsKeys("n", "e")
                .doesNotContainKeys("d", "p", "q");
    }

    @Test
    void 私钥派生公钥可与显式公钥并存() throws Exception {
        KeyPair pair = rsa();
        IdentityProperties props = propsWith(base64(pair.getPrivate()), "local-1");
        props.setVerificationKeys("gw-1=" + base64(pair.getPublic()));

        IdentityPublicKeyRing ring = IdentityPublicKeyRing.resolve(props);

        assertThat(ring.knownKids()).containsExactly("gw-1", "local-1");
        assertThat(ring.jwks()).hasSize(2);
    }

    @Test
    void kid冲突时报错而不是静默覆盖() throws Exception {
        KeyPair pair = rsa();
        IdentityProperties props = propsWith(base64(pair.getPrivate()), "same");
        props.setVerificationKeys("same=" + base64(pair.getPublic()));

        assertThatThrownBy(() -> IdentityPublicKeyRing.resolve(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("冲突");
    }

    @Test
    void kid为空时failClosed报错() throws Exception {
        KeyPair pair = rsa();
        IdentityProperties props = propsWith(base64(pair.getPrivate()), null);
        props.setLocalPrivateKid("");

        assertThatThrownBy(() -> IdentityPublicKeyRing.resolve(props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("local-private-kid 为空");
    }

    @Test
    void EC私钥派生出的公钥与原KeyPair公钥一致() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(384);
        KeyPair ec = generator.generateKeyPair();

        Map<String, Object> derived = IdentityPublicKeyRing.resolve(
                propsWith(base64(ec.getPrivate()), "local-ec")).jwks().get(0);
        Map<String, Object> original = IdentityPublicKeyRing
                .of(Map.of("explicit", base64(ec.getPublic()))).jwks().get(0);

        assertThat(derived.get("x")).isEqualTo(original.get("x"));
        assertThat(derived.get("y")).isEqualTo(original.get("y"));
        assertThat(derived).containsEntry("crv", "P-384");
    }

    @Test
    void P256_P384_P521私钥都能派生公钥并按曲线强度验签() throws Exception {
        for (int bits : new int[]{256, 384, 521}) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(bits);
            KeyPair ec = generator.generateKeyPair();
            String kid = "local-ec-" + bits;

            IdentityPublicKeyRing ring = IdentityPublicKeyRing.resolve(
                    propsWith(base64(ec.getPrivate()), kid));
            assertThat(ring.has(kid)).isTrue();

            String algorithm = switch (bits) {
                case 256 -> "SHA256withECDSA";
                case 384 -> "SHA384withECDSA";
                default -> "SHA512withECDSA";
            };
            String jwkAlg = switch (bits) {
                case 256 -> "ES256";
                case 384 -> "ES384";
                default -> "ES512";
            };
            String payload = "alice\n1765000000";
            Signature signer = Signature.getInstance(algorithm);
            signer.initSign(ec.getPrivate());
            signer.update(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            ring.verify(kid, payload, HexFormat.of().formatHex(signer.sign()));

            Map<String, Object> jwk = ring.jwks().get(0);
            assertThat(jwk).containsEntry("kid", kid)
                    .containsEntry("kty", "EC")
                    .containsEntry("alg", jwkAlg)
                    .containsKeys("crv", "x", "y")
                    .doesNotContainKeys("d");
        }
    }

    @Test
    void 非法私钥内容报错而不是被忽略() {
        assertThatThrownBy(() -> IdentityPublicKeyRing.resolve(propsWith("!!!not-base64!!!", "local-bad")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("local-private-key 解析失败");
    }
}
