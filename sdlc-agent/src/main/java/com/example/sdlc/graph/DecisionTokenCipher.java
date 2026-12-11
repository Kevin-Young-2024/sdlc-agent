package com.example.sdlc.graph;

import com.example.sdlc.workspace.WriteProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 审批决策响应中 token 的落库加密。
 *
 * approval_decision.response_json 会保存完整响应（含一次性审批 token）以支持重放。
 * 数据库备份、日志导出、运维直接查表都可能让明文 token 泄漏，而 token 等于提交权限。
 * 这里只对响应整体做 AES-GCM 加密，密文带 {@code enc:v1:} 前缀，读取时自动识别；
 * 无前缀的历史明文行继续可读，避免升级后旧决策全部失效。
 *
 * 密钥由环境变量提供（默认 APPROVAL_DECISION_KEY），经过 SHA-256 派生为 256 位 AES key。
 * 未配置密钥且写工具开启时启动失败：加密开着却没有密钥=静默明文落库，比直接报错更危险。
 */
@Component
public class DecisionTokenCipher {

    static final String PREFIX = "enc:v1:";

    private final byte[] key;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public DecisionTokenCipher(WriteProperties props) {
        this(props.getDecisionEncryptionKey());
    }

    DecisionTokenCipher(String seed) {
        if (seed == null || seed.isBlank()) {
            throw new IllegalStateException(
                    "审批决策 token 加密未配置密钥，已拒绝启动。请设置环境变量 APPROVAL_DECISION_KEY");
        }
        try {
            this.key = MessageDigest.getInstance("SHA-256")
                    .digest(seed.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("无法初始化审批决策加密密钥", e);
        }
    }

    /** 测试用：不加密的直通实现，只用于手工构造的仓储单测 */
    static DecisionTokenCipher noop() {
        return new DecisionTokenCipher((Void) null);
    }

    private DecisionTokenCipher(Void unused) {
        this.key = null;
    }

    public boolean enabled() {
        return key != null;
    }

    /** 加密后的字符串带版本前缀，便于将来换算法时双读 */
    public String seal(String plainJson) {
        if (key == null || plainJson == null) {
            return plainJson;
        }
        try {
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] ct = cipher.doFinal(plainJson.getBytes(StandardCharsets.UTF_8));
            byte[] packed = new byte[iv.length + ct.length];
            System.arraycopy(iv, 0, packed, 0, iv.length);
            System.arraycopy(ct, 0, packed, iv.length, ct.length);
            return PREFIX + Base64.getEncoder().encodeToString(packed);
        } catch (Exception e) {
            throw new IllegalStateException("加密审批决策响应失败", e);
        }
    }

    /** 识别前缀后解密；历史明文行原样返回 */
    public String open(String stored) {
        if (key == null || stored == null || !stored.startsWith(PREFIX)) {
            return stored;
        }
        try {
            byte[] packed = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            if (packed.length < 13) {
                throw new IllegalArgumentException("密文长度不合法");
            }
            byte[] iv = new byte[12];
            byte[] ct = new byte[packed.length - 12];
            System.arraycopy(packed, 0, iv, 0, 12);
            System.arraycopy(packed, 12, ct, 0, ct.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 验签失败不降级成明文：宁可这次重放失败，也不能把乱码当响应吐出去
            throw new IllegalStateException("审批决策响应解密失败", e);
        }
    }
}
