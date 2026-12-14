package com.example.sdlc.graph;

import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.identity.IdentityProperties;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.workspace.WriteProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 审计查询端点：筛选、分页、鉴权、注入安全、查询动作自身的审计 */
@SpringBootTest(properties = {"OPENAI_API_KEY=test-key", "app.repository.root=."})
class ApprovalAuditQueryTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private ApprovalAdminAudit audit;
    private ApprovalAdminController controller;
    private WriteProperties props;
    private RequestIdentity identity;

    @BeforeEach
    void setUp() {
        IdentityProperties identityProps = new IdentityProperties();
        identityProps.setSignatureRequired(false);
        identity = new RequestIdentity(identityProps, null);
        props = new WriteProperties();
        props.setAdminUsers(List.of("admin-1"));
        audit = new ApprovalAdminAudit(jdbcTemplate);
        controller = new ApprovalAdminController(jdbcTemplate, identity, props, audit);
        jdbcTemplate.update("DELETE FROM approval_admin_audit");
    }

    private void insert(String id, String actor, String action, String outcome, Instant at, String detail) {
        jdbcTemplate.update("""
                INSERT INTO approval_admin_audit
                    (audit_id, actor, action, thread_id, idem_key, outcome, detail, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, actor, action, null, null, outcome, detail, Timestamp.from(at));
    }

    private ApprovalAdminAudit.AuditFilter filter(String actor, String action, String outcome,
                                                   Instant from, Instant to, Integer limit, Long offset) {
        return new ApprovalAdminAudit.AuditFilter(actor, action, outcome, null, null, from, to, limit, offset);
    }

    private Map<String, Object> queryAs(String user, String action, Integer limit, Long offset) {
        return controller.audit(null, action, null, null, null, null, null, limit, offset,
                user, null, null, null);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> out) {
        return (List<Map<String, Object>>) out.get("items");
    }

    @Test
    void 组件按条件筛选并按时间倒序稳定分页() {
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        insert("a-1", "admin-1", "LIST", "OK", base, null);
        insert("a-2", "bob", "LIST", "DENIED", base.plusSeconds(1), null);
        insert("a-3", "admin-1", "ABANDON", "OK", base.plusSeconds(2), "撤销占位");

        ApprovalAdminAudit.AuditPage first =
                audit.query(filter("admin-1", null, "OK", null, null, 1, 0L));
        assertThat(first.total()).isEqualTo(2);
        assertThat(first.limit()).isEqualTo(1);
        assertThat(first.items()).extracting(ApprovalAdminAudit.AuditRow::auditId).containsExactly("a-3");

        ApprovalAdminAudit.AuditPage second =
                audit.query(filter("admin-1", null, "OK", null, null, 1, 1L));
        assertThat(second.total()).isEqualTo(2);
        assertThat(second.offset()).isEqualTo(1);
        assertThat(second.items()).extracting(ApprovalAdminAudit.AuditRow::auditId).containsExactly("a-1");
    }

    @Test
    void 组件支持时间范围且拒绝倒置范围() {
        Instant base = Instant.parse("2026-01-01T00:00:00Z");
        insert("t-1", "admin-1", "LIST", "OK", base, null);
        insert("t-2", "admin-1", "LIST", "OK", base.plusSeconds(10), null);
        insert("t-3", "admin-1", "LIST", "OK", base.plusSeconds(20), null);

        assertThat(audit.query(filter(null, null, null, base.plusSeconds(5), base.plusSeconds(15), null, null))
                .items()).extracting(ApprovalAdminAudit.AuditRow::auditId).containsExactly("t-2");
        assertThatThrownBy(() -> audit.query(filter(null, null, null, base.plusSeconds(20), base, null, null)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("起始不能晚于结束");
    }

    @Test
    void 组件夹紧limit与offset() {
        insert("c-1", "admin-1", "LIST", "OK", Instant.now(), null);

        ApprovalAdminAudit.AuditPage page = audit.query(filter(null, null, null, null, null, 10_000, -9L));
        assertThat(page.limit()).isEqualTo(ApprovalAdminAudit.MAX_AUDIT_LIMIT);
        assertThat(page.offset()).isZero();
        assertThat(page.items()).hasSize(1);

        ApprovalAdminAudit.AuditPage defaults = audit.query(null);
        assertThat(defaults.limit()).isEqualTo(ApprovalAdminAudit.DEFAULT_AUDIT_LIMIT);
    }

    @Test
    void 管理员能查到历史记录且字段完整() {
        Instant now = Instant.now();
        insert("seed-1", "bob", "LIST", "DENIED", now, "不在管理员白名单内");

        Map<String, Object> out = queryAs("admin-1", "LIST", null, null);

        assertThat(out).containsEntry("total", 1L).containsEntry("limit", 50).containsEntry("offset", 0);
        assertThat(items(out)).hasSize(1);
        Map<String, Object> row = items(out).get(0);
        assertThat(row).containsEntry("auditId", "seed-1")
                .containsEntry("actor", "bob")
                .containsEntry("action", "LIST")
                .containsEntry("outcome", "DENIED")
                .containsEntry("detail", "不在管理员白名单内");
        assertThat(row.get("createdAt").toString()).isNotBlank();
        assertThat(out.get("auditId")).as("查询动作自身也要留痕").isNotNull();
    }

    @Test
    void 查询自身的审计行不出现在本次结果_下次查询可见() {
        Map<String, Object> first = queryAs("admin-1", null, null, null);
        assertThat(items(first).toString()).doesNotContain((String) first.get("auditId"));
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM approval_admin_audit WHERE action = 'AUDIT_QUERY'", Integer.class))
                .isEqualTo(1);

        Map<String, Object> second = queryAs("admin-1", "AUDIT_QUERY", null, null);
        assertThat(second).containsEntry("total", 1L);
        assertThat(items(second)).extracting(r -> r.get("auditId"))
                .containsExactly(first.get("auditId"));
    }

    @Test
    void 筛选值走占位符_注入串只是查不到() {
        insert("safe-1", "admin-1", "LIST", "OK", Instant.now(), null);

        Map<String, Object> out = controller.audit("' OR 1=1 --", null, null, null, null,
                null, null, null, null, "admin-1", null, null, null);

        assertThat(out).containsEntry("total", 0L);
        assertThat(items(out)).isEmpty();
    }

    @Test
    void 非法时间参数给出400语义() {
        assertThatThrownBy(() -> controller.audit(null, null, null, null, null, "not-a-time", null,
                null, null, "admin-1", null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("from");
    }

    @Test
    void 端点同样夹紧limit与offset() {
        Map<String, Object> out = queryAs("admin-1", null, 10_000, -9L);

        assertThat(out).containsEntry("limit", ApprovalAdminAudit.MAX_AUDIT_LIMIT)
                .containsEntry("offset", 0);
    }

    @Test
    void 非管理员查询被拒且记为DENIED() {
        assertThatThrownBy(() -> queryAs("bob", null, null, null))
                .isInstanceOf(ForbiddenException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM approval_admin_audit WHERE actor = 'bob'"
                        + " AND outcome = 'DENIED' AND action = 'AUDIT_QUERY'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void 白名单为空时查询也进不来() {
        WriteProperties empty = new WriteProperties();
        ApprovalAdminController closed = new ApprovalAdminController(jdbcTemplate, identity, empty, audit);

        assertThatThrownBy(() -> closed.audit(null, null, null, null, null, null, null, null, null,
                "admin-1", null, null, null)).isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 无审计组件时查询可用但不写自身审计() {
        insert("bare-1", "admin-1", "LIST", "OK", Instant.now(), null);
        ApprovalAdminController bare = new ApprovalAdminController(jdbcTemplate, identity, props);

        Map<String, Object> out = bare.audit(null, null, null, null, null, null, null, null, null,
                "admin-1", null, null, null);

        assertThat(out).containsEntry("total", 1L);
        assertThat(out.get("auditId")).isNull();
    }
}
