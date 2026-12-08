package com.example.sdlc.graph;

import com.example.sdlc.identity.ForbiddenException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * threadId → 归属人绑定。
 *
 * 与 MemorySaver 同为进程内状态：重启后绑定与检查点一起丢失，未决审批无法恢复。
 * 已完成线程的绑定也保留，防止复用同一 threadId 读到旧检查点。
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
