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
    private volatile Instant lastAccessAt;
    private final Instant createdAt;

    public enum Status {
        INTERVIEWING,   // 访谈中
        REFINING,       // 未过门禁，回炉补充
        PASSED,         // 通过需求门
        ESCALATED       // 超出轮次上限，转人工
    }

    public InterviewSession(String id) {
        this(id, Instant.now());
    }

    /**
     * 指定创建时间。lastAccessAt 与 createdAt 取同一个值，
     * 避免"创建时间来自注入时钟、访问时间来自系统时钟"的不一致。
     */
    public InterviewSession(String id, Instant createdAt) {
        this.id = id;
        this.createdAt = createdAt;
        this.lastAccessAt = createdAt;
    }

    /**
     * 用持久化快照恢复内部状态。仅由仓储层调用：
     * 不走 markPassed 等方法，否则会重置 lastAccessAt 并把状态机推错。
     */
    public void restore(Status status, int round, String transcript,
                        RequirementSpec spec, FeasibilityScore score, Instant lastAccessAt) {
        this.status = status;
        this.round = round;
        this.transcript.setLength(0);
        if (transcript != null) {
            this.transcript.append(transcript);
        }
        this.spec = spec;
        this.score = score;
        this.lastAccessAt = lastAccessAt;
    }

    public String id() { return id; }
    public int round() { return round; }
    public Status status() { return status; }
    public RequirementSpec spec() { return spec; }
    public FeasibilityScore score() { return score; }
    public String transcript() { return transcript.toString(); }

    public Instant lastAccessAt() { return lastAccessAt; }

    public Instant createdAt() { return createdAt; }

    /**
     * 用指定时钟续期。淘汰判定与续期必须共用同一个时钟，
     * 否则状态变更用的是系统时间、TTL 判定用的是注入时钟，活跃会话会被误杀。
     *
     * 刻意不提供无参重载：内部随手调 Instant.now() 正是上一版的 bug 来源。
     */
    public void touch(Instant now) { this.lastAccessAt = now; }

    public void appendExchange(String userInput, String assistantReply) {
        transcript.append("用户: ").append(userInput).append('\n');
        transcript.append("助手: ").append(assistantReply).append("\n\n");
        round++;
    }

    public boolean canContinue() {
        return round < MAX_ROUNDS;
    }

    public void markRefining(RequirementSpec spec, FeasibilityScore score) {
        this.spec = spec;
        this.score = score;
        this.status = canContinue() ? Status.REFINING : Status.ESCALATED;
    }

    public void markPassed(RequirementSpec spec, FeasibilityScore score) {
        this.spec = spec;
        this.score = score;
        this.status = Status.PASSED;
    }

    public void markEscalated() {
        this.status = Status.ESCALATED;
    }
}
