package com.example.sdlc;

import com.example.sdlc.graph.IdempotencyConflictException;
import com.example.sdlc.identity.ForbiddenException;
import com.example.sdlc.workspace.LeaseConflictException;
import com.example.sdlc.workspace.WorkspaceException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/** 把应用异常转成合适的 HTTP 状态码，避免 500 泄漏内部细节 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<?> conflict(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    /** 审批会话归属校验失败：403，响应不携带任何会话状态 */
    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<?> forbidden(ForbiddenException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
    }

    /** 沙箱/审批流程：客户端错误 400，git 或 GitHub 侧失败 500 */
    @ExceptionHandler(WorkspaceException.class)
    public ResponseEntity<?> workspace(WorkspaceException e) {
        HttpStatus status = e.isClientError() ? HttpStatus.BAD_REQUEST : HttpStatus.INTERNAL_SERVER_ERROR;
        return ResponseEntity.status(status).body(Map.of("error", e.getMessage()));
    }

    /**
     * 并发推进被租约挡住：409 而不是 400。
     * 请求本身没问题（身份、参数都合法），只是同一线程已有一次决策在跑——
     * 用 400 会让客户端以为要改参数，用 409 才知道该稍后重试。
     */
    @ExceptionHandler(LeaseConflictException.class)
    public ResponseEntity<?> leaseConflict(LeaseConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    /** 幂等键复用冲突：也是 409，但客户端应该改请求而不是盲目重试 */
    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<?> idempotencyConflict(IdempotencyConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }
}
