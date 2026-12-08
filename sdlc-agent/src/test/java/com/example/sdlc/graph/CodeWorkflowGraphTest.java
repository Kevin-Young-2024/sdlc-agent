package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.example.sdlc.design.DesignSpec;
import com.example.sdlc.requirement.RequirementSpec;
import com.example.sdlc.workspace.ChangeSet;
import com.example.sdlc.workspace.CodeService;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 验证全流程图拓扑：通过直达 END，失败回流 code 且只重试一轮 */
class CodeWorkflowGraphTest {

    private final DesignSpec design = new DesignSpec(
            "d1", "r1", "架构", List.of(), List.of(), List.of("步骤一"), null);

    private RequirementSpec spec() {
        return new RequirementSpec("r1", "标题", "用户", "规则", "验收", List.of(), List.of());
    }

    private ChangeSet changes() {
        return new ChangeSet("ws-1", "ai/ws-1", "base", List.of(), 0, 0,
                "", false, "hash", Instant.now());
    }

    private ScoreNode passingScore() throws Exception {
        ScoreNode score = mock(ScoreNode.class);
        when(score.apply(any())).thenReturn(Map.of("passed", true, "total", 85));
        return score;
    }

    private DesignNode designNode() throws Exception {
        DesignNode design = mock(DesignNode.class);
        when(design.apply(any())).thenReturn(Map.of("design", this.design, "needHumanReview", false));
        return design;
    }

    private CodeNode codeNode() throws Exception {
        CodeNode code = mock(CodeNode.class);
        when(code.apply(any())).thenReturn(Map.of(
                "workspaceId", "ws-1",
                "changes", changes(),
                "codeResult", mock(CodeService.CodeResult.class),
                "reviewFeedback", ""));
        return code;
    }

    @Test
    void 自审通过时执行到END且每个节点只跑一次() throws Exception {
        SelfReviewNode review = mock(SelfReviewNode.class);
        when(review.apply(any())).thenReturn(Map.of(
                "reviewPassed", true, "reviewEscalated", false,
                "reviewRound", 1, "reviewFeedback", "", "reviewIssues", List.of()));

        CompiledGraph graph = new CodeWorkflowConfig().requirementToCodeGraph(
                passingScore(), designNode(), mock(RefineNode.class), codeNode(), review);

        OverAllState out = graph.invoke(Map.of(
                "spec", spec(), "refineRound", 0, "reviewRound", 0))
                .orElseThrow(() -> new IllegalStateException("流程无输出"));

        assertThat(out.<Integer>value("reviewRound")).contains(1);
        assertThat(out.<Boolean>value("reviewPassed")).contains(true);
        verify(review, times(1)).apply(any());
    }

    @Test
    void 自审失败未超限则回流code重试一次() throws Exception {
        SelfReviewNode review = mock(SelfReviewNode.class);
        when(review.apply(any()))
                .thenReturn(Map.of(
                        "reviewPassed", false, "reviewEscalated", false,
                        "reviewRound", 1, "reviewFeedback", "问题", "reviewIssues", List.of("问题")))
                .thenReturn(Map.of(
                        "reviewPassed", true, "reviewEscalated", false,
                        "reviewRound", 2, "reviewFeedback", "", "reviewIssues", List.of()));

        CodeNode code = codeNode();
        CompiledGraph graph = new CodeWorkflowConfig().requirementToCodeGraph(
                passingScore(), designNode(), mock(RefineNode.class), code, review);

        OverAllState out = graph.invoke(Map.of(
                "spec", spec(), "refineRound", 0, "reviewRound", 0))
                .orElseThrow(() -> new IllegalStateException("流程无输出"));

        assertThat(out.<Boolean>value("reviewPassed")).contains(true);
        verify(code, times(2)).apply(any());
        verify(review, times(2)).apply(any());
    }

    @Test
    void 达到重试上限后转人工不再执行code() throws Exception {
        SelfReviewNode review = mock(SelfReviewNode.class);
        when(review.apply(any())).thenReturn(Map.of(
                "reviewPassed", false, "reviewEscalated", true,
                "reviewRound", 2, "reviewFeedback", "问题", "reviewIssues", List.of("问题")));

        CodeNode code = codeNode();
        CompiledGraph graph = new CodeWorkflowConfig().requirementToCodeGraph(
                passingScore(), designNode(), mock(RefineNode.class), code, review);

        OverAllState out = graph.invoke(Map.of(
                "spec", spec(), "refineRound", 0, "reviewRound", 1))
                .orElseThrow(() -> new IllegalStateException("流程无输出"));

        assertThat(out.<Boolean>value("reviewEscalated")).contains(true);
        verify(code, times(1)).apply(any());
        verify(review, times(1)).apply(any());
    }
}
