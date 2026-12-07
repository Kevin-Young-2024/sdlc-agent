package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Optional;

/** 归档服务：只接受已通过门禁的需求，保证历史库里全是合格样本 */
@Service
public class RequirementArchiveService {

    private final RequirementArchiveRepository repository;
    private final String defaultProjectKey;

    public RequirementArchiveService(
            RequirementArchiveRepository repository,
            @Value("${app.project.key:default}") String defaultProjectKey) {
        this.repository = repository;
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
