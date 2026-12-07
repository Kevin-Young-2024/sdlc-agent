package com.example.sdlc.workspace;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 审批门：这是"模型无 git 能力"之外的第二道闸。
 * 重点验证 diff 指纹绑定——审批之后内容变了，原审批必须失效。
 */
class ApprovalFlowTest extends GitTestBase {

    ManagedWorkspace ws;

    @BeforeEach
    void setUp() {
        ws = new ManagedWorkspace(newSandbox(), props);
    }

    @Test
    void 完整流程_冻结_审批_提交() {
        ws.tools().writeFile("A.java", "class A {}\n", "新增");
        ChangeSet cs = ws.freeze();

        assertThat(cs.fileCount()).isEqualTo(1);
        assertThat(ws.state()).isEqualTo(ManagedWorkspace.State.PENDING);

        ManagedWorkspace.Approval approval = ws.approve();
        assertThat(ws.state()).isEqualTo(ManagedWorkspace.State.APPROVED);
        assertThat(approval.diffHash()).isEqualTo(cs.diffHash());
        assertThat(approval.expired()).isFalse();

        ws.verifyApproval(approval.token());
        String sha = ws.sandbox().commit("test commit");

        assertThat(sha).hasSize(40);
        ws.markCommitted();
        assertThat(ws.state()).isEqualTo(ManagedWorkspace.State.COMMITTED);
    }

    @Test
    void 未审批不能提交() {
        ws.tools().writeFile("A.java", "class A {}\n", "新增");
        ws.freeze();

        assertThatThrownBy(() -> ws.verifyApproval("随便一个token"))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("尚未审批");
    }

    @Test
    void 审批后内容变化则原审批作废() throws IOException {
        ws.tools().writeFile("A.java", "class A {}\n", "新增");
        ws.freeze();
        ManagedWorkspace.Approval approval = ws.approve();

        // 绕过状态机直接改磁盘，模拟"审批后又被动过"
        Files.writeString(ws.dir().resolve("A.java"), "class A { int evil; }\n", StandardCharsets.UTF_8);

        assertThatThrownBy(() -> ws.verifyApproval(approval.token()))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("发生变化");
    }

    @Test
    void 待审批状态下写工具被锁定() {
        ws.tools().writeFile("A.java", "class A {}\n", "新增");
        ws.freeze();

        String reply = ws.tools().writeFile("B.java", "class B {}\n", "再改一个");

        assertThat(reply).contains("拒绝");
        assertThat(reply).contains("等待审批");
    }

    @Test
    void 驳回后恢复可写() {
        ws.tools().writeFile("A.java", "class A {}\n", "新增");
        ws.freeze();
        ws.reject();

        assertThat(ws.state()).isEqualTo(ManagedWorkspace.State.DIRTY);
        assertThat(ws.tools().writeFile("B.java", "class B {}\n", "驳回后继续")).contains("已创建");
    }

    @Test
    void 令牌必须是审批发放的那一个() {
        ws.tools().writeFile("A.java", "class A {}\n", "新增");
        ws.freeze();
        ws.approve();

        assertThatThrownBy(() -> ws.verifyApproval("伪造的token"))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("凭证无效");
    }

    @Test
    void 审批过期后拒绝提交() {
        props.getGit().setApprovalTtlMinutes(0);
        ManagedWorkspace shortLived = new ManagedWorkspace(newSandbox(), props);
        shortLived.tools().writeFile("A.java", "class A {}\n", "新增");
        shortLived.freeze();
        ManagedWorkspace.Approval approval = shortLived.approve();

        assertThatThrownBy(() -> shortLived.verifyApproval(approval.token()))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("过期");
    }

    @Test
    void 已提交状态不能再写() {
        ws.tools().writeFile("A.java", "class A {}\n", "新增");
        ws.freeze();
        ws.approve();
        ws.sandbox().commit("done");
        ws.markCommitted();

        String reply = ws.tools().writeFile("B.java", "class B {}\n", "继续");

        assertThat(reply).contains("拒绝");
        assertThat(reply).contains("已提交");
    }

    @Test
    void 提交时主线漂移则拒绝() throws IOException {
        DeliveryServiceStub delivery = new DeliveryServiceStub(ws, props);
        ws.tools().writeFile("A.java", "class A {}\n", "新增");
        ws.freeze();
        String token = ws.approve().token();

        // 主仓库前进
        Files.writeString(repo.resolve("README.md"), "# 后续提交\n", StandardCharsets.UTF_8);
        git("add", ".");
        git("commit", "-m", "later");

        assertThatThrownBy(() -> delivery.commit(token, "msg"))
                .isInstanceOf(WorkspaceException.class)
                .hasMessageContaining("新提交");
    }

    /** 只走 commit 分支的轻量替身，避免为了一个断言起整个 Spring 上下文 */
    private static class DeliveryServiceStub {
        private final ManagedWorkspace ws;
        private final WriteProperties props;

        DeliveryServiceStub(ManagedWorkspace ws, WriteProperties props) {
            this.ws = ws;
            this.props = props;
        }

        void commit(String token, String message) {
            ws.verifyApproval(token);
            if (ws.sandbox().baseMoved()) {
                throw new WorkspaceException(
                        "主仓库 " + props.getGit().getBaseBranch() + " 在沙箱创建后有了新提交。", true);
            }
            ws.sandbox().commit(message);
        }
    }
}
