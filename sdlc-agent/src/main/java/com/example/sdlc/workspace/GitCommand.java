package com.example.sdlc.workspace;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * git 命令执行封装。
 *
 * 约束：
 * - GIT_TERMINAL_PROMPT=0：任何需要交互凭证的场景立刻失败，不挂住进程
 * - core.quotepath=false：中文路径不被转义成 \345\205\254 这种八进制
 * - 超时 60s：git 在等锁或等网络时不能拖死请求线程
 */
public final class GitCommand {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);

    private GitCommand() {
    }

    public record Result(int exitCode, String output) {
        public boolean ok() {
            return exitCode == 0;
        }
    }

    /** 执行 git，返回合并后的输出；不抛异常（调用方按 exitCode 判断） */
    public static Result run(Path workDir, String... args) {
        return runWithEnv(workDir, java.util.Map.of(), args);
    }

    /**
     * 带额外环境变量执行 git。
     *
     * push 凭证走环境变量而不是 URL：token 不进命令行参数（ps 可见）、
     * 也不写进 remote url（会落到 .git/config 明文）。
     */
    public static Result runWithEnv(Path workDir, java.util.Map<String, String> extraEnv, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.add("--no-pager");
        cmd.add("-c");
        cmd.add("core.quotepath=false");
        cmd.addAll(Arrays.asList(args));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(workDir.toFile());
        pb.redirectErrorStream(true);
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().put("GIT_ASKPASS", "");
        pb.environment().putAll(extraEnv);

        try {
            Process process = pb.start();
            String output;
            try (InputStream in = process.getInputStream()) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                in.transferTo(buf);
                output = buf.toString(StandardCharsets.UTF_8);
            }
            if (!process.waitFor(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return new Result(-1, "git 命令超时: " + String.join(" ", args));
            }
            return new Result(process.exitValue(), output);
        } catch (IOException e) {
            return new Result(-1, "git 执行失败: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(-1, "git 执行被中断");
        }
    }

    /** 执行 git，非零退出码抛异常 */
    public static Result runOrThrow(Path workDir, String... args) {
        Result r = run(workDir, args);
        if (!r.ok()) {
            throw new WorkspaceException("git 命令失败: " + String.join(" ", args) + "\n" + r.output());
        }
        return r;
    }
}
