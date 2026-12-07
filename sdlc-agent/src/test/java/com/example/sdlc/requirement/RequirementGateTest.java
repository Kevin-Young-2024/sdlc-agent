package com.example.sdlc.requirement;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 需求门逻辑单测：不依赖模型，验证加权计算、门禁判定和必需字段检查的确定性。
 */
class RequirementGateTest {

    private static RequirementSpec completeSpec() {
        return new RequirementSpec(
                "req-1",
                "支持用户修改绑定手机号",
                "已注册用户",
                "修改前需短信验证码校验，新号码需唯一",
                "修改成功后用新号码可登录，旧号码不可登录",
                List.of("不支持境外号码"),
                List.of()
        );
    }

    private static FeasibilityScore score(int clarity, int repoMatch, int scope,
                                          int complexity, int deps, int risk, int delivery) {
        return new FeasibilityScore(clarity, repoMatch, scope, complexity, deps, risk, delivery, "test");
    }

    @Test
    void 加权总分计算正确() {
        // 20*0.2 + 20*0.2 + 15*0.15 + 15*0.15 + 10*0.1 + 10*0.1 + 10*0.1 = 100
        assertEquals(100, score(100, 100, 100, 100, 100, 100, 100).total());
        // 全 50 分 → 50
        assertEquals(50, score(50, 50, 50, 50, 50, 50, 50).total());
        // 加权验证：clarity=80 其余=60 → 80*0.2 + 60*0.8 = 64
        assertEquals(64, score(80, 60, 60, 60, 60, 60, 60).total());
    }

    @Test
    void 门禁阈值六十分() {
        assertTrue(score(60, 60, 60, 60, 60, 60, 60).passed(), "恰好 60 分应放行");
        assertFalse(score(59, 59, 59, 59, 59, 59, 59).passed(), "59 分应拦截");
    }

    @Test
    void 必需字段齐全时放行() {
        RequirementSpec spec = completeSpec();
        assertTrue(spec.hasAllRequiredFields());
        assertTrue(spec.missingFields().isEmpty());
    }

    @Test
    void 缺失字段被精准识别() {
        RequirementSpec spec = new RequirementSpec(
                "req-2", "某功能", "待确认", "", "验收标准", List.of(), List.of()
        );
        assertFalse(spec.hasAllRequiredFields());
        assertEquals(List.of("businessRule"), spec.missingFields());
    }

    @Test
    void 空白与字面量null都视为缺失() {
        RequirementSpec spec = new RequirementSpec(
                "req-3", "  ", "null", "规则", "验收", List.of(), List.of()
        );
        assertEquals(List.of("title", "targetUser"), spec.missingFields());
    }

    @Test
    void 访谈会话轮次上限后转人工() {
        InterviewSession session = new InterviewSession("s-1");
        for (int i = 0; i < InterviewSession.MAX_ROUNDS; i++) {
            session.appendExchange("回答" + i, "追问" + i);
        }
        assertFalse(session.canContinue(), "达到上限后不应继续");
        session.markEscalated();
        assertEquals(InterviewSession.Status.ESCALATED, session.status());
    }

    @Test
    void 未过门禁但可继续时为回炉状态() {
        InterviewSession session = new InterviewSession("s-2");
        session.appendExchange("需求", "追问");
        session.markRefining(completeSpec(), score(40, 40, 40, 40, 40, 40, 40));
        assertEquals(InterviewSession.Status.REFINING, session.status());
    }
}
