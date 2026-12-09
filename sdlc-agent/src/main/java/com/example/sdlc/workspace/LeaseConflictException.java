package com.example.sdlc.workspace;

import java.time.Duration;

/**
 * 租约冲突：同一线程/沙箱已被另一个请求推进。
 *
 * 单独成一个异常类型而不是复用 {@link WorkspaceException}，
 * 是为了让 HTTP 层能稳定映射成 409（可重试）而不是 400（请求有问题）——
 * 客户端看到 400 会以为自己传错了参数，看到 409 才知道该稍后重试。
 */
public class LeaseConflictException extends RuntimeException {

    public LeaseConflictException(String message) {
        super(message);
    }

    /** 约定的租约键格式，避免各处手拼字符串出现 {@code approval:} 与 {@code approval-} 混用 */
    public static String approvalKey(String threadId) {
        return "approval:" + threadId;
    }

    public static String workspaceKey(String workspaceId) {
        return "workspace:" + workspaceId;
    }

    public static LeaseConflictException forThread(String threadId) {
        return new LeaseConflictException(
                "线程 " + threadId + " 正在被处理（上一次决策尚未结束），请稍后重试");
    }

    public static Duration defaultTtl() {
        return Duration.ofMinutes(5);
    }
}
