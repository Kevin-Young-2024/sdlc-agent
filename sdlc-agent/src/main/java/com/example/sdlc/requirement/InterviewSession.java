package com.example.sdlc.requirement;

import java.util.ArrayList;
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
