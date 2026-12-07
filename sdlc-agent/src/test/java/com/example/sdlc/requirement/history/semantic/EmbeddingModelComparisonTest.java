package com.example.sdlc.requirement.history.semantic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.transformers.TransformersEmbeddingModel;
import org.springframework.core.io.FileSystemResource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 中文语义能力对比：all-MiniLM-L6-v2（英文优化）vs bge-small-zh-v1.5（中文专用）。
 *
 * 默认跳过——需要 models/ 下的两个模型文件（见 setup-models.sh）。
 * 运行：mvn test -Dtest=EmbeddingModelComparisonTest -Dembedding.it=true
 *
 * 评判标准不是"分数更高"，而是：
 * 1) 中文近义改写能否排到第一（登录鉴权 ↔ 访问凭证校验）
 * 2) 正确结果与错误候选之间的分差是否足够大（避免噪声命中）
 */
@EnabledIfSystemProperty(named = "embedding.it", matches = "true")
class EmbeddingModelComparisonTest {

    /** 归档语料：三种措辞风格完全不同的中文需求 */
    private static final Map<String, String> CORPUS = new LinkedHashMap<>();

    static {
        CORPUS.put("auth", "需求：访问凭证校验与权限鉴别。目标用户：后端服务。"
                + "业务规则：对每次请求校验访问令牌的合法性与角色权限，拒绝未授权访问。"
                + "验收标准：无有效凭证的请求返回401；角色不足返回403。");
        CORPUS.put("history", "需求：为需求分析系统增加历史需求检索。目标用户：产品经理与研发负责人。"
                + "业务规则：可按关键词检索历史通过门禁的需求规格，结果按相似度排序。"
                + "验收标准：输入关键词返回相关历史需求，可查看完整规格与当时评分。");
        CORPUS.put("export", "需求：批量导出需求清单为表格文件。目标用户：项目经理。"
                + "业务规则：按筛选条件导出需求列表，包含标题、状态、评分列。"
                + "验收标准：导出的文件可被表格软件直接打开，数据与页面一致。");
    }

    /** 查询与期望命中的语料键：全部是"换个说法"的真实场景 */
    private static final Map<String, String> QUERIES = new LinkedHashMap<>();

    static {
        QUERIES.put("用户登录鉴权", "auth");
        QUERIES.put("权限不够时怎么处理", "auth");
        QUERIES.put("查询以前提过的类似需求", "history");
        QUERIES.put("把需求列表下载成表格", "export");
    }

    @Test
    void 对比两个模型的中文语义排序能力() throws Exception {
        TransformersEmbeddingModel mini = build(
                "file:./models/all-MiniLM-L6-v2/model.onnx",
                "file:./models/all-MiniLM-L6-v2/tokenizer.json");
        TransformersEmbeddingModel bge = build(
                "file:./models/bge-small-zh-v1.5/model.onnx",
                "file:./models/bge-small-zh-v1.5/tokenizer.json");

        System.out.println("\n===== 维度 =====");
        System.out.println("all-MiniLM-L6-v2  dim=" + mini.dimensions());
        System.out.println("bge-small-zh-v1.5 dim=" + bge.dimensions());

        Result miniResult = evaluate(mini, "all-MiniLM-L6-v2");
        Result bgeResult = evaluate(bge, "bge-small-zh-v1.5");

        System.out.println("\n===== 汇总 =====");
        System.out.printf("all-MiniLM-L6-v2  : top1=%d/%d, 平均 top1 分=%.4f, 平均分差=%.4f%n",
                miniResult.top1Hits, QUERIES.size(), miniResult.avgTop1, miniResult.avgMargin);
        System.out.printf("bge-small-zh-v1.5 : top1=%d/%d, 平均 top1 分=%.4f, 平均分差=%.4f%n",
                bgeResult.top1Hits, QUERIES.size(), bgeResult.avgTop1, bgeResult.avgMargin);

        // 中文专用模型必须至少不弱于英文模型——否则这次替换没有意义
        assertTrue(bgeResult.top1Hits >= miniResult.top1Hits,
                "中文模型 top1 命中数不应低于英文模型，实测 bge=" + bgeResult.top1Hits
                        + " mini=" + miniResult.top1Hits);
    }

