package com.example.sdlc.graph;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 保留期与 token 有效期的联动规则 */
class DecisionRetentionValidatorTest {

    @Test
    void 保留期等于有效期时合法() {
        assertThat(DecisionRetentionValidator.valid(30, 30)).isTrue();
    }

    @Test
    void 保留期长于有效期时合法_支持隔天拿回token() {
        assertThat(DecisionRetentionValidator.valid(30, 60 * 24)).isTrue();
    }

    @Test
    void 保留期短于有效期时非法() {
        assertThat(DecisionRetentionValidator.valid(30, 10)).isFalse();
    }

    @Test
    void 非正数按30分钟兜底() {
        assertThat(DecisionRetentionValidator.valid(0, 30)).isTrue();
        assertThat(DecisionRetentionValidator.valid(60, 0)).isFalse();
        assertThat(DecisionRetentionValidator.valid(-1, -1)).isTrue();
    }
}
