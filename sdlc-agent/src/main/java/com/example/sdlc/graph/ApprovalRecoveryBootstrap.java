package com.example.sdlc.graph;

import com.example.sdlc.workspace.WriteProperties;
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
 * 同时清理超过审批有效期仍未决策的僵尸记录（进程被杀、没人处理）。
 */
@Component
@Order(20)
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class ApprovalRecoveryBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ApprovalRecoveryBootstrap.class);

    private final ApprovalThreadRepository repository;
    private final ApprovalOwnership ownership;
    private final WriteProperties props;

    public ApprovalRecoveryBootstrap(ApprovalThreadRepository repository,
                                     ApprovalOwnership ownership,
                                     WriteProperties props) {
        this.repository = repository;
        this.ownership = ownership;
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            Duration ttl = props.getGit().getApprovalTtlMinutes() == 0
                    ? Duration.ofMinutes(30)
                    : Duration.ofMinutes(props.getGit().getApprovalTtlMinutes());
            Instant now = Instant.now();

            int stale = repository.deleteOlderThan(now.minus(ttl));
            if (stale > 0) {
                log.info("清理超过审批有效期({})的僵尸断点 {} 个", ttl, stale);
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
