package com.example.sdlc.requirement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 只读工具的安全测试。脱离模型直接测工具方法，验证路径守卫的有效性。
 */
class RepositoryToolsSecurityTest {

    private Path tempRoot;
    private Path outsideFile;
    private RepositoryPathGuard guard;
    private RepositoryReadTools tools;

    @BeforeEach
    void setUp() throws IOException {
        tempRoot = Files.createTempDirectory("repo-guard-test");
        Path src = Files.createDirectories(tempRoot.resolve("src/main/java"));
        Files.writeString(src.resolve("App.java"), "public class App {}\n// TODO: implement\n");
        Files.createDirectories(tempRoot.resolve(".git"));
        Files.writeString(tempRoot.resolve(".git/config"), "[core] secret");
        Files.writeString(tempRoot.resolve(".env"), "SECRET_KEY=abc123");
        Files.writeString(tempRoot.resolve("server.pem"), "private key");
        Files.createDirectories(tempRoot.resolve("target"));
        Files.writeString(tempRoot.resolve("target/App.class"), "binary");

        outsideFile = Files.createTempFile("outside-secret", ".txt");
        Files.writeString(outsideFile, "TOP SECRET");

        guard = new RepositoryPathGuard(tempRoot.toString(), true);
        tools = new RepositoryReadTools(guard);
    }

    @AfterEach
    void tearDown() throws IOException {
        // Windows 上文件句柄未释放会导致删除失败，用 deleteOnExit 兜底
        try {
            try (var walk = Files.walk(tempRoot)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) {}
                });
            }
            Files.deleteIfExists(outsideFile);
        } catch (IOException ignored) {
            outsideFile.toFile().deleteOnExit();
            tempRoot.toFile().deleteOnExit();
        }
    }

    @Test
    void 正常读取项目内源码文件() {
        String content = tools.readFile("src/main/java/App.java");
        assertTrue(content.contains("public class App"));
    }

    @Test
    void 拒绝路径穿越到项目外() {
        String outsidePath = outsideFile.toAbsolutePath().toString();
        String result = tools.readFile(outsidePath);
        assertTrue(result.startsWith("拒绝访问:"), "绝对路径越界应被拒绝: " + result);
    }

    @Test
    void 拒绝相对路径穿越() {
        String result = tools.readFile("../../etc/passwd");
        assertTrue(result.startsWith("拒绝访问:"));
    }

    @Test
    void 拒绝读取git目录() {
        String result = tools.readFile(".git/config");
        assertTrue(result.startsWith("拒绝访问:"), ".git 应被拒绝: " + result);
    }

    @Test
    void 拒绝读取环境变量文件() {
        String result = tools.readFile(".env");
        assertTrue(result.startsWith("拒绝访问:"));
    }

    @Test
    void 拒绝读取密钥扩展名文件() {
        String result = tools.readFile("server.pem");
        assertTrue(result.startsWith("拒绝访问:"));
    }

    @Test
    void 列目录时隐藏敏感目录() {
        String tree = tools.listProjectStructure("");
        assertFalse(tree.contains(".git"), "目录树不应暴露 .git");
        assertFalse(tree.contains(".env"), "目录树不应暴露 .env");
        assertFalse(tree.contains("target"), "目录树不应暴露构建产物");
        assertTrue(tree.contains("src/"), "应能看到正常源码目录");
    }

    @Test
    void 搜索不进入敏感目录() {
        String result = tools.searchCode("[core]", "");
        assertEquals("没有找到匹配", result, "不应搜索到 .git/config 中的内容");
    }

    @Test
    void 统计只算源码文件() {
        String stats = tools.countCodeLines("");
        assertTrue(stats.contains(".java"));
        assertFalse(stats.contains(".class"), "不应统计构建产物");
    }

    @Test
    void 文件不存在时优雅返回() {
        String result = tools.readFile("no-such-file.java");
        assertTrue(result.startsWith("拒绝访问:"));
    }
}
