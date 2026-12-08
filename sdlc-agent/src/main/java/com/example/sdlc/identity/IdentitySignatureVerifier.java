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
 *   X-User-Signature: hex(HMAC-SHA256(secret, userId + "\n" + timestamp))
 * </pre>
 *
 * 三道防线：
 * 1. 篡改——签名覆盖 userId 与 timestamp，改任一字段签名即失效；
 * 2. 重放——时间戳超出容差窗口直接拒绝（窗口默认 5 分钟，需时钟同步）；
 * 3. 时序攻击——用 MessageDigest.isEqual 做常量时间比较，不泄漏前缀匹配长度。
 *
 * 未配置密钥时 fail-closed：签名模式下宁可全部拒绝，也不降级成"放行"。
 * 降级放行会让一个配置疏漏变成静默的鉴权失效，这类问题很难在上线前被发现。
 */
@Component
public class IdentitySignatureVerifier {

    private static final Logger log = LoggerFactory.getLogger(IdentitySignatureVerifier.class);

    public static final String TIMESTAMP_HEADER = "X-User-Timestamp";
    public static final String SIGNATURE_HEADER = "X-User-Signature";

    private static final String ALGORITHM = "HmacSHA256";

    private final IdentityProperties props;
    private final Clock clock;
    /** 测试专用密钥覆盖；生产路径始终从环境变量读 */
    private final byte[] secretOverride;

    // 两个构造器时必须显式标注，否则 Spring 不知道选哪个
    @Autowired
    public IdentitySignatureVerifier(IdentityProperties props) {
        this(props, Clock.systemUTC(), null);
    }

    /** 供测试注入固定时钟与密钥，避免依赖进程环境变量 */
    IdentitySignatureVerifier(IdentityProperties props, Clock clock, String secretOverride) {
        this.props = props;
        this.clock = clock;
        this.secretOverride = secretOverride == null ? null : secretOverride.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 校验签名。不通过抛 {@link ForbiddenException}，错误信息不区分"签名错"与"时间戳过期"之外的细节。
     *
     * @param userId        身份头原值（已 trim）
     * @param timestamp     网关给出的 Unix 秒
     * @param signatureHex  网关给出的十六进制签名
     */
    public void verify(String userId, String timestamp, String signatureHex) {
        if (timestamp == null || timestamp.isBlank()) {
            throw new ForbiddenException("缺少签名时间戳请求头 " + TIMESTAMP_HEADER);
        }
        if (signatureHex == null || signatureHex.isBlank()) {
            throw new ForbiddenException("缺少身份签名请求头 " + SIGNATURE_HEADER);
        }

        long ts = parseTimestamp(timestamp);
        checkFreshness(ts);

        byte[] secret = secret();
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

    private byte[] secret() {
        if (secretOverride != null) {
            return secretOverride;
        }
        String env = props.getSigningSecretEnv();
        String value = env == null ? null : System.getenv(env);
        if (value == null || value.isBlank()) {
            // 不猜、不退化：缺密钥就是配置问题，宁可全拒也不放行
            log.error("身份签名已启用但环境变量 {} 未设置，所有请求将被拒绝", env);
            throw new ForbiddenException(
                    "服务未配置身份签名密钥（环境变量 " + env + "），已拒绝请求");
        }
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
