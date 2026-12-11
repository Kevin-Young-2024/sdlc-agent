package com.example.sdlc.workspace;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 沙箱写工具集。模型能看到的全部磁盘写入能力。
 *
 * 设计约束：
 * - 实例按会话创建，绑定单一沙箱，模型接触不到 workspaceId
 * - 不提供任何 git 操作，提交只能由服务层在审批后执行
 * - 失败返回可读错误而不是抛异常，让模型自己调整策略而不是中断循环
 */
public class RepositoryWriteTools {

    private static final int MAX_READ_BYTES = 100_000;
    private static final int MAX_TREE_NODES = 200;

    private final ManagedWorkspace workspace;
    private final WorkspaceSandbox sandbox;
    private final SandboxPathGuard guard;
    private final SessionBudget budget;

    public RepositoryWriteTools(ManagedWorkspace workspace) {
        this.workspace = workspace;
        this.sandbox = workspace.sandbox();
        this.guard = workspace.guard();
        this.budget = workspace.budget();
    }

    @Tool(description = """
            创建新文件或整体覆盖已有文件。新建文件时优先用这个。
            修改已有文件时优先用 replaceInFile：整体覆盖容易破坏无关代码、缩进和换行风格。
            reason 必填，说明为什么改这个文件，会进审计日志。""")
    public String writeFile(
            @ToolParam(description = "文件相对路径，例如 src/main/java/com/example/Foo.java") String path,
            @ToolParam(description = "完整文件内容") String content,
            @ToolParam(description = "改动理由，一句话") String reason) {
        workspace.used();

        if (reason == null || reason.isBlank()) {
            return reject("reason 不能为空：说明为什么改这个文件");
        }
        try {
            workspace.ensureWritable();
            Path target = guard.resolveForWrite(path);
            guard.validateContent(path, content);
            budget.checkBeforeWrite(path, content);

            boolean existed = Files.exists(target);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.writeString(target, content, StandardCharsets.UTF_8);
            budget.recordWrite(path);

            int lines = (int) content.lines().count();
            return (existed ? "已覆盖 " : "已创建 ") + path + "（" + lines + " 行）" + progress();
        } catch (WorkspaceException e) {
            return reject(e.getMessage());
        } catch (IOException e) {
            return reject("写入失败 " + path + ": " + e.getMessage());
        }
    }

    @Tool(description = """
            在已有文件中精确替换一段文本。改代码的主力工具。
            oldText 必须在文件中唯一出现：包含足够上下文（前后几行）以保证唯一。
            找不到或者匹配到多处都会失败且不改文件，此时应扩大上下文重试。""")
    public String replaceInFile(
            @ToolParam(description = "文件相对路径") String path,
            @ToolParam(description = "要被替换的原文，必须唯一匹配，含足够上下文") String oldText,
            @ToolParam(description = "替换后的新文本，空字符串表示删除这段") String newText,
            @ToolParam(description = "改动理由，一句话") String reason) {
        workspace.used();

        if (reason == null || reason.isBlank()) {
            return reject("reason 不能为空");
        }
        if (oldText == null || oldText.isEmpty()) {
            return reject("oldText 不能为空：先用 readFile 看清原文");
        }

        try {
            workspace.ensureWritable();
            Path target = guard.resolveForWrite(path);
            if (!Files.exists(target)) {
                return reject("文件不存在: " + path + "。新建文件用 writeFile。");
            }

            String raw = Files.readString(target, StandardCharsets.UTF_8);
            boolean crlf = raw.contains("\r\n");
            String content = crlf ? raw.replace("\r\n", "\n") : raw;
            String needle = oldText.replace("\r\n", "\n");
            String replacement = newText == null ? "" : newText.replace("\r\n", "\n");

            int first = content.indexOf(needle);
            if (first < 0) {
                return reject("在 " + path + " 中找不到 oldText。请先 readFile 确认原文（注意缩进和空格要完全一致）。");
            }
            if (content.indexOf(needle, first + 1) >= 0) {
                return reject("oldText 在 " + path + " 中匹配到多处，无法确定替换位置。"
                        + "请扩大上下文（包含前后各几行）使其唯一。");
            }

            String updated = content.substring(0, first) + replacement + content.substring(first + needle.length());
            guard.validateContent(path, updated);
            budget.checkBeforeWrite(path, updated);

            String out = crlf ? updated.replace("\n", "\r\n") : updated;
            Files.writeString(target, out, StandardCharsets.UTF_8);
            budget.recordWrite(path);

            int line = (int) content.substring(0, first).chars().filter(c -> c == '\n').count() + 1;
            return "已替换 " + path + " 第 " + line + " 行" + progress();
        } catch (WorkspaceException e) {
            return reject(e.getMessage());
        } catch (IOException e) {
            return reject("替换失败 " + path + ": " + e.getMessage());
        }
    }

