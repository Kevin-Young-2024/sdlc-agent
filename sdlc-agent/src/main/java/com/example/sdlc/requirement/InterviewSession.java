package com.example.sdlc.requirement;

import java.time.Instant;
import java.util.List;

/**
 * 一次需求访谈的状态。真实项目中应持久化到 DB，这里先用内存对象演示流程。
 */
public class InterviewSession {

    public static final int MAX_ROUNDS = 3;

    private final String id;
    private final StringBuilder transcript = new StringBuilder();
    private int round;
    private Status status = Status.INTERVIEWING;
    private RequirementSpec spec;
    private FeasibilityScore score;
    /** 最后一次被访问/推进的时间，TTL 淘汰依据。所有状态变更与读取都会刷新 */
    private volatile Instant lastAccessAt = Instant.now();

    public enum Status {
        INTERVIEWING,   // 访谈中
        REFINING,       // 未过门禁，回炉补充
        PASSED,         // 通过需求门
        ESCALATED       // 超出轮次上限，转人工
    }

    public InterviewSession(String id) {
        this.id = id;
    }

    public String id() { return id; }
    public int round() { return round; }
    public Status status() { return status; }
    public RequirementSpec spec() { return spec; }
    public FeasibilityScore score() { return score; }
    public String transcript() { return transcript.toString(); }

    public Instant lastAccessAt() { return lastAccessAt; }

    /** 读取方（查询、推进、进入设计/编码）调用，避免活跃会话被误淘汰 */
    public void touch() { touch(Instant.now()); }

    /** 用指定时钟续期。淘汰判定与续期必须共用同一个时钟，否则会误判活跃会话 */
    public void touch(Instant now) { this.lastAccessAt = now; }

    public void appendExchange(String userInput, String assistantReply) {
        transcript.append("用户: ").append(userInput).append('\n');
        transcript.append("助手: ").append(assistantReply).append("\n\n");
        round++;
        touch();
    }

    public boolean canContinue() {
        return round < MAX_ROUNDS;
    }

    public void markRefining(RequirementSpec spec, FeasibilityScore score) {
        this.spec = spec;
        this.score = score;
        this.status = canContinue() ? Status.REFINING : Status.ESCALATED;
        touch();
    }

    public void markPassed(RequirementSpec spec, FeasibilityScore score) {
        this.spec = spec;
        this.score = score;
        this.status = Status.PASSED;
        touch();
    }

    public void markEscalated() {
        this.status = Status.ESCALATED;
        touch();
    }
}
