package com.example.sdlc.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 交付服务：审批 → 提交 → 推送 → 建 PR。
 *
 * 模型触达不到这里，这是审批门能成立的前提。
 */
@Service
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class DeliveryService {

    private static final Logger log = LoggerFactory.getLogger(DeliveryService.class);

    private final WorkspaceRegistry registry;
    private final WriteProperties props;
    private final GitHubClient github;

    public DeliveryService(WorkspaceRegistry registry, WriteProperties props, GitHubClient github) {
        this.registry = registry;
        this.props = props;
        this.github = github;
    }

    public record CommitResult(String workspaceId, String branch, String commitSha, String message) {
    }

    /** 冻结变更集，进入待审批 */
    public ChangeSet submit(String workspaceId) {
        return registry.get(workspaceId).freeze();
    }

    public ManagedWorkspace.Approval approve(String workspaceId) {
        return registry.get(workspaceId).approve();
    }

    public void reject(String workspaceId) {
        registry.get(workspaceId).reject();
    }

    public void discard(String workspaceId) {
        registry.remove(workspaceId);
    }

    /** 提交。三重复核：审批凭证、有效期、diff 指纹；再检查 base 是否漂移 */
    public CommitResult commit(String workspaceId, String token, String message) {
        ManagedWorkspace ws = registry.get(workspaceId);
        ws.verifyApproval(token);

        if (ws.sandbox().baseMoved()) {
            throw WorkspaceException.rejected(
                    "主仓库 " + props.getGit().getBaseBranch() + " 在沙箱创建后有了新提交。"
                            + "为避免把过期代码写回去，本次提交被拒绝。请丢弃沙箱，基于最新代码重新执行。");
        }

        ChangeSet cs = ws.peek();
        String msg = (message == null || message.isBlank()) ? defaultMessage(cs) : message;
        String sha = ws.sandbox().commit(msg);
        ws.markCommitted();

        log.info("已提交 workspace={} branch={} sha={}", workspaceId, ws.sandbox().branch(), sha);
        return new CommitResult(workspaceId, ws.sandbox().branch(), sha, msg);
    }

    /** 推送到远程。远程不存在时先创建 GitHub 仓库并绑定 */
    public Map<String, Object> push(String workspaceId) {
        ManagedWorkspace ws = registry.get(workspaceId);

        if (ws.state() != ManagedWorkspace.State.COMMITTED) {
            throw WorkspaceException.rejected("请先提交（commit）再推送");
        }
        if (!props.getGit().isPushEnabled()) {
            throw WorkspaceException.rejected("push 未启用（app.agent.write.git.push-enabled=false）");
        }

        if (!ws.sandbox().hasRemote()) {
            if (!github.configured()) {
                throw WorkspaceException.rejected(
                        "沙箱没有远程仓库，且 GitHub 未配置（缺 token 或 owner/repo）");
            }
            github.ensureRepository();
            String[] rr = github.resolveRepo();
            ws.sandbox().addRemote("https://github.com/" + rr[0] + "/" + rr[1] + ".git");
        }

        String output = ws.sandbox().push(credentialEnv());
        ws.markPushed();
        log.info("已推送 workspace={} branch={}", workspaceId, ws.sandbox().branch());

        return Map.of(
                "workspaceId", workspaceId,
                "branch", ws.sandbox().branch(),
                "remote", ws.sandbox().hasRemote() ? "ok" : "",
                "output", output
        );
    }

    /** 创建 PR。要求已推送，否则 GitHub 会返回 422 */
    public GitHubClient.PullRequest openPullRequest(String workspaceId, String title, String body) {
        ManagedWorkspace ws = registry.get(workspaceId);

        if (!props.getGit().isPrEnabled()) {
            throw WorkspaceException.rejected("PR 未启用（app.agent.write.git.pr-enabled=false）");
        }
        if (!ws.isPushed()) {
            throw WorkspaceException.rejected("请先 push，再创建 PR");
        }

        ChangeSet cs = ws.peek();
        String prTitle = (title == null || title.isBlank()) ? "sdlc-agent: " + cs.fileCount() + " 个文件变更" : title;
        String prBody = (body == null || body.isBlank()) ? defaultPrBody(cs) : body;

        return github.createPullRequest(
                ws.sandbox().branch(), props.getGit().getPrBaseBranch(), prTitle, prBody);
    }

    /** GitHub 凭证走 git config 环境变量注入，不写进 remote url */
    private Map<String, String> credentialEnv() {
        String token = System.getenv(props.getGit().getTokenEnv());
        if (token == null || token.isBlank()) {
            return Map.of();
        }
        return Map.of(
                "GIT_CONFIG_COUNT", "1",
                "GIT_CONFIG_KEY_0", "url.https://x-access-token:" + token.trim() + "@github.com/.insteadOf",
                "GIT_CONFIG_VALUE_0", "https://github.com/"
        );
    }

    private String defaultMessage(ChangeSet cs) {
        StringBuilder sb = new StringBuilder("feat: sdlc-agent 自动变更\n\n");
        for (FileChange f : cs.files()) {
            sb.append("- ").append(f.display()).append('\n');
        }
        sb.append("\n由 sdlc-agent 生成，经人工审批后提交。\n");
        return sb.toString();
    }

    private String defaultPrBody(ChangeSet cs) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 变更摘要\n\n");
        sb.append("- 文件数：").append(cs.fileCount()).append('\n');
        sb.append("- 行变更：+").append(cs.totalAdded()).append(" / -").append(cs.totalRemoved()).append("\n\n");
        sb.append("| 文件 | 类型 | +/- |\n| --- | --- | --- |\n");
        for (FileChange f : cs.files()) {
            sb.append("| `").append(f.path()).append("` | ").append(f.type())
              .append(" | +").append(f.added()).append("/-").append(f.removed()).append(" |\n");
        }
        sb.append("\n---\n由 sdlc-agent 生成，人工审批通过后提交。\n");
        return sb.toString();
    }
}
