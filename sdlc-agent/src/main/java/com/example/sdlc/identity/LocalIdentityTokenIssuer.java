package com.example.sdlc.identity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Clock;
import java.util.HexFormat;

/**
 * 本机联调用的"网关替身"：生成一组可直接发给本服务的 X-User-* 签名头。
 *
 * 生产路径上身份由网关签发，服务只验签；这个组件是明确的例外，用于没有网关时
 * 本机跑通签名模式。因此它：
 * - 不签发 JWT / 会话 token，只生成网关协议里的那几个请求头；
 * - 优先复用 local-private-key（RSA/EC 私钥），否则退回 HMAC 当前密钥；
 * - 绝不把密钥或私钥放进返回值。
 *
 * 能不能被 HTTP 调到，由 LocalIdentityTokenController 的开关、profile 与回环限制决定，
 * 这里只负责"已获准之后怎么签"，保证与验签端用同一份协议和同一张曲线映射表。
 */
@Component
@Profile("!prod")
@ConditionalOnProperty(name = "app.agent.write.auth.local-token-enabled", havingValue = "true")
public class LocalIdentityTokenIssuer {

    /** 与 X-User-Id 的库列宽一致，同时挡住超长输入 */
    private static final int MAX_USER_ID_LENGTH = 128;

    private final IdentityProperties props;
    private final Clock clock;

    // 两个构造器时必须显式标注，否则 Spring 会去找不存在的默认构造器
    @Autowired
    public LocalIdentityTokenIssuer(IdentityProperties props) {
        this(props, Clock.systemUTC());
    }

    /** 测试用固定时钟 */
    LocalIdentityTokenIssuer(IdentityProperties props, Clock clock) {
        this.props = props;
        this.clock = clock;
    }

    public record IssuedToken(String userId, long timestampSeconds, String signatureHex,
                              String kid, String algorithm, String mode) {
    }

    public IssuedToken issue(String rawUserId) {
        String userId = requireSafeUserId(rawUserId);
        long ts = clock.instant().getEpochSecond();
        String payload = userId + "\n" + ts;

        String localKey = props.getLocalPrivateKey();
        if (localKey != null && !localKey.isBlank()) {
            PrivateKey key = parsePrivateKey(IdentityPublicKeyRing.decodeKeyMaterial(localKey));
            String algorithm = signAlgorithm(key);
            return new IssuedToken(userId, ts, sign(algorithm, key, payload),
                    props.getLocalPrivateKid(), algorithm, "asymmetric");
        }

        // 没有本地私钥就用网关当前正在签发的 HMAC 密钥；轮换模式下带上 current-kid
        IdentitySecretRing ring = IdentitySecretRing.resolve(props);
        String signature = IdentitySignatureVerifier.sign(ring.signingKey(), userId, ts);
        return new IssuedToken(userId, ts, signature, ring.currentKid(), "HmacSHA256", "hmac");
    }

    private static String requireSafeUserId(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("userId 不能为空");
        }
        String userId = raw.trim();
        if (userId.length() > MAX_USER_ID_LENGTH) {
            throw new IllegalArgumentException("userId 过长（上限 " + MAX_USER_ID_LENGTH + "）");
        }
        // payload 是 userId + "\n" + 时间戳，身份里出现换行/控制字符会让签名内容产生歧义
        if (userId.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("userId 不能包含控制字符");
        }
        return userId;
    }

    private static PrivateKey parsePrivateKey(byte[] der) {
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (Exception notRsa) {
            try {
                return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(der));
            } catch (Exception e) {
                throw new IllegalStateException("本地私钥必须是 PKCS#8 的 RSA 或 EC 私钥", e);
            }
        }
    }

    private static String signAlgorithm(PrivateKey key) {
        if (key instanceof ECPrivateKey ec) {
            return IdentityPublicKeyRing.ecVerifyAlgorithm(
                    ec.getParams().getCurve().getField().getFieldSize());
        }
        if ("RSA".equalsIgnoreCase(key.getAlgorithm())) {
            return "SHA256withRSA";
        }
        throw new IllegalStateException("本地私钥算法不受支持: " + key.getAlgorithm());
    }

    private static String sign(String algorithm, PrivateKey key, String payload) {
        try {
            Signature signer = Signature.getInstance(algorithm);
            signer.initSign(key);
            signer.update(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(signer.sign());
        } catch (Exception e) {
            throw new IllegalStateException("本地身份签发失败", e);
        }
    }
}
