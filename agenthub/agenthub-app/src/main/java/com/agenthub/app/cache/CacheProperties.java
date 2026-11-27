package com.agenthub.app.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 语义缓存的参数。
 *
 * <h2>阈值为什么是一个"必须实测"的参数，而不是可以从别处抄来的常量</h2>
 * 相似度阈值的数值含义<b>完全依附于向量模型</b>。同一个 0.92，
 * 在 {@code text-embedding-3-large} 上可能意味着"基本是同一句话"，
 * 在哈希替身上却是"逐字相同才命中"（因为哈希向量的余弦是词面重叠的稠密化，
 * 多一个词就会显著拉低）。把别处的阈值直接搬过来，得到的不是"稍保守/稍激进"，
 * 而是一个与预期完全不同的命中率曲线 —— 而它不会报错。
 *
 * <p>本工程的默认值 {@code 0.85} <b>不是</b>从别处抄来的，而是
 * {@code SemanticCacheCalibrationTest} 在评测集上实测标定的结果：
 * 它扫描阈值、报出误命中数与命中率，结论是"同租户不同问题的最高余弦为 0.7783"，
 * 于是任何高于 0.7783 的阈值都不会误命中，默认值取 0.85 留出约 0.07 的余量。
 * 换向量模型后必须重跑那段标定 —— 这个数字与模型是绑定的。
 *
 * <h2>{@code corpusVersion}：把"语料更新"变成一次显式的缓存失效</h2>
 * 缓存最经典的线上事故是：制度改了、语料更新了，缓存还在按 TTL 发旧答案，
 * 而用户看到的是一份语气笃定但已经作废的条文。靠"记得去清缓存"是不行的，
 * 所以这里把版本号编进 scope —— 更新语料时把版本号加一，
 * 旧条目因为键变了而<b>结构性地不可达</b>，之后靠 TTL 自然回收。
 *
 * @param enabled           总开关。关掉时所有查询直接未命中（用于对照实验）
 * @param similarityThreshold 余弦阈值，见类注释
 * @param maxEntriesPerScope 每个 scope 的条目上限。超出后按 LRU 淘汰
 * @param ttl               条目存活时间
 * @param corpusVersion     语料版本，见类注释
 */
@ConfigurationProperties(prefix = "agenthub.cache")
public record CacheProperties(boolean enabled,
                             double similarityThreshold,
                             int maxEntriesPerScope,
                             Duration ttl,
                             String corpusVersion) {

    public CacheProperties {
        if (similarityThreshold <= 0d || similarityThreshold > 1d) {
            throw new IllegalArgumentException("similarity-threshold 必须落在 (0,1]，收到 " + similarityThreshold);
        }
        if (maxEntriesPerScope <= 0) {
            throw new IllegalArgumentException("max-entries-per-scope 必须为正，收到 " + maxEntriesPerScope);
        }
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalArgumentException("ttl 必须为正，收到 " + ttl
                    + (ttl == null
                    ? "（null 一般不是写错了 yml，而是这段上下文根本没有配置源 —— "
                            + "@ConfigurationProperties 不像 @Value 那样自带默认值）"
                    : ""));
        }
        if (corpusVersion == null || corpusVersion.isBlank()) {
            throw new IllegalArgumentException("corpus-version 不能为空 —— 空版本号会让「更新语料」这件事无法表达");
        }
    }

    public static CacheProperties defaults() {
        return new CacheProperties(true, 0.85d, 128, Duration.ofHours(24), "v2");
    }
}
