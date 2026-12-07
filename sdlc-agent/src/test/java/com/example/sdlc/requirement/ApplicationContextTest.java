package com.example.sdlc.requirement;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 上下文冒烟测试：验证所有 bean 能正确注入。
 * 单元测试无法发现构造函数歧义等 Spring 容器问题，必须有这一层。
 */
@SpringBootTest(properties = {
        "OPENAI_API_KEY=test-key",
        "app.repository.root=."
})
class ApplicationContextTest {

    @Autowired
    private RepositoryPathGuard pathGuard;

    @Autowired
    private RepositoryReadTools readTools;

    @Autowired
    private RequirementAnalysisService analysisService;

    @Autowired
    private RequirementController controller;

    @Test
    void 所有bean都能注入() {
        assertNotNull(pathGuard);
        assertNotNull(readTools);
        assertNotNull(analysisService);
        assertNotNull(controller);
    }

    @Test
    void 只读工具能列出当前项目结构() {
        String tree = readTools.listProjectStructure("");
        assertNotNull(tree);
        assertFalse(tree.contains(".git"), "不应暴露 .git");
    }
}
