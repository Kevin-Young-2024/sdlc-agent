package com.example.sdlc.requirement.history;

import com.example.sdlc.requirement.history.semantic.SemanticArchiveIndex;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 历史需求检索：纯 Java 词法相似度，确定性、可单测、零外部依赖。
 *
 * 分词：中文按 2-gram，英文/数字按词；过滤通用停用词（自审指出的噪声源）。
 * 相似度：title 权重 2、businessRule 1.5、acceptanceCriteria 1，加权 Jaccard。
 */
@Service
public class RequirementSearchService {

    public static final int MAX_RESULTS = 10;

    /** 通用词过滤——避免 top10 被"系统/用户/支持/功能"这类泛化词占满 */
    private static final Set<String> STOP_WORDS = Set.of(
            "系统", "用户", "支持", "功能", "需求", "管理", "实现", "提供",
            "可以", "需要", "一个", "相关", "进行", "使用", "基于", "通过",
            "的", "了", "和", "与", "或", "在", "是", "有", "对"
    );

    /** RRF 融合常数：抑制头部排名过度主导，经验值 60 */
    private static final int RRF_K = 60;

    private final RequirementArchiveRepository repository;
    private final SemanticArchiveIndex semanticIndex;

    /** Spring 入口：语义层可选注入，关闭时 bean 不存在，退回纯词法检索 */
    @Autowired
    public RequirementSearchService(RequirementArchiveRepository repository,
                                    ObjectProvider<SemanticArchiveIndex> semanticIndexProvider) {
        this.repository = repository;
        this.semanticIndex = semanticIndexProvider.getIfAvailable();
    }

    /** 测试/纯词法场景便捷构造器 */
    public RequirementSearchService(RequirementArchiveRepository repository) {
        this(repository, (SemanticArchiveIndex) null);
    }

    /** 显式注入语义层的构造器（测试混合检索用） */
    public RequirementSearchService(RequirementArchiveRepository repository,
                                    SemanticArchiveIndex semanticIndex) {
        this.repository = repository;
        this.semanticIndex = semanticIndex;
    }

    public record HistoryHit(
            RequirementArchive archive,
            double similarity
    ) {}

    /**
     * 混合检索：词法 Jaccard + 语义向量，用 RRF（倒数排名融合）合并。
     *
     * 互补性：词法擅长精确关键词，语义擅长"登录↔鉴权"这类用词不同但概念相近的场景。
     * 语义层失败或未启用时自动退回纯词法，上层无感知。
     */
    public List<HistoryHit> search(String query, String projectKey, int limit) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        int effectiveLimit = Math.min(Math.max(limit, 1), MAX_RESULTS);

        List<RequirementArchive> all = repository.findByProject(projectKey);
        if (all.isEmpty()) {
            return List.of();
        }

        // 1) 词法通道：计算所有文档的 Jaccard 分数并排名
        Set<String> queryTokens = tokenize(query);
        Map<String, Double> lexicalScores = new HashMap<>();
        List<RequirementArchive> lexicalRanked = new ArrayList<>();
        if (!queryTokens.isEmpty()) {
            for (RequirementArchive archive : all) {
                double s = score(queryTokens, archive);
                if (s > 0) {
                    lexicalScores.put(archive.id(), s);
                    lexicalRanked.add(archive);
                }
            }
            lexicalRanked.sort(Comparator
                    .comparingDouble((RequirementArchive a) -> lexicalScores.get(a.id())).reversed()
                    .thenComparing(RequirementArchive::passedAt, Comparator.reverseOrder()));
        }

        // 2) 语义通道：向量召回 id 列表（语义关闭/失败时为空，自动退回纯词法）
        List<String> semanticIds = semanticIndex == null
                ? List.of() : semanticIndex.search(query, projectKey, MAX_RESULTS);

