package com.example.sdlc.requirement;

/**
 * 七维可行性评分。
 * 模型只负责各维度的 0-100 分值，加权求和由 Java 代码计算，保证确定性。
 */
public record FeasibilityScore(
        int clarity,        // 需求清晰度 20%
        int repoMatch,      // 仓库匹配度 20%
        int changeScope,    // 改动范围 15%
        int complexity,     // 技术复杂度 15%
        int externalDeps,   // 外部依赖 10%
        int risk,           // 风险等级 10%
        int deliveryForm,   // 交付形态 10%
        String reasoning
) {

    public static final int PASS_THRESHOLD = 60;

    /** 加权总分，四舍五入 */
    public int total() {
        double raw = clarity * 0.20
                + repoMatch * 0.20
                + changeScope * 0.15
                + complexity * 0.15
                + externalDeps * 0.10
                + risk * 0.10
                + deliveryForm * 0.10;
        return (int) Math.round(raw);
    }

    public boolean passed() {
        return total() >= PASS_THRESHOLD;
    }
}
