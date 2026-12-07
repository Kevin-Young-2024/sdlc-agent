package com.example.sdlc.design;

import java.util.List;

/**
 * 设计阶段产物。接收通过需求门的 RequirementSpec 后生成。
 * 包含技术方案、接口契约、架构决策记录，以及对抗式自审结果。
 */
public record DesignSpec(
        String id,
        String requirementId,
        String architecture,          // 架构设计
        List<InterfaceContract> interfaces,  // 接口契约
        List<Adr> adrs,               // 架构决策记录
        List<String> implementationSteps,    // 依赖图排序的实施步骤
        SelfReview selfReview        // 对抗式自审
) {

    public record InterfaceContract(
            String name,
            String method,
            String path,
            String request,
            String response
    ) {}

    public record Adr(
            String decision,
            String context,
            String alternatives,
            String consequence
    ) {}

    public record SelfReview(
            List<String> overConfidenceRisks,   // 最可能错在哪
            List<String> hiddenAssumptions,     // 未言明假设
            List<String> questionsForHuman      // 待人工确认
    ) {}

    /** 设计门：自审发现高风险项时需人工介入 */
    public boolean needsHumanReview() {
        return selfReview != null
                && (!selfReview.overConfidenceRisks().isEmpty()
                    || !selfReview.questionsForHuman().isEmpty());
    }
}
