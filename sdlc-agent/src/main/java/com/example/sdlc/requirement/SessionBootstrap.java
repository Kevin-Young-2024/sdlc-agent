package com.example.sdlc.requirement;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 启动时把持久化层里未过期的访谈会话载回内存。
 *
 * 放在 ApplicationRunner 而不是构造器/PostConstruct：此时数据源、
 * schema 初始化、仓储都已完成，恢复失败也不该拦下整个应用启动
 * （宁可丢会话也不能让服务起不来）。
 */
@Component
@Order(10)
public class SessionBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SessionBootstrap.class);

    private final InterviewSessionStore store;

    public SessionBootstrap(InterviewSessionStore store) {
        this.store = store;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            store.restore();
        } catch (RuntimeException e) {
            log.error("恢复持久化会话失败，本次启动以空会话集运行", e);
        }
    }
}
