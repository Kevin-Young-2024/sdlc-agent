package com.example.sdlc.identity;

import com.example.sdlc.graph.ForbiddenException;
import org.springframework.stereotype.Component;

/**
 * 从请求头解析当前用户身份。全局组件，访谈会话与审批线程共用。
 *
 * 安全边界：X-User-Id 必须由可信网关/反向代理注入并覆盖客户端同名头。
 * 若服务直接暴露在公网且客户端可自行指定该头，则归属校验只能防「猜到 ID」，
 * 不能防伪造身份——这是一项部署约束，不是代码能独自解决的问题。
 */
@Component
public class RequestIdentity {

    public static final String HEADER = "X-User-Id";
    private static final int MAX_LENGTH = 128;

    private final IdentityProperties props;

    public RequestIdentity(IdentityProperties props) {
        this.props = props;
    }

    /** 解析身份：缺失时按配置落为 anonymous 或直接拒绝 */
    public String resolve(String headerValue) {
        if (headerValue == null || headerValue.isBlank()) {
            if (props.isRequireIdentity()) {
                throw new ForbiddenException("缺少身份请求头 " + HEADER + "，无法归属会话");
            }
            return props.getAnonymousUser();
        }
        String value = headerValue.trim();
        if (value.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(HEADER + " 长度不能超过 " + MAX_LENGTH + " 字符");
        }
        return value;
    }
}
