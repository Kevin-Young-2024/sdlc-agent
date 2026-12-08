package com.example.sdlc.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 一次性沙箱：一个 git worktree。
 *
 * 主仓库工作区在任何时刻都不被触碰，这是整个写工具方案的安全基础。
 * 全项目只有这个类执行 git 命令。
 */
public class WorkspaceSandbox {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceSandbox.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String id;
    private final Path dir;
    private final Path mainRepo;
    private final String branch;
    private final String baseCommit;
    private final String baseRef;
    private final WriteProperties props;
    /** base 漂移检测用的引用名；重新挂载时才有值 */
    private final String driftBaseRef;

    private WorkspaceSandbox(String id, Path dir, Path mainRepo, String branch,
                             String baseCommit, String baseRef, WriteProperties props) {
        this(id, dir, mainRepo, branch, baseCommit, baseRef, props, null);
    }

    private WorkspaceSandbox(String id, Path dir, Path mainRepo, String branch,
                             String baseCommit, String baseRef, WriteProperties props,
                             String driftBaseRef) {
        this.id = id;
        this.dir = dir;
        this.mainRepo = mainRepo;
        this.branch = branch;
        this.baseCommit = baseCommit;
        this.baseRef = baseRef;
        this.driftBaseRef = driftBaseRef;
        this.props = props;
    }

    /** 在 workspaceDir 下新建 worktree，分支名带唯一后缀 */
    public static WorkspaceSandbox create(Path mainRepo, WriteProperties props) {
        String id = "ws-" + randomHex(6);
        Path root = Paths.get(props.getWorkspaceDir()).toAbsolutePath().normalize();

        try {
            Files.createDirectories(root);
        } catch (IOException e) {
            throw new WorkspaceException("无法创建沙箱根目录: " + root + " - " + e.getMessage());
        }

        Path dir = root.resolve(id);
        String branch = props.getGit().getBranchPrefix() + id;

        // base 不可达时回退 HEAD：默认 HEAD 保证当前分支没有 main 也能建
        String base = props.getGit().getBaseBranch();
        if (!GitCommand.run(mainRepo, "rev-parse", "--verify", base + "^{commit}").ok()) {
            log.warn("base 分支 {} 不可达，回退到 HEAD", base);
            base = "HEAD";
        }

        GitCommand.Result add = GitCommand.run(mainRepo, "worktree", "add", "-b", branch, dir.toString(), base);
        if (!add.ok()) {
            throw new WorkspaceException("创建 worktree 失败: " + add.output());
        }

        String commit = GitCommand.runOrThrow(dir, "rev-parse", "HEAD").output().trim();
        log.info("沙箱已创建 id={} branch={} dir={} base={}", id, branch, dir, commit);
        return new WorkspaceSandbox(id, dir, mainRepo, branch, commit, base, props);
    }

    /**
     * 重新挂载已存在的沙箱（进程重启后用）。
     *
     * 与 {@link #create} 的区别：不再 worktree add，只把磁盘上已有的工作区
     * 重新纳入注册表。worktree 目录在重启后通常还在，只是进程内的引用丢了。
     *
     * baseCommit 从分支与 base 的 merge-base 反推，用于判断 base 是否漂移。
     */
    public static WorkspaceSandbox reattach(Path mainRepo, WriteProperties props,
                                            String id, String branch, String baseRef) {
        Path dir = Paths.get(props.getWorkspaceDir()).toAbsolutePath().normalize().resolve(id);
        if (!Files.isDirectory(dir)) {
            throw new WorkspaceException("沙箱目录不存在，无法重新挂载: " + dir, true);
        }
        String resolvedBase = (baseRef == null || baseRef.isBlank()) ? "HEAD" : baseRef;
        // worktree 可能没被 git 登记（进程被 kill 导致），补一次 repair 让 git 能识别
        GitCommand.run(mainRepo, "worktree", "repair", dir.toString());

        String head = GitCommand.runOrThrow(dir, "rev-parse", "HEAD").output().trim();
        GitCommand.Result mergeBase = GitCommand.run(dir, "merge-base", head, resolvedBase);
        String baseCommit = mergeBase.ok() ? mergeBase.output().trim() : head;

        log.info("沙箱已重新挂载 id={} branch={} dir={} head={}", id, branch, dir, head);
        return new WorkspaceSandbox(id, dir, mainRepo, branch, head, baseCommit,
                props, resolvedBase);
    }

