package com.example.sdlc.graph;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.action.NodeAction;
import com.example.sdlc.workspace.ChangeSet;
import com.example.sdlc.workspace.CompileCheckService;
import com.example.sdlc.workspace.FileChange;
import com.example.sdlc.workspace.SandboxPathGuard;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 编码自审节点。
 *
 * 判定刻意做成确定性的：变更是否存在、是否碰了禁写文件、diff 是否疑似含凭据、
 * diff 是否被截断。这些都不交给模型——模型自评"我写得挺好"没有任何约束力。
 *
 * 最多重试一轮，之后转人工，避免图在 code ↔ selfReview 之间无限循环烧 token。
 */
@Component
@ConditionalOnProperty(name = "app.agent.write.enabled", havingValue = "true")
public class SelfReviewNode implements NodeAction {

    public static final int MAX_REVIEW_ROUNDS = 2;

    private final CompileCheckService compileCheck;

    /** 保留无参构造，便于纯逻辑单测 */
    public SelfReviewNode() {
        this(null);
    }

    @Autowired
    public SelfReviewNode(CompileCheckService compileCheck) {
        this.compileCheck = compileCheck;
    }

    @Override
    public Map<String, Object> apply(OverAllState state) throws Exception {
        // 编译与模型自审都可能耗时，租约已丢时在这里停手
        com.example.sdlc.workspace.LeaseGuard.ensureHeld();
        ChangeSet changes = (ChangeSet) state.value("changes").orElse(null);
        int round = state.value("reviewRound", 0);

        List<String> issues = review(changes);

        List<String> compileIssues = new ArrayList<>();
        Optional<CompileCheckService.Result> compileResult = runCompileCheck(state, changes);
        compileResult.filter(r -> r.run() && !r.ok()).ifPresent(r -> compileIssues.add(
                "编译校验失败（" + r.command() + "，exit=" + r.exitCode() + "）：\n"
                        + (r.output().isBlank() ? "(无输出)" : r.output())));
        issues.addAll(compileIssues);

        boolean passed = issues.isEmpty();
        int nextRound = round + 1;
        boolean escalated = !passed && nextRound >= MAX_REVIEW_ROUNDS;

        String feedback = passed
                ? ""
                : "自审未通过（第 " + nextRound + " 轮）：\n- "
                    + String.join("\n- ", issues) + "\n请修正后重新交付。";

        Map<String, Object> out = new HashMap<>();
        out.put("reviewPassed", passed);
        out.put("reviewRound", nextRound);
        out.put("reviewEscalated", escalated);
        out.put("reviewFeedback", feedback);
        out.put("reviewIssues", issues);
        compileResult.ifPresent(r -> out.put("compileCheck", r));
        return out;
    }

    private Optional<CompileCheckService.Result> runCompileCheck(OverAllState state, ChangeSet changes) {
        if (compileCheck == null || changes == null || changes.isEmpty()) {
            return Optional.empty();
        }
        String path = state.value("workspacePath", String.class).orElse("");
        if (path.isBlank()) {
            return Optional.empty();
        }
        return compileCheck.check(Path.of(path), changes);
    }

    /** 纯函数，便于单测；不改任何外部状态 */
    static List<String> review(ChangeSet changes) {
        List<String> issues = new ArrayList<>();
        if (changes == null) {
            issues.add("没有编码产物（状态中缺少 changes）");
            return issues;
        }
        if (changes.isEmpty()) {
            issues.add("模型没有产生任何文件改动，无法进入审批");
        }

        for (FileChange f : changes.files()) {
            if (SandboxPathGuard.isForbiddenPath(f.path())) {
                issues.add("改动了禁止写入的路径: " + f.path());
            }
            if (f.type() == FileChange.ChangeType.DELETED) {
                issues.add("删除了文件，需人工确认: " + f.path());
            }
        }

        if (SandboxPathGuard.containsSecret(changes.diff())) {
            issues.add("diff 中疑似包含凭据（密钥/token），禁止进入审批");
        }
        if (changes.diffTruncated()) {
            issues.add("diff 已被截断，无法完整审查，请缩小改动范围");
        }
        return issues;
    }
}
