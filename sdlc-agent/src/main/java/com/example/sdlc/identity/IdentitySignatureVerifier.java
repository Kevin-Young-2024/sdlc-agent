package com.example.sdlc.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;

/**
 * 网关注入身份的签名校验。
 *
 * 协议（网关每次请求计算，客户端无法自行构造）：
 * <pre>
 *   X-User-Id:        alice
 *   X-User-Timestamp: 1765000000            (Unix 秒)
 *   X-User-Kid:       k2                    (可选，仅密钥轮换时出现)
 *   X-User-Signature: hex(HMAC-SHA256(secret, userId + "\n" + timestamp))
 * </pre>
 *
 * 三道防线：
 * 1. 篡改——签名覆盖 userId 与 timestamp，改任一字段签名即失效；
 * 2. 重放——时间戳超出容差窗口直接拒绝（窗口默认 5 分钟，需时钟同步）；
 * 3. 时序攻击——用 MessageDigest.isEqual 做常量时间比较，不泄漏前缀匹配长度。
 *
 * 密钥来源交给 {@link IdentitySecretRing}：支持多把密钥同时有效，改密钥不需要重启。
 * 未配置密钥时 fail-closed：签名模式下宁可全部拒绝，也不降级成"放行"。
 * 降级放行会让一个配置疏漏变成静默的鉴权失效，这类问题很难在上线前被发现。
 *
 * 注意 kid **不参与签名计算**，它只是"去哪把密钥里找"的索引。
 * 这样做是为了让轮换对网关改动最小：网关只需多带一个头，签名算法一行不用动。
 */
@Component
public class IdentitySignatureVerifier {

    private static final Logger log = LoggerFactory.getLogger(IdentitySignatureVerifier.class);

    public static final String TIMESTAMP_HEADER = "X-User-Timestamp";
    public static final String SIGNATURE_HEADER = "X-User-Signature";
    public static final String KID_HEADER = "X-User-Kid";

    private static final String ALGORITHM = "HmacSHA256";

    private final IdentityProperties props;
    private final Clock clock;
    /** 测试专用密钥环覆盖；生产路径每次从配置/环境变量解析，保证改了配置立即生效 */
    private final IdentitySecretRing ringOverride;
    /** 上次解析失败的原因，避免每个请求都打一遍 ERROR 日志 */
    private volatile String lastConfigError;

    // 两个构造器时必须显式标注，否则 Spring 不知道选哪个
    @Autowired
    public IdentitySignatureVerifier(IdentityProperties props) {
        this(props, Clock.systemUTC(), (IdentitySecretRing) null);
    }

    /** 供测试注入固定时钟与密钥，避免依赖进程环境变量 */
    IdentitySignatureVerifier(IdentityProperties props, Clock clock, String secretOverride) {
        this(props, clock, secretOverride == null ? (IdentitySecretRing) null
                : IdentitySecretRing.ofSingle(secretOverride));
    }

    /** 供测试注入多密钥环 */
    IdentitySignatureVerifier(IdentityProperties props, Clock clock, IdentitySecretRing ring) {
        this.props = props;
        this.clock = clock;
        this.ringOverride = ring;
    }

    /**
     * 校验签名（不带 kid 的旧协议）。
     *
     * @param userId        身份头原值（已 trim）
     * @param timestamp     网关给出的 Unix 秒
     * @param signatureHex  网关给出的十六进制签名
     */
    public void verify(String userId, String timestamp, String signatureHex) {
        verify(userId, timestamp, signatureHex, null);
    }

