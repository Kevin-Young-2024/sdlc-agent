package com.example.sdlc.workspace;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Agent 写工具配置。
 *
 * 默认全部关闭：写工具是唯一能让模型改动磁盘的能力，必须显式开启。
 * 生产 profile 下即使配成 true 也会被 AgentWriteController 的 profile 条件挡掉。
 */
@Component
@ConfigurationProperties(prefix = "app.agent.write")
public class WriteProperties {

    /** 总开关。关闭时写工具 bean 不注册、REST 端点不存在 */
    private boolean enabled = false;

    /** 沙箱根目录，每个会话在其下建 ws-xxxxxx 子目录 */
    private String workspaceDir = "./data/workspaces";

    /** 单会话最多改动文件数 */
    private int maxFilesPerSession = 20;

    /** 单文件最多行数 */
    private int maxLinesPerFile = 2000;

    /** 单会话最多 diff 行数 */
    private int maxDiffLines = 5000;

    /** 单文件最大字节数（防大文件撑爆磁盘与上下文） */
    private int maxFileBytes = 512_000;

    /** 允许写入的扩展名白名单，空表示用内置默认值 */
    private List<String> allowedExtensions = List.of();

    /**
     * 僵尸审批清理间隔（毫秒）。由 ApprovalSweeper 的 @Scheduled 直接读取。
     * 原先只在启动时扫一次，长跑实例等于从不清理。
     */
    private long approvalSweepIntervalMs = 300_000;

    /** 首次清理延迟（毫秒），错开启动阶段的其他初始化 */
    private long approvalSweepInitialDelayMs = 60_000;

    /**
     * 决策幂等记录的保留期（分钟）。默认与审批 token 的 30 分钟有效期一致：
     * 回放返回一个早已过期的 token 没有意义，不如让客户端收到明确冲突。
     */
    private int decisionRetentionMinutes = 30;

    /**
     * 审批决策响应落库加密的种子。由环境变量 APPROVAL_DECISION_KEY 注入，不写进配置文件。
     * 写工具开启时为空将拒绝启动，避免明文 token 悄悄落库。
     */
    private String decisionEncryptionKey = "";

    /** 管理员用户列表：只有这些身份能调用决策管理接口。空表示接口不可用（fail-closed） */
    private java.util.List<String> adminUsers = java.util.List.of();

    /**
     * 沙箱孤儿目录的"静默期"（分钟）：目录最后修改时间早于该窗口，
     * 且没有任何活跃引用（内存注册表、待审批断点）时才回收。
     * 原先是固定 7 天，异常中断的目录最长会残留一周。
     */
    private int workspaceOrphanGraceMinutes = 120;

    private Git git = new Git();

    public static class Git {
        /** worktree 的起始提交。默认 HEAD，跟随当前分支，避免 main 不存在时建不出来 */
        private String baseBranch = "HEAD";
        /** Agent 分支前缀 */
        private String branchPrefix = "ai/";
        private String authorName = "sdlc-agent";
        private String authorEmail = "agent@local";
        /** 审批有效期（分钟），过期需重新审批 */
        private int approvalTtlMinutes = 30;
        /** 是否允许 push 到远程 */
        private boolean pushEnabled = false;
        /** 是否允许创建 PR */
        private boolean prEnabled = false;
        /** 远程名 */
        private String remote = "origin";
        /** GitHub owner，留空则尝试从 remote url 解析 */
        private String githubOwner = "";
        /** GitHub repo 名 */
        private String githubRepo = "";
        /** PR 的目标分支 */
        private String prBaseBranch = "main";
        /** GitHub token 所在的环境变量名，不落配置文件 */
        private String tokenEnv = "GITHUB_TOKEN";

