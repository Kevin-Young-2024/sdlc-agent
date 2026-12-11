package com.example.sdlc.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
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
 *
 * 公钥来源（同一 kid 空间，冲突即报错，不静默覆盖）：
 * 1. verification-keys 里显式配置的 X.509 公钥；
 * 2. verification-keys 整体指向环境变量；
 * 3. local-private-key 配置的本地 RSA 私钥派生出的公钥，用 local-private-kid 作为 kid。
 */
public final class IdentityPublicKeyRing {

    private static final Logger log = LoggerFactory.getLogger(IdentityPublicKeyRing.class);

    private enum Kind { RSA, EC }

    /** algorithm 是 JDK Signature 的算法名，按曲线强度选，不能固定写 SHA256withECDSA */
    private record Entry(PublicKey key, Kind kind, String algorithm) {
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

    /** 每次请求/每次 JWKS 生成都重新解析，配置变更无需重启 */
    public static IdentityPublicKeyRing resolve(IdentityProperties props) {
        Map<String, Entry> parsed = new LinkedHashMap<>();
        String raw = props.getVerificationKeys();
        if (raw != null && !raw.isBlank()) {
            String body = raw.trim();
            if (body.regionMatches(true, 0, "ENV:", 0, 4)) {
                String envName = body.substring(4).trim();
                String fromEnv = System.getenv(envName);
                if (fromEnv == null || fromEnv.isBlank()) {
                    throw new IllegalStateException("verification-keys 指向环境变量 " + envName + "，但该变量为空");
                }
                body = fromEnv.trim();
            }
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
        }
        String local = props.getLocalPrivateKey();
        if (local != null && !local.isBlank()) {
            String kid = props.getLocalPrivateKid();
            if (kid == null || kid.isBlank()) {
                throw new IllegalStateException("配置了 local-private-key，但 local-private-kid 为空");
            }
            if (parsed.containsKey(kid.trim())) {
                throw new IllegalStateException("local-private-kid 与 verification-keys 中的 kid 冲突: " + kid);
            }
            parsed.put(kid.trim(), deriveFromPrivateKey(kid.trim(), local));
        }
        if (!parsed.isEmpty()) {
            log.info("非对称验签已启用，接受 {} 把公钥: {}", parsed.size(), parsed.keySet());
        }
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
            Signature verifier = Signature.getInstance(entry.algorithm());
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
                ECPublicKey ec = (ECPublicKey) entry.key();
                int bits = ec.getParams().getCurve().getField().getFieldSize();
                int size = (bits + 7) / 8;
                jwk.put("kty", "EC");
                jwk.put("alg", ecJwkAlg(bits));
                jwk.put("crv", ecCrv(bits));
                jwk.put("x", b64url(fixed(ec.getW().getAffineX().toByteArray(), size)));
                jwk.put("y", b64url(fixed(ec.getW().getAffineY().toByteArray(), size)));
            }
            out.add(jwk);
        });
        return out;
    }

    /** 曲线 → 验签算法。未知曲线直接报错：固定用 SHA256 会让 P-384 的 ES384 签名永远验不过 */
    private static String ecVerifyAlgorithm(int bits) {
        return switch (bits) {
            case 256 -> "SHA256withECDSA";
            case 384 -> "SHA384withECDSA";
            case 521 -> "SHA512withECDSA";
            default -> throw new IllegalStateException("不支持的 EC 曲线位数 " + bits
                    + "，仅支持 P-256 / P-384 / P-521");
        };
    }

    private static String ecJwkAlg(int bits) {
        return switch (bits) {
            case 256 -> "ES256";
            case 384 -> "ES384";
            case 521 -> "ES512";
            default -> throw new IllegalStateException("不支持的 EC 曲线位数 " + bits);
        };
    }

    private static String ecCrv(int bits) {
        return switch (bits) {
            case 256 -> "P-256";
            case 384 -> "P-384";
            case 521 -> "P-521";
            default -> throw new IllegalStateException("不支持的 EC 曲线位数 " + bits);
        };
    }

    private static Entry parseKey(String kid, String value) {
        try {
            byte[] der = decodeKeyMaterial(value);
            X509EncodedKeySpec spec = new X509EncodedKeySpec(der);
            try {
                return new Entry(KeyFactory.getInstance("RSA").generatePublic(spec), Kind.RSA, "SHA256withRSA");
            } catch (Exception notRsa) {
                PublicKey ec = KeyFactory.getInstance("EC").generatePublic(spec);
                int bits = ((ECPublicKey) ec).getParams().getCurve().getField().getFieldSize();
                return new Entry(ec, Kind.EC, ecVerifyAlgorithm(bits));
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("verification-keys 中 kid=" + kid + " 的公钥无法解析", e);
        }
    }

    /**
     * 把本地 RSA 私钥（PKCS#8）派生出的公钥加入验签环：既能验签，也能通过 JWKS 发布。
     * EC 私钥里只有标量 d，JDK 没有从 PKCS#8 直接算回公钥点的公开 API；
     * 与其静默跳过这个配置项，不如明确报错要求改用 verification-keys 配公钥。
     */
    private static Entry deriveFromPrivateKey(String kid, String raw) {
        try {
            byte[] der = decodeKeyMaterial(raw);
            PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
            RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) KeyFactory.getInstance("RSA").generatePrivate(spec);
            PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(
                    new RSAPublicKeySpec(rsa.getModulus(), rsa.getPublicExponent()));
            log.info("本地私钥派生公钥已启用，kid={}", kid);
            return new Entry(pub, Kind.RSA, "SHA256withRSA");
        } catch (Exception e) {
            throw new IllegalStateException("local-private-key 解析失败：目前只支持 RSA 私钥（PKCS#8 Base64）。"
                    + "EC 私钥请改用 verification-keys 直接配置公钥", e);
        }
    }

    /** 支持裸 Base64、PEM 文本，以及 ENV:变量名 */
    private static byte[] decodeKeyMaterial(String raw) {
        String value = raw.trim();
        if (value.regionMatches(true, 0, "ENV:", 0, 4)) {
            String envName = value.substring(4).trim();
            String fromEnv = System.getenv(envName);
            if (fromEnv == null || fromEnv.isBlank()) {
                throw new IllegalStateException("密钥指向环境变量 " + envName + "，但该变量为空");
            }
            value = fromEnv.trim();
        }
        if (value.contains("BEGIN")) {
            return Base64.getMimeDecoder().decode(value
                    .replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replace("-----BEGIN PUBLIC KEY-----", "")
                    .replace("-----END PUBLIC KEY-----", ""));
        }
        return Base64.getDecoder().decode(value);
    }

    /** BigInteger.toByteArray 可能带一个符号位 0，JWK 要求无前导零 */
    private static byte[] unsigned(byte[] raw) {
        if (raw.length > 1 && raw[0] == 0) {
            return java.util.Arrays.copyOfRange(raw, 1, raw.length);
        }
        return raw;
    }

    /** 坐标必须补足曲线字节数；超长输入（理论上不该出现）截断高位而不是抛越界异常 */
    private static byte[] fixed(byte[] raw, int size) {
        byte[] out = unsigned(raw);
        if (out.length == size) {
            return out;
        }
        byte[] result = new byte[size];
        int copy = Math.min(out.length, size);
        System.arraycopy(out, Math.max(0, out.length - copy), result, size - copy, copy);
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
