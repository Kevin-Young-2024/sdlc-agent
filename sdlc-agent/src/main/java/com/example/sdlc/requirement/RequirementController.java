package com.example.sdlc.requirement;

import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/requirements")
public class RequirementController {

    private final RequirementAnalysisService service;

    public RequirementController(RequirementAnalysisService service) {
        this.service = service;
    }

    /** 提交原始需求，开始访谈 */
    @PostMapping("/intake")
    public RequirementAnalysisService.InterviewResult intake(@RequestBody Map<String, String> body) {
        String requirement = body.get("requirement");
        if (requirement == null || requirement.isBlank()) {
            throw new IllegalArgumentException("requirement 不能为空");
        }
        return service.start(requirement);
    }

    /** 回答追问 */
    @PostMapping("/{sessionId}/answer")
    public RequirementAnalysisService.InterviewResult answer(
            @PathVariable String sessionId,
            @RequestBody Map<String, String> body) {
        String answer = body.get("answer");
        if (answer == null || answer.isBlank()) {
            throw new IllegalArgumentException("answer 不能为空");
        }
        return service.answer(sessionId, answer);
    }

    /** 查询会话状态 */
    @GetMapping("/{sessionId}")
    public InterviewSession snapshot(@PathVariable String sessionId) {
        InterviewSession session = service.getSession(sessionId);
        if (session == null) {
            throw new IllegalArgumentException("会话不存在: " + sessionId);
        }
        return session;
    }
}
