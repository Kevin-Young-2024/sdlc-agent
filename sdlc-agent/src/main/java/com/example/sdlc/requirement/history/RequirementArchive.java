package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;

import java.time.Instant;
import java.util.List;

/**
 * 已通过门禁的需求归档快照。
 * 构造时做防御性拷贝，保证归档后不受原对象变更影响。
 */
public record RequirementArchive(
        String id,
        String title,
        String targetUser,
        String businessRule,
        String acceptanceCriteria,
        List<String> outOfScope,
        List<String> openQuestions,
        FeasibilityScore score,
        Instant passedAt,
        String projectKey
) {

    public RequirementArchive {
        outOfScope = outOfScope == null ? List.of() : List.copyOf(outOfScope);
        openQuestions = openQuestions == null ? List.of() : List.copyOf(openQuestions);
    }

    public static RequirementArchive from(RequirementSpec spec, FeasibilityScore score, String projectKey) {
        return new RequirementArchive(
                spec.id(), spec.title(), spec.targetUser(), spec.businessRule(),
                spec.acceptanceCriteria(), spec.outOfScope(), spec.openQuestions(),
                score, Instant.now(), projectKey
        );
    }

    /** 按 id 归档，重复归档同一 id 视为覆盖（幂等），解决自审提出的重复记录风险 */
    public String archiveKey() {
        return projectKey + "::" + id;
    }
}
