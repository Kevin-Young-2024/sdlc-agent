package com.example.sdlc.graph;

/**
 * 幂等键冲突：同一把键复用了不同载荷，或同一线程想用新键再次决策。
 *
 * 语义上和租约冲突一样是可重试的客户端错误（409），但原因不同：
 * 租约冲突意为"别人正在处理，稍后再试"，幂等冲突意为"请求本身重复且不一致，不能照原样重试"。
 */
public class IdempotencyConflictException extends RuntimeException {

    public IdempotencyConflictException(String message) {
        super(message);
    }
}
