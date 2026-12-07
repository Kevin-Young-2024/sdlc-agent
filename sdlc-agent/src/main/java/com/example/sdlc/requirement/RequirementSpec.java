package com.example.sdlc.requirement;

import java.util.List;

/**
 * 访谈结束后固化的强类型需求规格。
 * 这是需求门的产物，也是后续设计/编码/测试阶段的唯一输入契约。
 */
public record RequirementSpec(
        String id,
        String title,
        String targetUser,
        String businessRule,
        String acceptanceCriteria,
        List<String> outOfScope,
        List<String> openQuestions
) {

    /** 需求门放行所必需的四个字段 */
    public boolean hasAllRequiredFields() {
        return isPresent(title)
                && isPresent(targetUser)
                && isPresent(businessRule)
                && isPresent(acceptanceCriteria);
    }

    /** 返回缺失的必需字段名，供回炉时精准告知模型补什么 */
    public List<String> missingFields() {
        java.util.List<String> missing = new java.util.ArrayList<>();
        if (!isPresent(title)) missing.add("title");
        if (!isPresent(targetUser)) missing.add("targetUser");
        if (!isPresent(businessRule)) missing.add("businessRule");
        if (!isPresent(acceptanceCriteria)) missing.add("acceptanceCriteria");
        return List.copyOf(missing);
    }

    private static boolean isPresent(String value) {
        return value != null && !value.isBlank() && !"null".equalsIgnoreCase(value.trim());
    }
}
