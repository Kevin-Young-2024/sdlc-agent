package com.example.sdlc.requirement.history.semantic;

import com.example.sdlc.requirement.history.RequirementArchive;
import com.example.sdlc.requirement.history.RequirementArchiveRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.File;
import java.util.List;

/**
 * 向量索引启动期加载与自愈。
 *
 * 三种情况：
 * 1. 向量文件与当前模型维度一致 → 直接加载，重启不丢
 * 2. 维度不一致（换过 embedding 模型）→ 丢弃旧索引，从归档全量重建
 * 3. 文件缺失/损坏/加载后为空，但归档里有数据 → 重建
 *
 * 维度判断靠 sidecar 元信息（{@link VectorIndexMetaFile}），因为向量维度由模型决定：
 * all-MiniLM-L6-v2 = 384，bge-small-zh-v1.5 = 512。跨维度加载会得到垃圾相似度。
 *
 * 全程失败降级：重建失败只是没有语义召回，词法检索照常工作。
 */
@Component
@ConditionalOnProperty(name = "app.semantic.enabled", havingValue = "true", matchIfMissing = true)
public class SemanticIndexBootstrap implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SemanticIndexBootstrap.class);

    private final SimpleVectorStore vectorStore;
    private final EmbeddingModel embeddingModel;
    private final SemanticArchiveIndex semanticIndex;
    private final RequirementArchiveRepository repository;
    private final String vectorFile;

    public SemanticIndexBootstrap(SimpleVectorStore vectorStore,
                                  EmbeddingModel embeddingModel,
                                  SemanticArchiveIndex semanticIndex,
                                  RequirementArchiveRepository repository,
                                  @Value("${app.semantic.vector-file:./data/vectors.json}") String vectorFile) {
        this.vectorStore = vectorStore;
        this.embeddingModel = embeddingModel;
        this.semanticIndex = semanticIndex;
        this.repository = repository;
        this.vectorFile = vectorFile;
    }

    @Override
    public void run(ApplicationArguments args) {
        File file = new File(vectorFile);
        int currentDimensions;
        try {
            currentDimensions = embeddingModel.dimensions();
        } catch (Exception e) {
            log.warn("embedding 模型不可用，本次启动不启用语义召回", e);
            return;
        }

        Integer storedDimensions = VectorIndexMetaFile.readDimensions(file);
        boolean loaded = false;

        if (file.exists() && storedDimensions != null && storedDimensions == currentDimensions) {
            try {
                vectorStore.load(file);
                loaded = true;
                log.info("向量库已从 {} 加载（{} 维）", vectorFile, currentDimensions);
            } catch (Exception e) {
                log.warn("向量库加载失败，将从归档重建。file={}", vectorFile, e);
            }
        } else if (file.exists()) {
            log.warn("向量库维度与当前模型不一致（索引 {} 维，模型 {} 维），丢弃旧索引。file={}",
                    storedDimensions, currentDimensions, vectorFile);
        }

        List<RequirementArchive> archives = repository.findAll();

        // 加载成功但库是空的（文件损坏或被清空），同样需要重建
        if (loaded && !archives.isEmpty() && semanticIndex.isEmpty()) {
            log.warn("向量库加载后为空，从归档重建。");
            loaded = false;
        }

        if (!loaded && !archives.isEmpty()) {
            semanticIndex.reindexAll(archives);
        }

        // 元信息只在索引与当前模型维度一致时才有意义
        VectorIndexMetaFile.writeDimensions(file, currentDimensions);
    }
}