    @Tool(description = "删除文件。reason 必填。删除会在变更集里明确标出，供人审批时重点查看。")
    public String deleteFile(
            @ToolParam(description = "文件相对路径") String path,
            @ToolParam(description = "删除理由，一句话") String reason) {
        workspace.used();

        if (reason == null || reason.isBlank()) {
            return reject("reason 不能为空");
        }
        try {
            workspace.ensureWritable();
            Path target = guard.resolveForWrite(path);
            if (!Files.exists(target)) {
                return reject("文件不存在: " + path);
            }
            if (Files.isDirectory(target)) {
                return reject("是目录不是文件: " + path);
            }
            Files.delete(target);
            budget.recordDelete(path);
            return "已删除 " + path + progress();
        } catch (WorkspaceException e) {
            return reject(e.getMessage());
        } catch (IOException e) {
            return reject("删除失败 " + path + ": " + e.getMessage());
        }
    }

    @Tool(description = "重命名或移动文件。目标路径同样受写向规则约束。")
    public String moveFile(
            @ToolParam(description = "源文件相对路径") String from,
            @ToolParam(description = "目标相对路径") String to,
            @ToolParam(description = "移动理由，一句话") String reason) {
        workspace.used();

        if (reason == null || reason.isBlank()) {
            return reject("reason 不能为空");
        }
        try {
            workspace.ensureWritable();
            Path source = guard.resolveForWrite(from);
            Path target = guard.resolveForWrite(to);
            if (!Files.exists(source)) {
                return reject("源文件不存在: " + from);
            }
            if (Files.exists(target)) {
                return reject("目标已存在: " + to);
            }
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            budget.recordWrite(to);
            return "已移动 " + from + " → " + to + progress();
        } catch (WorkspaceException e) {
            return reject(e.getMessage());
        } catch (IOException e) {
            return reject("移动失败: " + e.getMessage());
        }
    }

    @Tool(description = "读取沙箱内文件内容，用于修改前确认原文。超过 100KB 会截断。")
    public String readFile(
            @ToolParam(description = "文件相对路径") String path) {
        workspace.used();

        try {
            Path target = guard.resolveForWrite(path);
            if (!Files.exists(target)) {
                return "文件不存在: " + path;
            }
            if (Files.size(target) > MAX_READ_BYTES) {
                byte[] head = new byte[MAX_READ_BYTES];
                try (var in = Files.newInputStream(target)) {
                    int read = in.readNBytes(head, 0, MAX_READ_BYTES);
                    return new String(head, 0, read, StandardCharsets.UTF_8)
                            + "\n\n... (文件超过 " + MAX_READ_BYTES + " 字节，已截断)";
                }
            }
            return Files.readString(target, StandardCharsets.UTF_8);
        } catch (WorkspaceException e) {
            return reject(e.getMessage());
        } catch (IOException e) {
            return reject("读取失败 " + path + ": " + e.getMessage());
        }
    }

    @Tool(description = "列出沙箱内目录结构，用于确认文件位置。传空字符串表示项目根目录。")
    public String listDirectory(
            @ToolParam(description = "目录相对路径，空字符串表示根目录") String path) {
        workspace.used();

        String rel = path == null ? "" : path.replace('\\', '/').trim();
        if (rel.equals(".")) {
            rel = "";
        }
        try {
            Path dir = rel.isEmpty() ? sandbox.dir() : guard.resolveForWrite(rel);
            if (!Files.isDirectory(dir)) {
                return "不是目录: " + path;
            }

            List<String> lines = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(dir, 2)) {
                List<Path> paths = walk
                        .filter(p -> !p.equals(dir))
                        .filter(this::visible)
                        .sorted(Comparator.comparing(p -> dir.relativize(p).toString()))
                        .limit(MAX_TREE_NODES)
                        .toList();
                for (Path p : paths) {
                    String name = dir.relativize(p).toString().replace('\\', '/');
                    if (Files.isDirectory(p)) name += "/";
                    lines.add(name);
                }
            }
            return lines.isEmpty() ? "(空目录)" : String.join("\n", lines);
        } catch (WorkspaceException e) {
            return reject(e.getMessage());
        } catch (IOException e) {
            return reject("列目录失败: " + e.getMessage());
        }
    }

    private boolean visible(Path p) {
        for (Path part : p) {
            String name = part.toString().toLowerCase();
            if (name.equals(".git") || name.equals("target") || name.equals("build")
                    || name.equals("node_modules") || name.equals("__pycache__")) {
                return false;
            }
        }
        return true;
    }

    private String progress() {
        return "　[" + budget.touchedCount() + " 个文件已改动]";
    }

    private String reject(String message) {
        return "拒绝: " + message;
    }
}
