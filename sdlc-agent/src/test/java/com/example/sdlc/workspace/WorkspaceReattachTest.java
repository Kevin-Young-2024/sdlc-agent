package com.example.sdlc.workspace;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 沙箱在进程重启后的重新挂载。
 *
 * 这是"审批断点能真正恢复"的前提：图状态和挂起索引都已落库，
 * 但沙箱是进程内对象，必须能按 id 把磁盘上的 worktree 接回来。
 */
class WorkspaceReattachTest extends GitTestBase {

    private WorkspaceSandbox create() {
        return WorkspaceSandbox.create(repo, props);
    }

    @Test
    void 重新挂载已存在的沙箱并能采集变更集() throws IOException {
        WorkspaceSandbox original = create();
        Files.writeString(original.dir().resolve("README.md"),
                "# test project\n新增一行\n", StandardCharsets.UTF_8);

        // 模拟重启：不经过原对象，直接按 id 挂回
        WorkspaceSandbox reattached = WorkspaceSandbox.reattach(
                repo, props, original.id(), original.branch(), props.getGit().getBaseBranch());

        assertThat(reattached.id()).isEqualTo(original.id());
        assertThat(reattached.dir()).isEqualTo(original.dir());
        assertThat(reattached.branch()).isEqualTo(original.branch());
        // 工作区里的改动仍在，说明接回的是同一个目录而不是新建的空目录
        ChangeSet changes = reattached.collect();
        assertThat(changes.fileCount()).isEqualTo(1);
        assertThat(changes.files().get(0).path()).isEqualTo("README.md");
    }

    @Test
    void 目录不存在时重新挂载明确报错() {
        assertThatThrownBy(() -> WorkspaceSandbox.reattach(
                repo, props, "ws-does-not-exist", "ai/ws-does-not-exist", "HEAD"))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("沙箱目录不存在");
    }

    @Test
    void 重新挂载后仍可在沙箱内提交() throws IOException {
        WorkspaceSandbox original = create();
        Files.writeString(original.dir().resolve("README.md"),
                "# test project\n改一行\n", StandardCharsets.UTF_8);

        WorkspaceSandbox reattached = WorkspaceSandbox.reattach(
                repo, props, original.id(), original.branch(), props.getGit().getBaseBranch());
        // collect() 负责 git add -A；commit 本身不 stage
        reattached.collect();
        String sha = reattached.commit("test: 重新挂载后提交");

        assertThat(sha).isNotBlank();
        // 提交落在沙箱分支上，主仓库工作区不受影响
        GitCommand.Result log = GitCommand.run(repo, "log", "--oneline", "-1", "ai/" + original.id());
        assertThat(log.output()).contains("重新挂载后提交");
        assertThat(GitCommand.run(repo, "status", "--porcelain").output()).isBlank();
    }

    @Test
    void 主仓库有新提交时重新挂载后判定为漂移() throws IOException, InterruptedException {
        WorkspaceSandbox original = create();
        String baseRef = props.getGit().getBaseBranch();
        WorkspaceSandbox reattached = WorkspaceSandbox.reattach(
                repo, props, original.id(), original.branch(), baseRef);
        assertThat(reattached.baseMoved()).isFalse();

        // 主仓库前进一个提交 —— 沙箱的 base 就旧了
        Files.writeString(repo.resolve("OTHER.md"), "other\n", StandardCharsets.UTF_8);
        git("add", ".");
        git("commit", "-m", "主仓库前进");

        assertThat(reattached.baseMoved()).isTrue();
    }
}
