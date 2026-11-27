package com.agenthub.app.cache;

import com.agenthub.common.api.R;
import com.agenthub.core.rag.EmbeddingModel;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 语义缓存的可观测入口。
 *
 * <h2>为什么命中率必须能被读出来</h2>
 * 缓存是本工程里唯一一个"做错了也不会报错"的组件：写坏了，系统照常工作，
 * 只是每次都走完整链路、每次都付模型的钱。这类组件的唯一验收方式就是
 * 把命中率读出来看。所以这个端点不是调试用的附属品，它是这个功能的一部分。
 *
 * <h2>为什么连"被规则拦下多少次"都报出来</h2>
 * 只报命中率，遇到"命中率偏低"时无法判断该调阈值还是该改规则。
 * {@code guardRejections}（数字/实体不一致）与 {@code similarityRejections}（不够像）
 * 分开报，一眼就能看出是哪一类。
 *
 * <p>⚠️ {@code DELETE} 清空缓存<b>在生产环境必须挂管理员权限</b>。
 * 本工程当前没有接入认证（租户身份由请求体传入），所以这里没有加；
 * 照搬这个端点上生产前，这一条必须补上 —— 否则任何人都能让全站缓存失效，
 * 进而把所有流量一次性打到模型上。
 */
@RestController
@RequestMapping("/api/cache")
public class SemanticCacheController {

    private final ChatAnswerCache cache;
    private final EmbeddingModel embeddingModel;

    public SemanticCacheController(ChatAnswerCache cache, EmbeddingModel embeddingModel) {
        this.cache = cache;
        this.embeddingModel = embeddingModel;
    }

    /**
     * 当前计数与生效参数。
     *
     * <p>{@code embeddingModelId} 是这里最能解释异常的一个字段：
     * 它是缓存键命名空间的一部分（见 {@code SemanticCache.Embedder#modelId}），
     * 于是"命中率今天突然掉下来了"有两种完全不同的原因 ——
     * 流量变了，或者<b>模型换了</b>（换了模型，旧条目全部读不到，缓存要重新预热）。
     * 只报命中率是分不出这两者的。
     */
    @GetMapping("/stats")
    public R<Map<String, Object>> stats() {
        SemanticCache.Stats stats = cache.stats();
        CacheProperties properties = cache.properties();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("enabled", properties.enabled());
        payload.put("similarityThreshold", properties.similarityThreshold());
        payload.put("embeddingModelId", embeddingModel.modelId());
        payload.put("embeddingDimension", embeddingModel.dimension());
        payload.put("maxEntriesPerScope", properties.maxEntriesPerScope());
        payload.put("ttlSeconds", properties.ttl().toSeconds());
        payload.put("corpusVersion", properties.corpusVersion());

        payload.put("lookups", stats.lookups());
        payload.put("hits", stats.hits());
        payload.put("misses", stats.misses());
        payload.put("hitRate", String.format("%.4f", stats.hitRate()));
        payload.put("guardRejections", stats.guardRejections());
        payload.put("similarityRejections", stats.similarityRejections());
        payload.put("stores", stats.stores());
        payload.put("expired", stats.expired());
        payload.put("evicted", stats.evicted());
        return R.ok(payload);
    }

    /** 清空全部缓存并重置计数（计数重置是为了让一次"对照实验"能从零开始算命中率）。 */
    @DeleteMapping
    public R<String> clear() {
        cache.clear();
        return R.ok("语义缓存已清空");
    }
}
