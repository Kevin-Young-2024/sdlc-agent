package com.example.sdlc.requirement;

import com.example.sdlc.graph.SessionOwnership;
import com.example.sdlc.identity.RequestIdentity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 访谈会话入口。sessionId 由服务端生成，创建时绑定 X-User-Id 归属，
 * 后续读取/推进会话前校验归属，越权 403。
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
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId) {
        String requirement = body.get("requirement");
        if (requirement == null || requirement.isBlank()) {
            throw new IllegalArgumentException("requirement 不能为空");
        }
        String owner = identity.resolve(userId);
        RequirementAnalysisService.InterviewResult result = service.start(requirement);
        sessionOwnership.bind(result.sessionId(), owner);
        return result;
    }

    /** 回答追问 */
    @PostMapping("/{sessionId}/answer")
    public RequirementAnalysisService.InterviewResult answer(
            @PathVariable String sessionId,
            @RequestBody Map<String, String> body,
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId) {
        sessionOwnership.requireOwner(sessionId, identity.resolve(userId));
        String answer = body.get("answer");
        if (answer == null || answer.isBlank()) {
            throw new IllegalArgumentException("answer 不能为空");
        }
        return service.answer(sessionId, answer);
    }

    /** 查询会话状态 */
    @GetMapping("/{sessionId}")
    public Map<String, Object> snapshot(
            @PathVariable String sessionId,
            @RequestHeader(value = RequestIdentity.HEADER, required = false) String userId) {
        sessionOwnership.requireOwner(sessionId, identity.resolve(userId));
        InterviewSession session = service.getSession(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("会话不存在: " + sessionId);
        }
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