    /**
     * 噪声基线：完全无关的查询能拿到多高相似度？
     *
     * 这个数字决定语义召回的相似度阈值。低于阈值的命中必须被丢弃，
     * 否则无关查询也会召回"历史需求"，并被注入访谈 prompt 形成污染。
     */
    @Test
    void 测量无关查询的相似度基线() throws Exception {
        TransformersEmbeddingModel bge = build(
                "file:./models/bge-small-zh-v1.5/model.onnx",
                "file:./models/bge-small-zh-v1.5/tokenizer.json");

        Map<String, float[]> docVectors = new LinkedHashMap<>();
        CORPUS.forEach((key, text) -> docVectors.put(key, bge.embed(text)));

        List<String> noiseQueries = List.of(
                "量子计算芯片流片排期",
                "公司年会抽奖程序",
                "楼下咖啡机坏了找谁修",
                "给猫做一个自动喂食器");

        double max = 0;
        for (String q : noiseQueries) {
            float[] qv = bge.embed(q);
            double top = docVectors.values().stream()
                    .mapToDouble(v -> cosine(qv, v))
                    .max().orElse(0);
            max = Math.max(max, top);
            System.out.printf("  无关查询「%s」最高相似度=%.4f%n", q, top);
        }
        System.out.printf("  无关查询相似度上限=%.4f%n", max);

        // 阈值留出安全余量：真实相关的下限实测约 0.4975
        assertTrue(max < 0.45, "无关查询相似度上限应低于阈值 0.45，实测 " + max);
    }

    private record Result(int top1Hits, double avgTop1, double avgMargin) {}
    private Result evaluate(TransformersEmbeddingModel model, String label) {
        System.out.println("\n===== " + label + " =====");
        Map<String, float[]> docVectors = new LinkedHashMap<>();
        CORPUS.forEach((key, text) -> docVectors.put(key, model.embed(text)));

        int hits = 0;
        double sumTop1 = 0;
        double sumMargin = 0;

        for (Map.Entry<String, String> q : QUERIES.entrySet()) {
            float[] qv = model.embed(q.getKey());
            // 按相似度降序排列候选
            List<Map.Entry<String, float[]>> ranked = docVectors.entrySet().stream()
                    .sorted((a, b) -> Double.compare(cosine(qv, b.getValue()), cosine(qv, a.getValue())))
                    .toList();

            double best = cosine(qv, ranked.get(0).getValue());
            double second = cosine(qv, ranked.get(1).getValue());
            boolean hit = ranked.get(0).getKey().equals(q.getValue());
            if (hit) hits++;
            sumTop1 += best;
            sumMargin += best - second;

            System.out.printf("  查询「%s」→ top1=%s(%.4f) top2=%s(%.4f) %s%n",
                    q.getKey(), ranked.get(0).getKey(), best,
                    ranked.get(1).getKey(), second, hit ? "✓" : "✗ 期望 " + q.getValue());
        }

        return new Result(hits, sumTop1 / QUERIES.size(), sumMargin / QUERIES.size());
    }

    private TransformersEmbeddingModel build(String modelUri, String tokenizerUri) throws Exception {
        TransformersEmbeddingModel model = new TransformersEmbeddingModel();
        model.setModelResource(new FileSystemResource(modelUri.replace("file:", "")));
        model.setTokenizerResource(new FileSystemResource(tokenizerUri.replace("file:", "")));
        model.setModelOutputName("last_hidden_state");
        model.setDisableCaching(true);
        model.afterPropertiesSet();
        return model;
    }

    private double cosine(float[] a, float[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }
}
