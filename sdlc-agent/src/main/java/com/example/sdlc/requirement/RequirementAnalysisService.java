package com.example.sdlc.requirement;

import com.example.sdlc.identity.SessionOwnership;
import com.example.sdlc.requirement.history.HistoryReferenceProvider;
import com.example.sdlc.requirement.history.RequirementArchiveService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.UUID;

/**
 * 需求分析核心服务：访谈式追问 → 结构化 Spec → 七维打分 → 需求门。
 *
 * 设计原则：
 * 1. 访谈与打分分离成两次模型调用，各自 Prompt 职责单一，效果更稳定。
 * 2. 加权求和在 Java 里做（FeasibilityScore.total()），模型只给各维度原始分。
 * 3. 门禁判定是纯代码逻辑，完全可单测，不依赖模型。
 */
@Service
public class RequirementAnalysisService {

    private static final String INTERVIEW_SYSTEM_PROMPT = """
            你是一位资深产品经理，正在通过访谈把一个模糊的需求澄清到可以进入开发的程度。

            你的工作方式：
            1. 先用自己的话复述你对需求的理解，让用户确认。
            2. 然后针对模糊点追问。一次最多问 3 个问题，优先问最影响实现的问题。
            3. 当需求存在多种合理解释时，列出 2-3 种选项让用户选，而不是自己假设。
            4. 重点挖清这四项：做什么、为谁做、关键业务规则、验收标准。
            5. 同时留意边界：明确不做什么，以及仍待确认的问题。

            用简洁的中文回答。不要编造用户没说的信息，不确定的就问。
            """;

    private static final String SPEC_SYSTEM_PROMPT = """
            你是一位资深产品经理。根据下面的访谈记录，提取出结构化需求规格。

            规则：
            - 四项必需内容必须填写：做什么(title)、为谁做(targetUser)、业务规则(businessRule)、验收标准(acceptanceCriteria)。
            - 如果访谈记录中确实没有某项信息，填入 "待确认"，不要编造。
            - outOfScope 列出明确不做的事；openQuestions 列出仍需人工确认的问题。
            - 用简洁中文，验收标准要可验证。
            """;

    private static final String SCORE_SYSTEM_PROMPT = """
            你是一位技术负责人，评估以下需求在当前系统中落地的可行性。

            你可以调用以下只读工具来了解项目现状（按需调用，不必全部调用）：
            - listProjectStructure：看项目目录结构和技术栈
            - readFile：读具体源码文件
            - searchCode：搜索相关代码位置
            - countCodeLines：统计代码规模

            评估 repoMatch（仓库匹配度）时，先用 listProjectStructure 看项目是什么技术栈、有哪些模块。
            评估 changeScope（改动范围）和 complexity（技术复杂度）时，可用 searchCode 定位相关代码。

            对七个维度各打 0-100 分，并给出简要理由：
            - clarity（需求清晰度）：信息是否充分、无歧义
            - repoMatch（仓库匹配度）：与现有项目的契合程度
            - changeScope（改动范围）：范围越小分越高
            - complexity（技术复杂度）：越简单分越高
            - externalDeps（外部依赖）：依赖越少分越高
            - risk（风险等级）：风险越低分越高
            - deliveryForm（交付形态）：是否能独立交付验证

            只输出各维度分值，不要计算总分——总分由程序计算。
            """;

    private static final Logger log = LoggerFactory.getLogger(RequirementAnalysisService.class);

    private final ChatClient chatClient;
    private final RepositoryReadTools readTools;
    private final RequirementArchiveService archiveService;
    private final HistoryReferenceProvider historyReference;
    private final SessionOwnership sessionOwnership;
    private final InterviewSessionStore sessionStore;

    public RequirementAnalysisService(ChatClient.Builder chatClientBuilder,
                                      RepositoryReadTools readTools,
                                      RequirementArchiveService archiveService,
                                      HistoryReferenceProvider historyReference,
                                      SessionOwnership sessionOwnership,
                                      InterviewSessionStore sessionStore) {
        this.chatClient = chatClientBuilder.build();
        this.readTools = readTools;
        this.archiveService = archiveService;
        this.historyReference = historyReference;
        this.sessionOwnership = sessionOwnership;
        this.sessionStore = sessionStore;
    }

    /** 启动时从持久层恢复未过期会话，由 {@link SessionBootstrap} 调用 */
    public int restoreSessions() {
        return sessionStore.restore();
    }

