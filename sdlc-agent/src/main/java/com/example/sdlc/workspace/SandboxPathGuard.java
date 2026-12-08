package com.example.sdlc.workspace;

import com.example.sdlc.requirement.RepositoryPathGuard;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 沙箱写向守卫。
 *
 * 只读守卫（RepositoryPathGuard）解决"不能出仓库"，
 * 这里解决"仓库内哪些不能碰"——模型改 CI 配置或依赖声明，等于拿到构建凭证。
 *
 * 组合而非继承：先跑只读校验，再叠写向规则，现有读路径零改动。
 */
public class SandboxPathGuard {

    /** 整文件禁止写入：这些文件的修改等价于提权 */
    private static final Set<String> FORBIDDEN_FILES = Set.of(
            ".gitlab-ci.yml", ".travis.yml", "jenkinsfile", "azure-pipelines.yml",
            "pom.xml", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts",
            "gradle.properties", "package.json", "package-lock.json", "yarn.lock", "pnpm-lock.yaml",
            "dockerfile", "docker-compose.yml", "docker-compose.yaml", ".dockerignore",
            "makefile", "cmakelists.txt"
    );

    /** 禁止写入的路径前缀（相对路径，以 / 开头） */
    private static final List<String> FORBIDDEN_PREFIXES = List.of(
            ".git/", ".github/workflows/", ".github/actions/",
            ".svn/", ".hg/", ".husky/"
    );

    /** 默认可写扩展名：只放源码、配置、文档，不放可执行脚本与二进制 */
    private static final Set<String> DEFAULT_EXTENSIONS = Set.of(
            ".java", ".kt", ".xml", ".yml", ".yaml", ".properties", ".json", ".sql",
            ".md", ".txt", ".js", ".ts", ".jsx", ".tsx", ".py", ".go", ".rs",
            ".html", ".css", ".scss", ".vue", ".svelte"
    );

    /** 凭据特征。命中即拒绝写入，不做任何"打个码再放行"的处理 */
    private static final List<Pattern> SECRET_PATTERNS = List.of(
            Pattern.compile("sk-[A-Za-z0-9_-]{20,}"),
            Pattern.compile("AKIA[0-9A-Z]{16}"),
            Pattern.compile("ghp_[A-Za-z0-9]{30,}"),
            Pattern.compile("github_pat_[A-Za-z0-9_]{30,}"),
            Pattern.compile("xox[baprs]-[A-Za-z0-9-]{10,}"),
            Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----"),
            Pattern.compile("(?i)(password|passwd|secret|token)\\s*[:=]\\s*[\"'][^\"']{12,}[\"']")
    );

    private final RepositoryPathGuard base;
    private final Path root;
    private final Set<String> allowedExtensions;

    public SandboxPathGuard(Path worktreeRoot, List<String> configuredExtensions) {
        this.root = worktreeRoot.toAbsolutePath().normalize();
        this.base = new RepositoryPathGuard(worktreeRoot.toString(), true);
        this.allowedExtensions = (configuredExtensions == null || configuredExtensions.isEmpty())
                ? DEFAULT_EXTENSIONS
                : Set.copyOf(configuredExtensions.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList());
    }

    /** 校验路径可写，返回绝对路径。父目录不存在时由调用方创建 */
    public Path resolveForWrite(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw WorkspaceException.rejected("路径不能为空");
        }

        String normalized = relativePath.replace('\\', '/').trim();

        // 先过只读守卫：越界、敏感目录、符号链接、密钥文件
        Path resolved;
        try {
            resolved = base.resolve(normalized);
        } catch (IllegalArgumentException e) {
            throw WorkspaceException.rejected(e.getMessage());
        }

        String lower = normalized.toLowerCase(Locale.ROOT);

        for (String prefix : FORBIDDEN_PREFIXES) {
            if (lower.startsWith(prefix) || lower.contains("/" + prefix)) {
                throw WorkspaceException.rejected("禁止写入该目录: " + relativePath);
            }
        }

        String fileName = resolved.getFileName() == null ? "" : resolved.getFileName().toString().toLowerCase(Locale.ROOT);
        if (FORBIDDEN_FILES.contains(fileName)) {
            throw WorkspaceException.rejected("禁止写入该文件（修改它等价于变更构建/CI 配置）: " + relativePath);
        }

        String ext = extensionOf(fileName);
        if (ext.isEmpty()) {
            throw WorkspaceException.rejected("拒绝写入无扩展名文件: " + relativePath);
        }
        if (!allowedExtensions.contains(ext)) {
            throw WorkspaceException.rejected("不允许写入该类型文件: " + ext + "（可写: " + allowedExtensions + "）");
        }

        return resolved;
    }

    /** 凭据扫描。宁可误拒，也不让密钥落进沙箱 */
    public void validateContent(String relativePath, String content) {
        if (content == null) return;
        for (Pattern p : SECRET_PATTERNS) {
            if (p.matcher(content).find()) {
                throw WorkspaceException.rejected(
                        "拒绝写入 " + relativePath + "：内容疑似包含凭据（命中规则 " + p.pattern() + "）。"
                                + "请改为从环境变量读取，不要在代码里出现明文密钥。");
            }
        }
    }

    /** 自审阶段复用：判断变更路径是否命中禁写规则，只判定不抛异常 */
    public static boolean isForbiddenPath(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return false;
        }
        String lower = relativePath.replace('\\', '/').toLowerCase(Locale.ROOT);
        for (String prefix : FORBIDDEN_PREFIXES) {
            if (lower.startsWith(prefix) || lower.contains("/" + prefix)) {
                return true;
            }
        }
        String fileName = lower.substring(lower.lastIndexOf('/') + 1);
        return FORBIDDEN_FILES.contains(fileName);
    }

    /** 自审阶段复用：扫描文本中是否疑似包含凭据 */
    public static boolean containsSecret(String content) {
        if (content == null) {
            return false;
        }
        return SECRET_PATTERNS.stream().anyMatch(p -> p.matcher(content).find());
    }

    private static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(dot) : "";
    }

    public Path root() {
        return root;
    }
}
