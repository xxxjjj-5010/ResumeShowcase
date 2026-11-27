package com.agenthub.app.cache;

import com.agenthub.app.kb.HashEmbedding;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("进程内语义缓存：命中判定 / 隔离 / 淘汰 / 计数")
class InMemorySemanticCacheTest {

    private static final double THRESHOLD = 0.85d;
    private static final long START = 1_700_000_000_000L;

    /** 可推进的时钟。TTL 与淘汰都依赖它，用真实时钟就得 sleep。 */
    private final AtomicLong now = new AtomicLong(START);

    private InMemorySemanticCache cache(int maxEntries) {
        return new InMemorySemanticCache(
                new CacheProperties(true, THRESHOLD, maxEntries, Duration.ofHours(24), "v1"),
                HashEmbedding::embed,
                now::get);
    }

    private static QuestionSignature sig(String question) {
        return QuestionSignature.of(question);
    }

    private static double cosine(String a, String b) {
        return HashEmbedding.cosine(HashEmbedding.embed(sig(a).normalized()), HashEmbedding.embed(sig(b).normalized()));
    }

    @Nested
    @DisplayName("命中判定")
    class HitJudgement {

        @Test
        @DisplayName("同一句话再问一遍：命中，相似度 1")
        void identicalQuestionHits() {
            InMemorySemanticCache cache = cache(128);
            cache.store("tenant-a", sig("出差住宿费标准是多少？"), "一线城市 600 元每晚。");

            Optional<SemanticCache.Hit> hit = cache.lookup("tenant-a", sig("出差住宿费标准是多少？"));

            assertThat(hit).isPresent();
            assertThat(hit.get().answer()).isEqualTo("一线城市 600 元每晚。");
            assertThat(hit.get().similarity()).isCloseTo(1d, org.assertj.core.data.Offset.offset(1e-6));
            assertThat(cache.stats().hits()).isEqualTo(1);
        }

        @Test
        @DisplayName("只差标点与空白：命中")
        void formOnlyDifferenceHits() {
            InMemorySemanticCache cache = cache(128);
            cache.store("tenant-a", sig("出差住宿费标准是多少？"), "一线城市 600 元每晚。");

            assertThat(cache.lookup("tenant-a", sig("出差住宿费标准是多少"))).isPresent();
            assertThat(cache.lookup("tenant-a", sig("  出差住宿费标准是多少  "))).isPresent();
        }

        @Test
        @DisplayName("问的是另一件事：不命中，且计入 similarityRejections")
        void differentQuestionMisses() {
            InMemorySemanticCache cache = cache(128);
            cache.store("tenant-a", sig("出差住宿费标准是多少？"), "一线城市 600 元每晚。");

            assertThat(cache.lookup("tenant-a", sig("今天天气怎么样？"))).isEmpty();
            assertThat(cache.stats().similarityRejections()).isPositive();
            assertThat(cache.stats().hits()).isZero();
        }

        @Test
        @DisplayName("句式相同仅数字不同：余弦高于阈值，必须靠硬否决拦下")
        void guardIsLoadBearingWhenOnlyTheNumberDiffers() {
            InMemorySemanticCache cache = cache(128);
            String cachedQuestion = "合同金额超过 50 万元需要谁签字？";
            String query = "合同金额超过 500 万元需要谁签字？";

            double similarity = cosine(cachedQuestion, query);
            assertThat(similarity)
                    .as("这一对的余弦（%.4f）必须高于阈值（%.2f），否则这条用例证明不了硬否决是必要的",
                            similarity, THRESHOLD)
                    .isGreaterThan(THRESHOLD);

            cache.store("tenant-a", sig(cachedQuestion), "法务与财务双签。");
            assertThat(cache.lookup("tenant-a", sig(query)))
                    .as("50 万与 500 万是两条不同的制度 —— 让它们互相命中就是用错误的条文回答用户")
                    .isEmpty();
            assertThat(cache.stats().guardRejections()).isEqualTo(1);
            assertThat(cache.stats().similarityRejections()).isZero();
        }
    }

    @Nested
    @DisplayName("隔离与生命周期")
    class IsolationAndLifecycle {

        @Test
        @DisplayName("逐字相同的提问，跨租户不得命中")
        void scopeIsolatesTenants() {
            InMemorySemanticCache cache = cache(128);
            cache.store("tenant-a", sig("出差住宿费标准是多少？"), "一线城市 600 元每晚。");

            assertThat(cache.lookup("tenant-b", sig("出差住宿费标准是多少？")))
                    .as("评测集 iso-001 与 iso-002 就是这种情况：同问不同租户，答案 600 与 350")
                    .isEmpty();
        }

