package com.example.sdlc.workspace;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 写向守卫：越界、提权文件、凭据三类拒绝。
 */
class SandboxPathGuardTest {

    @TempDir
    Path worktree;

    SandboxPathGuard guard;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(worktree.resolve("src/main/java"));
        Files.writeString(worktree.resolve("src/main/java/App.java"), "class App {}\n");
        guard = new SandboxPathGuard(worktree, null);
    }

    @Test
    void 正常源码路径放行() {
        assertThatCode(() -> guard.resolveForWrite("src/main/java/New.java")).doesNotThrowAnyException();
        assertThatCode(() -> guard.resolveForWrite("README.md")).doesNotThrowAnyException();
        assertThatCode(() -> guard.resolveForWrite("src/main/resources/application.yml")).doesNotThrowAnyException();
    }

    @Test
    void 路径穿越被拒绝() {
        assertThatThrownBy(() -> guard.resolveForWrite("../outside.txt"))
                .isInstanceOf(WorkspaceException.class);
        assertThatThrownBy(() -> guard.resolveForWrite("src/../../escape.java"))
                .isInstanceOf(WorkspaceException.class);
        assertThatThrownBy(() -> guard.resolveForWrite("C:/Windows/system.ini"))
                .isInstanceOf(WorkspaceException.class);
        assertThatThrownBy(() -> guard.resolveForWrite("/etc/passwd"))
                .isInstanceOf(WorkspaceException.class);
    }

    @Test
    void git内部路径被拒绝() {
        assertThatThrownBy(() -> guard.resolveForWrite(".git"))
                .isInstanceOf(WorkspaceException.class);
        assertThatThrownBy(() -> guard.resolveForWrite(".git/config"))
                .isInstanceOf(WorkspaceException.class);
        assertThatThrownBy(() -> guard.resolveForWrite(".git/hooks/pre-commit"))
                .isInstanceOf(WorkspaceException.class);
    }

    @Test
    void CI配置被拒绝() {
        assertThatThrownBy(() -> guard.resolveForWrite(".github/workflows/ci.yml"))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("禁止写入该目录");
        assertThatThrownBy(() -> guard.resolveForWrite("Jenkinsfile"))
                .isInstanceOf(WorkspaceException.class);
        assertThatThrownBy(() -> guard.resolveForWrite(".gitlab-ci.yml"))
                .isInstanceOf(WorkspaceException.class);
    }

    @Test
    void 依赖与容器文件被拒绝() {
        assertThatThrownBy(() -> guard.resolveForWrite("pom.xml"))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("禁止写入该文件");
        assertThatThrownBy(() -> guard.resolveForWrite("package.json"))
                .isInstanceOf(WorkspaceException.class);
        assertThatThrownBy(() -> guard.resolveForWrite("Dockerfile"))
                .isInstanceOf(WorkspaceException.class);
    }

    @Test
    void 密钥文件被拒绝() {
        assertThatThrownBy(() -> guard.resolveForWrite("server.key"))
                .isInstanceOf(WorkspaceException.class);
        assertThatThrownBy(() -> guard.resolveForWrite("cert.pem"))
                .isInstanceOf(WorkspaceException.class);
        assertThatThrownBy(() -> guard.resolveForWrite(".env"))
                .isInstanceOf(WorkspaceException.class);
    }

    @Test
    void 非白名单扩展名被拒绝() {
        assertThatThrownBy(() -> guard.resolveForWrite("run.sh"))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("不允许写入该类型文件");
        assertThatThrownBy(() -> guard.resolveForWrite("app.exe"))
                .isInstanceOf(WorkspaceException.class);
        assertThatThrownBy(() -> guard.resolveForWrite("Makefile"))
                .isInstanceOf(WorkspaceException.class);
    }

    @Test
    void 内容里的明文密钥被拒绝() {
        assertThatThrownBy(() -> guard.validateContent("Config.java",
                "String key = \"sk-abcdefghijklmnopqrstuvwxyz123456\";"))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("疑似包含凭据");

        assertThatThrownBy(() -> guard.validateContent("cert.java",
                "-----BEGIN RSA PRIVATE KEY-----"))
                .isInstanceOf(WorkspaceException.class);

        assertThatThrownBy(() -> guard.validateContent("Aws.java",
                "static final String K = \"AKIAIOSFODNN7EXAMPLE\";"))
                .isInstanceOf(WorkspaceException.class);

        assertThatThrownBy(() -> guard.validateContent("App.java",
                "String password = \"supersecretvalue123\";"))
                .isInstanceOf(WorkspaceException.class);
    }

    @Test
    void 正常代码不被凭据规则误伤() {
        assertThatCode(() -> guard.validateContent("App.java",
                "String token = System.getenv(\"GITHUB_TOKEN\");\n"
                        + "if (token == null) throw new IllegalStateException();\n"))
                .doesNotThrowAnyException();

        assertThatCode(() -> guard.validateContent("README.md",
                "配置 API Key 时请设置环境变量，不要写明文。\n"))
                .doesNotThrowAnyException();

        assertThatCode(() -> guard.validateContent("App.java",
                "int skipped = 3; // sk- 开头的字符串才是密钥\n"))
                .doesNotThrowAnyException();
    }
}
