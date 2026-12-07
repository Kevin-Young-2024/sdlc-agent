package com.example.sdlc.requirement.history.semantic;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.File;

/**
 * 向量库配置：SimpleVectorStore + 文件持久化。
 *
 * SimpleVectorStore 是 Spring AI 的内存实现，官方定位是测试/演示用；
 * 这里通过 save/load 落盘满足"重启不丢"，接口是标准 VectorStore，
 * 后续换 PgVector / Redis 只需替换本 Bean，上层检索代码零改动。
 */
@Configuration
@ConditionalOnProperty(name = "app.semantic.enabled", havingValue = "true", matchIfMissing = true)
public class VectorStoreConfig {

    private static final Logger log = LoggerFactory.getLogger(VectorStoreConfig.class);

    @Bean
    public SimpleVectorStore vectorStore(
            EmbeddingModel embeddingModel,
            @Value("${app.semantic.vector-file:./data/vectors.json}") String vectorFile) {
        SimpleVectorStore store = SimpleVectorStore.builder(embeddingModel).build();
        File file = new File(vectorFile);
        if (file.exists()) {
            try {
                store.load(file);
                log.info("向量库已从 {} 加载", vectorFile);
            } catch (Exception e) {
                log.warn("向量库加载失败，使用空库重建。file={}", vectorFile, e);
            }
        }
        return store;
    }
}
