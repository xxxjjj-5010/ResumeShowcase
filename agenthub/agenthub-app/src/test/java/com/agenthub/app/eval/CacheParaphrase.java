package com.agenthub.app.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 一条"改写问法"样本，用于标定语义缓存的阈值。
 *
 * <h2>为什么要把改写按"改动类型"分类，而不是混成一批</h2>
 * 对一套词面哈希向量来说，"只动了标点"和"换成了同义说法"是两种完全不同的难度，
 * 它们的命中率差得很远。混在一起报一个平均命中率，得到的数字既不能说明系统好，
 * 也不能说明系统差 —— 它只是在描述这批样本的难度构成。
 *
 * <p>分开报之后，结论才有指向：{@code punct}/{@code prefix} 类不命中说明
 * <b>归一化或阈值有问题</b>（可以修）；{@code synonym} 类不命中说明
 * <b>替身向量抓不住同义关系</b>（换真模型才能修，不是调参能解决的）。
 * 这两条结论对应的动作完全不同，所以它们必须是两个数字。
 *
 * @param id       样本编号
 * @param tenantId 提问身份，必须与 base 用例一致（跨租户的相似不是命中，是泄漏）
 * @param base     对应的评测集用例 id
 * @param kind     punct（仅标点/空白/全半角差异）/ prefix（加语气前缀）/ synonym（同义改写）
 * @param question 改写后的问法
 */
public record CacheParaphrase(String id, String tenantId, String base, String kind, String question) {

    /** 允许的改动类型。写错一个字就会让统计表多出一行孤零零的 1/1，所以显式校验。 */
    public static final Set<String> KINDS = Set.of("punct", "prefix", "synonym");

    /** 这两类是"离线替身必须能做到"的，门禁对它们卡死 100%。 */
    public static final Set<String> REQUIRED_KINDS = Set.of("punct", "prefix");

    public static final String RESOURCE = "eval/cache-paraphrases.jsonl";

    public CacheParaphrase {
        if (id == null || id.isBlank() || tenantId == null || tenantId.isBlank()
                || base == null || base.isBlank() || question == null || question.isBlank()) {
            throw new IllegalArgumentException("CacheParaphrase 的字段不可为空: " + id);
        }
        if (!KINDS.contains(kind)) {
            throw new IllegalArgumentException("未知改动类型: " + kind + "（样本 " + id + "）");
        }
    }

    /**
     * 从 classpath 读取。
     *
     * <p>与 {@link EvalCase#load()} 同一条纪律：解析失败直接抛，不静默跳过。
     * 少一条最难的样本，命中率就会"因为样本变简单"而变好看。
     */
    public static List<CacheParaphrase> load() {
        ObjectMapper mapper = new ObjectMapper();
        List<CacheParaphrase> out = new ArrayList<>();
        try (InputStream in = CacheParaphrase.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("改写样本集不存在: " + RESOURCE);
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            int lineNo = 0;
            for (String raw : text.split("\r?\n")) {
                lineNo++;
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                JsonNode node = mapper.readTree(line);
                out.add(new CacheParaphrase(
                        node.path("id").asText(null),
                        node.path("tenantId").asText(null),
                        node.path("base").asText(null),
                        node.path("kind").asText(""),
                        node.path("question").asText(null)));
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取改写样本集失败: " + RESOURCE, e);
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("改写样本集为空: " + RESOURCE);
        }
        return List.copyOf(out);
    }
}
