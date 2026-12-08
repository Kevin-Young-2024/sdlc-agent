package com.example.sdlc.requirement;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 访谈会话的存活策略。
 *
 * 会话与归属映射都在内存里，不淘汰会一直增长。按状态分档：
 * 访谈中/回炉中的会话是"还在用"，超时短一些；
 * 已通过（PASSED）的会话后续还要被设计/编码阶段消费，给更长的宽限；
 * 转人工（ESCALATED）的会话不再推进，但可能有人来查看结论，留中等时长。
 */
@Component
@ConfigurationProperties(prefix = "app.session")
public class SessionProperties {

    /** 是否启用定时清理。关闭后过期会话只在被访问时惰性判定 */
    private boolean evictionEnabled = true;

    /** 清理任务执行间隔 */
    private Duration cleanupInterval = Duration.ofMinutes(5);

    /** 访谈中 / 回炉中会话的空闲上限 */
    private Duration interviewingTtl = Duration.ofHours(2);

    /** 已通过需求门、等待进入设计或编码的会话 */
    private Duration passedTtl = Duration.ofHours(24);

    /** 转人工处理的会话 */
    private Duration escalatedTtl = Duration.ofHours(12);

    /** 单次清理最多处理多少条，避免长时间持锁 */
    private int batchSize = 500;

    public boolean isEvictionEnabled() {
        return evictionEnabled;
    }

    public void setEvictionEnabled(boolean evictionEnabled) {
        this.evictionEnabled = evictionEnabled;
    }

    public Duration getCleanupInterval() {
        return cleanupInterval;
    }

    public void setCleanupInterval(Duration cleanupInterval) {
        this.cleanupInterval = cleanupInterval;
    }

    public Duration getInterviewingTtl() {
        return interviewingTtl;
    }

    public void setInterviewingTtl(Duration interviewingTtl) {
        this.interviewingTtl = interviewingTtl;
    }

    public Duration getPassedTtl() {
        return passedTtl;
    }

    public void setPassedTtl(Duration passedTtl) {
        this.passedTtl = passedTtl;
    }

    public Duration getEscalatedTtl() {
        return escalatedTtl;
    }

    public void setEscalatedTtl(Duration escalatedTtl) {
        this.escalatedTtl = escalatedTtl;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }
}
