package com.example.sdlc.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** 编译校验必须只跑白名单命令，且能区分"没跑"与"跑失败" */
class CompileCheckServiceTest {

    @TempDir
    Path temp;

    private ChangeSet changes(String path) {
        return new ChangeSet("ws-1", "ai/ws-1", "base",
                List.of(new FileChange(path, FileChange.ChangeType.MODIFIED, 1, 0)),
                1, 0, "+ change", false, "hash", Instant.now());
    }

    private CompileCheckProperties.Command command(String marker, List<String> triggers, String... args) {
        CompileCheckProperties.Command c = new CompileCheckProperties.Command();
        c.setMarker(marker);
        c.setTriggers(triggers);
        c.setArgs(List.of(args));
        return c;
    }

    private CompileCheckService service(CompileCheckProperties props) {
        return new CompileCheckService(props);
    }

    @Test
    void 命中白名单并成功() throws Exception {
        Files.writeString(temp.resolve("pom.xml"), "<project/>");
        CompileCheckProperties props = new CompileCheckProperties();
        props.setCommands(List.of(command("pom.xml", List.of(".java"), "java", "-version")));

        Optional<CompileCheckService.Result> r = service(props).check(temp, changes("src/Main.java"));

        assertThat(r).isPresent();
        assertThat(r.get().run()).isTrue();
        assertThat(r.get().ok()).isTrue();
        assertThat(r.get().exitCode()).isZero();
        assertThat(r.get().output()).contains("version");
    }

    @Test
    void 编译失败保留退出码与输出() throws Exception {
        Files.writeString(temp.resolve("pom.xml"), "<project/>");
        CompileCheckProperties props = new CompileCheckProperties();
        props.setCommands(List.of(command("pom.xml", List.of(".java"), "java", "-no-such-option")));

        CompileCheckService.Result r = service(props).check(temp, changes("src/Main.java")).orElseThrow();

        assertThat(r.ok()).isFalse();
        assertThat(r.exitCode()).isNotZero();
        assertThat(r.output()).isNotBlank();
    }

    @Test
    void 后缀未命中时跳过不执行() throws Exception {
        Files.writeString(temp.resolve("pom.xml"), "<project/>");
        CompileCheckProperties props = new CompileCheckProperties();
        props.setCommands(List.of(command("pom.xml", List.of(".java"), "java", "-version")));

        assertThat(service(props).check(temp, changes("README.md"))).isEmpty();
    }

    @Test
    void 标记文件不存在时跳过() {
        CompileCheckProperties props = new CompileCheckProperties();
        props.setCommands(List.of(command("pom.xml", List.of(".java"), "java", "-version")));

        assertThat(service(props).check(temp, changes("src/Main.java"))).isEmpty();
    }

    @Test
    void 总开关关闭时不执行() throws Exception {
        Files.writeString(temp.resolve("pom.xml"), "<project/>");
        CompileCheckProperties props = new CompileCheckProperties();
        props.setEnabled(false);
        props.setCommands(List.of(command("pom.xml", List.of(".java"), "java", "-version")));

        assertThat(service(props).check(temp, changes("src/Main.java"))).isEmpty();
    }

    @Test
    void shell解释器被拒绝() throws Exception {
        Files.writeString(temp.resolve("pom.xml"), "<project/>");
        CompileCheckProperties props = new CompileCheckProperties();
        props.setCommands(List.of(command("pom.xml", List.of(".java"), "bash", "-c", "echo hi")));

        CompileCheckService.Result r = service(props).check(temp, changes("src/Main.java")).orElseThrow();

        assertThat(r.ok()).isFalse();
        assertThat(r.output()).contains("不在允许范围内");
    }

    @Test
    void 环境变量中的凭证被剔除() {
        var env = CompileCheckService.safeEnv();
        assertThat(env).containsEntry("GIT_TERMINAL_PROMPT", "0");
        assertThat(env.keySet()).noneMatch(k -> {
            String upper = k.toUpperCase(java.util.Locale.ROOT);
            return upper.contains("TOKEN") || upper.contains("KEY") || upper.contains("SECRET")
                    || upper.contains("PASSWORD") || upper.contains("CREDENTIAL");
        });
    }
}
