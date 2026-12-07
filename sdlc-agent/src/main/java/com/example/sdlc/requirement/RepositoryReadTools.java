package com.example.sdlc.requirement;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * 仓库只读工具集。供模型在评估"仓库匹配度"和"改动范围"时查看代码结构。
 *
 * 全部工具：
 * - 只读，不提供任何写入/删除能力
 * - 路径经过 RepositoryPathGuard 校验，无法越界或读取敏感文件
 * - 返回结果有大小上限，防止撑爆上下文
 */
@Component
public class RepositoryReadTools {

    private static final int MAX_FILE_BYTES = 100_000;      // 单文件最多读 100KB
    private static final int MAX_TREE_NODES = 300;          // 目录树最多 300 个节点
    private static final int MAX_SEARCH_RESULTS = 50;       // 搜索最多 50 条

    private final RepositoryPathGuard guard;

    public RepositoryReadTools(RepositoryPathGuard guard) {
        this.guard = guard;
    }

    @Tool(description = "列出项目目录结构。用于了解项目整体布局、技术栈和模块划分。" +
            "传空字符串表示项目根目录。返回文件和目录的相对路径列表。")
    public String listProjectStructure(
            @ToolParam(description = "要列出的目录相对路径，空字符串表示根目录") String path) {
        Path dir = guard.resolveDirectory(path == null ? "" : path);
        List<String> lines = new ArrayList<>();

        try (Stream<Path> walk = Files.walk(dir, 3)) {
            List<Path> paths = walk
                    .filter(p -> !p.equals(dir))
                    .filter(this::isVisible)
                    .sorted(Comparator.comparing(p -> dir.relativize(p).toString()))
                    .limit(MAX_TREE_NODES)
                    .toList();

            for (Path p : paths) {
                String rel = dir.relativize(p).toString().replace('\\', '/');
                if (Files.isDirectory(p)) rel += "/";
                lines.add(rel);
            }
            if (paths.size() >= MAX_TREE_NODES) {
                lines.add("... (结果已截断，共显示 " + MAX_TREE_NODES + " 项)");
            }
        } catch (IOException e) {
            return "读取目录失败: " + e.getMessage();
        }
        return lines.isEmpty() ? "(空目录)" : String.join("\n", lines);
    }

    @Tool(description = "读取指定源码文件的内容。用于查看具体实现、接口定义或配置。" +
            "文件超过 100KB 会截断。路径必须是项目内的相对路径。")
    public String readFile(
            @ToolParam(description = "文件相对路径，例如 src/main/java/App.java") String path) {
        Path file;
        try {
            file = guard.resolveFile(path);
        } catch (IllegalArgumentException e) {
            return "拒绝访问: " + e.getMessage();
        }

        try {
            long size = Files.size(file);
            if (size > MAX_FILE_BYTES) {
                String head = new String(Files.readAllBytes(file), 0, MAX_FILE_BYTES, StandardCharsets.UTF_8);
                return head + "\n\n... (文件超过 " + MAX_FILE_BYTES + " 字节，已截断)";
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "读取文件失败: " + e.getMessage();
        }
    }

    @Tool(description = "在项目源码中搜索关键字。用于定位相关代码、判断改动范围。" +
            "只搜索常见源码文件类型，返回最多 50 条匹配。")
    public String searchCode(
            @ToolParam(description = "要搜索的关键字，区分大小写") String keyword,
            @ToolParam(description = "搜索起始目录相对路径，空字符串表示根目录") String path) {
        if (keyword == null || keyword.isBlank()) {
            return "关键字不能为空";
        }
        Path dir;
        try {
            dir = guard.resolveDirectory(path == null ? "" : path);
        } catch (IllegalArgumentException e) {
            return "拒绝访问: " + e.getMessage();
        }

        List<String> results = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path file : walk.filter(Files::isRegularFile).filter(this::isSourceFile).toList()) {
                if (results.size() >= MAX_SEARCH_RESULTS) break;
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    if (lines.get(i).contains(keyword)) {
                        String rel = dir.relativize(file).toString().replace('\\', '/');
                        results.add(rel + ":" + (i + 1) + "  " + lines.get(i).trim());
                        if (results.size() >= MAX_SEARCH_RESULTS) break;
                    }
                }
            }
        } catch (IOException e) {
            return "搜索失败: " + e.getMessage();
        }
        if (results.isEmpty()) return "没有找到匹配";
        return String.join("\n", results);
    }

    @Tool(description = "统计项目代码规模：按文件类型统计文件数和行数。" +
            "用于评估改动范围和技术复杂度。")
    public String countCodeLines(
            @ToolParam(description = "统计目录相对路径，空字符串表示根目录") String path) {
        Path dir;
        try {
            dir = guard.resolveDirectory(path == null ? "" : path);
        } catch (IllegalArgumentException e) {
            return "拒绝访问: " + e.getMessage();
        }

        java.util.Map<String, Integer> fileCounts = new java.util.TreeMap<>();
        java.util.Map<String, Integer> lineCounts = new java.util.TreeMap<>();

        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path file : walk.filter(Files::isRegularFile).filter(this::isSourceFile).toList()) {
                String name = file.getFileName().toString();
                String ext = name.contains(".") ? name.substring(name.lastIndexOf('.')) : "(无扩展名)";
                try {
                    int lines = Files.readAllLines(file, StandardCharsets.UTF_8).size();
                    fileCounts.merge(ext, 1, Integer::sum);
                    lineCounts.merge(ext, lines, Integer::sum);
                } catch (IOException ignored) {
                    // 单个文件读取失败不影响整体统计
                }
            }
        } catch (IOException e) {
            return "统计失败: " + e.getMessage();
        }

        StringBuilder sb = new StringBuilder("文件类型\t文件数\t行数\n");
        int totalFiles = 0, totalLines = 0;
        for (String ext : fileCounts.keySet()) {
            sb.append(ext).append('\t').append(fileCounts.get(ext))
              .append('\t').append(lineCounts.get(ext)).append('\n');
            totalFiles += fileCounts.get(ext);
            totalLines += lineCounts.get(ext);
        }
        sb.append("合计\t").append(totalFiles).append('\t').append(totalLines);
        return sb.toString();
    }

    private boolean isSourceFile(Path p) {
        if (!isVisible(p)) return false;
        String name = p.getFileName().toString().toLowerCase();
        return name.endsWith(".java") || name.endsWith(".kt") || name.endsWith(".xml")
                || name.endsWith(".yml") || name.endsWith(".yaml") || name.endsWith(".properties")
                || name.endsWith(".json") || name.endsWith(".sql") || name.endsWith(".md")
                || name.endsWith(".js") || name.endsWith(".ts") || name.endsWith(".py")
                || name.endsWith(".go") || name.endsWith(".rs") || name.endsWith(".html")
                || name.endsWith(".css");
    }

    /** 过滤掉隐藏文件和构建产物目录 */
    private boolean isVisible(Path p) {
        for (Path part : p) {
            String name = part.toString().toLowerCase();
            if (name.startsWith(".") || name.equals("target") || name.equals("build")
                    || name.equals("node_modules")) {
                return false;
            }
        }
        return true;
    }
}