        // 3) 无语义结果时保持原有纯词法行为（ similarity 仍是 Jaccard 分数，兼容旧断言）
        if (semanticIds.isEmpty()) {
            return lexicalRanked.stream().limit(effectiveLimit)
                    .map(a -> new HistoryHit(a, lexicalScores.get(a.id())))
                    .toList();
        }

        // 4) RRF 融合：score(d) = Σ 1/(K + rank(d))
        Map<String, Double> rrf = new HashMap<>();
        for (int i = 0; i < lexicalRanked.size(); i++) {
            String id = lexicalRanked.get(i).id();
            rrf.merge(id, 1.0 / (RRF_K + i + 1), Double::sum);
        }
        for (int i = 0; i < semanticIds.size(); i++) {
            rrf.merge(semanticIds.get(i), 1.0 / (RRF_K + i + 1), Double::sum);
        }

        Map<String, RequirementArchive> byId = new HashMap<>();
        for (RequirementArchive a : all) byId.put(a.id(), a);

        return rrf.entrySet().stream()
                .filter(e -> byId.containsKey(e.getKey()))
                .sorted(Comparator
                        .comparingDouble((Map.Entry<String, Double> e) -> e.getValue()).reversed()
                        .thenComparing(e -> byId.get(e.getKey()).passedAt(), Comparator.reverseOrder()))
                .limit(effectiveLimit)
                .map(e -> new HistoryHit(byId.get(e.getKey()), e.getValue()))
                .toList();
    }

    /** 加权相似度：title 2、businessRule 1.5、acceptanceCriteria 1 */
    private double score(Set<String> queryTokens, RequirementArchive archive) {
        double title = jaccard(queryTokens, tokenize(archive.title()));
        double rule = jaccard(queryTokens, tokenize(archive.businessRule()));
        double criteria = jaccard(queryTokens, tokenize(archive.acceptanceCriteria()));

        double weighted = title * 2.0 + rule * 1.5 + criteria * 1.0;
        return weighted / 4.5;
    }

    private double jaccard(Set<String> a, Set<String> b) {
        if (b.isEmpty()) return 0;
        Set<String> intersection = new HashSet<>(a);
        intersection.retainAll(b);
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        return union.isEmpty() ? 0 : (double) intersection.size() / union.size();
    }

    /**
     * 中文 2-gram + 英文/数字按词。
     * 用 LinkedHashSet 保持顺序，便于调试。
     */
    Set<String> tokenize(String text) {
        if (text == null || text.isBlank()) return Set.of();

        Set<String> tokens = new LinkedHashSet<>();
        StringBuilder latin = new StringBuilder();

        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isLatinOrDigit(c)) {
                latin.append(Character.toLowerCase(c));
                continue;
            }
            flushLatin(latin, tokens);
            if (isChinese(c)) {
                // 中文单字不作为 token，只取相邻 2-gram
                continue;
            }
        }
        flushLatin(latin, tokens);

        // 中文按连续片段做 2-gram
        StringBuilder han = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isChinese(c)) {
                han.append(c);
            } else {
                addBigrams(han, tokens);
                han.setLength(0);
            }
        }
        addBigrams(han, tokens);

        tokens.removeAll(STOP_WORDS);
        return tokens;
    }

    private void addBigrams(StringBuilder han, Set<String> tokens) {
        for (int i = 0; i + 1 < han.length(); i++) {
            String gram = han.substring(i, i + 2);
            if (!STOP_WORDS.contains(gram)) tokens.add(gram);
        }
    }

    private void flushLatin(StringBuilder latin, Set<String> tokens) {
        if (latin.length() > 0) {
            String word = latin.toString();
            if (word.length() > 1 && !STOP_WORDS.contains(word)) tokens.add(word);
            latin.setLength(0);
        }
    }

    private boolean isChinese(char c) {
        return c >= '\u4e00' && c <= '\u9fff';
    }

    private boolean isLatinOrDigit(char c) {
        return Character.isLetterOrDigit(c) && !isChinese(c);
    }
}
