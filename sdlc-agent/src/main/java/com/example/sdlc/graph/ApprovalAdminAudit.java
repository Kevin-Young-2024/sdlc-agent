package com.example.sdlc.graph;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * 审批管理操作审计。
 *
 * 撤销 IN_PROGRESS 是危险动作（等于放开同一幂等键的二次推进），必须能追责；
 * 被拒绝的访问尝试同样记录，用于发现白名单被探测。
 *
 * 写入走 REQUIRES_NEW 独立事务：P12 踩过"响应返回了但写回没落盘"的坑——
 * 审计记录尤其不能依赖外围事务，否则被 kill 时连"谁动过"都查不到。
 * 审计失败只记日志，不让管理操作本身失败（可用性优先），但错误信息必须显式打印。
 */
@Component
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class ApprovalAdminAudit {

    private static final Logger log = LoggerFactory.getLogger(ApprovalAdminAudit.class);

    private static final String INSERT_SQL = """
            INSERT INTO approval_admin_audit
                (audit_id, actor, action, thread_id, idem_key, outcome, detail, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;
    private static final String DELETE_OLD_SQL =
            "DELETE FROM approval_admin_audit WHERE created_at < ?";

    /** 审计要能追责，保留期远长于决策幂等记录；到期由定时任务清理，避免表无界增长 */
    static final java.time.Duration RETENTION = java.time.Duration.ofDays(30);

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate writeTx;

    @Autowired
    public ApprovalAdminAudit(JdbcTemplate jdbcTemplate, PlatformTransactionManager txManager) {
        this(jdbcTemplate, new TransactionTemplate(txManager));
    }

    /** 测试/简化构造：自行按 DataSource 建事务管理器 */
    public ApprovalAdminAudit(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, jdbcTemplate.getDataSource() == null ? null
                : new TransactionTemplate(new DataSourceTransactionManager(jdbcTemplate.getDataSource())));
    }

    private ApprovalAdminAudit(JdbcTemplate jdbcTemplate, TransactionTemplate tx) {
        this.jdbcTemplate = jdbcTemplate;
        this.writeTx = tx;
        if (writeTx != null) {
            writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
    }

    /** @return 审计 id；失败时返回 null，绝不把异常抛给业务 */
    public String record(String actor, String action, String threadId, String idemKey,
                         String outcome, String detail) {
        String auditId = UUID.randomUUID().toString();
        try {
            Runnable insert = () -> jdbcTemplate.update(INSERT_SQL,
                    auditId, safe(actor), action, threadId, idemKey, outcome,
                    truncate(detail), Timestamp.from(Instant.now()));
            if (writeTx != null) {
                writeTx.execute(status -> {
                    insert.run();
                    return null;
                });
            } else {
                insert.run();
            }
            log.info("审批管理审计 actor={} action={} outcome={} thread={} auditId={}",
                    actor, action, outcome, threadId, auditId);
            return auditId;
        } catch (RuntimeException e) {
            log.error("审批管理审计写入失败 actor={} action={} outcome={}: {}",
                    actor, action, outcome, e.getMessage());
            return null;
        }
    }

    /** 周期清理过期审计；与僵尸审批共用同一个调度周期即可 */
    @Scheduled(
            fixedDelayString = "${app.agent.write.approval-sweep-interval-ms:300000}",
            initialDelayString = "${app.agent.write.approval-sweep-initial-delay-ms:60000}")
    public void sweep() {
        try {
            int removed = deleteOlderThan(Instant.now().minus(RETENTION));
            if (removed > 0) {
                log.info("回收过期审批管理审计 {} 条（保留期 {} 天）", removed, RETENTION.toDays());
            }
        } catch (RuntimeException e) {
            log.warn("审计记录清理失败，下一轮重试: {}", e.getMessage());
        }
    }

    /** 同样走独立事务，避免跟外围事务一起被回滚 */
    public int deleteOlderThan(Instant cutoff) {
        if (writeTx == null) {
            return jdbcTemplate.update(DELETE_OLD_SQL, Timestamp.from(cutoff));
        }
        Integer removed = writeTx.execute(status ->
                jdbcTemplate.update(DELETE_OLD_SQL, Timestamp.from(cutoff)));
        return removed == null ? 0 : removed;
    }

    private static String safe(String value) {
        return value == null || value.isBlank() ? "unknown" : value;
    }

    private static String truncate(String value) {
        if (value == null) {
            return null;
        }
        return value.length() <= 500 ? value : value.substring(0, 500);
    }
}
