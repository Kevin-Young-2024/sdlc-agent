package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.example.sdlc.workspace.ChangeSet;
import com.example.sdlc.workspace.FileChange;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 自审判定必须是确定性的，不依赖模型自评 */
class SelfReviewNodeTest {

    private final SelfReviewNode node = new SelfReviewNode();

    private ChangeSet changes(String path, String diff) {
        return changes(path, diff, false);
    }

    private ChangeSet changes(String path, String diff, boolean truncated) {
        return new ChangeSet(
                "ws-1", "ai/ws-1", "base",
                path == null ? List.of()
                        : List.of(new FileChange(path, FileChange.ChangeType.MODIFIED, 3, 1)),
                3, 1, diff, truncated, "hash", Instant.now());
    }

    private OverAllState state(ChangeSet cs, int round) {
        Map<String, Object> data = new java.util.HashMap<>();
        data.put("changes", cs);
        data.put("reviewRound", round);
        return new OverAllState(data);
    }

    @Test
    void 正常变更通过() throws Exception {
        Map<String, Object> result = node.apply(state(changes("src/Main.java", "+ String name = \"a\";"), 0));

        assertThat(result.get("reviewPassed")).isEqualTo(true);
        assertThat(result.get("reviewEscalated")).isEqualTo(false);
        assertThat(result.get("reviewRound")).isEqualTo(1);
        assertThat((List<?>) result.get("reviewIssues")).isEmpty();
    }

    @Test
    void 空变更被拒绝() throws Exception {
        Map<String, Object> result = node.apply(state(changes(null, ""), 0));

        assertThat(result.get("reviewPassed")).isEqualTo(false);
        assertThat((String) result.get("reviewFeedback")).contains("没有产生任何文件改动");
    }

    @Test
    void 缺少编码产物被拒绝() throws Exception {
        Map<String, Object> result = node.apply(state(null, 0));

        assertThat(result.get("reviewPassed")).isEqualTo(false);
        assertThat((String) result.get("reviewFeedback")).contains("没有编码产物");
    }

    @Test
    void 禁写文件被拒绝且指出路径() throws Exception {
        Map<String, Object> result = node.apply(state(changes("pom.xml", "+<dependency/>"), 0));

        assertThat(result.get("reviewPassed")).isEqualTo(false);
        assertThat((String) result.get("reviewFeedback")).contains("pom.xml");
    }

    @Test
    void diff中疑似凭据被拒绝() throws Exception {
        Map<String, Object> result = node.apply(
                state(changes("src/Config.java", "+ String key = \"sk-abcdefghijklmnopqrstuvwxyz\";"), 0));

        assertThat(result.get("reviewPassed")).isEqualTo(false);
        assertThat((String) result.get("reviewFeedback")).contains("凭据");
    }

    @Test
    void diff被截断时不能进入审批() throws Exception {
        Map<String, Object> result = node.apply(
                state(changes("src/Main.java", "+ something", true), 0));

        assertThat(result.get("reviewPassed")).isEqualTo(false);
        assertThat((String) result.get("reviewFeedback")).contains("截断");
    }

    @Test
    void 重试一轮后仍失败则转人工不无限回流() throws Exception {
        Map<String, Object> result = node.apply(
                state(changes(null, ""), SelfReviewNode.MAX_REVIEW_ROUNDS - 1));

        assertThat(result.get("reviewPassed")).isEqualTo(false);
        assertThat(result.get("reviewEscalated")).isEqualTo(true);
    }
}
