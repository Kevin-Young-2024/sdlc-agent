package com.example.sdlc.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * 在沙箱内执行白名单编译命令。
 *
 * 安全边界：
 * - 命令只能来自 {@link CompileCheckProperties}，模型无法传入；
 * - ProcessBuilder 参数数组，不经过 shell，杜绝命令拼接；
 * - 拒绝 shell 解释器作为可执行程序；
 * - 环境变量剔除含 TOKEN/KEY/SECRET/PASSWORD/CREDENTIAL 的项，避免凭证进入子进程；
 * - 输出重定向到临时文件并限时，防止管道阻塞或子进程挂死。
 */
@Component
public class CompileCheckService {

    private static final Logger log = LoggerFactory.getLogger(CompileCheckService.class);
    private static final List<String> SHELLS = List.of("sh", "bash", "cmd", "cmd.exe", "powershell", "pwsh");
    private static final List<String> SECRET_HINTS =
            List.of("TOKEN", "KEY", "SECRET", "PASSWORD", "CREDENTIAL", "APIKEY", "API_KEY");

    private final CompileCheckProperties props;

    public CompileCheckService(CompileCheckProperties props) {
        this.props = props;
    }

    /** 未命中白名单时返回 empty——"没跑"和"跑失败"必须区分开 */
    public Optional<Result> check(Path workspace, ChangeSet changes) {
        if (!props.isEnabled() || workspace == null || changes == null || changes.isEmpty()) {
            return Optional.empty();
        }
        CommandSpec spec = select(workspace, changes);
        if (spec == null) {
            return Optional.empty();
        }
        return Optional.of(run(workspace, spec));
    }

    /** 按配置顺序取第一条命中的规则 */
    CommandSpec select(Path workspace, ChangeSet changes) {
        for (CompileCheckProperties.Command c : props.getCommands()) {
            if (c.getArgs() == null || c.getArgs().isEmpty()) {
                continue;
            }
            String marker = c.getMarker() == null ? "" : c.getMarker().trim();
            if (!marker.isEmpty() && !Files.isRegularFile(workspace.resolve(marker))) {
                continue;
            }
            List<String> triggers = c.getTriggers() == null ? List.of() : c.getTriggers();
            boolean touched = triggers.isEmpty() || changes.files().stream()
                    .map(f -> f.path().toLowerCase(Locale.ROOT))
                    .anyMatch(p -> triggers.stream().anyMatch(t -> p.endsWith(t.toLowerCase(Locale.ROOT))));
            if (touched) {
                return new CommandSpec(List.copyOf(c.getArgs()));
            }
        }
        return null;
    }

    private Result run(Path workspace, CommandSpec spec) {
        List<String> args = spec.args();
        String exe = args.get(0).toLowerCase(Locale.ROOT);
        if (SHELLS.contains(exe) || exe.contains("/") || exe.contains("\\")) {
            // 配置被写坏时宁可跳过，也不给 shell 开后门
            log.warn("编译白名单命令被拒绝（shell 或路径形式的可执行程序）: {}", exe);
            return new Result(false, false, String.join(" ", args), -1,
                    "编译命令不在允许范围内");
        }

        Path output = null;
        try {
            output = Files.createTempFile("sdlc-compile-", ".log");
            ProcessBuilder pb = new ProcessBuilder(args);
            pb.directory(workspace.toFile());
            pb.environment().clear();
            pb.environment().putAll(safeEnv());
            pb.redirectErrorStream(true);
            pb.redirectOutput(output.toFile());

            Process p = pb.start();
            boolean finished = p.waitFor(Math.max(1, props.getTimeoutSeconds()), TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                p.waitFor(5, TimeUnit.SECONDS);
                return new Result(true, false, String.join(" ", args), -2,
                        "编译超时（" + props.getTimeoutSeconds() + " 秒），进程已终止");
            }
            String text = Files.readString(output, StandardCharsets.UTF_8);
            if (text.length() > props.getMaxOutputChars()) {
                text = "...(输出已截断)\n" + text.substring(text.length() - props.getMaxOutputChars());
            }
            return new Result(true, p.exitValue() == 0, String.join(" ", args), p.exitValue(), text.trim());
        } catch (IOException e) {
            return new Result(true, false, String.join(" ", args), -3,
                    "编译命令启动失败: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(true, false, String.join(" ", args), -4, "编译被中断");
        } finally {
            if (output != null) {
                try {
                    Files.deleteIfExists(output);
                } catch (IOException ignored) {
                    output.toFile().deleteOnExit();
                }
            }
        }
    }

    /** 只剔除敏感变量，其余保留（Windows 下 PATH/SystemRoot/USERPROFILE 都是必需的） */
    static Map<String, String> safeEnv() {
        Map<String, String> clean = new java.util.HashMap<>();
        System.getenv().forEach((k, v) -> {
            String upper = k.toUpperCase(Locale.ROOT);
            if (SECRET_HINTS.stream().noneMatch(upper::contains)) {
                clean.put(k, v);
            }
        });
        clean.put("GIT_TERMINAL_PROMPT", "0");
        return clean;
    }

    public record CommandSpec(List<String> args) {}

    /** run=false 表示没有命中白名单，不能当作编译失败 */
    public record Result(boolean run, boolean ok, String command, int exitCode, String output) {}
}
