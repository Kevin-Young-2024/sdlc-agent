package com.example.sdlc.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 非对称验签公钥环：kid → 公钥（RSA / EC）。
 *
 * 与 {@link IdentitySecretRing} 并列存在，而不是替换它：
 * - 对称 HMAC 密钥是共享密钥，网关和服务都要知道，泄漏任一端就得整体轮换；
 * - 非对称只有公钥进服务，私钥留在网关，更适合多服务验证同一签发方。
 *
 * 签名协议保持不变：仍覆盖 {@code userId + "\n" + timestamp}，签名字节用 hex 传输。
 * 网关只需把签名算法从 HMAC 换成 RSA/EC 私钥签名，并在 kid 上标明用哪把公钥验。
 */
public final class IdentityPublicKeyRing {

    private static final Logger log = LoggerFactory.getLogger(IdentityPublicKeyRing.class);

    private enum Kind { RSA, EC }

    private record Entry(PublicKey key, Kind kind) {
    }

    private final Map<String, Entry> keys;

    private IdentityPublicKeyRing(Map<String, Entry> keys) {
        this.keys = keys;
    }

    /** 测试用：直接注入 kid → Base64(X.509) 公钥 */
    public static IdentityPublicKeyRing of(Map<String, String> base64Keys) {
        Map<String, Entry> parsed = new LinkedHashMap<>();
        base64Keys.forEach((kid, value) -> parsed.put(kid.trim(), parseKey(kid.trim(), value)));
        return new IdentityPublicKeyRing(parsed);
    }

    public static IdentityPublicKeyRing resolve(IdentityProperties props) {
        String raw = props.getVerificationKeys();
        if (raw == null || raw.isBlank()) {
            return new IdentityPublicKeyRing(Map.of());
        }
        String body = raw.trim();
        if (body.regionMatches(true, 0, "ENV:", 0, 4)) {
            String envName = body.substring(4).trim();
            String fromEnv = System.getenv(envName);
            if (fromEnv == null || fromEnv.isBlank()) {
                throw new IllegalStateException("verification-keys 指向环境变量 " + envName + "，但该变量为空");
            }
            body = fromEnv.trim();
        }
        Map<String, Entry> parsed = new LinkedHashMap<>();
        for (String pair : body.split(",")) {
            String item = pair.trim();
            if (item.isEmpty()) {
                continue;
            }
            int eq = item.indexOf('=');
            if (eq <= 0 || eq == item.length() - 1) {
                throw new IllegalStateException("verification-keys 条目格式应为 kid=公钥，实际为: " + mask(item));
            }
            String kid = item.substring(0, eq).trim();
            if (parsed.containsKey(kid)) {
                throw new IllegalStateException("verification-keys 中 kid 重复: " + kid);
            }
            parsed.put(kid, parseKey(kid, item.substring(eq + 1).trim()));
        }
        log.info("非对称验签已启用，接受 {} 把公钥: {}", parsed.size(), parsed.keySet());
        return new IdentityPublicKeyRing(parsed);
    }

    public boolean has(String kid) {
        return kid != null && keys.containsKey(kid.trim());
    }

    public List<String> knownKids() {
        return new ArrayList<>(keys.keySet());
    }

    /** 用指定 kid 的公钥验签。签名为签名字节的 hex 编码 */
    public void verify(String kid, String payload, String signatureHex) {
        Entry entry = kid == null ? null : keys.get(kid.trim());
        if (entry == null) {
            throw new ForbiddenException("未知的签名密钥标识 kid=" + kid);
        }
        byte[] signature;
        try {
            signature = java.util.HexFormat.of().parseHex(signatureHex.trim().toLowerCase());
        } catch (RuntimeException e) {
            throw new ForbiddenException("非对称签名不是合法的十六进制");
        }
        try {
            String algorithm = entry.kind() == Kind.RSA ? "SHA256withRSA" : "SHA256withECDSA";
            Signature verifier = Signature.getInstance(algorithm);
            verifier.initVerify(entry.key());
            verifier.update(payload.getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(signature)) {
                throw new ForbiddenException("身份签名无效");
            }
        } catch (ForbiddenException e) {
            throw e;
        } catch (Exception e) {
            throw new ForbiddenException("非对称验签失败");
        }
    }

    /** 标准 JWKS。不含任何 HMAC 共享密钥，也不含本地私钥 */
    public List<Map<String, Object>> jwks() {
        List<Map<String, Object>> out = new ArrayList<>();
        keys.forEach((kid, entry) -> {
            Map<String, Object> jwk = new LinkedHashMap<>();
            jwk.put("kid", kid);
            jwk.put("use", "sig");
            if (entry.kind() == Kind.RSA) {
                java.security.interfaces.RSAPublicKey rsa = (java.security.interfaces.RSAPublicKey) entry.key();
                jwk.put("kty", "RSA");
                jwk.put("alg", "RS256");
                jwk.put("n", b64url(unsigned(rsa.getModulus().toByteArray())));
                jwk.put("e", b64url(unsigned(rsa.getPublicExponent().toByteArray())));
            } else {
                java.security.interfaces.ECPublicKey ec = (java.security.interfaces.ECPublicKey) entry.key();
                int size = (ec.getParams().getCurve().getField().getFieldSize() + 7) / 8;
                jwk.put("kty", "EC");
                jwk.put("alg", "ES256");
                jwk.put("crv", ec.getParams().getCurve().getField().getFieldSize() == 256 ? "P-256" : "P-384");
                jwk.put("x", b64url(fixed(ec.getW().getAffineX().toByteArray(), size)));
                jwk.put("y", b64url(fixed(ec.getW().getAffineY().toByteArray(), size)));
            }
            out.add(jwk);
        });
        return out;
    }

    private static Entry parseKey(String kid, String value) {
        try {
            byte[] der = value.contains("BEGIN")
                    ? Base64.getMimeDecoder().decode(value.replace("-----BEGIN PUBLIC KEY-----", "")
                            .replace("-----END PUBLIC KEY-----", ""))
                    : Base64.getDecoder().decode(value);
            X509EncodedKeySpec spec = new X509EncodedKeySpec(der);
            try {
                return new Entry(KeyFactory.getInstance("RSA").generatePublic(spec), Kind.RSA);
            } catch (Exception notRsa) {
                return new Entry(KeyFactory.getInstance("EC").generatePublic(spec), Kind.EC);
            }
        } catch (Exception e) {
            throw new IllegalStateException("verification-keys 中 kid=" + kid + " 的公钥无法解析", e);
        }
    }

    /** BigInteger.toByteArray 可能带一个符号位 0，JWK 要求无前导零 */
    private static byte[] unsigned(byte[] raw) {
        if (raw.length > 1 && raw[0] == 0) {
            return java.util.Arrays.copyOfRange(raw, 1, raw.length);
        }
        return raw;
    }

    private static byte[] fixed(byte[] raw, int size) {
        byte[] out = unsigned(raw);
        if (out.length == size) {
            return out;
        }
        byte[] result = new byte[size];
        System.arraycopy(out, 0, result, size - Math.min(out.length, size),
                Math.min(out.length, size));
        return result;
    }

    private static String b64url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String mask(String item) {
        int eq = item.indexOf('=');
        return eq <= 0 ? item : item.substring(0, eq) + "=***";
    }
}
