package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import com.example.sdlc.requirement.history.semantic.SemanticArchiveIndex;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Optional;

/** 归档服务：只接受已通过门禁的需求，保证历史库里全是合格样本 */
@Service
public class RequirementArchiveService {

    private final RequirementArchiveRepository repository;
    private final SemanticArchiveIndex semanticIndex;
    private final String defaultProjectKey;

    /** Spring 入口：语义层可选注入 */
    @Autowired
    public RequirementArchiveService(
            RequirementArchiveRepository repository,
            ObjectProvider<SemanticArchiveIndex> semanticIndexProvider,
            @Value("${app.project.key:default}") String defaultProjectKey) {
        this.repository = repository;
        this.semanticIndex = semanticIndexProvider.getIfAvailable();
        this.defaultProjectKey = defaultProjectKey;
    }

    /** 测试/纯词法场景便捷构造器 */
    public RequirementArchiveService(RequirementArchiveRepository repository, String defaultProjectKey) {
        this.repository = repository;
        this.semanticIndex = null;
        this.defaultProjectKey = defaultProjectKey;
    }

    /** 归档已通过门禁的需求；未通过直接拒绝 */
    public RequirementArchive archive(RequirementSpec spec, FeasibilityScore score) {
        return archive(spec, score, defaultProjectKey);
    }

    public RequirementArchive archive(RequirementSpec spec, FeasibilityScore score, String projectKey) {
        if (score == null || !score.passed()) {
            throw new IllegalArgumentException("未通过门禁的需求不允许归档");
        }
        RequirementArchive snapshot = RequirementArchive.from(spec, score, projectKey);
        repository.save(snapshot);
        // 同步写入语义索引；语义关闭时跳过，索引内部已 try-catch 不影响归档主流程
        if (semanticIndex != null) {
            semanticIndex.index(snapshot);
        }
        return snapshot;
    }

    public Optional<RequirementArchive> findById(String id) {
        return repository.findById(id, defaultProjectKey);
    }

    public Optional<RequirementArchive> findById(String id, String projectKey) {
        return repository.findById(id, projectKey);
    }

    public String defaultProjectKey() {
        return defaultProjectKey;
    }
}
