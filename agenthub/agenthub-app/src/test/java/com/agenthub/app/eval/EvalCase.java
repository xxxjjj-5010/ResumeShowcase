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
 * 一条评测用例。
 *
 * <h2>为什么用 JSONL 而不是写死在测试类里</h2>
 * 评测集的用途是"每次改动 Prompt / 切分策略 / 检索参数都跑一遍并对比"（这正是
 * {@code SeedKnowledge} 里 A-EVAL-01 那条制度写的事情）。写死在 Java 里的话，
 * 每次加一条用例都要改代码、过编译，改的人多了还会互相冲突；
 * 而扩充评测集本来应该是数据工作。JSONL 每行一条、可追加、可 diff，
 * 也方便直接接上别的工具做统计。
 *
 * <h2>字段语义</h2>
 * 断言刻意分成"正向"和"反向"两组，只测一头是不够的：
 * <ul>
 *   <li>{@code mustContain} 只测正向，会让"阈值调得过低、什么都答"通过；</li>
 *   <li>{@code expectRefuse} 只测反向，会让"阈值调得过高、什么都拒"通过。</li>
 * </ul>
 * 两边同时断言，阈值才有唯一解 —— 这也正是 {@code agenthub.rag.min-evidence}
 * 能被定下来的原因。
 *
 * <h2>为什么 mustContain 之外还要有 contentTerms（缺陷 103）</h2>
 * {@code mustContain} 是<b>逐字切片</b>，它精确、适合断言"离线替身有没有照抄原文"，
 * 但它同时把判据绑死在<b>替身的输出形态</b>上：真 LLM 会改写与自组织语言，
 * 「上限 15 天」被写成「年假上限为 15 天」就判失败 —— 而内容其实是对的。
 * 实测（第二十四轮）真模型因此 27/27 全挂，且<b>没有一条是答错内容</b>。
 *
 * <p>{@code contentTerms} 是<b>内容判据</b>：把"这条制度的核心事实"表达成
 * "若干关键词组，组内任一命中即可，组间必须全部命中"。例如「年假上限 15 天」
 * 记成 {@code [["年假"], ["上限"], ["15", "十五"]]}。匹配前会做归一化
 * （去掉空白与标点、统一大小写），所以"上限为 15 天"/"上限15天"都能命中。
 *
 * <p><b>关键词一律提炼自语料原文</b>（{@code SeedKnowledge}），
 * <b>不得来自模型的答案</b> —— 否则就成了"照着答案定判据"，即改尺子凑绿。
 * 每组里刻意保留一个<b>语境锚词</b>（如"年假"），目的是让"倒一篇别的文档"
 * 骗不过：数字可能凑巧出现，语境词不会。
 *
 * <p>两个字段并存，不是冗余：{@code mustContain} 继续承担"替身形状门禁"，
 * {@code contentTerms} 承担"内容对不对"。同一批用例由两把尺子分别量，
 * 归因时才能分清"是模型变了"还是"只是说法变了"。
 *
 * @param id            用例编号，报告与失败信息里用它定位
 * @param category      multi_hop / coref / out_of_scope / isolation
 * @param tenantId      提问身份，决定能检索到哪个租户的语料
 * @param question      用户问题原文
 * @param mustContain   答案里必须出现的片段（取自语料原文，不是改写过的说法）
 * @param contentTerms  内容判据：外层是"必须全部满足的组"，内层是"组内任一即可"的写法集合。
 *                      空表示这条用例没有内容判据（拒答类就是这样）
 * @param mustNotContain 答案里不得出现的片段。用于跨租户隔离：问 A 租户的问题，
 *                      答案里出现 B 租户的数字就说明隔离破了
 * @param expectRefuse  true 表示这条必须被拒答（语料里没有依据）
 */
