package com.example.sdlc.graph;

import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.identity.IdentityHeaders;
import com.example.sdlc.identity.IdentitySignatureVerifier;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.workspace.WriteProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 卡住的 IN_PROGRESS 决策的管理接口。
 *
 * 进程在恢复途中被 kill 时，幂等占位记录会保留为 IN_PROGRESS，客户端重放只会得到 409。
 * 原先只能等保留期到期由 ApprovalSweeper 清理，运维没有手段确认"图是否真的没在跑"。
 *
 * 三个安全约束：
 * 1. 管理员列表为空时**整个接口不可用**（fail-closed），避免任何人 self-declare 管理员；
 * 2. 身份走与业务端点同一套网关签名，不能靠裸 X-User-Id 提权；
 * 3. 列表只返回元数据，绝不回传 response_json——那里面是被加密保存的审批 token。
 */
@RestController
@RequestMapping("/api/admin/approvals")
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class ApprovalAdminController {

    private static final String LIST_SQL = """
            SELECT thread_id, idem_key, owner, decision, created_at
              FROM approval_decision WHERE status = 'IN_PROGRESS'
             ORDER BY created_at ASC
            """;
    private static final String COUNT_SQL =
            "SELECT COUNT(*) FROM approval_decision WHERE status = 'IN_PROGRESS'";

    private final JdbcTemplate jdbcTemplate;
    private final RequestIdentity identity;
    private final WriteProperties props;
    /** 可为 null（测试构造）：审计组件缺省时不阻断管理操作 */
    private final ApprovalAdminAudit audit;

    @org.springframework.beans.factory.annotation.Autowired
    public ApprovalAdminController(JdbcTemplate jdbcTemplate, RequestIdentity identity,
                                   WriteProperties props, ApprovalAdminAudit audit) {
        this.jdbcTemplate = jdbcTemplate;
        this.identity = identity;
        this.props = props;
        this.audit = audit;
    }

    /** 供测试/无审计组件的环境构造 */
    public ApprovalAdminController(JdbcTemplate jdbcTemplate, RequestIdentity identity,
                                   WriteProperties props) {
        this(jdbcTemplate, identity, props, null);
    }

    @GetMapping("/decisions")
    public Map<String, Object> list(
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
            @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
            @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid) {
        String actor = requireAdmin(userId, timestamp, signature, kid, "LIST", null, null);
        List<Map<String, Object>> items = jdbcTemplate.query(LIST_SQL, (rs, n) -> Map.of(
                "threadId", rs.getString("thread_id"),
                "idemKey", rs.getString("idem_key"),
                "owner", rs.getString("owner"),
                "decision", rs.getString("decision"),
                "createdAt", rs.getTimestamp("created_at").toInstant().toString()));
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("count", jdbcTemplate.queryForObject(COUNT_SQL, Integer.class));
        out.put("items", items);
        putAuditId(out, audit == null ? null : audit.record(actor, "LIST", null, null, "OK", null));
        return out;
    }

    /**
     * 撤销一条卡住的占位。
     *
     * 仅在调用方确认图已停止后使用：撤销会让同一幂等键可以再次提交决策。
     * 如果图其实还在跑，这里就等于放开了二次推进——所以接口只给显式配置的管理员，
     * 并把风险写进响应，避免误当成"普通重试"。
     */
    @PostMapping("/decisions/{threadId}/{idemKey}/abandon")
    public Map<String, Object> abandon(
            @PathVariable String threadId,
            @PathVariable String idemKey,
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
            @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
            @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid) {
        String actor = requireAdmin(userId, timestamp, signature, kid, "ABANDON", threadId, idemKey);
        int deleted = jdbcTemplate.update(
                "DELETE FROM approval_decision WHERE thread_id = ? AND idem_key = ? AND status = 'IN_PROGRESS'",
                threadId, idemKey);
        if (deleted == 0) {
            if (audit != null) {
                audit.record(actor, "ABANDON", threadId, idemKey, "FAILED", "没有可撤销的 IN_PROGRESS 决策");
            }
            throw new IllegalStateException("没有可撤销的 IN_PROGRESS 决策: " + threadId + " / " + idemKey);
        }
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("threadId", threadId);
        out.put("abandoned", true);
        out.put("warning", "已允许该幂等键重试，请确认原流程确已停止");
        putAuditId(out, audit == null ? null : audit.record(actor, "ABANDON", threadId, idemKey,
                "OK", "撤销 IN_PROGRESS 占位"));
        return out;
    }

    /**
     * 追责查询：分页检索审批管理审计。
     *
     * 与 list/abandon 共用同一套管理员校验（签名身份 + fail-closed 白名单），
     * 所以能查审计的人，本身就是被审计的人——查这个动作也会留一条 AUDIT_QUERY。
     *
     * 先查再记审计：本次查询自身那条记录不会出现在结果里，避免"查一次多一行"的自指噪音；
     * 下一次查询能看到上一次的查询记录，追责链完整。
     */
    @GetMapping("/audit")
    public Map<String, Object> audit(
            @RequestParam(required = false) String actor,
            @RequestParam(required = false) String action,
            @RequestParam(required = false) String outcome,
            @RequestParam(required = false) String threadId,
            @RequestParam(required = false) String idemKey,
            @RequestParam(required = false) String from,
            @RequestParam(required = false) String to,
            @RequestParam(required = false) Integer limit,
            @RequestParam(required = false) Long offset,
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
            @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
            @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid) {
        String actorResolved = requireAdmin(userId, timestamp, signature, kid, "AUDIT_QUERY", null, null);
        ApprovalAdminAudit.AuditFilter filter = new ApprovalAdminAudit.AuditFilter(
                actor, action, outcome, threadId, idemKey,
                parseInstant(from, "from"), parseInstant(to, "to"), limit, offset);
        // 3 参构造（测试/极简环境）下没有审计组件：查询仍可用，只是不写自身的审计行
        ApprovalAdminAudit queries = audit == null ? new ApprovalAdminAudit(jdbcTemplate) : audit;
        ApprovalAdminAudit.AuditPage page = queries.query(filter);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", page.total());
        out.put("limit", page.limit());
        out.put("offset", page.offset());
        out.put("items", page.items().stream().map(ApprovalAdminController::auditRowToMap).toList());
        // detail 只记用了哪些筛选维度，不回显筛选值：查询端点会展示 detail，
        // 不能让它变成"把任意客户端内容写进审计表再回显"的通道。
        putAuditId(out, audit == null ? null : audit.record(actorResolved, "AUDIT_QUERY", null, null,
                "OK", "查询维度:" + filterFields(filter)));
        return out;
    }

    private static Instant parseInstant(String raw, String name) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(raw.trim());
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(name + " 必须是 ISO-8601 时间（如 2026-01-01T00:00:00Z）");
        }
    }

    private static String filterFields(ApprovalAdminAudit.AuditFilter f) {
        List<String> fields = new ArrayList<>();
        if (has(f.actor())) fields.add("actor");
        if (has(f.action())) fields.add("action");
        if (has(f.outcome())) fields.add("outcome");
        if (has(f.threadId())) fields.add("threadId");
        if (has(f.idemKey())) fields.add("idemKey");
        if (f.from() != null) fields.add("from");
        if (f.to() != null) fields.add("to");
        fields.add("limit=" + (f.limit() == null ? ApprovalAdminAudit.DEFAULT_AUDIT_LIMIT : f.limit()));
        fields.add("offset=" + (f.offset() == null ? 0 : f.offset()));
        return String.join(",", fields);
    }

    private static boolean has(String value) {
        return value != null && !value.isBlank();
    }

    private static Map<String, Object> auditRowToMap(ApprovalAdminAudit.AuditRow row) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("auditId", row.auditId());
        item.put("actor", row.actor());
        item.put("action", row.action());
        item.put("threadId", row.threadId());
        item.put("idemKey", row.idemKey());
        item.put("outcome", row.outcome());
        item.put("detail", row.detail());
        item.put("createdAt", row.createdAt().toString());
        return item;
    }

    private String requireAdmin(String userId, String timestamp, String signature, String kid,
                                String action, String threadId, String idemKey) {
        String owner;
        try {
            owner = IdentityHeaders.of(userId, timestamp, signature, kid).resolve(identity);
        } catch (ForbiddenException e) {
            if (audit != null) {
                audit.record("unknown", action, threadId, idemKey, "DENIED", "身份解析失败");
            }
            throw e;
        }
        List<String> admins = props.getAdminUsers();
        if (admins == null || admins.isEmpty() || !admins.contains(owner)) {
            if (audit != null) {
                audit.record(owner, action, threadId, idemKey, "DENIED", "不在管理员白名单内");
            }
            throw new ForbiddenException("无权访问审批管理接口");
        }
        return owner;
    }

    private static void putAuditId(Map<String, Object> out, String auditId) {
        if (auditId != null) {
            out.put("auditId", auditId);
        }
    }
}
