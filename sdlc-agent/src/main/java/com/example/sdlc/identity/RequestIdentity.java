package com.example.sdlc.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 从请求头解析当前用户身份。全局组件，访谈会话与审批线程共用。
 *
 * 有两种模式，由 {@code app.agent.write.auth.signature-required} 决定：
 *
 * 1. <b>签名模式（默认）</b>：要求 {@code X-User-Id} + {@code X-User-Timestamp} +
 *    {@code X-User-Signature}，由 {@link IdentitySignatureVerifier} 验签。
 *    客户端自报的 X-User-Id 无法通过校验，所以「猜到别人的 ID」也冒充不了。
 *
 * 2. <b>裸请求头模式</b>：只读 X-User-Id，不做验证。仅限本机开发；
 *    此时归属校验只能防「猜到 ID」，不能防伪造身份。
 */
@Component
public class RequestIdentity {

    private static final Logger log = LoggerFactory.getLogger(RequestIdentity.class);

    public static final String HEADER = "X-User-Id";
    private static final int MAX_LENGTH = 128;

    private final IdentityProperties props;
    private final IdentitySignatureVerifier verifier;
    /** 裸请求头模式只告警一次，避免每请求刷日志 */
    private volatile boolean warnedInsecure;

    public RequestIdentity(IdentityProperties props, IdentitySignatureVerifier verifier) {
        this.props = props;
        this.verifier = verifier;
    }

    /**
     * 解析身份。
     *
     * @param userId     X-User-Id
     * @param timestamp  X-User-Timestamp（Unix 秒；签名模式下缺失即拒绝）
     * @param signature  X-User-Signature（十六进制；签名模式下缺失即拒绝）
     */
    public String resolve(String userId, String timestamp, String signature) {
        return resolve(userId, timestamp, signature, null);
    }

    /**
     * 解析身份（带密钥轮换的 kid）。
     *
     * @param kid X-User-Kid，可为空；为空时走当前密钥，与旧网关兼容
     */
    public String resolve(String userId, String timestamp, String signature, String kid) {
        if (props.isSignatureRequired()) {
            return resolveSigned(userId, timestamp, signature, kid);
        }
        return resolveHeaderOnly(userId);
    }

    private String resolveSigned(String userId, String timestamp, String signature, String kid) {
        String value = normalize(userId);
        if (value == null) {
            throw new ForbiddenException("缺少身份请求头 " + HEADER + "，无法归属会话");
        }
        // 先验签再认身份：签名不通过时 userId 本身也不可信，不应进入后续任何逻辑
        verifier.verify(value, timestamp, signature, kid);
        return value;
    }

    private String resolveHeaderOnly(String userId) {
        if (!warnedInsecure) {
            warnedInsecure = true;
            log.warn("身份签名校验已关闭，仅读取 {} 请求头。该模式只能防猜 ID、不能防伪造身份，"
                    + "请勿用于公网部署", HEADER);
        }
        String value = normalize(userId);
        if (value == null) {
            if (props.isRequireIdentity()) {
                throw new ForbiddenException("缺少身份请求头 " + HEADER + "，无法归属会话");
            }
            return props.getAnonymousUser();
        }
        return value;
    }

    private static String normalize(String userId) {
        if (userId == null || userId.isBlank()) {
            return null;
        }
        String value = userId.trim();
        if (value.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(HEADER + " 长度不能超过 " + MAX_LENGTH + " 字符");
        }
        return value;
    }
}
