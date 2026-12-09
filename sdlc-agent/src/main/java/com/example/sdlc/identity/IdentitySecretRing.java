package com.example.sdlc.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 验签用的密钥集合：同一时刻可以接受多把密钥，但只认一个"当前"密钥。
 *
 * 为什么需要它：改密钥如果只能"换掉重启"，就意味着必须停机；
 * 不停机就得让新旧密钥在一段时间内同时有效——网关还在用旧密钥签，
 * 服务已经认识新密钥，切换才能平滑。这个类就是那段"同时有效"的窗口。
 *
 * 两种来源，按优先级：
 * 1. {@code signing-keys} 配置（{@code kid=密钥,kid2=密钥2}，值写成 {@code ENV:变量名} 则从环境变量读）；
 * 2. 都没有时退回单密钥模式 {@code signing-secret-env}，协议里不带 kid，与旧网关完全兼容。
 *
 * 校验规则（与 {@link IdentitySignatureVerifier} 配合）：
 * - 请求带了 kid → 只在该 kid 对应的密钥上验，未知 kid 直接拒绝（不遍历所有密钥去"撞"）；
 * - 请求没带 kid → 单密钥模式下用唯一密钥验；多密钥模式下**只试当前密钥**。
 *   这样轮换完成后，旧网关（不带 kid、用旧密钥签）的请求会自然失效，不需要额外开关。
 */
public final class IdentitySecretRing {

    private static final Logger log = LoggerFactory.getLogger(IdentitySecretRing.class);

    private static final String ENV_PREFIX = "ENV:";

    /** kid → 密钥。顺序保留配置顺序，便于日志里看清当前/历史 */
    private final Map<String, byte[]> keys;
    /** 签发与"无 kid 请求"所用的密钥 id；单密钥模式为 null */
    private final String currentKid;
    /** 单密钥回退时用的密钥，多密钥模式下为 null */
    private final byte[] legacySecret;

    private IdentitySecretRing(Map<String, byte[]> keys, String currentKid, byte[] legacySecret) {
        this.keys = keys;
        this.currentKid = currentKid;
        this.legacySecret = legacySecret;
    }

    /**
     * 解析配置。解析失败直接抛异常而不是"少认几把密钥"——
     * 静默缺一把密钥会让所有用它的网关请求变成 403，且原因极难定位。
     */
    public static IdentitySecretRing resolve(IdentityProperties props) {
        String raw = props.getSigningKeys();
        Map<String, byte[]> parsed = parse(raw);
        if (!parsed.isEmpty()) {
            String kid = props.getCurrentKid();
            if (kid == null || kid.isBlank()) {
                throw new IllegalStateException(
                        "配置了多把签名密钥但未指定 current-kid，无法确定用哪把签发");
            }
            if (!parsed.containsKey(kid.trim())) {
                throw new IllegalStateException(
                        "current-kid=" + kid + " 不在 signing-keys 中，配置自相矛盾");
            }
            log.info("身份签名已启用密钥轮换：当前 kid={}，同时接受 {} 把密钥", kid.trim(), parsed.size());
            return new IdentitySecretRing(parsed, kid.trim(), null);
        }

        // 单密钥回退：与升级前的行为完全一致，协议不带 kid
        String env = props.getSigningSecretEnv();
        String value = env == null ? null : System.getenv(env);
        if (value == null || value.isBlank()) {
            // 不猜、不退化：缺密钥就是配置问题，宁可全拒也不放行
            log.error("身份签名已启用但环境变量 {} 未设置，所有请求将被拒绝", env);
            throw new ForbiddenException(
                    "服务未配置身份签名密钥（环境变量 " + env + "），已拒绝请求");
        }
        return new IdentitySecretRing(Map.of(), null, value.getBytes(StandardCharsets.UTF_8));
    }

