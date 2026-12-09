package com.example.sdlc.workspace;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.HashSet;
import java.util.Set;

/**
 * 让沙箱注册表知道"哪些沙箱还在等审批"。
 *
 * 为什么单独一个配置类：{@link WorkspaceRegistry} 在 workspace 包里，
 * 待审批断点在 graph 包里。直接注入 {@code ApprovalThreadRepository} 会形成
 * workspace ⇄ graph 的循环依赖；这里只查一张表的一列，用不到的卡片（比如审批
 * 功能关掉时）也自然退化成"没有待审批"。
 *
 * 查询失败不抛异常：孤儿清理是后台整理动作，DB 抖一下不该让应用起不来。
 */
@Configuration
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class WorkspaceGovernanceConfig {

    /**
     * 提供给注册表的"待审批沙箱 id 集合"。
     *
     * 用 ObjectProvider 而不是直接注入 DataSource：
     * 注册表是 {@code @PostConstruct} 里就要用到的，DB 必须在这一刻就能连上；
     * 如果 DataSource 还没就绪，宁可返回空集（本轮不清）也不要阻塞启动。
     */
    @Bean
    public java.util.function.Supplier<Set<String>> pendingWorkspaceIds(
            ObjectProvider<JdbcTemplate> jdbcProvider) {
        return () -> {
            JdbcTemplate jdbc = jdbcProvider.getIfAvailable();
            if (jdbc == null) {
                return Set.of();
            }
            return new HashSet<>(jdbc.query(
                    "SELECT workspace_id FROM approval_thread WHERE workspace_id IS NOT NULL",
                    (rs, rowNum) -> rs.getString(1)));
        };
    }

    @Bean
    public WorkspaceRegistry workspaceRegistry(WriteProperties props,
                                               @Value("${app.repository.root:${user.dir}}") String repositoryRoot,
                                               ObjectProvider<java.util.function.Supplier<Set<String>>> pendingProvider) {
        return new WorkspaceRegistry(props, repositoryRoot, pendingProvider.getIfAvailable());
    }
}
