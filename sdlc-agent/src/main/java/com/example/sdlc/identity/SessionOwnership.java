package com.example.sdlc.identity;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * sessionId → 归属人绑定。与 ApprovalOwnership 同为进程内状态。
 *
 * 会话 ID 由服务端 UUID 生成，客户端无法指定，因此不存在抢占他人 sessionId 的问题；
 * 本绑定用于防止猜到 UUID 后越权读取访谈内容或消费已通过的 Spec。
 *
 * 采用 fail-closed：未绑定的会话一律拒绝，而不是放行。
 * 这样即使将来有新的创建路径漏了绑定，后果是"会话不可访问"，而不是"会话对所有人开放"。
 */
@Component
public class SessionOwnership {

    private final Map<String, String> owners = new ConcurrentHashMap<>();

    /**
     * 会话创建时绑定归属。
     * 同一归属人重复绑定幂等；已被他人占用则拒绝，避免后来的创建路径把别人的会话改归属。
     */
    public void bind(String sessionId, String owner) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        if (owner == null || owner.isBlank()) {
            throw new ForbiddenException("归属人为空，不能创建会话");
        }
        String existing = owners.putIfAbsent(sessionId, owner);
        if (existing != null && !existing.equals(owner)) {
            throw new ForbiddenException("无权访问会话 " + sessionId);
        }
    }

    /** 读取、推进、消费会话前校验归属；未绑定视为无权访问 */
    public void requireOwner(String sessionId, String owner) {
        String actual = sessionId == null ? null : owners.get(sessionId);
        if (actual == null || !actual.equals(owner)) {
            throw new ForbiddenException("无权访问会话 " + sessionId);
        }
    }

    /** 会话结束或归档后释放绑定，避免进程内映射无限增长 */
    public void release(String sessionId) {
        if (sessionId != null) {
            owners.remove(sessionId);
        }
    }

    /** 仅供测试：清空进程内绑定。会话仓库 clear 也用它，因此是 public */
    public void clear() {
        owners.clear();
    }
}
