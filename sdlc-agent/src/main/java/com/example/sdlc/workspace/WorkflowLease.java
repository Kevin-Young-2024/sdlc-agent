package com.example.sdlc.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
 * 两点容易被忽略的加固：
 * 1. 每次获取都生成 {@code fence_token}，续期/释放只认这个 token。只认 owner 是不够的：
 *    同一用户重试时 owner 相同，旧请求的迟续期会去延长新请求的租约，互斥就静默失效了。
 * 2. 长流程（图恢复、git commit）由 {@link LeaseSession} 自动心跳续期，
 *    否则一次慢恢复超过 TTL 后，后一个请求就能进来推进同一个线程。
 *
 * 这仍然是**弱锁**：保证不并发，不保证不重复。心跳丢失时调用方可以
 * {@link LeaseSession#ensureHeld()} 主动停止，但已经提交给图的动作无法回滚。
 */
@Component
public class WorkflowLease {

    private static final Logger log = LoggerFactory.getLogger(WorkflowLease.class);

    /** 抢租约：行不存在则插入（expires_at 取过去时间，保证后续能正常抢） */
    private static final String INSERT_SQL = """
            INSERT INTO workflow_lease (lease_key, owner, expires_at, fence_token)
            VALUES (?, ?, ?, ?)
            """;

    /** 抢占：要么从未被持有，要么旧的已过期 */
    private static final String ACQUIRE_SQL = """
            UPDATE workflow_lease
               SET owner = ?, expires_at = ?, fence_token = ?
             WHERE lease_key = ? AND expires_at <= ?
            """;

    /**
     * 续期：必须同时满足「token 一致」和「尚未过期」。
     * 少了过期条件，一张已被抢走的租约仍可能被旧持有者续上（同 owner 时尤其隐蔽）。
     */
    private static final String RENEW_SQL = """
            UPDATE workflow_lease
               SET expires_at = ?
             WHERE lease_key = ? AND fence_token = ? AND expires_at > ?
            """;

    /** 释放：凭 token 删除，迟到的释放不会碰到新持有者 */
    private static final String RELEASE_SQL =
            "DELETE FROM workflow_lease WHERE lease_key = ? AND fence_token = ?";

    private static final String HOLDER_SQL =
            "SELECT owner, expires_at FROM workflow_lease WHERE lease_key = ? AND expires_at > ?";

    private static final String EXPIRES_SQL =
            "SELECT expires_at FROM workflow_lease WHERE lease_key = ?";

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final Duration defaultTtl;

    @Autowired
    public WorkflowLease(JdbcTemplate jdbcTemplate) {
        this(jdbcTemplate, Clock.systemUTC(), LeaseConflictException.defaultTtl());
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
        String token = UUID.randomUUID().toString().replace("-", "");

        int updated = jdbcTemplate.update(ACQUIRE_SQL,
                owner, Timestamp.from(expiresAt), token, key, Timestamp.from(now));
        if (updated == 0) {
            try {
                // 行不存在时插入；并发插入由主键仲裁，冲突说明别人刚抢到
                jdbcTemplate.update(INSERT_SQL, key, owner, Timestamp.from(expiresAt), token);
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
        return Optional.of(new Handle(key, owner, ttl, token));
    }

    /** 续期。返回 false 表示租约已失效（被别人抢走或已过期），调用方应立即停止推进 */
    public boolean renew(Handle handle) {
        if (handle == null || handle.token() == null || handle.token().isBlank()) {
            return false;
        }
        Instant now = clock.instant();
        int updated = jdbcTemplate.update(RENEW_SQL,
                Timestamp.from(now.plus(handle.ttl())),
                handle.key(), handle.token(), Timestamp.from(now));
        return updated > 0;
    }

    /** 释放。重复释放无害；token 不匹配时不会删掉别人的租约 */
    public void release(Handle handle) {
        if (handle == null || handle.token() == null || handle.token().isBlank()) {
            return;
        }
        jdbcTemplate.update(RELEASE_SQL, handle.key(), handle.token());
    }

    /** 当前持有着是谁（诊断用，不用于判断是否可用） */
    public Optional<String> holder(String key) {
        return jdbcTemplate.query(HOLDER_SQL,
                (rs, rowNum) -> rs.getString("owner"),
                key, Timestamp.from(clock.instant())).stream().findFirst();
    }

    /** 当前到期时间（诊断/测试用） */
    public Optional<Instant> expiresAt(String key) {
        return jdbcTemplate.query(EXPIRES_SQL,
                (rs, rowNum) -> rs.getTimestamp("expires_at").toInstant(), key)
                .stream().findFirst();
    }

    /**
     * 给已抢到的租约挂上心跳。调用方必须用 try-with-resources 包住整段临界区，
     * 并在不可逆动作前调用 {@link LeaseSession#ensureHeld()}。
     */
    public LeaseSession heartbeat(Handle handle) {
        return new LeaseSession(this, handle, heartbeatInterval(handle.ttl()));
    }

    /** 心跳间隔取 TTL 的 1/3：至少能容忍连续两次调度延迟而不丢租约 */
    static Duration heartbeatInterval(Duration ttl) {
        Duration interval = ttl.dividedBy(3);
        return interval.isZero() ? Duration.ofMillis(1) : interval;
    }

    /** 租约凭证。token 是每次获取唯一的 fencing 值 */
    public record Handle(String key, String owner, Duration ttl, String token) {
        /** 兼容旧调用点：没有 token 的凭证不能续期也不能释放 */
        public Handle(String key, String owner, Duration ttl) {
            this(key, owner, ttl, "");
        }
    }

    /** 临界区内的自动续期会话。close() 会停止心跳并释放租约 */
    public static final class LeaseSession implements AutoCloseable {

        private final WorkflowLease lease;
        private final Handle handle;
        private final ScheduledExecutorService scheduler;
        private final AtomicBoolean lost = new AtomicBoolean();

        private LeaseSession(WorkflowLease lease, Handle handle, Duration interval) {
            this.lease = lease;
            this.handle = handle;
            this.scheduler = Executors.newSingleThreadScheduledExecutor(heartbeatThreadFactory());
            long millis = Math.max(1L, interval.toMillis());
            scheduler.scheduleAtFixedRate(this::tick, millis, millis, TimeUnit.MILLISECONDS);
        }

        /** 测试用空实现：不续期、不释放，也不持有线程 */
        public static LeaseSession noop() {
            return new LeaseSession(null, null, (Void) null);
        }

        private LeaseSession(WorkflowLease lease, Handle handle, Void unused) {
            this.lease = null;
            this.handle = handle;
            this.scheduler = null;
        }

        private void tick() {
            if (lost.get()) {
                return;
            }
            try {
                if (!lease.renew(handle)) {
                    lost.set(true);
                    log.error("租约 {} 心跳续期失败：已过期或被其他实例抢占，停止续期", handle.key());
                }
            } catch (RuntimeException e) {
                lost.set(true);
                log.error("租约 {} 心跳续期异常，停止续期", handle.key(), e);
            }
        }

        /** 不可逆动作之前调用：租约已丢就立刻停手，不再写检查点/发 token */
        public void ensureHeld() {
            if (scheduler == null || handle == null) {
                return; // noop：测试替身，没有真实租约可校验
            }
            if (isLost()) {
                throw new LeaseConflictException(
                        "租约 " + handle.key() + " 在推进期间失效，已停止操作，请重试");
            }
        }

        public boolean isLost() {
            return lost.get();
        }

        public Handle handle() {
            return handle;
        }

        @Override
        public void close() {
            if (scheduler != null) {
                scheduler.shutdownNow();
                lease.release(handle);
            }
        }

        private static ThreadFactory heartbeatThreadFactory() {
            return runnable -> {
                Thread t = new Thread(runnable, "lease-heartbeat");
                t.setDaemon(true);
                return t;
            };
        }
    }
}
