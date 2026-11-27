package com.agenthub.app.ai;

import com.agenthub.core.rag.EmbeddingModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 真实向量模型客户端 —— OpenAI 兼容的 {@code POST /embeddings}。
 *
 * <h2>它做三件事，其中两件容易漏</h2>
 * <ol>
 *   <li>拼请求、解析 {@code data[0].embedding}（显式的那件事）；</li>
 *   <li><b>把结果 L2 归一化</b>（容易漏）。多数商用 embedding 本身已是单位长度，
 *       于是"不归一化也能跑"—— 直到换成一个不是单位长度的端点（本机部署的模型、
 *       某些网关的截断输出），相似度就混进模长比例，阈值随之失去含义。
 *       归一化是 {@link EmbeddingModel} 的契约，不能靠"对端大概会做"；
 *       而且归一化本身是廉价且幂等的，重复做没有代价。</li>
 *   <li><b>校验返回长度等于声明维度</b>（容易漏）。维度是 pgvector 的列宽，
 *       不校验的后果是插入时报一个与真实原因隔了好几层的错误。</li>
 * </ol>
 *
 * <h2>中文文本的构造方式</h2>
 * 请求体用 Jackson 序列化而不是字符串拼接。拼接看起来更省事，但一旦文本里出现
 * 引号、反斜杠或换行（语料里很常见），拼出来的就不是合法 JSON ——
 * 而对端返回的是 400，你从错误消息里看不出来是"我们的序列化坏了"。
 */
public final class HttpEmbeddingModel implements EmbeddingModel {

    /** OpenAI 兼容端点路径。 */
    static final String PATH = "/embeddings";

    private final RemoteModelOptions options;
    private final HttpModelTransport transport;
    private final ObjectMapper mapper = new ObjectMapper();

    public HttpEmbeddingModel(RemoteModelOptions options, HttpModelTransport transport) {
        this.options = options;
        this.transport = transport;
    }

    @Override
    public int dimension() {
        return options.embeddingDimension();
    }

    @Override
    public float[] embed(String text) {
        if (text == null || text.isBlank()) {
            return new float[dimension()];
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("model", options.embeddingModel());
        body.put("input", text);

        String response = transport.postJson(PATH, body.toString());
        float[] raw = parseEmbedding(response);
        if (raw.length != dimension()) {
            throw new IllegalStateException(String.format(
                    "向量维度不符：模型 %s 返回 %d 维，而配置声明 %d 维（agenthub.model.remote.embedding-dimension）。"
                            + "维度是 pgvector 列宽的唯一来源，不匹配时必须立刻失败 —— "
                            + "否则错误会推迟到写库或相似度计算时才以另一种面貌出现。",
                    options.embeddingModel(), raw.length, dimension()));
        }
        return normalize(raw);
    }

    /**
     * 从响应体里取出向量。
     *
     * <p>协议上正确的形状是 {@code {"data":[{"embedding":[...]}]}}。这里对"缺字段"
     * 与"字段类型不对"都给一句能定位的错误，而不是让 {@code NullPointerException}
     * 或 {@code ClassCastException} 冒到上层 —— 那些异常看不出是对端变了协议。
     */
    private float[] parseEmbedding(String response) {
        JsonNode embedding;
        try {
            JsonNode root = mapper.readTree(response);
            JsonNode data = root.path("data");
            if (!data.isArray() || data.isEmpty()) {
                throw new IllegalStateException("响应里没有 data 数组");
            }
            embedding = data.get(0).path("embedding");
        } catch (IllegalStateException e) {
            throw new IllegalStateException("解析向量响应失败（" + e.getMessage() + "）："
                    + abbreviate(response), e);
        } catch (Exception e) {
            throw new IllegalStateException("解析向量响应失败（" + e.getClass().getSimpleName()
                    + "）：" + abbreviate(response), e);
        }
        if (!embedding.isArray() || embedding.isEmpty()) {
            throw new IllegalStateException("data[0].embedding 不是非空数组：" + abbreviate(response));
        }
        float[] vector = new float[embedding.size()];
        for (int i = 0; i < vector.length; i++) {
            JsonNode v = embedding.get(i);
            if (!v.isNumber()) {
                throw new IllegalStateException("data[0].embedding[" + i + "] 不是数字：" + v);
            }
            vector[i] = (float) v.asDouble();
        }
        return vector;
    }

    /**
     * L2 归一化。
     *
     * <p>零向量（模长为 0）保持原样返回，<b>不做除法</b>：除以 0 会得到
     * {@code NaN}，而 NaN 会顺着点积传播，最终表现为"所有相似度都是 NaN"、
     * 缓存永不命中、且没有任何异常可查。零向量保留为全零，它与任何向量的点积是 0，
     * 语义上正确地表示"没有相似度"。
     */
    private static float[] normalize(float[] vector) {
        double sumOfSquares = 0d;
        for (float v : vector) {
            sumOfSquares += v * (double) v;
        }
        if (sumOfSquares <= 0d || !Double.isFinite(sumOfSquares)) {
            return vector;
        }
        float norm = (float) Math.sqrt(sumOfSquares);
        for (int i = 0; i < vector.length; i++) {
            vector[i] /= norm;
        }
        return vector;
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "(空)";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= 300 ? flat : flat.substring(0, 300) + "…(截断)";
    }

    /**
     * 身份串必须带上<b>模型名</b>，不能只有维度。
     *
     * <p>"1536 维"是一个维度，不是一个空间。两代同为 1536 维的模型产出的向量互不可比，
     * 而只用维度做身份会让它们的缓存条目互相命中 —— 症状是换模型后
     * 相似度凭空乱跳，且没有任何异常。带上模型名，换模型即等于换命名空间。
     */
    @Override
    public String modelId() {
        return "http:" + options.embeddingModel() + ":" + dimension();
    }

    @Override
    public String describe() {
        return "http-embedding(" + options.embeddingModel() + "/" + dimension() + "d)";
    }
}
