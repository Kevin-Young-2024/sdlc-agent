package com.example.sdlc.requirement.history.semantic;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.history.RequirementArchive;
import com.example.sdlc.requirement.history.RequirementArchiveRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 启动期向量库自愈：核心是"维度不匹配绝不加载旧索引"。
 *
 * 这是换 embedding 模型时最容易踩的坑——384 维的旧向量配 512 维新模型，
 * 不会报错，只会安静地返回垃圾相似度。所以维度校验必须被测试锁住。
 */
class SemanticIndexBootstrapTest {

    private static final int MINILM_DIMS = 384;
    private static final int BGE_DIMS = 512;

    @TempDir
    Path tempDir;

    private SimpleVectorStore vectorStore;
    private EmbeddingModel embeddingModel;
    private SemanticArchiveIndex semanticIndex;
    private RequirementArchiveRepository repository;
    private File vectorFile;

    @BeforeEach
    void setUp() {
        vectorStore = mock(SimpleVectorStore.class);
        embeddingModel = mock(EmbeddingModel.class);
        semanticIndex = mock(SemanticArchiveIndex.class);
        repository = mock(RequirementArchiveRepository.class);
        vectorFile = tempDir.resolve("vectors.json").toFile();
    }

    private SemanticIndexBootstrap bootstrap() {
        return new SemanticIndexBootstrap(
                vectorStore, embeddingModel, semanticIndex, repository, vectorFile.getPath());
    }

    @Test
    void 维度一致时直接加载不重建() throws IOException {
        Files.writeString(vectorFile.toPath(), "{}");
        VectorIndexMetaFile.writeDimensions(vectorFile, BGE_DIMS);
        when(embeddingModel.dimensions()).thenReturn(BGE_DIMS);
        when(repository.findAll()).thenReturn(List.of(archive("a1")));
        when(semanticIndex.isEmpty()).thenReturn(false);

        bootstrap().run(null);

        verify(vectorStore).load(vectorFile);
        verify(semanticIndex, never()).reindexAll(any());
    }

    @Test
    void 维度不一致时丢弃旧索引并从归档重建() throws IOException {
        Files.writeString(vectorFile.toPath(), "{\"stale\":true}");
        VectorIndexMetaFile.writeDimensions(vectorFile, MINILM_DIMS);
        when(embeddingModel.dimensions()).thenReturn(BGE_DIMS);
        when(repository.findAll()).thenReturn(List.of(archive("a1"), archive("a2")));

        bootstrap().run(null);

        verify(vectorStore, never()).load(any(java.io.File.class));
        verify(semanticIndex).reindexAll(any());
        assertEquals(BGE_DIMS, VectorIndexMetaFile.readDimensions(vectorFile),
                "重建后元信息应更新为新模型维度");
    }

    @Test
    void 向量文件缺失时从归档重建() {
        when(embeddingModel.dimensions()).thenReturn(BGE_DIMS);
        when(repository.findAll()).thenReturn(List.of(archive("a1")));

        bootstrap().run(null);

        verify(vectorStore, never()).load(any(java.io.File.class));
        verify(semanticIndex).reindexAll(any());
    }

    @Test
    void 加载后为空也会重建() throws IOException {
        Files.writeString(vectorFile.toPath(), "{}");
        VectorIndexMetaFile.writeDimensions(vectorFile, BGE_DIMS);
        when(embeddingModel.dimensions()).thenReturn(BGE_DIMS);
        when(repository.findAll()).thenReturn(List.of(archive("a1")));
        when(semanticIndex.isEmpty()).thenReturn(true);

        bootstrap().run(null);

        verify(semanticIndex).reindexAll(any());
    }

    @Test
    void 归档为空时不重建也不报错() {
        when(embeddingModel.dimensions()).thenReturn(BGE_DIMS);
        when(repository.findAll()).thenReturn(List.of());

        bootstrap().run(null);

        verify(semanticIndex, never()).reindexAll(any());
        assertEquals(BGE_DIMS, VectorIndexMetaFile.readDimensions(vectorFile),
                "空归档也应写入元信息，避免下次启动重复判定");
    }

    @Test
    void 模型不可用时不重建避免启动失败() {
        when(embeddingModel.dimensions()).thenThrow(new IllegalStateException("onnx 加载失败"));

        bootstrap().run(null);

        verify(semanticIndex, never()).reindexAll(any());
    }

    private RequirementArchive archive(String id) {
        FeasibilityScore score = new FeasibilityScore(
                80, 80, 80, 80, 80, 80, 80, "ok");
        return new RequirementArchive(
                id, "标题" + id, "产品经理", "业务规则", "验收标准",
                List.of(), List.of(), score, Instant.now(), "default");
    }
}