    /**
     * 开始一次新访谈，返回首轮追问。
     *
     * 归属在创建会话之前绑定：绑定失败（身份为空/ID 冲突）时不会产生"无主会话"，
     * 也不会白跑一次模型调用。
     */
    public InterviewResult start(String rawRequirement, String owner) {
        String sessionId = UUID.randomUUID().toString();
        // 创建即绑定归属：绑定失败时不会产生任何会话记录
        InterviewSession session = sessionStore.create(sessionId, owner);

        // 自审步骤 8：只在开始访谈时检索一次历史参考，拼接进 user prompt。
        // 参考段落由 HistoryReferenceProvider 做条数/长度截断并明确标注"仅供参考"。
        String historicalContext = historyReference.render(rawRequirement);
        String reply = chatClient.prompt()
                .system(INTERVIEW_SYSTEM_PROMPT)
                .user(historicalContext + "用户提出的需求是：" + rawRequirement + "\n\n请开始访谈。")
                .call()
                .content();

        session.appendExchange(rawRequirement, reply);
        // 首轮对话也要落库：否则重启后会话在、但访谈记录是空的
        sessionStore.save(session);
        return new InterviewResult(sessionId, reply, session.status(), null, null);
    }

    /** 继续访谈：用户回答后，先判断能否固化 Spec，不能则继续追问 */
    public InterviewResult answer(String sessionId, String userAnswer, String owner) {
        InterviewSession session = getSession(sessionId, owner);
        if (session.status() != InterviewSession.Status.INTERVIEWING
                && session.status() != InterviewSession.Status.REFINING) {
            throw new IllegalStateException("会话已结束，状态: " + session.status());
        }

        // 从访谈记录中提取结构化 Spec
        RequirementSpec spec = chatClient.prompt()
                .system(SPEC_SYSTEM_PROMPT)
                .user("访谈记录：\n" + session.transcript() + "\n用户最新回答：" + userAnswer)
                .call()
                .entity(RequirementSpec.class);

        // 四项必需齐全才打分；否则继续追问缺失项
        if (!spec.hasAllRequiredFields()) {
            String prompt = "当前缺失：" + String.join("、", spec.missingFields())
                    + "。请针对这些缺失项追问用户。用户最新回答：" + userAnswer;
            String reply = chatClient.prompt()
                    .system(INTERVIEW_SYSTEM_PROMPT)
                    .user(session.transcript() + "\n" + prompt)
                    .call()
                    .content();
            session.appendExchange(userAnswer, reply);

            if (!session.canContinue()) {
                session.markEscalated();
            }
            sessionStore.save(session);
            return new InterviewResult(sessionId, reply, session.status(), spec, null);
        }

        FeasibilityScore score = score(spec);

        // 需求门：纯代码判定
        if (score.passed()) {
            session.markPassed(spec, score);
            sessionStore.save(session);
            // 旁路归档：失败不影响主流程，只记日志
            try {
                archiveService.archive(spec, score);
            } catch (Exception e) {
                log.warn("需求归档失败，不影响主流程。specId={}", spec.id(), e);
            }
            String reply = "需求已通过评审，总分 " + score.total() + "。可以进入设计阶段。";
            return new InterviewResult(sessionId, reply, session.status(), spec, score);
        }

        // 未通过：携带缺项回炉
        session.markRefining(spec, score);
        sessionStore.save(session);
        String reply = "当前可行性总分 " + score.total() + "（需 ≥ " + FeasibilityScore.PASS_THRESHOLD
                + "）。请针对低分维度补充信息。";
        if (!session.canContinue()) {
            session.markEscalated();
            // 回炉后轮次耗尽会转人工，状态已变，需再存一次
            sessionStore.save(session);
            reply = "已达到最大访谈轮次，需求仍不达标，转人工处理。最终得分 " + score.total() + "。";
        }
        return new InterviewResult(sessionId, reply, session.status(), spec, score);
    }

    /**
     * 七维可行性打分，供访谈流程与 Graph 编排节点共用。
     * 挂载只读工具，让模型能查看仓库辅助评估"仓库匹配度"和"改动范围"。
     */
    public FeasibilityScore score(RequirementSpec spec) {
        return chatClient.prompt()
                .system(SCORE_SYSTEM_PROMPT)
                .user("需求规格：\n" + spec
                        + "\n\n请先用工具了解项目结构，再给出各维度评分。")
                .tools(readTools)
                .call()
                .entity(FeasibilityScore.class);
    }

    /**
     * 读取会话。归属校验在这里统一做，所有调用方（REST、Graph、将来的新入口）
     * 都绕不过去；未绑定或非归属人一律 403。
     */
    public InterviewSession getSession(String sessionId, String owner) {
        sessionOwnership.requireOwner(sessionId, owner);
        InterviewSession session = sessionStore.get(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("会话不存在: " + sessionId);
        }
        return session;
    }

    /** 一次访谈交互的返回结果 */
    public record InterviewResult(
            String sessionId,
            String message,
            InterviewSession.Status status,
            RequirementSpec spec,
            FeasibilityScore score
    ) {}
}