        public String getBaseBranch() { return baseBranch; }
        public void setBaseBranch(String baseBranch) { this.baseBranch = baseBranch; }
        public String getBranchPrefix() { return branchPrefix; }
        public void setBranchPrefix(String branchPrefix) { this.branchPrefix = branchPrefix; }
        public String getAuthorName() { return authorName; }
        public void setAuthorName(String authorName) { this.authorName = authorName; }
        public String getAuthorEmail() { return authorEmail; }
        public void setAuthorEmail(String authorEmail) { this.authorEmail = authorEmail; }
        public int getApprovalTtlMinutes() { return approvalTtlMinutes; }
        public void setApprovalTtlMinutes(int approvalTtlMinutes) { this.approvalTtlMinutes = approvalTtlMinutes; }
        public boolean isPushEnabled() { return pushEnabled; }
        public void setPushEnabled(boolean pushEnabled) { this.pushEnabled = pushEnabled; }
        public boolean isPrEnabled() { return prEnabled; }
        public void setPrEnabled(boolean prEnabled) { this.prEnabled = prEnabled; }
        public String getRemote() { return remote; }
        public void setRemote(String remote) { this.remote = remote; }
        public String getGithubOwner() { return githubOwner; }
        public void setGithubOwner(String githubOwner) { this.githubOwner = githubOwner; }
        public String getGithubRepo() { return githubRepo; }
        public void setGithubRepo(String githubRepo) { this.githubRepo = githubRepo; }
        public String getPrBaseBranch() { return prBaseBranch; }
        public void setPrBaseBranch(String prBaseBranch) { this.prBaseBranch = prBaseBranch; }
        public String getTokenEnv() { return tokenEnv; }
        public void setTokenEnv(String tokenEnv) { this.tokenEnv = tokenEnv; }
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getWorkspaceDir() { return workspaceDir; }
    public void setWorkspaceDir(String workspaceDir) { this.workspaceDir = workspaceDir; }
    public int getMaxFilesPerSession() { return maxFilesPerSession; }
    public void setMaxFilesPerSession(int maxFilesPerSession) { this.maxFilesPerSession = maxFilesPerSession; }
    public int getMaxLinesPerFile() { return maxLinesPerFile; }
    public void setMaxLinesPerFile(int maxLinesPerFile) { this.maxLinesPerFile = maxLinesPerFile; }
    public int getMaxDiffLines() { return maxDiffLines; }
    public void setMaxDiffLines(int maxDiffLines) { this.maxDiffLines = maxDiffLines; }
    public int getMaxFileBytes() { return maxFileBytes; }
    public void setMaxFileBytes(int maxFileBytes) { this.maxFileBytes = maxFileBytes; }
    public List<String> getAllowedExtensions() { return allowedExtensions; }
    public void setAllowedExtensions(List<String> allowedExtensions) { this.allowedExtensions = allowedExtensions; }
    public long getApprovalSweepIntervalMs() { return approvalSweepIntervalMs; }
    public void setApprovalSweepIntervalMs(long approvalSweepIntervalMs) { this.approvalSweepIntervalMs = approvalSweepIntervalMs; }
    public long getApprovalSweepInitialDelayMs() { return approvalSweepInitialDelayMs; }
    public void setApprovalSweepInitialDelayMs(long approvalSweepInitialDelayMs) { this.approvalSweepInitialDelayMs = approvalSweepInitialDelayMs; }
    public int getDecisionRetentionMinutes() { return decisionRetentionMinutes; }
    public void setDecisionRetentionMinutes(int decisionRetentionMinutes) { this.decisionRetentionMinutes = decisionRetentionMinutes; }
    public String getDecisionEncryptionKey() { return decisionEncryptionKey; }
    public void setDecisionEncryptionKey(String decisionEncryptionKey) { this.decisionEncryptionKey = decisionEncryptionKey; }
    public java.util.List<String> getAdminUsers() { return adminUsers; }
    public void setAdminUsers(java.util.List<String> adminUsers) { this.adminUsers = adminUsers; }
    public int getWorkspaceOrphanGraceMinutes() { return workspaceOrphanGraceMinutes; }
    public void setWorkspaceOrphanGraceMinutes(int workspaceOrphanGraceMinutes) { this.workspaceOrphanGraceMinutes = workspaceOrphanGraceMinutes; }
    public Git getGit() { return git; }
    public void setGit(Git git) { this.git = git; }
}
