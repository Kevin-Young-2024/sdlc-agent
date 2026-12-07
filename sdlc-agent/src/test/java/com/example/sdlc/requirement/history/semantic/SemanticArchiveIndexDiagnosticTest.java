package com.example.sdlc.requirement.history.semantic;

import com.example.sdlc.requirement.FeasibilityScore;
import com.example.sdlc.requirement.RequirementSpec;
import com.example.sdlc.requirement.history.RequirementArchive;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.ai.transformers.TransformersEmbeddingModel;
import org.springframework.ai.vectorstore.SimpleVectorStore;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 完整路径集成测试（默认禁用，启用条件同 EmbeddingDiagnosticTest） */
@Disabled("需要本地 ONNX 模型与 DJL native 库，手动启用")
class SemanticArchiveIndexDiagnosticTest {

    @Test
    void 完整路径写入过滤检索落盘() throws Exception {
        TransformersEmbeddingModel model = new TransformersEmbeddingModel();
        model.setModelResource("file:./models/all-MiniLM-L6-v2/model.onnx");
        model.setTokenizerResource("file:./models/all-MiniLM-L6-v2/tokenizer.json");
        model.setModelOutputName("last_hidden_state");
        model.setDisableCaching(true);
        model.afterPropertiesSet();

        SimpleVectorStore store = SimpleVectorStore.builder(model).build();
        String vectorFile = "./target/diag-vectors.json";
        SemanticArchiveIndex index = new SemanticArchiveIndex(store, vectorFile, true);

        RequirementSpec spec = new RequirementSpec("auth-2", "访问凭证校验与权限鉴别", "后端服务",
                "对每次请求校验访问令牌合法性与角色权限", "无凭证返回401", List.of(), List.of());
        RequirementArchive a = RequirementArchive.from(spec,
                new FeasibilityScore(80, 80, 75, 70, 75, 75, 80, "ok"), "diagproj");

        index.index(a);
        System.out.println("VECTOR_FILE_EXISTS=" + new java.io.File(vectorFile).exists());

        List<String> hits = index.search("用户登录鉴权", "diagproj", 5);
        System.out.println("FILTERED_HITS=" + hits);
        assertFalse(hits.isEmpty(), "带项目过滤的语义检索应召回");
    }
}
