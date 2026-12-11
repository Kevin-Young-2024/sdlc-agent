package com.example.sdlc.graph;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 审批决策的幂等记录。
 *
 * 图的恢复不可回滚，所以"客户端超时后重试"不能真的再跑一遍：那会签发第二个 token、
 * 扣两遍预算。这里在跑图之前先占位（IN_PROGRESS），跑完把完整响应落库（DONE）。
 * 同一个 (threadId, 幂等键) 重放时直接返回首次响应，包括首次签发的 token。
 *
 * 之所以要区分 IN_PROGRESS：进程在恢复途中被 kill 时，占位记录还在。
 * 如果把它当成"没有决策"，重试会二次恢复；宁可让客户端收到 409 等管理员清理。
 */
@Repository
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class ApprovalDecisionStore {

    private static final Logger log = LoggerFactory.getLogger(ApprovalDecisionStore.class);

    public static final String IDEMPOTENCY_HEADER = "X-Idempotency-Key";

    private static final String INSERT_SQL = """
            INSERT INTO approval_decision
                (thread_id, idem_key, owner, decision, payload_hash, status, created_at)
            VALUES (?, ?, ?, ?, ?, 'IN_PROGRESS', ?)
            """;
    private static final String FIND_SQL = """
            SELECT * FROM approval_decision WHERE thread_id = ? AND idem_key = ?
            """;
    private static final String FIND_ANY_SQL = """
            SELECT * FROM approval_decision WHERE thread_id = ?
            ORDER BY created_at DESC FETCH FIRST 1 ROW ONLY
            """;
    private static final String COMPLETE_SQL = """
            UPDATE approval_decision
               SET status = 'DONE', response_json = ?, completed_at = ?
             WHERE thread_id = ? AND idem_key = ? AND status = 'IN_PROGRESS'
            """;
    private static final String ABANDON_SQL = """
            DELETE FROM approval_decision
             WHERE thread_id = ? AND idem_key = ? AND status = 'IN_PROGRESS'
            """;
    private static final String DELETE_EXPIRED_SQL =
            "DELETE FROM approval_decision WHERE created_at < ?";

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;
    private final TransactionTemplate writeTx;
    private final DecisionTokenCipher cipher;

    /** 测试构造器：不加密，仅验证 SQL 语义 */
    public ApprovalDecisionStore(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this(jdbcTemplate, jsonMapper,
                jdbcTemplate == null || jdbcTemplate.getDataSource() == null
                        ? null : new DataSourceTransactionManager(jdbcTemplate.getDataSource()),
                DecisionTokenCipher.noop());
    }

    /** 测试构造器：注入固定加密器验证密文落库 */
    ApprovalDecisionStore(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper, DecisionTokenCipher cipher) {
        this(jdbcTemplate, jsonMapper,
                jdbcTemplate == null || jdbcTemplate.getDataSource() == null
                        ? null : new DataSourceTransactionManager(jdbcTemplate.getDataSource()),
                cipher);
    }

    @Autowired
    public ApprovalDecisionStore(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper,
                                 PlatformTransactionManager txManager, DecisionTokenCipher cipher) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
        this.cipher = cipher == null ? DecisionTokenCipher.noop() : cipher;
        // 图恢复过程里 H2Saver 也会碰数据库连接，不能让决策记录跟着别人的事务回滚。
        // 所有写操作强制 REQUIRES_NEW，确保响应在方法返回前已经落盘。
        this.writeTx = txManager == null ? null : new TransactionTemplate(txManager);
        if (this.writeTx != null) {
            this.writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
    }

    private <T> T inWriteTx(Supplier<T> action) {
        return writeTx == null ? action.get() : writeTx.execute(status -> action.get());
    }

    /** 幂等键缺省用 threadId：一个线程本来就只允许一次决策 */
    public static String normalizeKey(String threadId, String supplied) {
        return supplied == null || supplied.isBlank() ? threadId : supplied.trim();
    }

    /** 决策内容的指纹。幂等键相同但内容变了，必须拒绝而不是静默返回旧结果 */
    public static String payloadHash(String decision, String note) {
        String value = (decision == null ? "" : decision.trim().toLowerCase(Locale.ROOT))
                + "\n" + (note == null ? "" : note);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 SHA-256 实现", e);
        }
    }

    /** 占位。返回 false 表示同一把键已被占用，调用方应按重放处理 */
    public boolean reserve(String threadId, String idemKey, String owner,
                           String decision, String payloadHash, Instant now) {
        return inWriteTx(() -> {
            try {
                jdbcTemplate.update(INSERT_SQL, threadId, idemKey, owner, decision,
                        payloadHash, Timestamp.from(now));
                return true;
            } catch (DuplicateKeyException e) {
                log.info("决策幂等键冲突 thread={} key={}", threadId, idemKey);
                return false;
            }
        });
    }

    /** 跑图成功后写回完整响应（含 approvalToken，落库前加密） */
    public void complete(String threadId, String idemKey, Map<String, Object> response, Instant now) {
        inWriteTx(() -> {
            int updated = jdbcTemplate.update(COMPLETE_SQL,
                    cipher.seal(jsonMapper.writeValueAsString(response)), Timestamp.from(now),
                    threadId, idemKey);
            if (updated == 0) {
                throw new IllegalStateException("决策记录已完成或被清理，无法写回响应: " + threadId);
            }
            return null;
        });
    }

    /** 仅在还没开始改图状态时撤销占位，让客户端可以安全重试 */
    public void abandon(String threadId, String idemKey) {
        inWriteTx(() -> {
            jdbcTemplate.update(ABANDON_SQL, threadId, idemKey);
            return null;
        });
    }

    public Optional<DecisionRecord> find(String threadId, String idemKey) {
        return read(FIND_SQL, threadId, idemKey);
    }

    /** 该线程是否已有决策（用于拒绝"换个幂等键再决策一次"） */
    public Optional<DecisionRecord> findAnyForThread(String threadId) {
        return read(FIND_ANY_SQL, threadId);
    }

    public int deleteOlderThan(Instant cutoff) {
        return inWriteTx(() -> jdbcTemplate.update(DELETE_EXPIRED_SQL, Timestamp.from(cutoff)));
    }

    private Optional<DecisionRecord> read(String sql, Object... args) {
        return jdbcTemplate.query(sql, (rs, rowNum) -> new DecisionRecord(
                rs.getString("thread_id"),
                rs.getString("idem_key"),
                rs.getString("owner"),
                rs.getString("decision"),
                rs.getString("payload_hash"),
                rs.getString("status"),
                readResponse(rs.getString("response_json")),
                rs.getTimestamp("created_at").toInstant()), args).stream().findFirst();
    }

    private Map<String, Object> readResponse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readValue(cipher.open(json), Map.class);
        } catch (RuntimeException e) {
            throw new IllegalStateException("审批决策响应反序列化失败", e);
        }
    }

    /** 决策记录 */
    public record DecisionRecord(String threadId, String idemKey, String owner,
                                 String decision, String payloadHash, String status,
                                 Map<String, Object> response, Instant createdAt) {

        public boolean done() {
            return "DONE".equals(status) && response != null;
        }
    }
}
