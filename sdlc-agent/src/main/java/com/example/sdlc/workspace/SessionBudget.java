package com.example.sdlc.workspace;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单会话写入配额。
 *
 * 超限时直接报错让模型收敛，不做静默截断——模型看到明确错误才会换策略。
 */
public class SessionBudget {

    private final int maxFiles;
    private final int maxLinesPerFile;
    private final int maxFileBytes;

    private final Map<String, Integer> touchedFiles = new ConcurrentHashMap<>();

    public SessionBudget(int maxFiles, int maxLinesPerFile, int maxFileBytes) {
        this.maxFiles = maxFiles;
        this.maxLinesPerFile = maxLinesPerFile;
        this.maxFileBytes = maxFileBytes;
    }

    /** 写入前调用：校验单文件体积与文件数配额 */
    public void checkBeforeWrite(String path, String content) {
        int bytes = content == null ? 0 : content.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (bytes > maxFileBytes) {
            throw WorkspaceException.rejected(
                    "文件过大: " + path + " 约 " + bytes + " 字节，上限 " + maxFileBytes
                            + "。请拆分文件或只写关键部分。");
        }

        int lines = content == null ? 0 : (int) content.lines().count();
        if (lines > maxLinesPerFile) {
            throw WorkspaceException.rejected(
                    "文件行数超限: " + path + " 有 " + lines + " 行，上限 " + maxLinesPerFile
                            + "。请拆分文件。");
        }

        if (!touchedFiles.containsKey(path) && touchedFiles.size() >= maxFiles) {
            throw WorkspaceException.rejected(
                    "本会话已改动 " + touchedFiles.size() + " 个文件，达到上限 " + maxFiles
                            + "。请先完成当前文件，或说明还需要改哪些文件以便人工评估。");
        }
    }

    public void recordWrite(String path) {
        touchedFiles.merge(path, 1, Integer::sum);
    }

    public void recordDelete(String path) {
        touchedFiles.merge(path, 1, Integer::sum);
    }

    public int touchedCount() {
        return touchedFiles.size();
    }
}
