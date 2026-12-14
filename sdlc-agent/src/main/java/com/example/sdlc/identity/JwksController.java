package com.example.sdlc.identity;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 标准 JWKS 发布端点：{@code GET /.well-known/jwks.json}。
 *
 * 只发布公钥（kid / kty / alg / n,e 或 crv,x,y），绝不输出 HMAC 共享密钥或本地私钥。
 * 网关换成非对称签发后，对端可以靠这个端点核对当前有效的公钥；轮换时新旧公钥会同时出现。
 *
 * JWKS 是"每个请求都可能被拉一次"的探测端点，所以做了两层缓存：
 * 1. 服务端按配置指纹缓存解析结果（进程内），配置串一变立即失效，另有 jwks-cache-seconds 兜底 TTL；
 *    jwks-cache-enabled=false 可关掉这层，多实例需要配置变更零延迟可见时使用；
 * 2. 标准 HTTP 缓存：Cache-Control: public,max-age=N + ETag，支持 If-None-Match 返回 304。
 *
 * 配置解析失败时返回空 keys 且**不写缓存**：环境变量改好后下一个请求就能看到新公钥，
 * 不会因为缓存把一次错误固化住；同时返回空集合而不是 500，避免暴露内部配置细节。
 */
@RestController
@ConditionalOnProperty(name = "app.agent.write.auth.jwks-enabled", havingValue = "true",
        matchIfMissing = true)
public class JwksController {

    private final IdentityProperties props;
    private final Clock clock;
    private volatile Cached cached;

    private record Cached(String configKey, List<Map<String, Object>> keys,
                          String etag, Instant builtAt) {
    }

    @Autowired
    public JwksController(IdentityProperties props) {
        this(props, Clock.systemUTC());
    }

    /** 供测试注入固定时钟 */
    JwksController(IdentityProperties props, Clock clock) {
        this.props = props;
        this.clock = clock;
    }

    @GetMapping("/.well-known/jwks.json")
    public ResponseEntity<Map<String, Object>> jwks(
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        Cached doc = document();
        long seconds = Math.max(1, props.getJwksCacheSeconds());
        HttpHeaders headers = new HttpHeaders();
        headers.setCacheControl(CacheControl.maxAge(seconds, TimeUnit.SECONDS).cachePublic());
        headers.setETag(doc.etag());
        if (matches(ifNoneMatch, doc.etag())) {
            return new ResponseEntity<>(null, headers, HttpStatus.NOT_MODIFIED);
        }
        return new ResponseEntity<>(Map.of("keys", doc.keys()), headers, HttpStatus.OK);
    }

    private Cached document() {
        String configKey = props.getVerificationKeys() + "|" + props.getLocalPrivateKey()
                + "|" + props.getLocalPrivateKid();
        Instant now = clock.instant();
        long ttl = Math.max(1, props.getJwksCacheSeconds());
        boolean cacheEnabled = props.isJwksCacheEnabled();
        Cached hit = cached;
        if (cacheEnabled && hit != null && hit.configKey().equals(configKey)
                && now.isBefore(hit.builtAt().plusSeconds(ttl))) {
            return hit;
        }
        List<Map<String, Object>> keys;
        try {
            keys = IdentityPublicKeyRing.resolve(props).jwks();
        } catch (RuntimeException e) {
            // 不写缓存：配置修好后立刻可见
            return new Cached(configKey, List.of(), etag(List.of()), now);
        }
        Cached fresh = new Cached(configKey, keys, etag(keys), now);
        // 关闭缓存时也不覆盖已有缓存，多实例/频繁改配置场景下每次都重新解析，
        // ETag 仍按内容算，304 语义不变。
        if (cacheEnabled) {
            cached = fresh;
        }
        return fresh;
    }

    /** 内容寻址的强 ETag；keys 用 LinkedHashMap 构造，序列化顺序稳定 */
    private static String etag(List<Map<String, Object>> keys) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(keys.toString().getBytes(StandardCharsets.UTF_8));
            return "\"" + HexFormat.of().formatHex(digest) + "\"";
        } catch (Exception e) {
            throw new IllegalStateException("计算 JWKS ETag 失败", e);
        }
    }

    private static boolean matches(String ifNoneMatch, String etag) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }
        for (String candidate : ifNoneMatch.split(",")) {
            String value = candidate.trim();
            if (value.equals("*") || value.equals(etag)
                    || value.equals("W/" + etag)) {
                return true;
            }
        }
        return false;
    }
}
