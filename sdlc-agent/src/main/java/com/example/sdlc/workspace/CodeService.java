package com.example.sdlc.workspace;

import com.example.sdlc.design.DesignSpec;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 编码阶段：把技术方案交给模型，在沙箱里落地。
 *
 * 模型跑完后变更集由服务层自动采集，模型的自述只作为说明文字，
 * 不作为"改了什么"的依据——以磁盘为准。
 */
@Service
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class CodeService {

    private static final String CODING_SYSTEM_PROMPT = """
            你是一位资深工程师，在隔离沙箱中按指令修改代码。当前目录是项目根目录。

            工作纪律：
            1. 动手前先看：用 listDirectory 看结构，用 readFile 读要改的文件。不要凭想象改代码。
            2. 改已有文件用 replaceInFile，oldText 必须唯一匹配（含前后几行上下文）。
               writeFile 只用于新建文件——整体覆盖已有文件会破坏无关代码和缩进。
            3. 保持项目现有代码风格、缩进、命名习惯，不要顺手重构无关代码。
            4. 一次推进一个可编译的小步，改完一个文件确认无误再动下一个。
            5. 以下内容严禁写入：CI 配置、依赖声明（pom.xml/build.gradle/package.json）、
               容器文件、密钥文件。确实需要改时，在总结里说明，由人处理。
            6. 不要在代码里写明文密钥，从环境变量读取。

            完成后用中文说明三件事：改了哪些文件、每个文件改了什么、哪些没做完或需要人确认。
            """;

    private final ChatClient chatClient;
    private final WorkspaceRegistry registry;

    public CodeService(ChatClient.Builder chatClientBuilder, WorkspaceRegistry registry) {
        this.chatClient = chatClientBuilder.build();
        this.registry = registry;
    }

    public record CodeResult(String workspaceId, String summary, ChangeSet changes) {
    }

    /** 新建沙箱并执行设计方案的完整实现 */
    public CodeResult implement(DesignSpec design) {
        ManagedWorkspace ws = registry.create();
        return implementIn(ws, taskFromDesign(design, null));
    }

    /**
     * 把设计方案转成给模型的实施指令。Graph 的自审回流会把上一轮问题通过 feedback 传回来，
     * 让模型在**同一个沙箱**里修正，而不是重新开一个工作区。
     */
    public String taskFromDesign(DesignSpec design, String feedback) {
        String task = buildTaskFromDesign(design);
        if (feedback == null || feedback.isBlank()) {
            return task;
        }
        return task + "\n## 上一轮自审发现的问题（必须修正）\n" + feedback
                + "\n请只针对这些问题改动，不要重写已经正确的部分。\n";
    }

    /** 在已有沙箱内按自然语言指令继续修改 */
    public CodeResult implementIn(ManagedWorkspace ws, String instruction) {
        ws.ensureWritable();

        String summary;
        try {
            summary = chatClient.prompt()
                    .system(CODING_SYSTEM_PROMPT)
                    .user(instruction)
                    .tools(ws.tools())
                    .call()
                    .content();
        } catch (RuntimeException e) {
            throw new WorkspaceException(
                    "编码阶段执行失败（沙箱 " + ws.id() + " 已保留，可查看改动或丢弃）: " + e.getMessage());
        }

        ChangeSet changes = ws.peek();
        return new CodeResult(ws.id(), summary, changes);
    }

    private String buildTaskFromDesign(DesignSpec design) {
        StringBuilder sb = new StringBuilder("技术方案如下，请按实施步骤落地。\n\n");

        sb.append("## 架构\n").append(design.architecture()).append("\n\n");

        if (design.interfaces() != null && !design.interfaces().isEmpty()) {
            sb.append("## 接口契约\n");
            for (DesignSpec.InterfaceContract c : design.interfaces()) {
                sb.append("- ").append(c.method()).append(' ').append(c.path())
                  .append("  (").append(c.name()).append(")\n");
                sb.append("  请求: ").append(c.request()).append('\n');
                sb.append("  响应: ").append(c.response()).append('\n');
            }
            sb.append('\n');
        }

        if (design.implementationSteps() != null && !design.implementationSteps().isEmpty()) {
            sb.append("## 实施步骤（按依赖顺序）\n");
            int i = 1;
            for (String step : design.implementationSteps()) {
                sb.append(i++).append(". ").append(step).append('\n');
            }
            sb.append('\n');
        }

        if (design.selfReview() != null && design.selfReview().hiddenAssumptions() != null
                && !design.selfReview().hiddenAssumptions().isEmpty()) {
            sb.append("## 已知隐含假设（实现时要留意）\n");
            for (String a : design.selfReview().hiddenAssumptions()) {
                sb.append("- ").append(a).append('\n');
            }
        }

        return sb.toString();
    }
}
