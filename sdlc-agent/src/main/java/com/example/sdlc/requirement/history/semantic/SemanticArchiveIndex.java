package com.example.sdlc.requirement.history.semantic;

import com.example.sdlc.requirement.history.RequirementArchive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.io.File;
import java.util.List;
import java.util.Map;

/**
 * 语义索引：把归档需求写入向量库，并提供语义相似度召回。
 *
 * 与词法检索互补：词法擅长精确关键词（"用户注册"），
 * 语义擅长概念相近但用词不同（"登录" ↔ "鉴权"、"找回密码" ↔ "重置凭证"）。
 * 所有操作失败都降级，绝不阻断归档与访谈主流程。
 */
@Service
@ConditionalOnProperty(name = "app.semantic.enabled", havingValue = "true", matchIfMissing = true)
public class SemanticArchiveIndex {

    private static final Logger log = LoggerFactory.getLogger(SemanticArchiveIndex.class);
    public static final String META_ARCHIVE_ID = "archiveId";
    public static final String META_PROJECT_KEY = "projectKey";

    private final SimpleVectorStore vectorStore;
    private final String vectorFile;
    private final boolean enabled;

    public SemanticArchiveIndex(
            SimpleVectorStore vectorStore,
            @Value("${app.semantic.vector-file:./data/vectors.json}") String vectorFile,
            @Value("${app.semantic.enabled:true}") boolean enabled) {
        this.vectorStore = vectorStore;
        this.vectorFile = vectorFile;
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** 归档一条需求到向量库：先删同 id 旧向量（幂等），再写入，最后落盘 */
    public void index(RequirementArchive archive) {
        if (!enabled) return;
        try {
            String documentId = docId(archive);
            vectorStore.delete(List.of(documentId));
            vectorStore.add(List.of(toDocument(archive, documentId)));
            persist();
            log.debug("需求已写入语义索引。id={}, projectKey={}", archive.id(), archive.projectKey());
        } catch (Exception e) {
            log.warn("语义索引写入失败，词法检索仍可用。id={}", archive.id(), e);
        }
    }

    /** 语义召回：返回命中的 archiveId 列表，按相似度降序 */
    public List<String> search(String query, String projectKey, int topK) {
        if (!enabled || query == null || query.isBlank()) return List.of();
        try {
            SearchRequest request = SearchRequest.builder()
                    .query(query)
                    .topK(topK)
                    .similarityThreshold(0.0)
                    .filterExpression(META_PROJECT_KEY + " == '" + escape(projectKey) + "'")
                    .build();
            return vectorStore.similaritySearch(request).stream()
                    .map(doc -> doc.getMetadata().get(META_ARCHIVE_ID))
                    .filter(v -> v != null)
                    .map(String::valueOf)
                    .toList();
        } catch (Exception e) {
            log.warn("语义召回失败，本次退回纯词法检索。projectKey={}", projectKey, e);
            return List.of();
        }
    }

    /** 向量库落盘。单独抽出便于测试与失败隔离 */
    void persist() {
        try {
            File file = new File(vectorFile);
            File parent = file.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            vectorStore.save(file);
        } catch (Exception e) {
            log.warn("向量库落盘失败。file={}", vectorFile, e);
        }
    }

    private Document toDocument(RequirementArchive a, String documentId) {
        // 内容聚焦在语义特征上，避免通用词稀释向量
        String content = "需求：" + a.title()
                + "。目标用户：" + a.targetUser()
                + "。业务规则：" + a.businessRule()
                + "。验收标准：" + a.acceptanceCriteria();
        return Document.builder()
                .id(documentId)
                .text(content)
                .metadata(Map.of(
                        META_ARCHIVE_ID, a.id(),
                        META_PROJECT_KEY, a.projectKey()))
                .build();
    }

    private String docId(RequirementArchive a) {
        return a.projectKey() + "::" + a.id();
    }

    /** 过滤表达式里的字符串转义，防止 projectKey 含引号破坏表达式 */
    private String escape(String value) {
        return value == null ? "" : value.replace("'", "''");
    }
}
