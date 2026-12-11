package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.example.sdlc.design.DesignSpec;
import com.example.sdlc.workspace.CodeService;
import com.example.sdlc.workspace.LeaseGuard;
import com.example.sdlc.workspace.ManagedWorkspace;
import com.example.sdlc.workspace.WorkspaceRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 编码节点：设计门通过后，在隔离沙箱里按设计方案落地代码。
 *
 * 自审回流时复用同一个 workspaceId——重开沙箱会丢掉上一轮已改好的部分，
 * 反馈也就无从"修正"，只能整段重写。
 */
@Component
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class CodeNode implements NodeAction {

    private final CodeService codeService;
    private final WorkspaceRegistry registry;

    public CodeNode(CodeService codeService, WorkspaceRegistry registry) {
        this.codeService = codeService;
        this.registry = registry;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) throws Exception {
        // 模型调用前检查租约：心跳线程发现丢失后，不能继续烧 token 或改沙箱
        LeaseGuard.ensureHeld();
        DesignSpec design = (DesignSpec) state.value("design")
                .orElseThrow(() -> new IllegalStateException("状态中缺少 design"));

        String existingId = state.value("workspaceId", String.class).orElse("");
        ManagedWorkspace ws = existingId.isBlank() ? registry.create() : registry.get(existingId);

        String feedback = state.value("reviewFeedback", String.class).orElse("");
        CodeService.CodeResult result =
                codeService.implementIn(ws, codeService.taskFromDesign(design, feedback));

        // 自审要靠它定位沙箱执行白名单编译；存字符串避免检查点序列化 Path
        String workspacePath = ws.dir() == null ? "" : ws.dir().toString();
        return Map.of(
                "workspaceId", result.workspaceId(),
                "workspacePath", workspacePath,
                "codeResult", result,
                "changes", result.changes(),
                // 反馈已被本轮消费，清空避免影响下一轮自审
                "reviewFeedback", ""
        );
    }
}
