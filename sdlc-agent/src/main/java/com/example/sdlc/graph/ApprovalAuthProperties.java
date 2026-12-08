package com.example.sdlc.graph;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 审批会话的轻量身份配置。
 *
 * 本项目不引入认证框架，身份来自网关注入的 {@code X-User-Id} 请求头。
 * require-identity=true 时，缺失请求头直接拒绝，适合部署在可信网关之后的生产环境。
 */
@ConfigurationProperties(prefix = "app.agent.write.auth")
public class ApprovalAuthProperties {

    /** 是否强制要求 X-User-Id。默认关闭，缺失时落为 anonymous，保持单用户本地开发兼容 */
    private boolean requireIdentity = false;

    /** 缺失身份头时使用的默认归属人 */
    private String anonymousUser = "anonymous";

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
}
