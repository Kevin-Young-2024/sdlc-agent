package com.example.sdlc.identity;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 请求身份配置。保留历史前缀 app.agent.write.auth，但它同时服务于访谈会话与审批线程。
 *
 * 本项目不引入认证框架，身份来自网关注入的 X-User-Id 请求头。
 * require-identity=true 时，缺失请求头直接拒绝，适合部署在可信网关之后的生产环境。
 */
@Component
@ConfigurationProperties(prefix = "app.agent.write.auth")
public class IdentityProperties {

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
