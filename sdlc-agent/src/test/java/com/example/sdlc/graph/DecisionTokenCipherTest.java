package com.example.sdlc.graph;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 决策响应落库加密：密文不可读、往返一致、历史明文可读、密钥缺失拒绝启动 */
class DecisionTokenCipherTest {

    @Test
    void 密文不含明文token且可往返() {
        DecisionTokenCipher cipher = new DecisionTokenCipher("seed-1");
        String plain = "{\"approvalToken\":\"tok-secret-123\",\"status\":\"COMPLETED\"}";

        String sealed = cipher.seal(plain);

        assertThat(sealed).startsWith(DecisionTokenCipher.PREFIX);
        assertThat(sealed).doesNotContain("tok-secret-123");
        assertThat(cipher.open(sealed)).isEqualTo(plain);
    }

    @Test
    void 同一明文两次加密结果不同_随机数不复用() {
        DecisionTokenCipher cipher = new DecisionTokenCipher("seed-1");
        String plain = "{\"approvalToken\":\"tok\"}";

        assertThat(cipher.seal(plain)).isNotEqualTo(cipher.seal(plain));
    }

    @Test
    void 历史明文行原样返回() {
        DecisionTokenCipher cipher = new DecisionTokenCipher("seed-1");
        String legacy = "{\"approvalToken\":\"legacy\"}";
        assertThat(cipher.open(legacy)).isEqualTo(legacy);
    }

    @Test
    void 篡改密文会失败而不是吐出乱码() {
        DecisionTokenCipher cipher = new DecisionTokenCipher("seed-1");
        String sealed = cipher.seal("{\"a\":1}");
        String tampered = sealed.substring(0, sealed.length() - 2) + "AA";

        assertThatThrownBy(() -> cipher.open(tampered))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 没有密钥直接拒绝构造() {
        assertThatThrownBy(() -> new DecisionTokenCipher(""))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("APPROVAL_DECISION_KEY");
    }

    @Test
    void 直通实现用于不加密的仓储单测() {
        DecisionTokenCipher noop = DecisionTokenCipher.noop();
        assertThat(noop.enabled()).isFalse();
        assertThat(noop.seal("plain")).isEqualTo("plain");
        assertThat(noop.open("plain")).isEqualTo("plain");
    }
}
