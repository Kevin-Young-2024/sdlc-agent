package com.example.sdlc.identity;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 本地签发的协议正确性：签出来的头必须能被本服务的验签路径原样接受 */
class LocalIdentityTokenIssuerTest {

    private static final long TS = 1765000000L;

    private static Clock clock() {
        return Clock.fixed(Instant.ofEpochSecond(TS), ZoneOffset.UTC);
    }

    private static String base64(java.security.Key key) {
        return Base64.getEncoder().encodeToString(key.getEncoded());
    }

    private static LocalIdentityTokenIssuer.IssuedToken issue(IdentityProperties props, String userId) {
        return new LocalIdentityTokenIssuer(props, clock()).issue(userId);
    }

    @Test
    void HMAC当前密钥签出的头能过验签且带currentKid() {
        IdentityProperties props = new IdentityProperties();
        props.setSigningKeys("k2=hmac-secret,k1=old-secret");
        props.setCurrentKid("k2");

        var token = issue(props, "alice");

        assertThat(token.mode()).isEqualTo("hmac");
        assertThat(token.kid()).isEqualTo("k2");
        assertThat(token.timestampSeconds()).isEqualTo(TS);
        assertThat(token.signatureHex()).isEqualTo(IdentitySignatureVerifier.sign(
                "hmac-secret".getBytes(StandardCharsets.UTF_8), "alice", TS));
        new IdentitySignatureVerifier(props, clock(), (String) null)
                .verify("alice", Long.toString(TS), token.signatureHex(), "k2");
    }

    @Test
    void RSA本地私钥签出的头能过公钥环验签() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        IdentityProperties props = new IdentityProperties();
        props.setLocalPrivateKey(base64(pair.getPrivate()));
        props.setLocalPrivateKid("local-1");

        var token = issue(props, "bob");

        assertThat(token.mode()).isEqualTo("asymmetric");
        assertThat(token.kid()).isEqualTo("local-1");
        assertThat(token.algorithm()).isEqualTo("SHA256withRSA");
        IdentityPublicKeyRing.resolve(props)
                .verify("local-1", "bob\n" + TS, token.signatureHex());
    }

    @Test
    void EC本地私钥按曲线强度签发() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(384);
        KeyPair pair = generator.generateKeyPair();
        IdentityProperties props = new IdentityProperties();
        props.setLocalPrivateKey(base64(pair.getPrivate()));
        props.setLocalPrivateKid("local-ec");

        var token = issue(props, "carol");

        assertThat(token.algorithm()).isEqualTo("SHA384withECDSA");
        IdentityPublicKeyRing.resolve(props)
                .verify("local-ec", "carol\n" + TS, token.signatureHex());
    }

    @Test
    void userId为空_超长_含控制字符都拒绝() {
        LocalIdentityTokenIssuer issuer = new LocalIdentityTokenIssuer(new IdentityProperties(), clock());

        assertThatThrownBy(() -> issuer.issue("  "))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不能为空");
        assertThatThrownBy(() -> issuer.issue("x".repeat(129)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("过长");
        assertThatThrownBy(() -> issuer.issue("alice\n999"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("控制字符");
    }

    @Test
    void userId会被trim且不改变签名的payload() {
        IdentityProperties props = new IdentityProperties();
        props.setSigningKeys("k1=hmac-secret");
        props.setCurrentKid("k1");

        var token = issue(props, "  alice  ");

        assertThat(token.userId()).isEqualTo("alice");
        assertThat(token.signatureHex()).isEqualTo(IdentitySignatureVerifier.sign(
                "hmac-secret".getBytes(StandardCharsets.UTF_8), "alice", TS));
    }
}
