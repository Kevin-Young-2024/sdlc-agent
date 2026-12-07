package com.example.sdlc.requirement.history.semantic;

import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 向量库配置：只负责构建空库，加载/重建交给 {@link SemanticIndexBootstrap}。
 *
 * 之所以把加载挪出去：加载前必须知道当前模型的向量维度，维度不匹配时要丢弃旧索引
 * 并从归档重算——这个决策需要同时依赖 EmbeddingModel、仓储和索引服务，
 * 放在 Bean 构造里会形成循环依赖。
 *
 * SimpleVectorStore 是 Spring AI 的内存实现，通过 save/load 落盘满足"重启不丢"；
 * 接口是标准 VectorStore，后续换 PgVector / Redis 只需替换本 Bean，上层检索零改动。
 */
@Configuration
@ConditionalOnProperty(name = "app.semantic.enabled", havingValue = "true", matchIfMissing = true)
public class VectorStoreConfig {

    @Bean
    public SimpleVectorStore vectorStore(EmbeddingModel embeddingModel) {
        return SimpleVectorStore.builder(embeddingModel).build();
    }
}
