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

    private WorkspaceSandbox(String id, Path dir, Path mainRepo, String branch,
                             String baseCommit, String baseRef, WriteProperties props) {
        this.id = id;
        this.dir = dir;
        this.mainRepo = mainRepo;
        this.branch = branch;
        this.baseCommit = baseCommit;
        this.baseRef = baseRef;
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
        GitCommand.Result current = GitCommand.run(mainRepo, "rev-parse", baseRef + "^{commit}");
        return !current.ok() || !current.output().trim().equals(baseCommit);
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
