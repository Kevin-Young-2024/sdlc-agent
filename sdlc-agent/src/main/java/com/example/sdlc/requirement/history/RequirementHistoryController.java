package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/** 历史需求检索接口 */
@RestController
@RequestMapping("/api/requirements/history")
public class RequirementHistoryController {

    private final RequirementSearchService searchService;
    private final RequirementArchiveService archiveService;

    public RequirementHistoryController(RequirementSearchService searchService,
                                        RequirementArchiveService archiveService) {
        this.searchService = searchService;
        this.archiveService = archiveService;
    }

    /** 按关键字检索历史需求，无匹配返回空列表 */
    @GetMapping("/search")
    public Map<String, Object> search(
            @RequestParam String q,
            @RequestParam(defaultValue = "10") int limit,
            @RequestParam(required = false) String projectKey) {

        if (q == null || q.isBlank()) {
            throw new IllegalArgumentException("q 不能为空");
        }
        String key = projectKey == null || projectKey.isBlank()
                ? archiveService.defaultProjectKey() : projectKey;

        List<RequirementSearchService.HistoryHit> hits = searchService.search(q, key, limit);

        List<Map<String, Object>> items = hits.stream().map(hit -> {
            RequirementArchive a = hit.archive();
            return Map.<String, Object>of(
                    "id", a.id(),
                    "title", a.title(),
                    "targetUser", a.targetUser(),
                    "businessRule", a.businessRule(),
                    "acceptanceCriteria", a.acceptanceCriteria(),
                    "totalScore", a.score().total(),
                    "similarity", Math.round(hit.similarity() * 1000) / 1000.0,
                    "passedAt", a.passedAt().toString()
            );
        }).toList();

        return Map.of("items", items, "total", items.size());
    }

    /** 查看完整 Spec 与当时的评分快照 */
    @GetMapping("/{id}")
    public ResponseEntity<?> detail(@PathVariable String id,
                                    @RequestParam(required = false) String projectKey) {
        var found = (projectKey == null || projectKey.isBlank())
                ? archiveService.findById(id)
                : archiveService.findById(id, projectKey);

        return found.<ResponseEntity<?>>map(a -> ResponseEntity.ok(Map.of(
                "id", a.id(),
                "title", a.title(),
                "targetUser", a.targetUser(),
                "businessRule", a.businessRule(),
                "acceptanceCriteria", a.acceptanceCriteria(),
                "outOfScope", a.outOfScope(),
                "openQuestions", a.openQuestions(),
                "score", Map.of(
                        "clarity", a.score().clarity(),
                        "repoMatch", a.score().repoMatch(),
                        "changeScope", a.score().changeScope(),
                        "complexity", a.score().complexity(),
                        "externalDeps", a.score().externalDeps(),
                        "risk", a.score().risk(),
                        "deliveryForm", a.score().deliveryForm(),
                        "reasoning", a.score().reasoning(),
                        "total", a.score().total(),
                        "passed", a.score().passed()
                ),
                "passedAt", a.passedAt().toString(),
                "projectKey", a.projectKey()
        ))).orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("error", "历史需求不存在: " + id)));
    }

    /** 手工补录归档，仅测试/开发环境暴露（自审要求：生产不暴露写入端点） */
    @PostMapping("/archive")
    @Profile("!prod")
    public ResponseEntity<?> archive(@RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        Map<String, Object> specMap = (Map<String, Object>) body.get("spec");
        @SuppressWarnings("unchecked")
        Map<String, Object> scoreMap = (Map<String, Object>) body.get("score");
        if (specMap == null || scoreMap == null) {
            throw new IllegalArgumentException("spec 和 score 不能为空");
        }

        RequirementSpec spec = new RequirementSpec(
                str(specMap, "id"), str(specMap, "title"), str(specMap, "targetUser"),
                str(specMap, "businessRule"), str(specMap, "acceptanceCriteria"),
                strList(specMap.get("outOfScope")), strList(specMap.get("openQuestions"))
        );
        FeasibilityScore score = new FeasibilityScore(
                intVal(scoreMap, "clarity"), intVal(scoreMap, "repoMatch"),
                intVal(scoreMap, "changeScope"), intVal(scoreMap, "complexity"),
                intVal(scoreMap, "externalDeps"), intVal(scoreMap, "risk"),
                intVal(scoreMap, "deliveryForm"), str(scoreMap, "reasoning")
        );

        String projectKey = body.get("projectKey") == null
                ? archiveService.defaultProjectKey() : body.get("projectKey").toString();
        RequirementArchive archived = archiveService.archive(spec, score, projectKey);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Map.of("id", archived.id(), "archived", true));
    }

    private static String str(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v == null ? "" : v.toString();
    }

    private static int intVal(Map<String, Object> m, String key) {
        Object v = m.get(key);
        if (v instanceof Number n) return n.intValue();
        return v == null ? 0 : Integer.parseInt(v.toString());
    }

    @SuppressWarnings("unchecked")
    private static List<String> strList(Object v) {
        if (v instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return List.of();
    }
}
