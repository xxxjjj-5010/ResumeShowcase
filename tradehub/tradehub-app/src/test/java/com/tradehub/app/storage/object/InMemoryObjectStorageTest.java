package com.tradehub.app.storage.object;

import com.tradehub.domain.storage.ObjectStorage;
import com.tradehub.domain.storage.StorageStats;
import com.tradehub.domain.storage.StoredObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 对象存储替身的语义测试（<b>不需要 MinIO</b>）。
 *
 * <h2>为什么替身值得被认真测</h2>
 * 它不只是"离线跑得起来的权宜之计"——它定义了<b>端口的语义</b>：
 * 覆盖是不是幂等、删除不存在的键算不算失败、读到的字节是不是副本、
 * 预签名 URL 的形状对不对。真实现（{@code MinioObjectStorage}）必须与它行为等价，
 * 所以这里的每一条断言，都是真实现那边的验收标准。
 *
 * <h2>时钟用 {@link Clock#fixed}</h2>
 * 因为这个类里唯一与时间有关的断言是"到期时刻 = 现在 + ttl"。
 * 用真时钟会让它变成一条永远差几十毫秒的模糊断言，而模糊断言抓不到"ttl 加反了"这种错。
 */
class InMemoryObjectStorageTest {

    private static final Instant NOW = Instant.parse("2026-09-29T07:30:00Z");
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final Clock clock = Clock.fixed(NOW, ZONE);
    private final InMemoryObjectStorage storage = new InMemoryObjectStorage(clock);

    private static final String KEY = "invoice/ORD-1.json";
    private static final String JSON = "{\"orderId\":\"ORD-1\"}";

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Nested
    @DisplayName("读写往返")
    class RoundTrip {

        @Test
        void putThenGetReturnsSameBytes() {
            StoredObject put = storage.put(KEY, bytes(JSON), "application/json");

            assertThat(put.key()).isEqualTo(KEY);
            assertThat(put.size()).isEqualTo(JSON.length());
            assertThat(put.contentType()).isEqualTo("application/json");
            assertThat(put.hasEtag()).isTrue();

            Optional<byte[]> got = storage.get(KEY);
            assertThat(got).isPresent();
            assertThat(new String(got.get(), StandardCharsets.UTF_8)).isEqualTo(JSON);
        }

        @Test
        @DisplayName("覆盖是幂等的：同一内容写两次得到同一个 etag（否则基于 etag 的比对在替身上永远失败）")
        void putIsIdempotentForSameContent() {
            StoredObject first = storage.put(KEY, bytes(JSON), "application/json");
            StoredObject second = storage.put(KEY, bytes(JSON), "application/json");

            assertThat(second.etag()).isEqualTo(first.etag());
            assertThat(storage.stats().objects()).isEqualTo(1);
        }

        @Test
        @DisplayName("覆盖会换掉内容与 etag：以最后一次为准")
        void putOverwritesContent() {
            storage.put(KEY, bytes(JSON), "application/json");
            storage.put(KEY, bytes("{\"v\":2}"), "application/json");

            assertThat(new String(storage.get(KEY).orElseThrow(), StandardCharsets.UTF_8))
                    .isEqualTo("{\"v\":2}");
            assertThat(storage.stats().objects()).isEqualTo(1);
        }

        @Test
        @DisplayName("读到的字节是副本：调用方改它不该改到「存储里的内容」")
        void getReturnsDefensiveCopy() {
            storage.put(KEY, bytes(JSON), "application/json");
            byte[] first = storage.get(KEY).orElseThrow();
            first[0] = 'X';   // 篡改拿到的数组

            assertThat(new String(storage.get(KEY).orElseThrow(), StandardCharsets.UTF_8))
                    .isEqualTo(JSON);   // 存储里的内容没被改到
        }

        @Test
        void getMissingReturnsEmptyAndCountsMiss() {
            assertThat(storage.get("invoice/NOPE.json")).isEmpty();
            assertThat(storage.stats().misses()).isEqualTo(1);
            assertThat(storage.stats().hits()).isZero();
        }
    }

    @Nested
    @DisplayName("白描、删除与存在性")
    class Metadata {

        @Test
        void statReflectsStoredMetadata() {
            StoredObject put = storage.put(KEY, bytes(JSON), "application/json");
            StoredObject stat = storage.stat(KEY).orElseThrow();

            assertThat(stat.size()).isEqualTo(put.size());
            assertThat(stat.contentType()).isEqualTo("application/json");
            assertThat(stat.etag()).isEqualTo(put.etag());
            assertThat(stat.lastModified()).isEqualTo(NOW);
        }

        @Test
        void statMissingIsEmpty() {
            assertThat(storage.stat(KEY)).isEmpty();
        }

        @Test
        @DisplayName("删除不存在的键不算失败（端口契约里的幂等承诺）")
        void deleteIsIdempotent() {
            storage.delete("invoice/NOPE.json");
            storage.delete("invoice/NOPE.json");

            assertThat(storage.stats().deletes()).isEqualTo(2);
            assertThat(storage.stats().errors()).isZero();
        }

        @Test
        void deleteRemovesObject() {
            storage.put(KEY, bytes(JSON), "application/json");
            storage.delete(KEY);

            assertThat(storage.exists(KEY)).isFalse();
            assertThat(storage.stats().objects()).isZero();
        }

        @Test
        void existsAgreesWithStat() {
            assertThat(storage.exists(KEY)).isFalse();
            storage.put(KEY, bytes(JSON), "application/json");
            assertThat(storage.exists(KEY)).isTrue();
        }
    }

    @Nested
    @DisplayName("预签名 URL")
    class Presign {

        @Test
        @DisplayName("形状对齐真实 URL：路径 + 有效期 + 签名位（但签名是占位串，明确不可用）")
        void urlHasExpectedShape() {
            String url = storage.presignedGetUrl(KEY, Duration.ofMinutes(15));

            assertThat(url).startsWith("memory://object-storage/");
            assertThat(url).contains("X-Amz-Expires=900");
            assertThat(url).contains("X-Amz-Signature=");
            // 这一条是刻意的：占位串必须自我暴露，免得被人当成能用的链接。
            assertThat(url).contains("not-a-real-signature");
        }

        @Test
        @DisplayName("有效期超过 S3 SigV4 的 7 天硬上限时拒绝签发，而不是静默截断")
        void rejectsTtlOverSevenDays() {
            assertThatThrownBy(() -> storage.presignedGetUrl(KEY, Duration.ofDays(8)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("604800");
        }

        @Test
        @DisplayName("7 天整是允许的（边界含在内）")
        void acceptsExactlySevenDays() {
            assertThat(storage.presignedGetUrl(KEY, Duration.ofDays(7))).isNotBlank();
        }

        @Test
        void rejectsNonPositiveTtl() {
            assertThatThrownBy(() -> storage.presignedGetUrl(KEY, Duration.ZERO))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> storage.presignedGetUrl(KEY, Duration.ofSeconds(-1)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> storage.presignedGetUrl(KEY, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("端口边界的校验")
    class Boundary {

        @Test
        @DisplayName("非法键在端口入口就被拒（路径穿越不该走到存储侧）")
        void rejectsInvalidKey() {
            assertThatThrownBy(() -> storage.put("invoice/../x.json", bytes(JSON), "application/json"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> storage.get("invoice\\x.json"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> storage.delete("/leading"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void rejectsBlankContentType() {
            assertThatThrownBy(() -> storage.put(KEY, bytes(JSON), "  "))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        void rejectsNullContent() {
            assertThatThrownBy(() -> storage.put(KEY, null, "application/json"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("观测计数")
    class Counters {

        @Test
        @DisplayName("每个计数各归各位，且替身问得到对象数（真实现给 -1）")
        void countersAreAccurate() {
            storage.put(KEY, bytes(JSON), "application/json");
            storage.get(KEY);                     // hit
            storage.get("invoice/NOPE.json");     // miss
            storage.delete("invoice/NOPE.json");
            storage.presignedGetUrl(KEY, Duration.ofMinutes(15));

            StorageStats stats = storage.stats();
            assertThat(stats.puts()).isEqualTo(1);
            assertThat(stats.gets()).isEqualTo(2);
            assertThat(stats.hits()).isEqualTo(1);
            assertThat(stats.misses()).isEqualTo(1);
            assertThat(stats.deletes()).isEqualTo(1);
            assertThat(stats.presigned()).isEqualTo(1);
            assertThat(stats.errors()).isZero();
            assertThat(stats.objects()).isEqualTo(1);
            assertThat(stats.knowsObjectCount()).isTrue();
        }
    }
}
