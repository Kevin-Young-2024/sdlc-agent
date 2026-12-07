package com.example.sdlc.requirement.history;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 默认归档实现：内存。重启不丢失需配置 app.archive.store=jdbc 切换到 JDBC 实现。 */
@Repository
@ConditionalOnProperty(name = "app.archive.store", havingValue = "memory", matchIfMissing = true)
public class InMemoryArchiveRepository implements RequirementArchiveRepository {

    private final ConcurrentHashMap<String, RequirementArchive> store = new ConcurrentHashMap<>();

    @Override
    public void save(RequirementArchive archive) {
        store.put(archive.archiveKey(), archive);
    }

    @Override
    public Optional<RequirementArchive> findById(String id, String projectKey) {
        return Optional.ofNullable(store.get(projectKey + "::" + id));
    }

    @Override
    public List<RequirementArchive> findByProject(String projectKey) {
        return store.values().stream()
                .filter(a -> a.projectKey().equals(projectKey))
                .sorted(Comparator.comparing(RequirementArchive::passedAt).reversed())
                .toList();
    }

    @Override
    public List<RequirementArchive> findAll() {
        return store.values().stream()
                .sorted(Comparator.comparing(RequirementArchive::passedAt).reversed())
                .toList();
    }
}
