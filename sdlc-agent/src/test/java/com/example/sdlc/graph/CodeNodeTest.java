package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.example.sdlc.design.DesignSpec;
import com.example.sdlc.workspace.ChangeSet;
import com.example.sdlc.workspace.CodeService;
import com.example.sdlc.workspace.ManagedWorkspace;
import com.example.sdlc.workspace.WorkspaceRegistry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 编码节点：首轮建沙箱，自审回流必须复用同一个沙箱并带上反馈 */
class CodeNodeTest {

    private final DesignSpec design = new DesignSpec(
            "d1", "r1", "架构", List.of(), List.of(), List.of("步骤一"), null);

    private ChangeSet changes() {
        return new ChangeSet("ws-1", "ai/ws-1", "base", List.of(), 0, 0,
                "", false, "hash", Instant.now());
    }

    @Test
    void 首轮新建沙箱且不带旧反馈() throws Exception {
        WorkspaceRegistry registry = mock(WorkspaceRegistry.class);
        CodeService codeService = mock(CodeService.class);
        ManagedWorkspace ws = mock(ManagedWorkspace.class);
        when(registry.create()).thenReturn(ws);
        when(codeService.taskFromDesign(eq(design), any())).thenReturn("任务");
        when(codeService.implementIn(eq(ws), eq("任务")))
                .thenReturn(new CodeService.CodeResult("ws-1", "完成", changes()));

        Map<String, Object> data = new HashMap<>();
        data.put("design", design);
        Map<String, Object> result = new CodeNode(codeService, registry).apply(new OverAllState(data));

        assertThat(result.get("workspaceId")).isEqualTo("ws-1");
        assertThat(result.get("changes")).isNotNull();
        assertThat(result.get("reviewFeedback")).isEqualTo("");
        verify(registry).create();
        verify(registry, never()).get(anyString());
        verify(codeService).taskFromDesign(eq(design), eq(""));
    }

    @Test
    void 自审回流复用原沙箱并把问题注入指令() throws Exception {
        WorkspaceRegistry registry = mock(WorkspaceRegistry.class);
        CodeService codeService = mock(CodeService.class);
        ManagedWorkspace ws = mock(ManagedWorkspace.class);
        when(registry.get("ws-1")).thenReturn(ws);
        when(codeService.taskFromDesign(eq(design), eq("自审问题"))).thenReturn("修正任务");
        when(codeService.implementIn(eq(ws), eq("修正任务")))
                .thenReturn(new CodeService.CodeResult("ws-1", "已修正", changes()));

        Map<String, Object> data = new HashMap<>();
        data.put("design", design);
        data.put("workspaceId", "ws-1");
        data.put("reviewFeedback", "自审问题");
        Map<String, Object> result = new CodeNode(codeService, registry).apply(new OverAllState(data));

        assertThat(result.get("workspaceId")).isEqualTo("ws-1");
        verify(registry, never()).create();
        verify(codeService).taskFromDesign(eq(design), eq("自审问题"));
        verify(codeService).implementIn(eq(ws), eq("修正任务"));
    }

    @Test
    void 缺少设计产物时直接失败不创建沙箱() {
        WorkspaceRegistry registry = mock(WorkspaceRegistry.class);
        CodeService codeService = mock(CodeService.class);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> new CodeNode(codeService, registry).apply(new OverAllState(Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("design");

        verifyNoInteractions(registry, codeService);
    }
}
