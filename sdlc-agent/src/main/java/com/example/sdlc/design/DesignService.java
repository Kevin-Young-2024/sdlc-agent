package com.example.sdlc.design;

import com.example.sdlc.requirement.RequirementSpec;
import com.example.sdlc.requirement.RepositoryReadTools;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

/**
 * 设计阶段服务：接收通过门禁的 RequirementSpec，生成技术方案并做对抗式自审。
 */
@Service
public class DesignService {

    private static final String DESIGN_SYSTEM_PROMPT = """
            你是一位资深架构师。根据需求规格和项目现状，产出可执行的技术方案。

            架构纪律（必须遵守）：
            1. 按依赖图排序实施步骤，而不是按重要性：数据库 → 接口 → 业务逻辑 → 调用方。
            2. 垂直切片优先：每一个切片必须可编译、可验证，不要按技术层横切。
            3. 若单一步骤触碰文件超过 5 个，或跨越 2 个以上子系统，必须拆成更小的步骤。
            4. 每 2-3 步插入一个检查点，说明如何验证这一段已完成。
            5. 技术方案要贴合项目现有技术栈，不要引入不必要的新框架。

            你可以调用只读工具查看项目结构和代码，确保方案贴合实际。

            产出内容：
            - architecture：架构设计，说明分层与关键组件
            - interfaces：接口契约列表（REST 风格，含路径和请求响应结构）
            - adrs：关键架构决策，每个含决策、背景、备选方案、后果
            - implementationSteps：按依赖图排序的实施步骤，含检查点

            用简洁中文，不要写空话套话。
            """;

    private static final String REVIEW_SYSTEM_PROMPT = """
            你是一位以挑剔著称的技术评审专家。下面是一个技术方案，请做对抗式自审。

            假设方案作者过度自信，最可能错在哪里？具体指出：
            1. overConfidenceRisks：最可能导致返工或故障的 2-4 个风险点，要具体，不要泛泛而谈。
            2. hiddenAssumptions：方案未言明但实现时会暴露的假设。
            3. questionsForHuman：必须由人拍板的问题（涉及 trade-off、业务优先级、安全底线）。

            不要重复方案已有的内容。只输出真正有信息量的质疑。用简洁中文。
            """;

    private final ChatClient chatClient;
    private final RepositoryReadTools readTools;

    public DesignService(ChatClient.Builder chatClientBuilder, RepositoryReadTools readTools) {
        this.chatClient = chatClientBuilder.build();
        this.readTools = readTools;
    }

    /** 生成技术方案（不含自审） */
    public DesignSpec draft(RequirementSpec spec) {
        String designId = "design-" + spec.id();

        var draft = chatClient.prompt()
                .system(DESIGN_SYSTEM_PROMPT)
                .user("需求规格：\n" + spec
                        + "\n\n请先查看项目结构，再产出技术方案。")
                .tools(readTools)
                .call()
                .entity(DesignDraft.class);

        return new DesignSpec(
                designId,
                spec.id(),
                draft.architecture(),
                draft.interfaces() == null ? java.util.List.of() : draft.interfaces(),
                draft.adrs() == null ? java.util.List.of() : draft.adrs(),
                draft.implementationSteps() == null ? java.util.List.of() : draft.implementationSteps(),
                null
        );
    }

    /** 对抗式自审，返回带自审结果的完整 DesignSpec */
    public DesignSpec review(DesignSpec draft) {
        var review = chatClient.prompt()
                .system(REVIEW_SYSTEM_PROMPT)
                .user("技术方案：\n" + draft)
                .call()
                .entity(DesignSpec.SelfReview.class);

        return new DesignSpec(
                draft.id(),
                draft.requirementId(),
                draft.architecture(),
                draft.interfaces(),
                draft.adrs(),
                draft.implementationSteps(),
                review
        );
    }

    /** 完整设计流程：生成 + 自审 */
    public DesignSpec design(RequirementSpec spec) {
        return review(draft(spec));
    }

    /* 中间结构化输出载体：Spring AI 的 .entity() 需要具体类型 */
    public record DesignDraft(
            String architecture,
            java.util.List<DesignSpec.InterfaceContract> interfaces,
            java.util.List<DesignSpec.Adr> adrs,
            java.util.List<String> implementationSteps
    ) {}
}
