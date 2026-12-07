package com.example.sdlc.requirement.history;

import org.springframework.stereotype.Repository;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 内存归档实现。原型阶段使用，重启数据不丢失需求时可替换为 JDBC 实现。 */
@Repository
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
}
