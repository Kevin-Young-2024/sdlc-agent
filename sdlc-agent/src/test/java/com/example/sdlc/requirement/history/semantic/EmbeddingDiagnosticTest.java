package com.example.sdlc.requirement.history.semantic;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.ai.transformers.TransformersEmbeddingModel;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 真实 ONNX 模型集成测试（默认禁用，避免 CI 加载 90MB 模型）。
 *
 * 启用条件：
 * 1. models/all-MiniLM-L6-v2/model.onnx 与 tokenizer.json 已就位
 * 2. 环境变量 RUST_LIBRARY_PATH 指向 models/djl-native/tokenizers.dll（绕过 Windows DJL native bug）
 * 运行：去掉 @Disabled 后 mvn test -Dtest=EmbeddingDiagnosticTest
 */
@Disabled("需要本地 ONNX 模型与 DJL native 库，手动启用")
class EmbeddingDiagnosticTest {

    @Test
    void 本地ONNX能算出向量() throws Exception {
        TransformersEmbeddingModel model = new TransformersEmbeddingModel();
        model.setModelResource("file:./models/all-MiniLM-L6-v2/model.onnx");
        model.setTokenizerResource("file:./models/all-MiniLM-L6-v2/tokenizer.json");
        model.setModelOutputName("last_hidden_state");
        model.setDisableCaching(true);
        model.afterPropertiesSet();

        float[] v = model.embed("用户登录鉴权");
        assertNotNull(v);
        assertTrue(v.length > 0, "向量维度应大于0");
        System.out.println("EMBEDDING_DIM=" + v.length + " FIRST=" + v[0]);
    }
}
