package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.example.sdlc.workspace.ChangeSet;
import com.example.sdlc.workspace.CompileCheckProperties;
import com.example.sdlc.workspace.CompileCheckService;
import com.example.sdlc.workspace.FileChange;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** 自审要把编译结果纳入判定，但"没跑编译"不能算失败 */
class SelfReviewCompileTest {

    private final ChangeSet changes = new ChangeSet(
            "ws-1", "ai/ws-1", "base",
            List.of(new FileChange("src/Main.java", FileChange.ChangeType.MODIFIED, 1, 0)),
            1, 0, "+ change", false, "hash", Instant.now());

    private OverAllState state() {
        Map<String, Object> data = new HashMap<>();
        data.put("changes", changes);
        data.put("reviewRound", 0);
        data.put("workspacePath", "D:/tmp/ws-1");
        return new OverAllState(data);
    }

    @Test
    void 编译失败使自审不通过并回流() throws Exception {
        CompileCheckService failing = new CompileCheckService(new CompileCheckProperties()) {
            @Override
            public Optional<Result> check(Path workspace, ChangeSet cs) {
                return Optional.of(new Result(true, false, "mvn -o compile", 1, "COMPILATION ERROR"));
            }
        };

        Map<String, Object> out = new SelfReviewNode(failing).apply(state());

        assertThat(out.get("reviewPassed")).isEqualTo(false);
        assertThat((String) out.get("reviewFeedback")).contains("编译校验失败").contains("COMPILATION ERROR");
        assertThat(out.get("compileCheck")).isNotNull();
    }

    @Test
    void 未命中白名单不影响自审结论() throws Exception {
        CompileCheckService skipping = new CompileCheckService(new CompileCheckProperties()) {
            @Override
            public Optional<Result> check(Path workspace, ChangeSet cs) {
                return Optional.empty();
            }
        };

        Map<String, Object> out = new SelfReviewNode(skipping).apply(state());

        assertThat(out.get("reviewPassed")).isEqualTo(true);
        assertThat(out).doesNotContainKey("compileCheck");
    }

    @Test
    void 编译通过则自审通过() throws Exception {
        CompileCheckService ok = new CompileCheckService(new CompileCheckProperties()) {
            @Override
            public Optional<Result> check(Path workspace, ChangeSet cs) {
                return Optional.of(new Result(true, true, "mvn -o compile", 0, "BUILD SUCCESS"));
            }
        };

        Map<String, Object> out = new SelfReviewNode(ok).apply(state());

        assertThat(out.get("reviewPassed")).isEqualTo(true);
    }
}