public record EvalCase(String id,
                       String category,
                       String tenantId,
                       String question,
                       List<String> mustContain,
                       List<List<String>> contentTerms,
                       List<String> mustNotContain,
                       boolean expectRefuse) {

    /** 合法的场景分类。写错分类会让统计表出现一个孤零零的 1/1，所以这里显式校验。 */
    public static final Set<String> CATEGORIES =
            Set.of("multi_hop", "coref", "out_of_scope", "isolation");

    /** 评测集资源路径。 */
    public static final String RESOURCE = "eval/qa-eval.jsonl";

    public EvalCase {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("用例 id 不能为空");
        }
        if (!CATEGORIES.contains(category)) {
            throw new IllegalArgumentException("未知分类: " + category + "（用例 " + id + "）");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId 不能为空：用例 " + id);
        }
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question 不能为空：用例 " + id);
        }
        mustContain = mustContain == null ? List.of() : List.copyOf(mustContain);
        contentTerms = contentTerms == null ? List.of() : contentTerms.stream()
                .map(g -> g == null ? List.<String>of() : List.copyOf(g))
                .toList();
        mustNotContain = mustNotContain == null ? List.of() : List.copyOf(mustNotContain);
        if (expectRefuse && !mustContain.isEmpty()) {
            throw new IllegalArgumentException("应拒答的用例不该再要求包含片段：用例 " + id);
        }
        if (expectRefuse && !contentTerms.isEmpty()) {
            // 拒答用例的判据是"没有给出制度事实"，写死关键词反而会诱导出
            // "只要不提这几个词就算拒答"这种可被绕过的判据。
            throw new IllegalArgumentException("应拒答的用例不该有内容判据：用例 " + id);
        }
        for (List<String> group : contentTerms) {
            if (group.isEmpty() || group.stream().anyMatch(t -> t == null || t.isBlank())) {
                // 空组会让"全部满足"永真/永假，这种默默改变判据语义的写法必须在加载期就拦下。
                throw new IllegalArgumentException("内容判据的组不能为空、也不能含空词：用例 " + id);
            }
        }
    }

    /**
     * 从 classpath 读取评测集。
     *
     * <p>解析失败直接抛异常而不是跳过该行：一条读不出来的用例如果被静默丢掉，
     * 评测通过率会"因为少了条难题"而变好看，这是评测基础设施最不该有的行为。
     */
    public static List<EvalCase> load() {
        ObjectMapper mapper = new ObjectMapper();
        List<EvalCase> cases = new ArrayList<>();
        try (InputStream in = EvalCase.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("评测集不存在: " + RESOURCE);
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            int lineNo = 0;
            for (String raw : text.split("\r?\n")) {
                lineNo++;
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                try {
                    cases.add(parse(mapper.readTree(line)));
                } catch (RuntimeException e) {
                    throw new IllegalStateException("评测集第 " + lineNo + " 行解析失败: " + e.getMessage(), e);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取评测集失败: " + RESOURCE, e);
        }
        if (cases.isEmpty()) {
            throw new IllegalStateException("评测集为空: " + RESOURCE);
        }
        return List.copyOf(cases);
    }

    private static EvalCase parse(JsonNode node) {
        return new EvalCase(
                node.path("id").asText(null),
                node.path("category").asText(""),
                node.path("tenantId").asText(null),
                node.path("question").asText(null),
                strings(node.path("mustContain")),
                termGroups(node.path("contentTerms")),
                strings(node.path("mustNotContain")),
                node.path("expectRefuse").asBoolean(false));
    }

    private static List<String> strings(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(n -> out.add(n.asText()));
        }
        return out;
    }

    /**
     * 解析内容判据。元素允许两种写法：
     * <ul>
     *   <li>{@code "年假"} —— 单个词，等价于只含它的一个组；</li>
     *   <li>{@code ["15","十五"]} —— 一组同义写法，命中任一即可。</li>
     * </ul>
     * 两种写法都允许，是因为绝大多数组其实只有一个词，逼着人写成
     * {@code ["年假"]} 只会让评测集变啰嗦、更容易写错。
     */
    private static List<List<String>> termGroups(JsonNode array) {
        List<List<String>> out = new ArrayList<>();
        if (array == null || !array.isArray()) {
            return out;
        }
        for (JsonNode n : array) {
            if (n.isArray()) {
                List<String> alternatives = new ArrayList<>();
                n.forEach(alt -> alternatives.add(alt.asText()));
                out.add(alternatives);
            } else {
                out.add(List.of(n.asText()));
            }
        }
        return out;
    }
}
