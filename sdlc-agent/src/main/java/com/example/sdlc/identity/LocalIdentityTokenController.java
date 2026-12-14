package com.example.sdlc.identity;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 本机联调的身份签发端点：返回一组能直接用于本服务签名模式的 X-User-* 请求头。
 *
 * 服务在架构上只验签、不签发；这里是为"没有网关时也要能跑通签名模式"开的唯一例外。
 * 四道限制叠加，误开也不至于变成公网上的身份伪造接口：
 * 1. 显式开关 local-token-enabled，默认 false；
 * 2. prod profile 下不注册；
 * 3. 只接受回环地址（127.0.0.1 / ::1）；
 * 4. userId 由签发组件做长度与控制字符校验。
 *
 * 响应只有请求头和协议元数据，密钥与私钥一概不回显。
 */
@RestController
@RequestMapping("/api/identity/local-token")
@Profile("!prod")
@ConditionalOnProperty(name = "app.agent.write.auth.local-token-enabled", havingValue = "true")
public class LocalIdentityTokenController {

    private static final Logger log = LoggerFactory.getLogger(LocalIdentityTokenController.class);

    private final LocalIdentityTokenIssuer issuer;
    private final IdentityProperties props;

    @Autowired
    public LocalIdentityTokenController(LocalIdentityTokenIssuer issuer, IdentityProperties props) {
        this.issuer = issuer;
        this.props = props;
    }

    @PostMapping
    public Map<String, Object> issue(@RequestParam String userId, HttpServletRequest request) {
        requireLoopback(request);
        LocalIdentityTokenIssuer.IssuedToken token = issuer.issue(userId);

        Map<String, Object> headers = new LinkedHashMap<>();
        headers.put(RequestIdentity.HEADER, token.userId());
        headers.put(IdentitySignatureVerifier.TIMESTAMP_HEADER, Long.toString(token.timestampSeconds()));
        headers.put(IdentitySignatureVerifier.SIGNATURE_HEADER, token.signatureHex());
        if (token.kid() != null && !token.kid().isBlank()) {
            headers.put(IdentitySignatureVerifier.KID_HEADER, token.kid());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("headers", headers);
        out.put("expiresAt", Instant.ofEpochSecond(token.timestampSeconds())
                .plus(props.getSignatureTolerance()).toString());
        out.put("mode", token.mode());
        out.put("algorithm", token.algorithm());
        out.put("warning", "仅供本机联调：这组请求头等价于网关签发的身份，请勿外传或用于生产");
        // 只记"谁被签发过"，不记签名值，更不记密钥
        log.warn("本地身份签发 userId={} mode={} kid={} remote={}",
                token.userId(), token.mode(), token.kid(), request.getRemoteAddr());
        return out;
    }

    /** 反向代理后的 remoteAddr 不是回环地址，因此即使误开也只对本机直接请求可用 */
    static void requireLoopback(HttpServletRequest request) {
        String addr = request == null ? null : request.getRemoteAddr();
        if (addr == null || !(addr.equals("127.0.0.1") || addr.equals("::1")
                || addr.equals("0:0:0:0:0:0:0:1"))) {
            throw new ForbiddenException("本地身份签发仅允许回环地址访问");
        }
    }
}
