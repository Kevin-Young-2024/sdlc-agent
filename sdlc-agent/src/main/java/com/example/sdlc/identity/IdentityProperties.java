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

    /**
     * 密钥轮换：当前用于**签发**（校验时用于收尾）的密钥 id。
     *
     * 不轮换时留空即可：不配置 kid 的部署走"单密钥模式"，协议里也不带 kid 头，
     * 与升级前的网关完全兼容。
     */
    private String currentKid = "";

    /**
     * 可接受的密钥表，格式 {@code kid=密钥}，多个用逗号分隔，例如 {@code k2=new,k1=old}。
     *
     * 之所以支持"多把密钥同时有效"，是因为轮换必须能不停机完成：
     * 先让服务认识新密钥（新旧都验），再切网关签发，最后才把旧密钥删掉。
     * 任何一步都要求服务同一时刻能验两把密钥，否则切换窗口内所有请求都会 403。
     *
     * 密钥本身仍可留在环境变量里：这里写变量名（{@code ENV:变量名}）则从环境变量读整串。
     */
    private String signingKeys = "";

    /**
     * 非对称验签公钥表，格式 {@code kid=ENV:变量名} 或 {@code kid=Base64(X.509 SubjectPublicKeyInfo)}。
     * 支持 RSA（RS256）与 EC（ES256），按实际公钥类型自动选择算法。
     *
     * 网关改用私钥签发后，服务这里配对应公钥即可验签，无需再共享 HMAC 密钥。
     * HMAC 与非对称可同时存在：kid 命中哪一类就用哪一类验，未知 kid 一律拒绝。
     */
    private String verificationKeys = "";

    /** 是否暴露 JWKS 端点 /.well-known/jwks.json；只在配置了非对称公钥时有内容 */
    private boolean jwksEnabled = true;

    /**
     * 本地私钥（PKCS#8，Base64 或 ENV:变量名），可选。
     * 配置后由它派生公钥，既加入验签环也发布到 JWKS——不再是"预留不生效"的配置项。
     * 支持 RSA 与 EC（素数域命名曲线）；EC 私钥由标量 d 与曲线参数算回公钥点 W = d·G。
     * 其它算法的私钥明确报错，引导改用 verification-keys 配公钥，不做静默忽略。
     */
    private String localPrivateKey = "";

    /** 本地私钥派生出的公钥使用的 kid；须与网关签发时的 kid 一致 */
    private String localPrivateKid = "local";

    /** JWKS 响应的 max-age 与本地缓存秒数；配置变更会让缓存立即失效，该值只兜底 */
    private long jwksCacheSeconds = 300;

    /**
     * 是否启用 JWKS 进程内缓存。默认开启；多实例部署各实例各自缓存，但配置指纹一致、
     * 内容必然相同，不影响正确性。需要"配置一改立刻在各实例生效"可关闭，代价是每次请求重新解析。
     */
    private boolean jwksCacheEnabled = true;

    /**
     * 是否开放本机联调用的签名头签发端点。默认 false；prod profile 下即使为 true 也不注册，
     * 且真启用了也只接受回环地址。生产身份仍应由网关签发，服务只验签。
     */
    private boolean localTokenEnabled = false;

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

    public String getCurrentKid() {
        return currentKid;
    }

    public void setCurrentKid(String currentKid) {
        this.currentKid = currentKid;
    }

    public String getSigningKeys() {
        return signingKeys;
    }

    public void setSigningKeys(String signingKeys) {
        this.signingKeys = signingKeys;
    }

    public String getVerificationKeys() {
        return verificationKeys;
    }

    public void setVerificationKeys(String verificationKeys) {
        this.verificationKeys = verificationKeys;
    }

    public boolean isJwksEnabled() {
        return jwksEnabled;
    }

    public void setJwksEnabled(boolean jwksEnabled) {
        this.jwksEnabled = jwksEnabled;
    }

    public String getLocalPrivateKey() {
        return localPrivateKey;
    }

    public void setLocalPrivateKey(String localPrivateKey) {
        this.localPrivateKey = localPrivateKey;
    }

    public String getLocalPrivateKid() {
        return localPrivateKid;
    }

    public void setLocalPrivateKid(String localPrivateKid) {
        this.localPrivateKid = localPrivateKid;
    }

    public long getJwksCacheSeconds() {
        return jwksCacheSeconds;
    }

    public void setJwksCacheSeconds(long jwksCacheSeconds) {
        this.jwksCacheSeconds = jwksCacheSeconds;
    }

    public boolean isJwksCacheEnabled() {
        return jwksCacheEnabled;
    }

    public void setJwksCacheEnabled(boolean jwksCacheEnabled) {
        this.jwksCacheEnabled = jwksCacheEnabled;
    }

    public boolean isLocalTokenEnabled() {
        return localTokenEnabled;
    }

    public void setLocalTokenEnabled(boolean localTokenEnabled) {
        this.localTokenEnabled = localTokenEnabled;
    }
}
