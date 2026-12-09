package com.example.sdlc.identity;

/**
 * 网关注入的身份三元组（可带密钥轮换用的 kid）。
 *
 * 为什么不直接做成 {@code @RequestHeader} 参数对象：
 * 1. record / 普通类上的 {@code @RequestHeader} 不会被 Spring 视为请求参数，
 *    这类对象会被当成请求体静默绑成 null——签名校验就会被悄悄跳过；
 * 2. {@code @RequestHeader} 的 {@code @Target} 只允许方法参数，放在字段上直接编译失败。
 *
 * 所以 Controller 仍然逐个声明请求头，但一律通过 {@link #of} 构造本对象再
 * {@link #resolve}，保证「验签」这件事只有一个入口，新增端点不会漏。
 *
 * kid 不传时保留三参工厂，语义等同旧协议（走当前密钥）。
 */
public record IdentityHeaders(String userId, String timestamp, String signature, String kid) {

    /** 从三个请求头构造，Controller 里保持一行（不含 kid） */
    public static IdentityHeaders of(String userId, String timestamp, String signature) {
        return new IdentityHeaders(userId, timestamp, signature, null);
    }

    /** 带 kid 的四参构造：密钥轮换时网关会带上 */
    public static IdentityHeaders of(String userId, String timestamp, String signature, String kid) {
        return new IdentityHeaders(userId, timestamp, signature, kid);
    }

    /** 解析并验签，返回可信归属人；不通过抛 ForbiddenException */
    public String resolve(RequestIdentity identity) {
        return identity.resolve(userId, timestamp, signature, kid);
    }
}
