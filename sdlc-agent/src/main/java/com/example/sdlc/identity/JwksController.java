package com.example.sdlc.identity;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 标准 JWKS 发布端点：{@code GET /.well-known/jwks.json}。
 *
 * 只发布公钥（kid / kty / alg / n,e 或 crv,x,y），绝不输出 HMAC 共享密钥或本地私钥。
 * 网关换成非对称签发后，对端可以靠这个端点核对当前有效的公钥；轮换时新旧公钥会同时出现。
 *
 * 默认关闭签名校验的本地开发模式下端点仍可访问，但返回空 keys，不泄漏任何东西。
 */
@RestController
@ConditionalOnProperty(name = "app.agent.write.auth.jwks-enabled", havingValue = "true",
        matchIfMissing = true)
public class JwksController {

    private final IdentityProperties props;

    public JwksController(IdentityProperties props) {
        this.props = props;
    }

    @GetMapping("/.well-known/jwks.json")
    public Map<String, Object> jwks() {
        List<Map<String, Object>> keys;
        try {
            keys = IdentityPublicKeyRing.resolve(props).jwks();
        } catch (RuntimeException e) {
            // 配置有误时返回空集合而不是 500：JWKS 是给对端探测用的，
            // 报错会暴露内部配置细节，空 keys 已经能表达"当前没有可用公钥"
            keys = List.of();
        }
        return Map.of("keys", keys);
    }
}