    /**
     * 校验签名。
     *
     * @param kid 网关给出的密钥标识；为空表示走旧协议（单密钥，或轮换模式下的当前密钥）
     */
    public void verify(String userId, String timestamp, String signatureHex, String kid) {
        if (timestamp == null || timestamp.isBlank()) {
            throw new ForbiddenException("缺少签名时间戳请求头 " + TIMESTAMP_HEADER);
        }
        if (signatureHex == null || signatureHex.isBlank()) {
            throw new ForbiddenException("缺少身份签名请求头 " + SIGNATURE_HEADER);
        }

        long ts = parseTimestamp(timestamp);
        checkFreshness(ts);

        String payload = userId + "\n" + ts;
        // kid 命中非对称公钥就走 RSA/EC 验签；否则回退到 HMAC 共享密钥。
        // 未知 kid 在两条路径上都会 fail-closed，不会退化成"不验签"。
        IdentityPublicKeyRing publicKeys = publicKeys();
        if (kid != null && !kid.isBlank() && publicKeys.has(kid)) {
            publicKeys.verify(kid, payload, signatureHex);
            return;
        }
        byte[] secret = ring().verifyKey(kid);
        String expected = sign(secret, userId, ts);
        // 常量时间比较：避免按字节短路比较泄漏有效前缀长度
        boolean ok = MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                signatureHex.trim().toLowerCase().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            throw new ForbiddenException("身份签名无效");
        }
    }

    /** 计算签名，供网关侧复用同一实现，避免两端算法漂移 */
    public static String sign(byte[] secret, String userId, long timestampSeconds) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret, ALGORITHM));
            String payload = userId + "\n" + timestampSeconds;
            return HexFormat.of().formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("计算身份签名失败", e);
        }
    }

    /** 当前用于签发的 kid（网关换密钥时参考）；单密钥模式返回 null */
    public String currentKid() {
        return ring().currentKid();
    }

    /** 供网关确认"服务已经认识新密钥"，是轮换安全的第一步 */
    public java.util.List<String> knownKids() {
        return ring().knownKids();
    }

    private long parseTimestamp(String raw) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new ForbiddenException("签名时间戳格式非法: " + raw);
        }
    }

    private void checkFreshness(long timestampSeconds) {
        Duration tolerance = props.getSignatureTolerance();
        Instant requestTime;
        try {
            requestTime = Instant.ofEpochSecond(timestampSeconds);
        } catch (RuntimeException e) {
            throw new ForbiddenException("签名时间戳超出可表示范围");
        }
        Duration skew = Duration.between(requestTime, clock.instant()).abs();
        if (skew.compareTo(tolerance) > 0) {
            throw new ForbiddenException(
                    "身份签名已过期或时间超前（允许偏差 " + tolerance.toSeconds() + " 秒），请检查网关与本服务的时钟");
        }
    }

    /**
     * 每次请求都重新解析配置，而不是缓存到字段里。
     *
     * 这样改密钥只需改配置源（环境变量文件 / 配置中心）后重启配置刷新，
     * 不必等应用重启；解析成本是一次字符串切分，相对 HMAC 可以忽略。
     * 解析失败不缓存异常对象，只降级成 fail-closed（全拒），并记住失败原因避免刷日志。
     */
    /** 非对称公钥环每次请求都重新解析，配置变更无需重启（与 HMAC 环一致） */
    private IdentityPublicKeyRing publicKeys() {
        try {
            return IdentityPublicKeyRing.resolve(props);
        } catch (RuntimeException e) {
            if (!e.getMessage().equals(lastConfigError)) {
                lastConfigError = e.getMessage();
                log.error("非对称验签公钥配置有误，相关请求将被拒绝: {}", e.getMessage());
            }
            throw new ForbiddenException("非对称验签公钥配置有误：" + e.getMessage());
        }
    }

    private IdentitySecretRing ring() {
        if (ringOverride != null) {
            return ringOverride;
        }
        try {
            IdentitySecretRing resolved = IdentitySecretRing.resolve(props);
            lastConfigError = null;
            return resolved;
        } catch (ForbiddenException e) {
            // 缺密钥：原样抛给调用方（已经是 fail-closed 的语义）
            throw e;
        } catch (RuntimeException e) {
            if (!e.getMessage().equals(lastConfigError)) {
                lastConfigError = e.getMessage();
                log.error("身份签名密钥配置有误，所有请求将被拒绝: {}", e.getMessage());
            }
            throw new ForbiddenException("身份签名密钥配置有误：" + e.getMessage());
        }
    }
}
