package com.example.sdlc.graph;

import com.example.sdlc.identity.ForbiddenException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * threadId → 归属人绑定。
 *
 * 这个映射是 fail-closed 校验的依据：查不到就是 403。
 * 进程内状态意味着重启后会丢，因此由 {@link ApprovalRecoveryBootstrap} 按库里的
 * 待审批记录重建；已经决策完成的线程不重建——它的 pending 记录已被删除，
 * 重启后再绑定回去只会留下一个"绑着但查不到断点"的残影（见 25.4 的实测记录）。
 */
@Component
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class ApprovalOwnership {

    private final Map<String, String> owners = new ConcurrentHashMap<>();

    /** 启动流程时绑定。threadId 一经占用不可复用，即使归属人相同 */
    public void bind(String threadId, String owner) {
        if (threadId == null || threadId.isBlank()) {
            throw new IllegalArgumentException("threadId 不能为空");
        }
        if (owner == null || owner.isBlank()) {
            throw new ForbiddenException("归属人为空，不能启动审批流程");
        }
        String existing = owners.putIfAbsent(threadId, owner);
        if (existing != null) {
            throw new ForbiddenException("线程 " + threadId + " 已存在，不能复用；请重新发起流程");
        }
    }

    /**
     * 查询/决策前校验归属。与 SessionOwnership 一致采用 fail-closed：
     * 未绑定的线程一律拒绝，避免漏绑时静默变成公开可恢复。
     */
    public void requireOwner(String threadId, String owner) {
        String actual = threadId == null ? null : owners.get(threadId);
        if (actual == null || !actual.equals(owner)) {
            throw new ForbiddenException("无权访问审批线程 " + threadId);
        }
    }

    /** 流程结束（未挂起或已完成决策）后释放，避免映射无界增长 */
    public void release(String threadId) {
        if (threadId != null) {
            owners.remove(threadId);
        }
    }

    /** 仅供测试：清空进程内绑定 */
    void clear() {
        owners.clear();
    }
}
