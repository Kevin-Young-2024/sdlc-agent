package com.example.sdlc.requirement.history;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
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

    private final RequirementArchiveRepository repository;

    public RequirementSearchService(RequirementArchiveRepository repository) {
        this.repository = repository;
    }

    public record HistoryHit(
            RequirementArchive archive,
            double similarity
    ) {}

    /**
     * 检索历史需求。无匹配返回空列表，不抛异常。
     */
    public List<HistoryHit> search(String query, String projectKey, int limit) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        int effectiveLimit = Math.min(Math.max(limit, 1), MAX_RESULTS);
        Set<String> queryTokens = tokenize(query);
        if (queryTokens.isEmpty()) {
            return List.of();
        }

        List<HistoryHit> hits = new ArrayList<>();
        for (RequirementArchive archive : repository.findByProject(projectKey)) {
            double score = score(queryTokens, archive);
            if (score > 0) {
                hits.add(new HistoryHit(archive, score));
            }
        }

        hits.sort(Comparator
                .comparingDouble(HistoryHit::similarity).reversed()
                .thenComparing(h -> h.archive().passedAt(), Comparator.reverseOrder()));

        return hits.stream().limit(effectiveLimit).toList();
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
