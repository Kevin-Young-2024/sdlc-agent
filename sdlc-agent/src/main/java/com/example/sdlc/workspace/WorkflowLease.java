package com.example.sdlc.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.Optional;

/**
 * 线程级互斥租约：同一个 threadId（或 workspaceId）同一时刻只允许一个请求推进。
 *
 * 为什么必须有：一次审批决策要串起四步——更新检查点、恢复图、写库、发放 token。
 * 这四步没法放进一个事务（图执行不可回滚），于是并发请求或双实例部署下会出现
 * "两边都恢复成功、事后索引被删了"这种沉默的重复推进：看起来 200，实际上预算被扣了两遍。
 * 靠请求内的状态检查挡不住，只能在最前面加一道互斥。
 *
 * 实现选的是**库内 CAS 租约**而不是进程内锁：
 * - 单实例下等价于一把锁；
 * - 多实例下靠数据库主键做仲裁，不需要引入 Redis / ZooKeeper 这类额外依赖；
 * - 进程被 kill 时租约不会被"永久持有"，到点可被抢占。
 *
 * 注意这是一个**弱锁**：它保证不并发，不保证不重复。租约时长必须覆盖最长的图恢复耗时，
 * 否则一个慢请求的租约会被下一个请求抢走，互斥就失效了。默认 5 分钟远大于审批恢复耗时。
 */
@Component
public class WorkflowLease {

    private static final Logger log = LoggerFactory.getLogger(WorkflowLease.class);

    /** 抢租约：行不存在则插入（expires_at 取过去时间，保证后续能正常抢） */
    private static final String INSERT_SQL = """
            INSERT INTO workflow_lease (lease_key, owner, expires_at)
            VALUES (?, ?, ?)
            """;

    /** 抢占：要么从未被持有，要么旧的已过期 */
    private static final String ACQUIRE_SQL = """
            UPDATE workflow_lease
               SET owner = ?, expires_at = ?
             WHERE lease_key = ? AND expires_at <= ?
            """;

    /** 续期/释放都只认自己那一行，避免误改别人的租约 */
    private static final String RENEW_SQL = """
            UPDATE workflow_lease
               SET expires_at = ?
             WHERE lease_key = ? AND owner = ?
            """;

    private static final String RELEASE_SQL =
            "DELETE FROM workflow_lease WHERE lease_key = ? AND owner = ?";

    private static final String HOLDER_SQL =
            "SELECT owner, expires_at FROM workflow_lease WHERE lease_key = ? AND expires_at > ?";

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final Duration defaultTtl;

    @org.springframework.beans.factory.annotation.Autowired
    public WorkflowLease(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, Clock.systemUTC(), Duration.ofMinutes(5));
    }

    /** 供测试注入固定时钟与短租约 */
    WorkflowLease(JdbcTemplate jdbcTemplate, Clock clock, Duration defaultTtl) {
        this.jdbcTemplate = jdbcTemplate;
        this.clock = clock;
        this.defaultTtl = defaultTtl;
    }

    /**
     * 尝试抢占租约，成功返回持有者凭证。
     *
     * @param key   租约键，约定为 {@code approval:<threadId>} 或 {@code workspace:<id>}
     * @param owner 当前请求的身份，同时作为持有者标识
     * @return 抢到返回凭证；已被别人持有返回 empty（调用方应回 409，而不是 500）
     */
    public Optional<Handle> tryAcquire(String key, String owner) {
        return tryAcquire(key, owner, defaultTtl);
    }

    public Optional<Handle> tryAcquire(String key, String owner, Duration ttl) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("租约键不能为空");
        }
        if (owner == null || owner.isBlank()) {
            throw new IllegalArgumentException("租约持有者不能为空");
        }
        Instant now = clock.instant();
        Instant expiresAt = now.plus(ttl);

        int updated = jdbcTemplate.update(ACQUIRE_SQL,
                owner, Timestamp.from(expiresAt), key, Timestamp.from(now));
        if (updated == 0) {
            try {
                // 行不存在时插入；并发插入由主键仲裁，冲突说明别人刚抢到
                jdbcTemplate.update(INSERT_SQL, key, owner, Timestamp.from(expiresAt));
                updated = 1;
            } catch (org.springframework.dao.DataAccessException e) {
                // 插入冲突不是错误，是"别人抢先了"，交给下面统一返回 empty
                log.debug("租约 {} 插入冲突，视为已被占用", key);
            }
        }
        if (updated == 0) {
            log.info("租约 {} 已被占用，拒绝并发推进", key);
            return Optional.empty();
        }
        return Optional.of(new Handle(key, owner, ttl));
    }

    /** 续期。返回 false 表示租约已失效（被别人抢走），调用方应立即停止推进 */
    public boolean renew(Handle handle) {
        int updated = jdbcTemplate.update(RENEW_SQL,
                Timestamp.from(clock.instant().plus(handle.ttl())),
                handle.key(), handle.owner());
        return updated > 0;
    }

    /** 释放。重复释放无害 */
    public void release(Handle handle) {
        if (handle == null) {
            return;
        }
        jdbcTemplate.update(RELEASE_SQL, handle.key(), handle.owner());
    }

    /** 当前持有着是谁（诊断用，不用于判断是否可用） */
    public Optional<String> holder(String key) {
        return jdbcTemplate.query(HOLDER_SQL,
                (rs, rowNum) -> rs.getString("owner"),
                key, Timestamp.from(clock.instant())).stream().findFirst();
    }

    /** 租约凭证。带上 ttl 是为了续期与原租约保持一致 */
    public record Handle(String key, String owner, Duration ttl) {
    }
}
