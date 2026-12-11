package com.example.sdlc.workspace;

/**
 * 把租约会话传递到图节点边界的检查器。
 *
 * 问题：心跳目前只在 Controller 的临界区里保活，图节点（CodeNode / SelfReviewNode）
 * 是异步执行的，中间会调用模型、编译、git 操作。心跳线程发现租约丢失后只置 lost 标志，
 * 若节点不主动检查，后面仍会继续烧模型 token、改写沙箱——这正是"心跳异常只记日志、
 * 不中断正在跑的图调用"那条遗留项。
 *
 * 做法：Controller 用 {@link #run(WorkflowLease.LeaseSession, Supplier)} 包住整段图推进，
 * 把当前会话放进 ThreadLocal；节点在不可逆动作前调用 {@link #ensureHeld()}。
 * 没有绑定会话时（例如直接单测节点）直接放行，避免改变既有调用方行为。
 *
 * 为什么不用 Thread.interrupt() 中断模型调用：对阻塞式 HTTP/线程池调用不可靠，
 * 且会打断无关的共享线程；在节点边界显式检查是更确定的停手点。
 */
public final class LeaseGuard {

    private static final ThreadLocal<WorkflowLease.LeaseSession> CURRENT = new ThreadLocal<>();

    private LeaseGuard() {
    }

    /**
     * 在租约会话作用域内执行一段图推进。会话结束时无论成功失败都清理 ThreadLocal，
     * 避免线程池复用线程时把上一个请求的租约带到下一个请求。
     */
    public static <T> T run(WorkflowLease.LeaseSession session, ThrowingSupplier<T> action) throws Exception {
        WorkflowLease.LeaseSession prior = CURRENT.get();
        CURRENT.set(session);
        try {
            return action.get();
        } finally {
            if (prior == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(prior);
            }
        }
    }

    @FunctionalInterface
    public interface ThrowingSupplier<T> {
        T get() throws Exception;
    }

    /** 节点边界检查：租约已丢则抛 409，让整条图推进停下来 */
    public static void ensureHeld() {
        WorkflowLease.LeaseSession session = CURRENT.get();
        if (session != null) {
            session.ensureHeld();
        }
    }

    /** 当前是否有绑定的租约会话（节点测试断言用） */
    public static boolean bound() {
        return CURRENT.get() != null;
    }

    /** 仅供测试清理，避免线程复用造成的跨用例污染 */
    static void clear() {
        CURRENT.remove();
    }
}
