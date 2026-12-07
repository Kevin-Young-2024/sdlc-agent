package com.example.sdlc.requirement.history;

import java.util.List;
import java.util.Optional;

/** 归档仓储接口：内存实现与未来的 JDBC 实现共用，切换不动上层 */
public interface RequirementArchiveRepository {

    /** 幂等保存：同一 archiveKey 覆盖 */
    void save(RequirementArchive archive);

    Optional<RequirementArchive> findById(String id, String projectKey);

    List<RequirementArchive> findByProject(String projectKey);

    /** 全量读出：向量索引重建时用（换 embedding 模型后维度变化，旧向量必须重算） */
    List<RequirementArchive> findAll();
}