    /** 采集变更集。stage 只发生在沙箱 index，不影响主仓库 */
    public ChangeSet collect() {
        GitCommand.runOrThrow(dir, "add", "-A");

        String statusOut = GitCommand.runOrThrow(dir, "status", "--porcelain").output();
        String numstatOut = GitCommand.runOrThrow(dir, "diff", "--cached", "--numstat").output();
        String fullDiff = GitCommand.runOrThrow(dir, "diff", "--cached", "--no-color").output();

        List<FileChange> files = parseChanges(statusOut, numstatOut);
        int added = files.stream().mapToInt(FileChange::added).sum();
        int removed = files.stream().mapToInt(FileChange::removed).sum();

        int maxDiffLines = props.getMaxDiffLines();
        String[] lines = fullDiff.split("\n", -1);
        boolean truncated = lines.length > maxDiffLines;
        String shown = truncated ? String.join("\n", java.util.Arrays.copyOf(lines, maxDiffLines)) : fullDiff;

        return new ChangeSet(id, branch, baseCommit, files, added, removed,
                shown, truncated, sha256(fullDiff), java.time.Instant.now());
    }

    /** base 是否已漂移（主仓库有新提交）。漂移时拒绝提交，不自动 rebase */
    public boolean baseMoved() {
        // 重新挂载后 baseCommit 是 merge-base，不能用它和 base 的最新提交直接比；
        // 改用「base 的最新提交是否仍在当前分支祖先链上」判断：不在即漂移
        if (driftBaseRef != null) {
            GitCommand.Result merged = GitCommand.run(dir, "merge-base", "--is-ancestor",
                    driftBaseRef, "HEAD");
            if (merged.ok()) {
                // 以 base 当前指向为基准是否还在 HEAD 祖先里，需要反过来查
                GitCommand.Result baseHead = GitCommand.run(mainRepo, "rev-parse",
                        driftBaseRef + "^{commit}");
                if (!baseHead.ok()) {
                    return true;
                }
                String baseTip = baseHead.output().trim();
                return !baseTip.equals(baseCommit) && !isAncestor(baseTip, baseCommit);
            }
            return true;
        }
        GitCommand.Result current = GitCommand.run(mainRepo, "rev-parse", baseRef + "^{commit}");
        return !current.ok() || !current.output().trim().equals(baseCommit);
    }

    /** candidate 是否为 descendant 的祖先 */
    private boolean isAncestor(String candidate, String descendant) {
        return GitCommand.run(dir, "merge-base", "--is-ancestor", candidate, descendant).ok();
    }

    /** 当前分支是否有未提交改动 */
    public boolean isDirty() {
        GitCommand.Result r = GitCommand.run(dir, "status", "--porcelain");
        return r.ok() && !r.output().isBlank();
    }

    /** 在沙箱内提交。作者信息通过 -c 传入，不改全局 git config */
    public String commit(String message) {
        GitCommand.runOrThrow(dir,
                "-c", "user.name=" + props.getGit().getAuthorName(),
                "-c", "user.email=" + props.getGit().getAuthorEmail(),
                "commit", "-m", message);
        return GitCommand.runOrThrow(dir, "rev-parse", "HEAD").output().trim();
    }

    /** 推送到远程。凭证通过环境变量注入，失败信息原样返回，不吞异常 */
    public String push(java.util.Map<String, String> credentialEnv) {
        GitCommand.Result r = GitCommand.runWithEnv(dir, credentialEnv,
                "push", "-u", props.getGit().getRemote(), branch);
        if (!r.ok()) {
            throw new WorkspaceException("push 失败: " + r.output());
        }
        return r.output();
    }

