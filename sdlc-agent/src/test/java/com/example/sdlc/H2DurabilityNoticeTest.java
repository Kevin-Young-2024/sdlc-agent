package com.example.sdlc;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 落盘边界告警只针对 H2 文件库，不误伤内存库与外置库 */
class H2DurabilityNoticeTest {

    @Test
    void 只有H2文件库触发提示() {
        assertThat(H2DurabilityNotice.isH2FileUrl("jdbc:h2:file:./data/sdlc;DB_CLOSE_DELAY=-1")).isTrue();
        assertThat(H2DurabilityNotice.isH2FileUrl("jdbc:h2:mem:test")).isFalse();
        assertThat(H2DurabilityNotice.isH2FileUrl("jdbc:h2:tcp://localhost/testdb")).isFalse();
        assertThat(H2DurabilityNotice.isH2FileUrl("jdbc:postgresql://localhost:5432/sdlc")).isFalse();
        assertThat(H2DurabilityNotice.isH2FileUrl(null)).isFalse();
    }
}