        @Test
        @DisplayName("TTL 到期后条目不可达，且计入 expired")
        void expiredEntriesAreNotServed() {
            InMemorySemanticCache cache = cache(128);
            cache.store("tenant-a", sig("年假上限是多少天？"), "上限 15 天。");
            assertThat(cache.lookup("tenant-a", sig("年假上限是多少天？"))).isPresent();

            now.addAndGet(Duration.ofHours(25).toMillis());

            assertThat(cache.lookup("tenant-a", sig("年假上限是多少天？"))).isEmpty();
            assertThat(cache.stats().expired()).isEqualTo(1);
        }

        @Test
        @DisplayName("容量上限触发淘汰，保留最近写入的")
        void capacityIsEnforced() {
            InMemorySemanticCache cache = cache(2);
            cache.store("tenant-a", sig("问题一是什么？"), "答案一");
            cache.store("tenant-a", sig("问题二是什么？"), "答案二");
            cache.store("tenant-a", sig("问题三是什么？"), "答案三");

            assertThat(cache.sizeOf("tenant-a")).isEqualTo(2);
            assertThat(cache.stats().evicted()).isEqualTo(1);
            assertThat(cache.lookup("tenant-a", sig("问题一是什么？"))).as("最旧的应已被淘汰").isEmpty();
            assertThat(cache.lookup("tenant-a", sig("问题三是什么？"))).isPresent();
        }

        @Test
        @DisplayName("同一句话重复写入是覆盖，不是追加")
        void repeatedStoreOverwrites() {
            InMemorySemanticCache cache = cache(128);
            cache.store("tenant-a", sig("年假上限是多少天？"), "上限 15 天。");
            cache.store("tenant-a", sig("年假上限是多少天？"), "上限 15 天（校正版）。");

            assertThat(cache.sizeOf("tenant-a")).isEqualTo(1);
            assertThat(cache.lookup("tenant-a", sig("年假上限是多少天？")).orElseThrow().answer())
                    .isEqualTo("上限 15 天（校正版）。");
        }
    }

    @Nested
    @DisplayName("计数与参数校验")
    class CountersAndValidation {

        @Test
        @DisplayName("命中率的分母包含未命中，且不会出现 NaN")
        void hitRateIsWellDefined() {
            InMemorySemanticCache cache = cache(128);
            assertThat(cache.stats().hitRate()).isZero();

            cache.store("tenant-a", sig("年假上限是多少天？"), "上限 15 天。");
            cache.lookup("tenant-a", sig("年假上限是多少天？"));
            cache.lookup("tenant-a", sig("今天天气怎么样？"));

            SemanticCache.Stats stats = cache.stats();
            assertThat(stats.lookups()).isEqualTo(2);
            assertThat(stats.hits()).isEqualTo(1);
            assertThat(stats.misses()).isEqualTo(1);
            assertThat(stats.hitRate()).isCloseTo(0.5d, org.assertj.core.data.Offset.offset(1e-9));
        }

        @Test
        @DisplayName("空 scope 是编程错误，直接拒绝 —— 它等于把不同租户的答案混在一起")
        void blankScopeIsRejected() {
            InMemorySemanticCache cache = cache(128);
            assertThatThrownBy(() -> cache.store("  ", sig("年假上限是多少天？"), "x"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("阈值必须落在 (0,1]，越界在启动期就报错")
        void invalidThresholdFailsFast() {
            assertThatThrownBy(() -> new CacheProperties(true, 0d, 128, Duration.ofHours(1), "v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new CacheProperties(true, 1.5d, 128, Duration.ofHours(1), "v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new CacheProperties(true, 0.9d, 128, Duration.ZERO, "v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new CacheProperties(true, 0.9d, 128, Duration.ofHours(1), " "))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("clear 之后数据与计数都归零")
        void clearResetsEverything() {
            InMemorySemanticCache cache = cache(128);
            cache.store("tenant-a", sig("年假上限是多少天？"), "上限 15 天。");
            cache.lookup("tenant-a", sig("年假上限是多少天？"));

            cache.clear();

            assertThat(cache.sizeOf("tenant-a")).isZero();
            assertThat(cache.stats().lookups()).isZero();
            assertThat(cache.stats().stores()).isZero();
        }
    }
}
