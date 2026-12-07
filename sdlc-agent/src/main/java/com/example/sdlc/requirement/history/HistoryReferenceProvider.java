package com.example.sdlc.requirement.history;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 访谈历史参考注入（自审步骤 8）。
 *
 * 设计纪律：
 * 1. 只在访谈开始时检索一次——每轮都检索会累积延迟，破坏访谈体验。
 * 2. 条数与字段长度双重截断——历史参考不能挤占 token 预算。
 * 3. 明确标注"仅供参考、不得替代用户表述"——防止历史需求污染用户的真实诉求。
 * 4. 检索失败一律降级为空串——辅助能力绝不能阻断主流程。
 */
@Component
public class HistoryReferenceProvider {

    private static final Logger log = LoggerFactory.getLogger(HistoryReferenceProvider.class);

    private static final String HEADER = """
            以下是历史上已通过门禁的相似需求，仅供你了解本项目的常见表述和验收口径。
            重要：这些只是参考案例，不是用户本次的需求。绝不能把参考里的内容当成用户已确认的信息，
            也不能据此跳过追问或替用户做假设。当用户表述与参考冲突时，以用户表述为准。
            <历史参考>
            """;
    private static final String FOOTER = "</历史参考>";

    private final RequirementSearchService searchService;
    private final String defaultProjectKey;
    private final boolean enabled;
    private final int maxItems;
    private final int maxChars;

    public HistoryReferenceProvider(
            RequirementSearchService searchService,
            @Value("${app.project.key:default}") String defaultProjectKey,
            @Value("${app.history.reference.enabled:true}") boolean enabled,
            @Value("${app.history.reference.max-items:3}") int maxItems,
            @Value("${app.history.reference.max-chars:160}") int maxChars) {
        this.searchService = searchService;
        this.defaultProjectKey = defaultProjectKey;
        this.enabled = enabled;
        this.maxItems = Math.max(1, maxItems);
        this.maxChars = Math.max(40, maxChars);
    }

    /** 用默认项目键生成参考段落；无匹配或关闭时返回空串 */
    public String render(String rawRequirement) {
        return render(rawRequirement, defaultProjectKey);
    }

    /** 生成可直接拼进 user prompt 的历史参考段落；任何异常都降级为空串 */
    public String render(String rawRequirement, String projectKey) {
        if (!enabled || rawRequirement == null || rawRequirement.isBlank()) {
            return "";
        }
        try {
            List<RequirementSearchService.HistoryHit> hits =
                    searchService.search(rawRequirement, projectKey, maxItems);
            if (hits.isEmpty()) {
                return "";
            }

            StringBuilder sb = new StringBuilder(HEADER);
            for (int i = 0; i < hits.size(); i++) {
                RequirementArchive a = hits.get(i).archive();
                sb.append("\n[参考 ").append(i + 1).append("] 标题：").append(clip(a.title()))
                        .append("\n  为谁做：").append(clip(a.targetUser()))
                        .append("\n  业务规则：").append(clip(a.businessRule()))
                        .append("\n  验收标准：").append(clip(a.acceptanceCriteria()));
            }
            sb.append('\n').append(FOOTER).append("\n\n");
            return sb.toString();
        } catch (Exception e) {
            // 参考注入是辅助能力，失败不应影响访谈主流程
            log.warn("历史参考注入失败，本次跳过。projectKey={}", projectKey, e);
            return "";
        }
    }

    /** 单字段按字符上限截断，防止长文本挤占 token */
    private String clip(String text) {
        if (text == null || text.isBlank()) return "（未提供）";
        String clean = text.replaceAll("\\s+", " ").trim();
        return clean.length() <= maxChars ? clean : clean.substring(0, maxChars) + "…";
    }
}
