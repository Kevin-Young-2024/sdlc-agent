package com.example.sdlc.workspace;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 沙箱隔离性：这是整个方案的安全基础，主仓库必须全程不受影响。
 */
class WorkspaceSandboxTest extends GitTestBase {

    @Test
    void 沙箱内改文件时主仓库保持干净() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();

        Files.writeString(sandbox.dir().resolve("README.md"), "# changed in sandbox\n", StandardCharsets.UTF_8);

        assertThat(sandbox.isDirty()).isTrue();
        // 主仓库：工作区干净，文件内容未变
        assertThat(gitOutput("status", "--porcelain").trim()).isEmpty();
        assertThat(Files.readString(repo.resolve("README.md"))).isEqualTo("# test project\n");
    }

    @Test
    void 采集变更集区分新增与修改并统计行数() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();

        Files.writeString(sandbox.dir().resolve("README.md"), "# test project\n新增一行\n", StandardCharsets.UTF_8);
        Files.writeString(sandbox.dir().resolve("src/main/java/New.java"), "public class New {}\n", StandardCharsets.UTF_8);

        ChangeSet cs = sandbox.collect();

        assertThat(cs.fileCount()).isEqualTo(2);
        assertThat(cs.files()).extracting(FileChange::path)
                .containsExactly("README.md", "src/main/java/New.java");
        assertThat(cs.files()).extracting(FileChange::type)
                .containsExactly(FileChange.ChangeType.MODIFIED, FileChange.ChangeType.ADDED);
        assertThat(cs.totalAdded()).isGreaterThan(0);
        assertThat(cs.diffHash()).hasSize(64);
        assertThat(cs.diff()).contains("README.md");
    }

    @Test
    void diff指纹对内容敏感() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();

        Files.writeString(sandbox.dir().resolve("README.md"), "版本 A\n", StandardCharsets.UTF_8);
        String hashA = sandbox.collect().diffHash();

        Files.writeString(sandbox.dir().resolve("README.md"), "版本 B\n", StandardCharsets.UTF_8);
        String hashB = sandbox.collect().diffHash();

        assertThat(hashA).isNotEqualTo(hashB);
    }

    @Test
    void 销毁沙箱后worktree列表复原且目录消失() {
        WorkspaceSandbox sandbox = newSandbox();
        String dirName = sandbox.dir().getFileName().toString();

        assertThat(gitOutput("worktree", "list")).contains(dirName);

        sandbox.destroy();

        assertThat(gitOutput("worktree", "list")).doesNotContain(dirName);
        assertThat(Files.exists(sandbox.dir())).isFalse();
    }

    @Test
    void base分支不可达时回退HEAD() {
        props.getGit().setBaseBranch("不存在的分支");
        WorkspaceSandbox sandbox = newSandbox();

        assertThat(sandbox.baseCommit()).hasSize(40);
    }

    @Test
    void 沙箱分支名带唯一前缀() {
        WorkspaceSandbox a = newSandbox();
        WorkspaceSandbox b = newSandbox();

        assertThat(a.branch()).startsWith("ai/ws-");
        assertThat(a.branch()).isNotEqualTo(b.branch());
    }

    @Test
    void 主仓库有新提交后检测到base漂移() throws IOException {
        WorkspaceSandbox sandbox = newSandbox();

        assertThat(sandbox.baseMoved()).isFalse();

        Files.writeString(repo.resolve("README.md"), "# 主仓库新提交\n", StandardCharsets.UTF_8);
        git("add", ".");
        git("commit", "-m", "later commit");

        assertThat(sandbox.baseMoved()).isTrue();
    }

    @Test
    void 无改动时冻结变更集被拒绝() {
        WorkspaceSandbox sandbox = newSandbox();
        ManagedWorkspace ws = new ManagedWorkspace(sandbox, props);

        assertThatThrownBy(ws::freeze)
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("没有任何改动");
    }
}
