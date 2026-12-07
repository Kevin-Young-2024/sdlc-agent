package com.example.sdlc.workspace;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 真 git 仓库的测试基类：每个用例一个独立仓库，避免共享状态。
 */
abstract class GitTestBase {

    @TempDir
    Path tempDir;

    Path repo;
    WriteProperties props;

    private final List<WorkspaceSandbox> createdSandboxes = new ArrayList<>();

    @BeforeEach
    void initRepo() throws IOException, InterruptedException {
        repo = tempDir.resolve("repo");
        Files.createDirectories(repo);

        git("init", "-b", "main");
        git("config", "user.name", "test");
        git("config", "user.email", "test@local");
        git("config", "commit.gpgsign", "false");

        Files.writeString(repo.resolve("README.md"), "# test project\n", StandardCharsets.UTF_8);
        Files.createDirectories(repo.resolve("src/main/java"));
        Files.writeString(repo.resolve("src/main/java/App.java"),
                "public class App {\n    public static void main(String[] a) {}\n}\n", StandardCharsets.UTF_8);
        git("add", ".");
        git("commit", "-m", "init");

        props = new WriteProperties();
        props.setEnabled(true);
        props.setWorkspaceDir(tempDir.resolve("workspaces").toString());
        props.getGit().setBaseBranch("HEAD");
        props.getGit().setBranchPrefix("ai/");
        props.getGit().setApprovalTtlMinutes(30);
    }

    /** 创建沙箱并登记，用例结束统一销毁（Windows 上 worktree 会占用临时目录） */
    WorkspaceSandbox newSandbox() {
        WorkspaceSandbox sandbox = WorkspaceSandbox.create(repo, props);
        createdSandboxes.add(sandbox);
        return sandbox;
    }

    @AfterEach
    void destroySandboxes() {
        for (WorkspaceSandbox sandbox : createdSandboxes) {
            try {
                sandbox.destroy();
            } catch (RuntimeException ignored) {
                // 清理失败不影响用例结论
            }
        }
        createdSandboxes.clear();
    }

    void git(String... args) {
        GitCommand.Result r = GitCommand.run(repo, args);
        if (!r.ok()) {
            throw new IllegalStateException("git " + String.join(" ", args) + " 失败: " + r.output());
        }
    }

    String gitOutput(String... args) {
        return GitCommand.run(repo, args).output();
    }
}
