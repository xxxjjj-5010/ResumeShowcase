package com.agenthub.app.kb;

/**
 * 一条知识库文档。
 *
 * @param id       文档 ID，融合与精排全程用它做标识，不参与文本相似度计算
 * @param tenantId 所属租户。检索时作为<b>下推条件</b>使用，不做"取回来再过滤"
 * @param title    标题，会被拼进给模型的上下文
 * @param body     正文
 */
public record KnowledgeDoc(String id, String tenantId, String title, String body) {

    public KnowledgeDoc {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("doc id must not be blank");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank: doc=" + id);
        }
        title = title == null ? "" : title;
        body = body == null ? "" : body;
    }

    /** 参与向量化的完整文本。标题的权重靠"重复一次"来提 —— 标题里的词通常是文档主题。 */
    public String embedText() {
        return title + "\n" + title + "\n" + body;
    }

    /** 给模型的短描述。截断是为了让 prompt 里能塞进更多条候选，而不是被一两条长文占满。 */
    public String describe(int maxChars) {
        String flat = body.replaceAll("\\s+", " ").trim();
        String excerpt = flat.length() <= maxChars ? flat : flat.substring(0, maxChars) + "…";
        return "【" + title + "】" + excerpt;
    }
}
