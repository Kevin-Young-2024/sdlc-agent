package com.example.sdlc.identity;

/** 归属校验失败：403，不泄漏他人会话/线程的任何状态 */
public class ForbiddenException extends RuntimeException {

    public ForbiddenException(String message) {
        super(message);
    }
}
