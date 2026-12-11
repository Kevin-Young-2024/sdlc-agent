package com.example.sdlc.graph;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** 审计组件：独立事务落盘、到期清理、写入失败不阻断业务 */
@SpringBootTest(properties = {"OPENAI_API_KEY=test-key", "app.repository.root=."})
class ApprovalAdminAuditTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private ApprovalAdminAudit audit;

    @BeforeEach
    void setUp() {
        audit = new ApprovalAdminAudit(jdbcTemplate);
        jdbcTemplate.update("DELETE FROM approval_admin_audit");
    }

    @Test
    void 写入后立即可查_不依赖外围事务() {
        String id = audit.record("admin-1", "ABANDON", "t-1", "k-1", "OK", "撤销占位");

        assertThat(id).isNotBlank();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM approval_admin_audit WHERE audit_id = ?", Integer.class, id))
                .isEqualTo(1);
    }

    @Test
    void 清理只删超过截止时间的记录() {
        audit.record("admin-1", "LIST", null, null, "OK", null);

        assertThat(audit.deleteOlderThan(Instant.now().minusSeconds(5))).isZero();
        assertThat(audit.deleteOlderThan(Instant.now().plusSeconds(5))).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM approval_admin_audit", Integer.class)).isZero();
    }

    @Test
    void 审计写入失败时返回null而不是抛给业务() {
        JdbcTemplate broken = org.mockito.Mockito.mock(JdbcTemplate.class);
        org.mockito.Mockito.when(broken.getDataSource()).thenReturn(null);
        org.mockito.Mockito.when(broken.update(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(Object[].class)))
                .thenThrow(new IllegalStateException("DB down"));
        ApprovalAdminAudit isolated = new ApprovalAdminAudit(broken);

        assertThat(isolated.record("admin-1", "LIST", null, null, "OK", null)).isNull();
    }
}
