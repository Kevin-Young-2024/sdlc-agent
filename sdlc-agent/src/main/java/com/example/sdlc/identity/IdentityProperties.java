package com.example.sdlc.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 请求身份配置。保留历史前缀 app.agent.write.auth，但它同时服务于访谈会话与审批线程。
 *
 * 身份有两种来源，按 {@code signature-required} 切换：
 * 1. 网关签名（生产默认）：X-User-Id 必须附带 IDENTITY_SIGNING_SECRET 的 HMAC-SHA256 签名，
 *    客户端自报身份无效，从而堵住「猜 ID / 伪造身份」。
 * 2. 裸请求头（本地开发）：只读 X-User-Id，不做验证。仅限请求不进公网的本地环境。
 */
@Component
@ConfigurationProperties(prefix = "app.agent.write.auth")
public class IdentityProperties {

    /** 裸请求头模式下是否强制要求 X-User-Id 非空；签名模式下该项无意义（签名本身就要求身份存在） */
    private boolean requireIdentity = false;

    /** 裸请求头模式下，缺失身份头时使用的默认归属人 */
    private String anonymousUser = "anonymous";

    /**
     * 是否要求身份头带网关签名。默认 true——安全默认值。
     * 本地单机开发若不便造签名，可显式设为 false，但那样只防猜 ID，不防伪造。
     */
    private boolean signatureRequired = true;

    /** 存放 HMAC 共享密钥的环境变量名。密钥本身不写进配置文件 */
    private String signingSecretEnv = "IDENTITY_SIGNING_SECRET";

    /** 签名时间戳允许的偏差窗口，用于防重放；网关与本服务需做时钟同步 */
    private Duration signatureTolerance = Duration.ofMinutes(5);

    public boolean isRequireIdentity() {
        return requireIdentity;
    }

    public void setRequireIdentity(boolean requireIdentity) {
        this.requireIdentity = requireIdentity;
    }

    public String getAnonymousUser() {
        return anonymousUser;
    }

    public void setAnonymousUser(String anonymousUser) {
        this.anonymousUser = anonymousUser;
    }

    public boolean isSignatureRequired() {
        return signatureRequired;
    }

    public void setSignatureRequired(boolean signatureRequired) {
        this.signatureRequired = signatureRequired;
    }

    public String getSigningSecretEnv() {
        return signingSecretEnv;
    }

    public void setSigningSecretEnv(String signingSecretEnv) {
        this.signingSecretEnv = signingSecretEnv;
    }

    public Duration getSignatureTolerance() {
        return signatureTolerance;
    }

    public void setSignatureTolerance(Duration signatureTolerance) {
        this.signatureTolerance = signatureTolerance;
    }
}
