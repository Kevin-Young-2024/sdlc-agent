package com.example.sdlc.workspace;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 写工具行为：以磁盘结果为准，不以返回文案为准。
 */
class RepositoryWriteToolsTest extends GitTestBase {

    ManagedWorkspace ws;
    RepositoryWriteTools tools;

    @BeforeEach
    void setUp() {
        ws = new ManagedWorkspace(newSandbox(), props);
        tools = ws.tools();
    }

    @Test
    void 创建新文件落盘() {
        String reply = tools.writeFile("src/main/java/New.java", "public class New {}\n", "新增类");

        assertThat(reply).contains("已创建");
        assertThat(read("src/main/java/New.java")).isEqualTo("public class New {}\n");
    }

    @Test
    void replaceInFile精确替换() {
        String reply = tools.replaceInFile("src/main/java/App.java",
                "public static void main(String[] a) {}",
                "public static void main(String[] a) { System.out.println(1); }",
                "加一行输出");

        assertThat(reply).contains("已替换");
        assertThat(read("src/main/java/App.java")).contains("System.out.println(1)");
    }

    @Test
    void 找不到原文时不改文件() {
        String before = read("src/main/java/App.java");

        String reply = tools.replaceInFile("src/main/java/App.java",
                "这段代码不存在", "x", "尝试替换");

        assertThat(reply).contains("拒绝");
        assertThat(reply).contains("找不到 oldText");
        assertThat(read("src/main/java/App.java")).isEqualTo(before);
    }

    @Test
    void 多处匹配时拒绝并提示扩大上下文() throws IOException {
        Files.writeString(ws.dir().resolve("Dup.java"),
                "int a = 1;\nint a = 1;\n", StandardCharsets.UTF_8);

        String reply = tools.replaceInFile("Dup.java", "int a = 1;", "int a = 2;", "改值");

        assertThat(reply).contains("匹配到多处");
        assertThat(read("Dup.java")).isEqualTo("int a = 1;\nint a = 1;\n");
    }

    @Test
    void 保持原有CRLF换行风格() throws IOException {
        Files.writeString(ws.dir().resolve("Win.java"),
                "class Win {\r\n    int x = 1;\r\n}\r\n", StandardCharsets.UTF_8);

        tools.replaceInFile("Win.java", "int x = 1;", "int x = 2;", "改值");

        assertThat(read("Win.java")).isEqualTo("class Win {\r\n    int x = 2;\r\n}\r\n");
    }

    @Test
    void 删除文件() {
        String reply = tools.deleteFile("README.md", "不再需要");

        assertThat(reply).contains("已删除");
        assertThat(Files.exists(ws.dir().resolve("README.md"))).isFalse();
    }

    @Test
    void 移动文件() {
        String reply = tools.moveFile("src/main/java/App.java", "src/main/java/Application.java", "改名");

        assertThat(reply).contains("已移动");
        assertThat(Files.exists(ws.dir().resolve("src/main/java/App.java"))).isFalse();
        assertThat(Files.exists(ws.dir().resolve("src/main/java/Application.java"))).isTrue();
    }

    @Test
    void 写入CI配置被拒绝() {
        String reply = tools.writeFile(".github/workflows/ci.yml", "on: push\n", "改流水线");

        assertThat(reply).contains("拒绝");
        assertThat(Files.exists(ws.dir().resolve(".github/workflows/ci.yml"))).isFalse();
    }

    @Test
    void 写入依赖文件被拒绝() {
        String reply = tools.writeFile("pom.xml", "<project/>", "加依赖");

        assertThat(reply).contains("拒绝");
        assertThat(Files.exists(ws.dir().resolve("pom.xml"))).isFalse();
    }

    @Test
    void 写入明文密钥被拒绝() {
        String reply = tools.writeFile("src/main/java/Config.java",
                "class Config { String k = \"sk-abcdefghijklmnopqrstuvwxyz012345\"; }\n", "配置密钥");

        assertThat(reply).contains("拒绝");
        assertThat(Files.exists(ws.dir().resolve("src/main/java/Config.java"))).isFalse();
    }

    @Test
    void 超出文件数配额后拒绝() {
        // 基类基线上限 20，这里改小验证
        ManagedWorkspace small = new ManagedWorkspace(newSandbox(), propsWithMaxFiles(2));
        RepositoryWriteTools t = small.tools();

        assertThat(t.writeFile("A.java", "class A {}\n", "1")).contains("已创建");
        assertThat(t.writeFile("B.java", "class B {}\n", "2")).contains("已创建");
        assertThat(t.writeFile("C.java", "class C {}\n", "3")).contains("达到上限");
        assertThat(Files.exists(small.dir().resolve("C.java"))).isFalse();
    }

    @Test
    void 改已有文件不计入新文件配额() {
        ManagedWorkspace small = new ManagedWorkspace(newSandbox(), propsWithMaxFiles(2));
        RepositoryWriteTools t = small.tools();

        assertThat(t.writeFile("A.java", "class A {}\n", "1")).contains("已创建");
        // 同一路径多次写只算一个文件
        assertThat(t.writeFile("A.java", "class A { int x; }\n", "2")).contains("已覆盖");
        assertThat(t.writeFile("A.java", "class A { int y; }\n", "3")).contains("已覆盖");
    }

    @Test
    void 缺reason被拒绝() {
        String reply = tools.writeFile("A.java", "class A {}\n", "");

        assertThat(reply).contains("reason 不能为空");
        assertThat(Files.exists(ws.dir().resolve("A.java"))).isFalse();
    }

    @Test
    void 读取沙箱内已改内容() throws IOException {
        Files.writeString(ws.dir().resolve("README.md"), "# 改过了\n", StandardCharsets.UTF_8);

        assertThat(tools.readFile("README.md")).isEqualTo("# 改过了\n");
    }

    private WriteProperties propsWithMaxFiles(int n) {
        WriteProperties p = new WriteProperties();
        p.setEnabled(true);
        p.setWorkspaceDir(props.getWorkspaceDir());
        p.setMaxFilesPerSession(n);
        p.getGit().setBaseBranch("HEAD");
        p.getGit().setBranchPrefix("ai/");
        return p;
    }

    private String read(String relative) {
        try {
            return Files.readString(ws.dir().resolve(relative), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
