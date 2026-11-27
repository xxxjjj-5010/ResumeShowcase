package com.agenthub.app.eval;

import com.agenthub.app.kb.KnowledgeDoc;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一条<b>检索级</b>评测用例：查询 → 标注相关文档 ID。
 *
 * <h2>与 {@link EvalCase} 的分工</h2>
 * {@code EvalCase} 标注的是"答案里必须出现什么片段"，验的是端到端；
 * 本类标注的是"应该召回哪几篇文档"，验的是召回这一层。
 * 两者不能互相替代：端到端通过可能是模型强，也可能是精排把错误的召回救回来了；
 * 而"检索召回率"这个指标必须在召回层量，否则它衡量的其实是整条链路。
 *
 * @param id       用例编号
 * @param tenantId 提问身份。检索层把租户下推成 SQL 的 WHERE 条件，
 *                 所以检索评测也必须带租户，否则量出来的不是线上的那条路径
 * @param query    用户问句原文
 * @param relevant 标注相关文档 ID，按相关度降序；Recall@k 按集合交集统计
 * @param kind     semantic（口语化改写，词面弱）/ exact（含编号、金额、英文标识符，词面强）
 */
public record RetrievalEvalCase(String id,
                                String tenantId,
                                String query,
                                List<String> relevant,
                                String kind) {

    /** 两类必须分开统计：它们正是"为什么需要两路召回"的两侧证据，合成一个总召回率会互相抵消。 */
    public static final Set<String> KINDS = Set.of("semantic", "exact");

    public static final String RESOURCE = "eval/retrieval-eval.jsonl";

    public RetrievalEvalCase {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("用例 id 不能为空");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId 不能为空：用例 " + id);
        }
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query 不能为空：用例 " + id);
        }
        if (!KINDS.contains(kind)) {
            throw new IllegalArgumentException("未知 kind: " + kind + "（用例 " + id + "）");
        }
        if (relevant == null || relevant.isEmpty()) {
            throw new IllegalArgumentException(
                    "relevant 不能为空：用例 " + id + "。" +
                            "把'它算不算召回成功'定义清楚是用例存在的唯一意义；" +
                            "留空的用例只会让召回率虚高。");
        }
        relevant = List.copyOf(new LinkedHashSet<>(relevant));
    }

    /**
     * 从 classpath 读取评测集，并<b>对着真实语料校验每一条标注</b>。
     *
     * <h2>为什么校验放在加载器里，而不是靠人自觉</h2>
     * 标注里写错一个文档 ID 是个"安静"的错误：那条用例永远召不回这一篇，
     * 表现为"召回率就是上不去"，而所有断言仍然会给出一个看起来很合理的数字。
     * 同理，把 tenant-b 的文档标给 tenant-a 的用例会让隔离逻辑正确地把文档挡在门外，
     * 结果同样是"召回率偏低"——这两种情况都只有校验能区分。
     *
     * <p>所以这里做三件事，任何一件不成立就抛异常、并且<b>绝不静默跳过该用例</b>
     * （静默跳过会让评测集缩水，而门禁照样绿）：
     * <ol>
     *   <li>JSON 解析必须成功；</li>
     *   <li>每个 relevant 文档 ID 必须存在于语料；</li>
     *   <li>该文档的 tenantId 必须与本用例的 tenantId 一致。</li>
     * </ol>
     */
    public static List<RetrievalEvalCase> load(List<KnowledgeDoc> corpus) {
        Map<String, KnowledgeDoc> byId = new java.util.HashMap<>();
        for (KnowledgeDoc doc : corpus) {
            byId.put(doc.id(), doc);
        }
        ObjectMapper mapper = new ObjectMapper();
        List<RetrievalEvalCase> cases = new ArrayList<>();
        try (InputStream in = RetrievalEvalCase.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("检索评测集不存在: " + RESOURCE);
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
                    RetrievalEvalCase c = parse(mapper.readTree(line));
                    for (String docId : c.relevant()) {
                        KnowledgeDoc doc = byId.get(docId);
                        if (doc == null) {
                            throw new IllegalStateException(
                                    "relevant 里的文档不存在: " + docId + "（用例 " + c.id() + "）");
                        }
                        if (!doc.tenantId().equals(c.tenantId())) {
                            throw new IllegalStateException(
                                    "标注的文档不属于该租户: doc=" + docId + " 属于 " + doc.tenantId()
                                            + "，但用例 " + c.id() + " 是 " + c.tenantId()
                                            + "（这条会让隔离逻辑把它正确地挡掉，从而把召回率永久压低）");
                        }
                    }
                    cases.add(c);
                } catch (RuntimeException e) {
                    throw new IllegalStateException(
                            "检索评测集第 " + lineNo + " 行解析/校验失败: " + e.getMessage(), e);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取检索评测集失败: " + RESOURCE, e);
        }
        if (cases.isEmpty()) {
            throw new IllegalStateException("检索评测集为空: " + RESOURCE);
        }
        return List.copyOf(cases);
    }

    private static RetrievalEvalCase parse(JsonNode node) {
        List<String> relevant = new ArrayList<>();
        JsonNode arr = node.path("relevant");
        if (arr.isArray()) {
            arr.forEach(n -> relevant.add(n.asText()));
        }
        return new RetrievalEvalCase(
                node.path("id").asText(null),
                node.path("tenantId").asText(null),
                node.path("query").asText(null),
                relevant,
                node.path("kind").asText(""));
    }
}
