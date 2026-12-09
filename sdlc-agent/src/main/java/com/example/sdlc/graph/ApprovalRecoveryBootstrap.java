package com.example.sdlc.graph;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * 启动时恢复待审批线程的归属绑定。
 *
 * 检查点与挂起索引都已落库，但 {@link ApprovalOwnership} 仍是进程内状态。
 * 不恢复的话，重启后 {@code requireOwner} 会 fail-closed 拒绝所有人——
 * 断点存了却谁也恢复不了，等于白存。
 *
 * 责任边界：这里**只恢复，不清理**。僵尸断点由 {@link ApprovalSweeper} 定时回收，
 * 这样长跑实例与刚启动的实例走同一条清理路径，不会出现"重启才清、不重启就不清"的两套行为。
 */
@Component
@Order(20)
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class ApprovalRecoveryBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ApprovalRecoveryBootstrap.class);

    private final ApprovalThreadRepository repository;
    private final ApprovalOwnership ownership;
    private final ApprovalSweeper sweeper;

    public ApprovalRecoveryBootstrap(ApprovalThreadRepository repository,
                                     ApprovalOwnership ownership,
                                     ApprovalSweeper sweeper) {
        this.repository = repository;
        this.ownership = ownership;
        this.sweeper = sweeper;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            Duration ttl = sweeper.ttl();
            Instant now = Instant.now();

            // 先扫一遍僵尸：被清掉的断点不该再绑回到内存里
            try {
                sweeper.sweepNow();
            } catch (RuntimeException e) {
                log.warn("启动时清理僵尸断点失败，继续恢复流程: {}", e.getMessage());
            }

            int restored = 0;
            for (ApprovalThreadRepository.PendingApproval pending :
                    repository.findCreatedSince(now.minus(ttl))) {
                try {
                    ownership.bind(pending.threadId(), pending.owner());
                    restored++;
                } catch (RuntimeException e) {
                    // 单个线程冲突不该打断其余恢复
                    log.warn("恢复审批线程 {} 的归属失败: {}", pending.threadId(), e.getMessage());
                }
            }
            if (restored > 0) {
                log.info("恢复 {} 个待审批线程的归属绑定", restored);
            }
        } catch (RuntimeException e) {
            log.error("恢复待审批线程失败，本次启动无法继续已挂起的审批", e);
        }
    }
}
