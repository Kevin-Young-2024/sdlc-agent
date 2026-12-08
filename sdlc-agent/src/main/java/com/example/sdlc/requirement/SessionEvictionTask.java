package com.example.sdlc.requirement;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 定时淘汰超时访谈会话。
 *
 * 没有引入调度框架，用 Spring 自带的 {@code @Scheduled}；间隔取
 * {@code app.session.cleanup-interval}。清理任务本身不抛异常，
 * 单次失败不能让后续调度被取消。
 */
@Component
public class SessionEvictionTask {

    private static final Logger log = LoggerFactory.getLogger(SessionEvictionTask.class);

    private final InterviewSessionStore store;
    private final SessionProperties props;

    public SessionEvictionTask(InterviewSessionStore store, SessionProperties props) {
        this.store = store;
        this.props = props;
    }

    @Scheduled(
            fixedDelayString = "${app.session.cleanup-interval-ms:300000}",
            initialDelayString = "${app.session.cleanup-initial-delay-ms:60000}")
    public void evict() {
        if (!props.isEvictionEnabled()) {
            return;
        }
        try {
            store.evictExpired();
        } catch (RuntimeException e) {
            // 清理失败不影响业务；下一轮会重试
            log.warn("会话过期清理失败", e);
        }
    }
}
