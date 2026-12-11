package com.example.sdlc.graph;

import com.example.sdlc.workspace.WriteProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 回收僵尸审批断点。
 *
 * 断点落库解决了"重启能恢复"，但也带来一个新问题：**没人处理的断点永远不会消失**。
 * 进程被 kill、审批人离职、需求作废——这些记录会一直占着 approval_thread、
 * 对应沙箱目录和归属绑定。原先只在启动时扫一次，长跑实例（几个月不重启）等于从不清理。
 *
 * 这里把它抽成独立的清扫器，由 {@code @Scheduled} 周期驱动：
 * 1. 删掉超过审批有效期的 pending 记录（审批 token 也早过期了，留着没有意义）；
 * 2. 同步释放内存里的归属绑定，否则 fail-closed 下会留下"绑了但查不到"的残留。
 *
 * 清理失败只记日志：一个脏记录不该让整个清扫永久停摆。
 */
@Component
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class ApprovalSweeper {

    private static final Logger log = LoggerFactory.getLogger(ApprovalSweeper.class);

    /** 审批有效期缺失或配成 0 时的兜底，与 ManagedWorkspace 发放 token 的口径保持一致 */
    static final Duration FALLBACK_TTL = Duration.ofMinutes(30);

    private final ApprovalThreadRepository repository;
    private final ApprovalOwnership ownership;
    private final ApprovalDecisionStore decisionStore;
    private final WriteProperties props;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public ApprovalSweeper(ApprovalThreadRepository repository,
                           ApprovalOwnership ownership,
                           ApprovalDecisionStore decisionStore,
                           WriteProperties props) {
        this(repository, ownership, decisionStore, props, Clock.systemUTC());
    }

    /** 供测试注入固定时钟，避免依赖真实时间流逝 */
    ApprovalSweeper(ApprovalThreadRepository repository, ApprovalOwnership ownership,
                    ApprovalDecisionStore decisionStore, WriteProperties props, Clock clock) {
        this.repository = repository;
        this.ownership = ownership;
        this.decisionStore = decisionStore;
        this.props = props;
        this.clock = clock;
    }

    /** 旧测试构造器：不关心幂等记录清理时传 null 即可 */
    ApprovalSweeper(ApprovalThreadRepository repository, ApprovalOwnership ownership,
                    WriteProperties props, Clock clock) {
        this(repository, ownership, null, props, clock);
    }

    @Scheduled(
            fixedDelayString = "${app.agent.write.approval-sweep-interval-ms:300000}",
            initialDelayString = "${app.agent.write.approval-sweep-initial-delay-ms:60000}")
    public void sweep() {
        try {
            sweepNow();
        } catch (RuntimeException e) {
            log.warn("僵尸审批清理失败，下一轮重试", e);
        }
    }

    /**
     * 执行一轮清理，返回清掉的条数。
     *
     * 必须在删库之前先取出待删列表：删完就查不到 threadId 了，
     * 归属绑定会永久残留（内存态，重启才能清）。
     */
    int sweepNow() {
        // 幂等记录的清理不能挂在"有待审批过期记录"分支里：
        // 没有僵尸断点时，过期的决策记录同样会无限堆积。
        sweepDecisions();
        Duration ttl = ttl();
        Instant cutoff = clock.instant().minus(ttl);

        List<String> expired = repository.findCreatedBefore(cutoff).stream()
                .map(ApprovalThreadRepository.PendingApproval::threadId)
                .toList();
        if (expired.isEmpty()) {
            return 0;
        }

        int deleted = repository.deleteOlderThan(cutoff);
        expired.forEach(ownership::release);

        log.info("回收僵尸审批断点 {} 个（超过有效期 {}）", deleted, ttl);
        return deleted;
    }

    /**
     * 幂等记录单独按自己的保留期清理：它比待审批记录活得久一点，
     * 才能在客户端重试时返回首次结果。过期后 token 也早已失效，留着没有意义。
     */
    private void sweepDecisions() {
        if (decisionStore == null) {
            return;
        }
        int minutes = props.getDecisionRetentionMinutes();
        Duration retention = minutes > 0 ? Duration.ofMinutes(minutes) : FALLBACK_TTL;
        int removed = decisionStore.deleteOlderThan(clock.instant().minus(retention));
        if (removed > 0) {
            log.info("回收过期审批决策幂等记录 {} 条", removed);
        }
    }

    Duration ttl() {
        int minutes = props.getGit().getApprovalTtlMinutes();
        return minutes <= 0 ? FALLBACK_TTL : Duration.ofMinutes(minutes);
    }
}
