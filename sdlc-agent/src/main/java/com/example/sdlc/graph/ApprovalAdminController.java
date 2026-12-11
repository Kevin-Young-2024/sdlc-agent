package com.example.sdlc.graph;

import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.identity.IdentityHeaders;
import com.example.sdlc.identity.IdentitySignatureVerifier;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.workspace.WriteProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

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
@RequestMapping("/api/admin/approvals/decisions")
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

    public ApprovalAdminController(JdbcTemplate jdbcTemplate, RequestIdentity identity,
                                   WriteProperties props) {
        this.jdbcTemplate = jdbcTemplate;
        this.identity = identity;
        this.props = props;
    }

    @GetMapping
    public Map<String, Object> list(
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
            @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
            @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid) {
        requireAdmin(userId, timestamp, signature, kid);
        List<Map<String, Object>> items = jdbcTemplate.query(LIST_SQL, (rs, n) -> Map.of(
                "threadId", rs.getString("thread_id"),
                "idemKey", rs.getString("idem_key"),
                "owner", rs.getString("owner"),
                "decision", rs.getString("decision"),
                "createdAt", rs.getTimestamp("created_at").toInstant().toString()));
        return Map.of("count", jdbcTemplate.queryForObject(COUNT_SQL, Integer.class), "items", items);
    }

    /**
     * 撤销一条卡住的占位。
     *
     * 仅在调用方确认图已停止后使用：撤销会让同一幂等键可以再次提交决策。
     * 如果图其实还在跑，这里就等于放开了二次推进——所以接口只给显式配置的管理员，
     * 并把风险写进响应，避免误当成"普通重试"。
     */
    @PostMapping("/{threadId}/{idemKey}/abandon")
    public Map<String, Object> abandon(
            @PathVariable String threadId,
            @PathVariable String idemKey,
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
            @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
            @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid) {
        requireAdmin(userId, timestamp, signature, kid);
        int deleted = jdbcTemplate.update(
                "DELETE FROM approval_decision WHERE thread_id = ? AND idem_key = ? AND status = 'IN_PROGRESS'",
                threadId, idemKey);
        if (deleted == 0) {
            throw new IllegalStateException("没有可撤销的 IN_PROGRESS 决策: " + threadId + " / " + idemKey);
        }
        return Map.of("threadId", threadId, "abandoned", true,
                "warning", "已允许该幂等键重试，请确认原流程确已停止");
    }

    private void requireAdmin(String userId, String timestamp, String signature, String kid) {
        String owner = IdentityHeaders.of(userId, timestamp, signature, kid).resolve(identity);
        List<String> admins = props.getAdminUsers();
        if (admins == null || admins.isEmpty() || !admins.contains(owner)) {
            throw new ForbiddenException("无权访问审批管理接口");
        }
    }
}
