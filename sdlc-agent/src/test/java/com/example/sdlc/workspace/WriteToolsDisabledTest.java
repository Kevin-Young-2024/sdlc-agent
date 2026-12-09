package com.example.sdlc.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 开关语义：关闭时整条链路不注册，生产环境不暴露任何写入入口。
 */
class WriteToolsDisabledTest {

    @TempDir
    Path repoRoot;

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withUserConfiguration(TestConfig.class)
                .withBean(CodeService.class, () -> org.mockito.Mockito.mock(CodeService.class))
                .withPropertyValues("app.repository.root=" + repoRoot.toString().replace('\\', '/'));
    }

    @Test
    void 默认关闭时沙箱相关bean都不存在() {
        runner()
                .withPropertyValues("app.agent.write.enabled=false")
                .run(ctx -> {
                    assertThat(ctx).doesNotHaveBean(WorkspaceRegistry.class);
                    assertThat(ctx).doesNotHaveBean(DeliveryService.class);
                    assertThat(ctx).doesNotHaveBean(GitHubClient.class);
                    assertThat(ctx).doesNotHaveBean(AgentWriteController.class);
                });
    }

    @Test
    void 未显式配置时等同关闭() {
        runner().run(ctx -> {
            assertThat(ctx).doesNotHaveBean(WorkspaceRegistry.class);
            assertThat(ctx).hasSingleBean(WriteProperties.class);
            assertThat(ctx.getBean(WriteProperties.class).isEnabled()).isFalse();
        });
    }

    @Test
    void 开启后bean正常注册() {
        runner()
                .withPropertyValues(
                        "app.agent.write.enabled=true",
                        "app.agent.write.workspace-dir=" + repoRoot.resolve("ws").toString().replace('\\', '/'))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(WorkspaceRegistry.class);
                    assertThat(ctx).hasSingleBean(DeliveryService.class);
                    assertThat(ctx).hasSingleBean(AgentWriteController.class);
                });
    }

    @Test
    void 沙箱组件都带开关注解() {
        assertThat(WorkspaceRegistry.class.isAnnotationPresent(ConditionalOnProperty.class)).isTrue();
        assertThat(DeliveryService.class.isAnnotationPresent(ConditionalOnProperty.class)).isTrue();
        assertThat(AgentWriteController.class.isAnnotationPresent(ConditionalOnProperty.class)).isTrue();
        assertThat(GitHubClient.class.isAnnotationPresent(ConditionalOnProperty.class)).isTrue();
    }

    @Configuration
    @EnableConfigurationProperties(WriteProperties.class)
    @Import({WorkspaceGovernanceConfig.class, DeliveryService.class, GitHubClient.class,
            AgentWriteController.class})
    static class TestConfig {
        @Bean
        JsonMapper jsonMapper() {
            return JsonMapper.builder().build();
        }

        /** 租约依赖 JdbcTemplate：这里给一个不落库的替身，只关心 bean 装配是否成立 */
        @Bean
        WorkflowLease workflowLease() {
            return org.mockito.Mockito.mock(WorkflowLease.class);
        }
    }
}
