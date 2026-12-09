package com.example.sdlc.requirement;

import com.example.sdlc.identity.IdentityHeaders;
import com.example.sdlc.identity.IdentitySignatureVerifier;
import com.example.sdlc.identity.RequestIdentity;
import com.example.sdlc.identity.SessionOwnership;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 访谈会话入口。
 *
 * 归属最终由 {@link RequirementAnalysisService} 强制（创建时绑定、读取/推进时校验），
 * 这里保留一层 HTTP 边界校验：越权在进入业务前就返回 403，且不会触发任何模型调用。
 */
@RestController
@RequestMapping("/api/requirements")
public class RequirementController {

    private final RequirementAnalysisService service;
    private final RequestIdentity identity;
    private final SessionOwnership sessionOwnership;

    public RequirementController(RequirementAnalysisService service,
                                 RequestIdentity identity,
                                 SessionOwnership sessionOwnership) {
        this.service = service;
        this.identity = identity;
        this.sessionOwnership = sessionOwnership;
    }

    /** 提交原始需求，开始访谈 */
    @PostMapping("/intake")
    public RequirementAnalysisService.InterviewResult intake(
            @RequestBody Map<String, String> body,
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
            @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
            @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid) {
        String owner = IdentityHeaders.of(userId, timestamp, signature, kid).resolve(identity);
        String requirement = body.get("requirement");
        if (requirement == null || requirement.isBlank()) {
            throw new IllegalArgumentException("requirement 不能为空");
        }
        return service.start(requirement, owner);
    }

    /** 回答追问 */
    @PostMapping("/{sessionId}/answer")
    public RequirementAnalysisService.InterviewResult answer(
            @PathVariable String sessionId,
            @RequestBody Map<String, String> body,
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
            @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
            @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid) {
        String owner = IdentityHeaders.of(userId, timestamp, signature, kid).resolve(identity);
        sessionOwnership.requireOwner(sessionId, owner);
        String answer = body.get("answer");
        if (answer == null || answer.isBlank()) {
            throw new IllegalArgumentException("answer 不能为空");
        }
        return service.answer(sessionId, answer, owner);
    }

    /** 查询会话状态 */
    @GetMapping("/{sessionId}")
    public Map<String, Object> snapshot(
            @PathVariable String sessionId,
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId,
            @RequestHeader(value = IdentitySignatureVerifier.TIMESTAMP_HEADER, required = false) String timestamp,
            @RequestHeader(value = IdentitySignatureVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(value = IdentitySignatureVerifier.KID_HEADER, required = false) String kid) {
        String owner = IdentityHeaders.of(userId, timestamp, signature, kid).resolve(identity);
        sessionOwnership.requireOwner(sessionId, owner);
        InterviewSession session = service.getSession(sessionId, owner);
        // InterviewSession 的 accessor 是 id() 形式，Jackson 不会序列化成属性，显式组装
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", session.id());
        out.put("round", session.round());
        out.put("status", session.status());
        out.put("spec", session.spec());
        out.put("score", session.score());
        out.put("transcript", session.transcript());
        return out;
    }
}
