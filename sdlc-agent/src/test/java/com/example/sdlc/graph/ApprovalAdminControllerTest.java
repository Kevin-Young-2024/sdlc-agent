package com.example.sdlc.graph;

import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.identity.IdentityProperties;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.workspace.WriteProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 管理接口：管理员白名单、fail-closed、不泄漏 token、只能撤销 IN_PROGRESS */
@SpringBootTest(properties = {"OPENAI_API_KEY=test-key", "app.repository.root=."})
class ApprovalAdminControllerTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<String> threads = new ArrayList<>();
    private ApprovalAdminController controller;
    private ApprovalAdminAudit audit;

    @BeforeEach
    void setUp() {
        IdentityProperties identityProps = new IdentityProperties();
        identityProps.setSignatureRequired(false);
        RequestIdentity identity = new RequestIdentity(identityProps, null);
        WriteProperties props = new WriteProperties();
        props.setAdminUsers(List.of("admin-1"));
        audit = new ApprovalAdminAudit(jdbcTemplate);
        controller = new ApprovalAdminController(jdbcTemplate, identity, props, audit);
        jdbcTemplate.update("DELETE FROM approval_admin_audit");
    }

    @AfterEach
    void cleanUp() {
        threads.forEach(id -> jdbcTemplate.update("DELETE FROM approval_decision WHERE thread_id = ?", id));
    }

    private String reserve(String owner, String status) {
        String thread = "admin-" + UUID.randomUUID();
        threads.add(thread);
        jdbcTemplate.update("""
                INSERT INTO approval_decision
                    (thread_id, idem_key, owner, decision, payload_hash, status, created_at,
                     response_json, completed_at)
                VALUES (?, ?, ?, 'approved', 'h', ?, ?, ?, NULL)
                """, thread, thread, owner, status, java.sql.Timestamp.from(Instant.now()),
                "{\"approvalToken\":\"tok-secret\"}");
        return thread;
    }

    @Test
    void 管理员能列出IN_PROGRESS记录且不含token() {
        reserve("alice", "IN_PROGRESS");

        Map<String, Object> out = controller.list("admin-1", null, null, null);

        assertThat(out).containsEntry("count", 1);
        assertThat(out.get("items").toString()).doesNotContain("tok-secret");
    }

    @Test
    void 非管理员访问被拒() {
        assertThatThrownBy(() -> controller.list("bob", null, null, null))
                .isInstanceOf(ForbiddenException.class);
    }

    @Test
    void 白名单为空时谁都进不来() {
        IdentityProperties identityProps = new IdentityProperties();
        identityProps.setSignatureRequired(false);
        WriteProperties props = new WriteProperties();
        ApprovalAdminController closed = new ApprovalAdminController(
                jdbcTemplate, new RequestIdentity(identityProps, null), props, audit);
        assertThatThrownBy(() -> closed.list("admin-1", null, null, null))
                .isInstanceOf(ForbiddenException.class)
                .hasMessageContaining("无权");
    }

    @Test
    void 撤销写入独立事务审计且响应带auditId() {
        String pending = reserve("alice", "IN_PROGRESS");

        Map<String, Object> out = controller.abandon(pending, pending, "admin-1", null, null, null);
        String auditId = (String) out.get("auditId");

        assertThat(auditId).isNotBlank();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM approval_admin_audit WHERE audit_id = ? AND action = 'ABANDON'"
                        + " AND outcome = 'OK' AND actor = 'admin-1'", Integer.class, auditId))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM approval_admin_audit WHERE audit_id = ?", Integer.class, auditId))
                .isEqualTo(1);
    }

    @Test
    void 越权访问也被记为DENIED() {
        assertThatThrownBy(() -> controller.list("bob", null, null, null))
                .isInstanceOf(ForbiddenException.class);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM approval_admin_audit WHERE actor = 'bob'"
                        + " AND outcome = 'DENIED' AND action = 'LIST'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void 白名单为空时的拒绝也进审计() {
        IdentityProperties identityProps = new IdentityProperties();
        identityProps.setSignatureRequired(false);
        WriteProperties props = new WriteProperties();
        ApprovalAdminController closed = new ApprovalAdminController(
                jdbcTemplate, new RequestIdentity(identityProps, null), props, audit);

        assertThatThrownBy(() -> closed.list("admin-1", null, null, null))
                .isInstanceOf(ForbiddenException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM approval_admin_audit WHERE outcome = 'DENIED'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void 管理员可撤销IN_PROGRESS_但不能碰DONE() {
        String pending = reserve("alice", "IN_PROGRESS");
        String done = reserve("alice", "DONE");

        Map<String, Object> out = controller.abandon(pending, pending, "admin-1", null, null, null);
        assertThat(out).containsEntry("abandoned", true);

        Long doneCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM approval_decision WHERE thread_id = ?", Long.class, done);
        assertThat(doneCount).isEqualTo(1);
        assertThatThrownBy(() -> controller.abandon(done, done, "admin-1", null, null, null))
                .isInstanceOf(IllegalStateException.class);
    }
}