    /** 测试与显式注入用：直接给 kid → 密钥表 */
    public static IdentitySecretRing of(Map<String, String> keys, String currentKid) {
        Map<String, byte[]> converted = new LinkedHashMap<>();
        keys.forEach((k, v) -> converted.put(k, v.getBytes(StandardCharsets.UTF_8)));
        return new IdentitySecretRing(converted, currentKid, null);
    }

    /** 测试用：单密钥模式 */
    public static IdentitySecretRing ofSingle(String secret) {
        return new IdentitySecretRing(Map.of(), null,
                secret == null ? null : secret.getBytes(StandardCharsets.UTF_8));
    }

    public boolean rotationEnabled() {
        return !keys.isEmpty();
    }

    /** 签发用的 kid；单密钥模式返回 null（协议里不带 kid） */
    public String currentKid() {
        return currentKid;
    }

    /** 签发用的密钥 */
    public byte[] signingKey() {
        if (rotationEnabled()) {
            byte[] key = keys.get(currentKid);
            if (key == null) {
                // 配置在启动后被人改了 current-kid 而密钥表没跟上：这是运维事故，必须报错
                throw new IllegalStateException("当前 kid " + currentKid + " 没有对应密钥");
            }
            return key;
        }
        if (legacySecret == null) {
            throw new ForbiddenException("服务未配置身份签名密钥，已拒绝请求");
        }
        return legacySecret;
    }

    /**
     * 校验时挑密钥。
     *
     * @param kid 请求头里的 X-User-Kid，可为空（旧协议）
     * @return 用于验签的密钥
     */
    public byte[] verifyKey(String kid) {
        if (kid != null && !kid.isBlank()) {
            byte[] key = keys.get(kid.trim());
            if (key == null) {
                // 未知 kid 不遍历所有密钥去撞：那等于把"密钥数量"变成攻击面，
                // 也会让日志里出现一堆无意义的验签失败
                throw new ForbiddenException("未知的签名密钥标识 kid=" + kid.trim());
            }
            return key;
        }
        if (!rotationEnabled()) {
            if (legacySecret == null) {
                throw new ForbiddenException("服务未配置身份签名密钥，已拒绝请求");
            }
            return legacySecret;
        }
        // 轮换模式下无 kid 的请求只认当前密钥：保证切完后旧密钥自动退役
        return signingKey();
    }

    /** 诊断用：当前接受哪些 kid（不返回密钥内容） */
    public List<String> knownKids() {
        return new ArrayList<>(keys.keySet());
    }

    private static Map<String, byte[]> parse(String raw) {
        Map<String, byte[]> result = new LinkedHashMap<>();
        if (raw == null || raw.isBlank()) {
            return result;
        }
        String body = raw.trim();
        if (body.regionMatches(true, 0, ENV_PREFIX, 0, ENV_PREFIX.length())) {
            String envName = body.substring(ENV_PREFIX.length()).trim();
            String fromEnv = System.getenv(envName);
            if (fromEnv == null || fromEnv.isBlank()) {
                throw new IllegalStateException(
                        "signing-keys 指向环境变量 " + envName + "，但该变量为空");
            }
            body = fromEnv.trim();
        }
        for (String pair : body.split(",")) {
            String item = pair.trim();
            if (item.isEmpty()) {
                continue;
            }
            int eq = item.indexOf('=');
            if (eq <= 0 || eq == item.length() - 1) {
                // 格式错误不能跳过：漏掉的可能是正在用的那把
                throw new IllegalStateException(
                        "signing-keys 条目格式应为 kid=密钥，实际为: " + mask(item));
            }
            String kid = item.substring(0, eq).trim();
            String secret = item.substring(eq + 1).trim();
            if (result.put(kid, secret.getBytes(StandardCharsets.UTF_8)) != null) {
                throw new IllegalStateException("signing-keys 中 kid 重复: " + kid);
            }
        }
        return result;
    }

    /** 异常信息里别把密钥原样打出去 */
    private static String mask(String item) {
        int eq = item.indexOf('=');
        return eq <= 0 ? item : item.substring(0, eq) + "=***";
    }
}
