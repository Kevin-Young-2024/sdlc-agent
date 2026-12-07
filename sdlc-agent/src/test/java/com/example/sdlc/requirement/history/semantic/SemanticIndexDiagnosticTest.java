package com.example.sdlc.requirement.history.semantic;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import com.example.sdlc.requirement.history.RequirementArchive;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.transformers.TransformersEmbeddingModel;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.SimpleVectorStore;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 真实模型语义检索集成测试（默认禁用，启用条件同 EmbeddingDiagnosticTest） */
@Disabled("需要本地 ONNX 模型与 DJL native 库，手动启用")
class SemanticIndexDiagnosticTest {

    @Test
    void 语义检索能召回用词不同但概念相近的需求() throws Exception {
        TransformersEmbeddingModel model = new TransformersEmbeddingModel();
        model.setModelResource("file:./models/all-MiniLM-L6-v2/model.onnx");
        model.setTokenizerResource("file:./models/all-MiniLM-L6-v2/tokenizer.json");
        model.setModelOutputName("last_hidden_state");
        model.setDisableCaching(true);
        model.afterPropertiesSet();

        SimpleVectorStore store = SimpleVectorStore.builder(model).build();

        RequirementSpec spec = new RequirementSpec("auth-1", "访问凭证校验与权限鉴别", "后端服务",
                "对每次请求校验访问令牌合法性与角色权限", "无凭证返回401，角色不足返回403",
                List.of(), List.of());
        RequirementArchive a = RequirementArchive.from(spec,
                new FeasibilityScore(80, 80, 75, 70, 75, 75, 80, "ok"), "test");

        // 写入
        store.add(List.of(Document.builder()
                .id("test::auth-1")
                .text("需求：" + a.title() + "。业务规则：" + a.businessRule())
                .metadata(java.util.Map.of("archiveId", a.id(), "projectKey", "test"))
                .build()));
        System.out.println("STORE_SIZE_AFTER_ADD=" +
                store.similaritySearch(SearchRequest.builder().query("x").topK(10).build()).size());

        // 用完全不同的词检索
        List<Document> hits = store.similaritySearch(SearchRequest.builder()
                .query("用户登录鉴权")
                .topK(5)
                .similarityThreshold(0.0)
                .build());
        System.out.println("SEMANTIC_HITS=" + hits.size());
        for (Document d : hits) {
            System.out.println("HIT id=" + d.getId() + " score=" +
                    d.getScore() + " text=" + d.getText().substring(0, Math.min(30, d.getText().length())));
        }
        assertFalse(hits.isEmpty(), "语义检索应召回至少一条");
    }
}
