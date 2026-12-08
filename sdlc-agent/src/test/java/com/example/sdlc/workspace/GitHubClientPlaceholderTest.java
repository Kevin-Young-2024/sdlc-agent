package com.example.sdlc.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P4 配置模板里的假 token 不能被当成已配置。
 * 否则 configured() 会返回 true，进而拿假凭证打 /user 拿到 401，报出误导性错误。
 */
class GitHubClientPlaceholderTest {

    @TempDir
    Path tempDir;

    private GitHubClient client(String tokenEnv) {
        WriteProperties props = new WriteProperties();
        props.setEnabled(true);
        props.getGit().setTokenEnv(tokenEnv);
        props.getGit().setGithubRepo("sdlc-agent");
        return new GitHubClient(props, JsonMapper.builder().build(), tempDir.toString());
    }

    @Test
    void 常见占位写法都被识别() {
        String[] placeholders = {
                null, "", "   ", "REPLACE_ME", "replace_me", "replace-me",
                "your-token", "YOUR_GITHUB_TOKEN", "changeme", "xxx", "placeholder",
                "todo", "<your token>", "${GITHUB_TOKEN}", "ghp_xxx", "github_pat_xxx",
                "ghp_example"
        };
        for (String p : placeholders) {
            assertThat(GitHubClient.isPlaceholderToken(p))
                    .as("占位符应被识别: [%s]", p)
                    .isTrue();
        }
    }

    @Test
    void 真实token不会被误判为占位符() {
        assertThat(GitHubClient.isPlaceholderToken("ghp_abc123def456ghi789jkl012mno345pqr678")).isFalse();
        assertThat(GitHubClient.isPlaceholderToken("github_pat_11ABCDEFG0abcdefghijkl_KLMNOPQRSTUVWXYZ0123456789")).isFalse();
    }

    @Test
    void token未设置时视为未配置且不发起网络请求() {
        // 指向一个必然不存在的变量名，避免依赖宿主环境
        GitHubClient c = client("SDLC_TEST_NO_SUCH_GITHUB_TOKEN_VAR");

        assertThat(c.usableToken()).isNull();
        assertThat(c.configured()).isFalse();
    }

    @Test
    void 未就绪时快速失败且报错可操作不发起网络请求() {
        GitHubClient c = client("SDLC_TEST_NO_SUCH_GITHUB_TOKEN_VAR");

        assertThatThrownBy(() -> c.createPullRequest("ai/test", "main", "t", "b"))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("github-repo");
    }
}
