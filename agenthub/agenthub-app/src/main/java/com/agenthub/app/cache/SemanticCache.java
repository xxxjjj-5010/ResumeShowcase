package com.agenthub.app.cache;

import com.agenthub.core.rag.EmbeddingModel;

import java.util.Optional;
import java.util.function.Function;

/**
 * 语义缓存端口 —— 把"问过的相似问题"直接换成一个已有答案，跳过一次完整的 ReAct 循环。
 *
 * <h2>它省的是什么</h2>
 * 不是"省一次数据库查询"这种量级。一次对话的成本构成是：模型调用（按 token 计费、
 * 秒级延迟）× 轮数，加上工具调用。企业问答里重复率极高 ——
 * 「出差住宿费标准是多少」会在每个新员工入职时被问一遍。
 * 命中一次缓存省掉的是<b>整条链路</b>，这是这个组件唯一的价值来源。
 *
 * <h2>scope 为什么是必须的参数，而且必须由调用方传</h2>
 * 见 {@link QuestionSignature}：本项目评测集里 {@code iso-001} / {@code iso-002}
 * 是逐字相同的提问、租户不同、答案相反。<b>缓存键里少一个租户维度，
 * 就是把 A 租户的制度条文发给 B 租户</b> —— 这不是性能问题，是数据泄漏。
 *
 * <p>所以本接口不提供"默认 scope"，也不做 scope 的推导：推导逻辑一旦写在实现里，
 * 换一个调用场景（比如按用户隔离）就会漏掉；写成必填参数，漏掉它编译就不过。
 *
 * <h2>失败一律不抛</h2>
 * 缓存是<b>纯优化</b>：它坏了，系统应当只是变慢，而不是变错。
 * 所以两个调用点都必须吞掉所有异常 —— 这个约束写在实现里（各自的 try/catch），
 * 而不是靠调用方自觉。
 *
 * @see InMemorySemanticCache
 * @see RedisSemanticCache
 */
public interface SemanticCache {

    /**
     * 查缓存。
     *
     * @param scope     隔离维度，见类注释。本工程用 {@code tenantId}
     * @param signature 提问指纹
     * @return 命中的答案；未命中返回 {@link Optional#empty()}
     */
    Optional<Hit> lookup(String scope, QuestionSignature signature);

    /**
     * 写缓存。
     *
     * <p>调用方负责判断"这个答案值不值得缓存"（见 {@code ChatAnswerCache} 的准入规则）。
     * 本方法只负责存，不做质量判断 —— 否则"什么算好答案"会被写两遍，
     * 而两处判断总有一天会不一致。
     */
    void store(String scope, QuestionSignature signature, String answer);

    /** 当前计数快照。用于算命中率，也是判断"缓存到底有没有在工作"的唯一依据。 */
    Stats stats();

    /** 清空。管理端点与测试用。 */
    void clear();

    /**
     * 一次命中。
     *
     * @param answer          当初缓存的答案
     * @param similarity      与本次提问的余弦相似度
     * @param matchedQuestion 命中的那条原始提问（排障时最需要的东西：
     *                        "为什么这条能命中"看着相似度是看不出来的）
     */
    record Hit(String answer, double similarity, String matchedQuestion) {
    }

    /**
     * 计数快照。
     *
     * <p>刻意区分 {@code guardRejections} 与 {@code similarityRejections}：
     * 前者是"硬否决拦下的"（数字/实体不一致），后者是"不够像"。
     * 只报一个"未命中"总数，就永远不知道<b>该调阈值还是该加规则</b>。
     *
     * @param lookups               查询次数（含未命中）
     * @param hits                  命中次数
     * @param guardRejections       因数字/实体不一致被硬否决的次数
     * @param similarityRejections  通过了硬否决但相似度不足的次数
     * @param stores                写入次数
     * @param expired               读取时发现已过期而丢弃的条目数
     * @param evicted               因容量上限被淘汰的条目数
     */
    record Stats(long lookups,
                 long hits,
                 long guardRejections,
                 long similarityRejections,
                 long stores,
                 long expired,
                 long evicted) {

        /** 命中率。没有查询时定义为 0 而不是 NaN —— 让报告里不会出现 {@code NaN%}。 */
        public double hitRate() {
            return lookups == 0 ? 0d : (double) hits / lookups;
        }

        public long misses() {
            return lookups - hits;
        }
    }

    /**
     * 向量化函数 —— 端口形态的适配层。
     *
     * <p>做成参数而不是在实现里直接调 {@code HashEmbedding.embed}，
     * 是为了让"换真 embedding 模型"只改一个装配点。
     *
     * <h2>{@link #modelId()} 解决的是"换模型之后存量条目怎么办"</h2>
     * 不同模型产出的向量<b>不可比</b>：都在 1536 维、都是单位长度，但来自不同的空间，
     * 点积接近随机数。于是"换模型"这件事必然要求缓存里的存量条目整体失效 ——
     * 否则换模型的当天就会出现"相似度乱跳、偶尔命中一个毫不相关的答案"，
     * 而这种错误没有任何异常可查。
     *
     * <p>把 {@code modelId} 拼进缓存键的命名空间，这个"整体失效"就<b>由代码保证</b>，
     * 不再依赖运维记得清空：旧模型写下的条目在新模型下天然读不到
     * （它们的 key 前缀不一样），随后自然过期。
     *
     * <p>默认值刻意是常量 {@code "unknown"} 而不是类名一类的东西：
     * 本接口的实现常常是 lambda（{@code HashEmbedding::embed}），而 lambda 的类名
     * 形如 {@code ...$$Lambda$14/0x...}，<b>每次启动都可能不同</b> ——
     * 用它做命名空间会让缓存重启即全冷，且症状是"命中率莫名偏低"，很难归因。
     * 需要真正区分模型时用 {@link #of}，它会把模型的 {@code modelId()} 带上。
     */
    @FunctionalInterface
    interface Embedder extends Function<String, float[]> {

        /** 命名空间标识。见接口注释：默认值必须稳定，否则缓存重启即全冷。 */
        default String modelId() {
            return "unknown";
        }

        /**
         * 由 {@link EmbeddingModel} 构造 —— <b>生产装配应当走这个入口</b>。
         *
         * <p>它存在的意义是"不可能忘"：直接写 {@code model::embed} 会丢掉
         * {@link #modelId()}（方法引用拿不到默认实现之外的东西），
         * 于是换模型时命名空间纹丝不动，混用两种向量。这里把两件事绑成一个动作。
         */
        static Embedder of(EmbeddingModel model) {
            return new Embedder() {
                @Override
                public float[] apply(String text) {
                    return model.embed(text);
                }

                @Override
                public String modelId() {
                    return model.modelId();
                }
            };
        }
    }

    /** 余弦相似度（两个向量都已 L2 归一化时即点积）。 */
    static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0d;
        }
        double dot = 0d;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * (double) b[i];
        }
        return dot;
    }
}
