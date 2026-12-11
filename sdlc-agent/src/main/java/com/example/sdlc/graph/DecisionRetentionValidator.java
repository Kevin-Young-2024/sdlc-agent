package com.example.sdlc.graph;

import com.example.sdlc.workspace.WriteProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 决策保留期与审批 token 有效期的启动期一致性校验。
 *
 * 两个值分开配，但语义上必须满足「保留期 >= token 有效期」：
 * 决策记录存在的意义就是让客户端在超时后拿回首次签发的 token。
 * 如果保留期比 token 活得短，客户端重放时记录已被清扫，只能拿到 409，
 * 而它以为自己拿回的是一个可用凭证——这是配置层面的沉默错配，启动就拦住。
 *
 * 只在写工具开启时校验；写工具关闭时这两个配置没有实际作用，不该挡住启动。
 */
@Component
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class DecisionRetentionValidator {

    /** 与 ApprovalSweeper 的兜底保持一致：非正数视为 30 分钟 */
    static final int FALLBACK_MINUTES = 30;

    public DecisionRetentionValidator(WriteProperties props) {
        int ttl = effective(props.getGit().getApprovalTtlMinutes());
        int retention = effective(props.getDecisionRetentionMinutes());
        if (retention < ttl) {
            throw new IllegalStateException(
                    "决策保留期(" + retention + "m) 必须 >= 审批 token 有效期(" + ttl
                            + "m)，否则重放时拿到的将是已过期的凭证。"
                            + "请同时调整 AGENT_DECISION_RETENTION_MINUTES 与 AGENT_APPROVAL_TTL_MINUTES");
        }
    }

    /** 供测试直接校验规则，不必构造 Spring 上下文 */
    static boolean valid(int ttlMinutes, int retentionMinutes) {
        return effective(retentionMinutes) >= effective(ttlMinutes);
    }

    private static int effective(int minutes) {
        return minutes > 0 ? minutes : FALLBACK_MINUTES;
    }
}
