package com.example.sdlc.graph;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * sessionId → 归属人绑定。与 ApprovalOwnership 同为进程内状态。
 *
 * 会话 ID 由服务端 UUID 生成，客户端无法指定，因此不存在抢占他人 sessionId 的问题；
 * 本绑定用于防止猜到 UUID 后越权读取访谈内容或消费已通过的 Spec。
 */
@Component
public class SessionOwnership {

    private final Map<String, String> owners = new ConcurrentHashMap<>();

    /** 访谈创建时绑定归属 */
    public void bind(String sessionId, String owner) {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId 不能为空");
        }
        if (owner == null || owner.isBlank()) {
            throw new ForbiddenException("归属人为空，不能创建会话");
        }
        owners.put(sessionId, owner);
    }

    /** 读取/推进/消费会话前校验归属；未绑定的会话交给调用方原有逻辑处理 */
    public void requireOwner(String sessionId, String owner) {
        String actual = owners.get(sessionId);
        if (actual == null) {
            return;
        }
        if (!actual.equals(owner)) {
            throw new ForbiddenException("无权访问会话 " + sessionId);
        }
    }

    /** 仅供测试：清空进程内绑定 */
    void clear() {
        owners.clear();
    }
}
