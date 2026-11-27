package com.agenthub.app.ai;

import java.time.Duration;

/**
 * 远端模型（OpenAI 兼容协议）的连接参数 —— 显式构造的 record，与 {@code PgVectorOptions} 同构。
 *
 * <h2>为什么不用 {@code @ConfigurationProperties}</h2>
 * 工程里 {@code PgVectorOptions} 已经踩过这个坑并留了说明：{@code AgentCoreConfiguration}
 * 会被评测跑分器用一个"只注册配置类"的 {@code AnnotationConfigApplicationContext} 直接加载，
 * 而 {@code @ConfigurationProperties} 绑定的 record 在那种上下文里<b>字段会全是 null</b>
 * （它依赖 {@code ConfigurationPropertiesBindingPostProcessor} 与可读的配置源）。
 * {@code @Value("${...:默认}")} 自带默认值、照样能跑，于是最坏的失败模式
 * （"评测里跑通、线上炸"）就不会出现。这里沿用同一套：参数在 {@code @Bean} 方法里用
 * {@code @Value} 取，显式传给构造器，默认值只有一个来源。
 *
 * <h2>为什么把"维度"列为必填</h2>
 * 见 {@link com.agenthub.core.rag.EmbeddingModel#dimension()}：pgvector 的列宽由它决定，
 * 而 pgvector 不支持原地改维度。把维度做成必填，等于把"换模型要同时改 schema"
 * 这件事从一句话变成一个编译期就能看见的参数。
 *
 * <h2>apiKey 允许为空</h2>
 * 不是所有 OpenAI 兼容端点都需要鉴权：本机跑 llama.cpp / vLLM / Ollama 的
 * {@code /v1} 兼容层时通常不校验 Key。允许为空让"默认路径不需要任何密钥"
 * 这条承诺在换成真模型后依然成立；为空时不下发 {@code Authorization} 头。
 *
 * @param baseUrl           API 根地址，例如 {@code https://api.openai.com/v1}（不含末尾斜杠）
 * @param apiKey            密钥；为空则不下发 Authorization 头
 * @param chatModel         对话模型名
 * @param embeddingModel    向量模型名
 * @param embeddingDimension 向量维度，必须 > 0
 * @param timeout           单次请求超时
 * @param maxAttempts       最大尝试次数（含首次）。1 表示不重试
 */
public record RemoteModelOptions(String baseUrl,
                                 String apiKey,
                                 String chatModel,
                                 String embeddingModel,
                                 int embeddingDimension,
                                 Duration timeout,
                                 int maxAttempts) {

    /** 尝试次数上限。再高只是把"对端挂了"变成"我们挂得更慢"，对可用性没有帮助。 */
    private static final int MAX_ATTEMPTS_LIMIT = 5;

    public RemoteModelOptions {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("agenthub.model.remote.base-url 不能为空");
        }
        baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (chatModel == null || chatModel.isBlank()) {
            throw new IllegalArgumentException("agenthub.model.remote.chat-model 不能为空");
        }
        if (embeddingModel == null || embeddingModel.isBlank()) {
            throw new IllegalArgumentException("agenthub.model.remote.embedding-model 不能为空");
        }
        if (embeddingDimension <= 0) {
            throw new IllegalArgumentException(
                    "agenthub.model.remote.embedding-dimension 必须为正 —— "
                            + "它决定 pgvector 的列宽，不能缺省猜一个");
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("agenthub.model.remote.timeout 必须为正");
        }
        if (maxAttempts < 1 || maxAttempts > MAX_ATTEMPTS_LIMIT) {
            throw new IllegalArgumentException(
                    "agenthub.model.remote.max-attempts 必须在 1.." + MAX_ATTEMPTS_LIMIT + " 之间");
        }
    }

    /** 拼接端点路径。{@code path} 以 {@code /} 开头。 */
    public String endpoint(String path) {
        return baseUrl + (path.startsWith("/") ? path : "/" + path);
    }

    /** 是否需要下发鉴权头。 */
    public boolean hasApiKey() {
        return apiKey != null && !apiKey.isBlank();
    }

    /**
     * 可安全写进日志的自述串。
     *
     * <p>只给出"有没有配 Key"与 Key 的长度，<b>不给出任何前缀或后缀</b> ——
     * 常见的"打印前 4 位便于辨认"泄漏的正是最容易与其它系统关联的那几位。
     */
    public String describe() {
        return "openai-compatible(base=" + baseUrl
                + ", chat=" + chatModel
                + ", embed=" + embeddingModel + "/" + embeddingDimension + "d"
                + ", timeout=" + timeout
                + ", attempts=" + maxAttempts
                + ", key=" + (hasApiKey() ? "已配置(len=" + apiKey.length() + ")" : "未配置") + ")";
    }
}
