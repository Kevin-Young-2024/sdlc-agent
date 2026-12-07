package com.example.sdlc.requirement;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Set;

/**
 * 仓库路径安全守卫。
 *
 * 让模型能读仓库，但绝不能读到仓库之外。所有只读工具必须经过这里。
 * 防护点：
 * 1. 路径必须解析后在根目录下（挡住 ../ 穿越和绝对路径）
 * 2. 禁止访问敏感目录（.git、target、node_modules 等）
 * 3. 禁止访问敏感文件（密钥、凭证、环境变量文件）
 * 4. 符号链接不允许指向根目录之外
 */
@Component
public class RepositoryPathGuard {

    /** 允许访问的仓库根目录，可通过配置覆盖 */
    private final Path root;

    /** 禁止访问的目录名（出现在路径任意层级都拒绝） */
    private static final Set<String> FORBIDDEN_DIRS = Set.of(
            ".git", ".svn", ".hg", "target", "build", "node_modules",
            ".idea", ".vscode", ".workbuddy", "__pycache__"
    );

    /** 禁止访问的文件名（大小写不敏感） */
    private static final Set<String> FORBIDDEN_FILES = Set.of(
            ".env", ".env.local", ".env.production", "id_rsa", "id_ed25519",
            "credentials.json", "application-prod.yml", "application-production.yml",
            ".npmrc", ".pypirc", "settings.xml", "server.key", "keystore.jks"
    );

    /** 敏感文件扩展名 */
    private static final Set<String> FORBIDDEN_EXTENSIONS = Set.of(
            ".pem", ".key", ".p12", ".pfx", ".jks", ".keystore"
    );

    /**
     * Spring 注入构造：根目录必须通过配置显式指定，不依赖启动目录。
     * 默认值为当前工作目录，但生产环境强烈建议显式配置。
     */
    @Autowired
    public RepositoryPathGuard(@Value("${app.repository.root:${user.dir}}") String rootPath) {
        this.root = Paths.get(rootPath).toAbsolutePath().normalize();
        if (!Files.isDirectory(this.root)) {
            throw new IllegalStateException("仓库根目录不存在: " + this.root);
        }
    }

    /** 供测试与沙箱守卫直接指定根目录 */
    public RepositoryPathGuard(String rootPath, boolean skipValidation) {
        this.root = Paths.get(rootPath).toAbsolutePath().normalize();
    }

    /** 校验并返回安全路径；不安全时抛出 IllegalArgumentException */
    public Path resolve(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            throw new IllegalArgumentException("路径不能为空");
        }

        Path resolved = root.resolve(relativePath).normalize();

        // 关键：normalize 之后必须仍在 root 之下
        if (!resolved.startsWith(root)) {
            throw new IllegalArgumentException("路径越界: " + relativePath);
        }

        // 逐级检查敏感目录和文件
        for (String part : relativePath.replace('\\', '/').split("/")) {
            String lower = part.toLowerCase();
            if (FORBIDDEN_DIRS.contains(lower)) {
                throw new IllegalArgumentException("禁止访问目录: " + part);
            }
            if (FORBIDDEN_FILES.contains(lower)) {
                throw new IllegalArgumentException("禁止访问文件: " + part);
            }
            int dot = lower.lastIndexOf('.');
            if (dot > 0 && FORBIDDEN_EXTENSIONS.contains(lower.substring(dot))) {
                throw new IllegalArgumentException("禁止访问文件类型: " + part);
            }
        }

        // 符号链接必须指向根目录内
        try {
            if (Files.exists(resolved) && Files.isSymbolicLink(resolved)) {
                Path target = resolved.toRealPath();
                if (!target.startsWith(root)) {
                    throw new IllegalArgumentException("符号链接指向根目录之外: " + relativePath);
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("无法校验路径: " + relativePath, e);
        }

        return resolved;
    }

    /** 校验路径存在且是文件 */
    public Path resolveFile(String relativePath) {
        Path p = resolve(relativePath);
        if (!Files.exists(p)) {
            throw new IllegalArgumentException("文件不存在: " + relativePath);
        }
        if (!Files.isRegularFile(p)) {
            throw new IllegalArgumentException("不是文件: " + relativePath);
        }
        return p;
    }

    /** 校验路径存在且是目录 */
    public Path resolveDirectory(String relativePath) {
        Path p = resolve(relativePath.isEmpty() ? "." : relativePath);
        if (!Files.exists(p)) {
            throw new IllegalArgumentException("目录不存在: " + relativePath);
        }
        if (!Files.isDirectory(p)) {
            throw new IllegalArgumentException("不是目录: " + relativePath);
        }
        return p;
    }

    public Path root() {
        return root;
    }
}
