package com.example.sdlc.graph;

/** 审批会话归属校验失败：403，不泄漏他人会话的任何状态 */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