    /** 远程是否已配置 */
    public boolean hasRemote() {
        return GitCommand.run(dir, "remote", "get-url", props.getGit().getRemote()).ok();
    }

    /** 添加远程仓库，URL 不含凭证 */
    public void addRemote(String url) {
        GitCommand.runOrThrow(dir, "remote", "add", props.getGit().getRemote(), url);
    }

    /** 删除 worktree。Windows 上文件占用常见，重试后走递归删除兜底 */
    public void destroy() {
        for (int attempt = 0; attempt < 3; attempt++) {
            GitCommand.Result r = GitCommand.run(mainRepo, "worktree", "remove", "--force", dir.toString());
            if (r.ok()) {
                log.info("沙箱已删除 id={}", id);
                return;
            }
            sleepQuietly(200);
        }

        log.warn("worktree remove 失败，改用递归删除: {}", dir);
        deleteRecursively(dir);
        GitCommand.run(mainRepo, "worktree", "prune");
    }

    private void deleteRecursively(Path target) {
        if (!target.toAbsolutePath().normalize().startsWith(dir.toAbsolutePath().normalize())) {
            throw new WorkspaceException("拒绝删除沙箱之外的路径: " + target);
        }
        if (!Files.exists(target)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(target)) {
            List<Path> all = new ArrayList<>(walk.toList());
            all.sort(Comparator.reverseOrder());
            for (Path p : all) {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.debug("删除 {} 失败: {}", p, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("遍历沙箱目录失败: {}", e.getMessage());
        }
    }

    private List<FileChange> parseChanges(String statusOut, String numstatOut) {
        Map<String, int[]> stats = new HashMap<>();
        for (String line : numstatOut.split("\n")) {
            if (line.isBlank()) continue;
            String[] parts = line.split("\t", 3);
            if (parts.length < 3) continue;
            int added = parseCount(parts[0]);
            int removed = parseCount(parts[1]);
            stats.put(normalizePath(parts[2]), new int[]{added, removed});
        }

        List<FileChange> changes = new ArrayList<>();
        for (String line : statusOut.split("\n")) {
            if (line.length() < 4) continue;
            String xy = line.substring(0, 2);
            String path = normalizePath(line.substring(3).trim());
            if (path.contains(" -> ")) {
                path = path.substring(path.indexOf(" -> ") + 4);
            }
            if (path.startsWith("\"") && path.endsWith("\"") && path.length() > 1) {
                path = path.substring(1, path.length() - 1);
            }

            FileChange.ChangeType type = classify(xy);
            int[] stat = stats.getOrDefault(path, new int[]{0, 0});
            changes.add(new FileChange(path, type, stat[0], stat[1]));
        }
        changes.sort(Comparator.comparing(FileChange::path));
        return changes;
    }

    private static FileChange.ChangeType classify(String xy) {
        if (xy.equals("??") || xy.startsWith("A")) return FileChange.ChangeType.ADDED;
        if (xy.startsWith("D")) return FileChange.ChangeType.DELETED;
        if (xy.startsWith("R")) return FileChange.ChangeType.RENAMED;
        return FileChange.ChangeType.MODIFIED;
    }

    private static int parseCount(String s) {
        if (s == null || s.isBlank() || "-".equals(s)) return 0;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String normalizePath(String p) {
        return p.replace('\\', '/').trim();
    }

    private static String randomHex(int bytes) {
        byte[] buf = new byte[bytes];
        RANDOM.nextBytes(buf);
        return HexFormat.of().formatHex(buf);
    }

    static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public String id() { return id; }
    public Path dir() { return dir; }
    public Path mainRepo() { return mainRepo; }
    public String branch() { return branch; }
    public String baseCommit() { return baseCommit; }
}
