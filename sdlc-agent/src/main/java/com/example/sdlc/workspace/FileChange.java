package com.example.sdlc.workspace;

/** 单个文件的变更摘要 */
public record FileChange(String path, ChangeType type, int added, int removed) {

    public enum ChangeType {
        ADDED, MODIFIED, DELETED, RENAMED
    }

    public String display() {
        String sign = switch (type) {
            case ADDED -> "+";
            case DELETED -> "-";
            case RENAMED -> "→";
            case MODIFIED -> "~";
        };
        return sign + " " + path + " (+" + added + "/-" + removed + ")";
    }
}
