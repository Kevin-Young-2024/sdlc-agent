package com.example.sdlc.workspace;

import java.time.Instant;
import java.util.List;

/**
 * 一次会话的完整变更集。
 *
 * diffHash 覆盖**完整** diff：审批绑定它，commit 前重新计算比对。
 * diff 字段可能被截断（只影响展示），哈希始终基于全量内容。
 */
public record ChangeSet(
        String workspaceId,
        String branch,
        String baseCommit,
        List<FileChange> files,
        int totalAdded,
        int totalRemoved,
        String diff,
        boolean diffTruncated,
        String diffHash,
        Instant createdAt) {

    public ChangeSet {
        files = List.copyOf(files);
    }

    public boolean isEmpty() {
        return files.isEmpty();
    }

    public int fileCount() {
        return files.size();
    }

    /** 给模型/用户看的摘要，不带完整 diff */
    public String summary() {
        if (isEmpty()) {
            return "无改动";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(fileCount()).append(" 个文件, +").append(totalAdded).append("/-").append(totalRemoved).append('\n');
        for (FileChange f : files) {
            sb.append("  ").append(f.display()).append('\n');
        }
        if (diffTruncated) {
            sb.append("(diff 已截断，仅展示前部分)\n");
        }
        return sb.toString();
    }
}
