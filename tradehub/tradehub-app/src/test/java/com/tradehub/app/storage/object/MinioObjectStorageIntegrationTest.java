package com.tradehub.app.storage.object;

import com.tradehub.domain.storage.ObjectStorage;
import com.tradehub.domain.storage.StorageStats;
import com.tradehub.domain.storage.StoredObject;
import io.minio.MinioClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 对象存储真实现（MinIO）的集成测试 —— 需要一台真的 MinIO。
 *
 * <h2>它验的是什么（以及为什么替身测不了）</h2>
 * 替身（{@code InMemoryObjectStorage}）能证明编排规则，但证明不了下面这三件真事：
 * <ol>
 *   <li><b>签名是真的</b>：预签名 URL 拿出去必须能<b>被 MinIO 接受</b>并返回 200 ——
 *       这是"签了一个 URL"与"签了一个<b>能用的</b> URL"之间的全部区别；</li>
 *   <li><b>到期是真的</b>：一个过期签名必须被服务端拒绝。替身签的是占位串，
 *       永远"不会过期"，所以"有效期"这件事只有真机能证；</li>
 *   <li><b>内容是逐字节一致的</b>：取回来的字节必须与放进去的完全相同 ——
 *       不是长度相同、不是能解析，而是<b>同一个字节序列</b>。</li>
 * </ol>
 *
 * <h2>为什么不用 SDK 的 getObject 验，而非要发一次真 HTTP</h2>
 * 因为"受控下发"的<b>用户</b>拿到的就是那个 URL，不是我们的 SDK。用 SDK 取回内容
 * 只能证明"我的密钥能用"，证明不了"把这个 URL 贴进浏览器能拿到东西" ——
 * 而后者才是这个功能对外承诺的东西。所以这里的取证走 {@link HttpClient}，
 * 与真实客户端同一条路径（签名头 / 查询串 / 路径编码都要过 MinIO 那一关）。
 *
 * <h2>跳过机制与 PgStorageIntegrationTest / ShardingRoutingIntegrationTest 一致</h2>
 * {@code @BeforeAll} 只探测、不中止；每个用例在 {@code @BeforeEach} 里 assume 一次，
 * 让"没条件验"在 surefire 报告里如实计成 Skipped 而不是 Tests run: 0。
 */
@DisplayName("对象存储真实现（MinIO）")
class MinioObjectStorageIntegrationTest {

    /** 与 infra/docker-compose.yml 里的 hub-minio 一致。 */
    private static final String ENDPOINT = System.getProperty("tradehub.minio.endpoint", "http://127.0.0.1:9000");
    private static final String ACCESS_KEY = System.getProperty("tradehub.minio.access-key", "hubadmin");
    private static final String SECRET_KEY = System.getProperty("tradehub.minio.secret-key", "hub123456");

    /** 测试专用桶：与生产桶（hub-tradehub）分开，避免集成测试把演示数据搅浑。 */
    private static final String BUCKET = "hub-tradehub-it";

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    private static boolean reachable;
    private static String unreachableReason;

    private static ObjectStorage storage;
    private static final List<String> createdKeys = new ArrayList<>();

    @BeforeAll
    static void probeMinio() {
        try {
            HttpResponse<String> response = HTTP.send(
                    HttpRequest.newBuilder(URI.create(ENDPOINT + "/minio/health/live"))
                            .GET().timeout(Duration.ofSeconds(3)).build(),
                    HttpResponse.BodyHandlers.ofString());
            reachable = response.statusCode() == 200;
            if (!reachable) {
                unreachableReason = "MinIO 健康检查返回 " + response.statusCode() + "（" + ENDPOINT + "）";
            }
        } catch (Exception e) {
            reachable = false;
            unreachableReason = "MinIO 不可达（" + ENDPOINT + "）：" + e.getClass().getSimpleName();
        }
        if (reachable) {
            MinioClient client = MinioClient.builder()
                    .endpoint(ENDPOINT)
                    .credentials(ACCESS_KEY, SECRET_KEY)
                    .build();
            storage = new MinioObjectStorage(client, BUCKET, Clock.systemUTC());
        }
    }

    @BeforeEach
    void requireMinio() {
        // 如实跳过而不是"空跑通过"：surefire 报告里的 Skipped 会让"这台机器没起 MinIO"可见。
        Assumptions.assumeTrue(reachable, () -> unreachableReason);
    }

    @AfterAll
    static void cleanUp() {
        if (storage == null) {
            return;
        }
        for (String key : createdKeys) {
            try {
                storage.delete(key);
            } catch (RuntimeException ignored) {
                // 清理失败不影响结论（测试桶本来就是一次性的）。
            }
        }
    }

    private static String newKey(String suffix) {
        String key = "it/" + System.nanoTime() + suffix;
        createdKeys.add(key);
        return key;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static HttpResponse<byte[]> get(String url) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET()
                .timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    @Test
    @DisplayName("★ 预签名 URL 真的能用：PUT 之后经它取回的字节与放进去的逐字节相同")
    void presignedUrlActuallyServesTheContent() throws Exception {
        String key = newKey(".json");
        byte[] content = bytes("{\"orderId\":\"ORD-IT\",\"note\":\"逐字节比对\"}");

        StoredObject put = storage.put(key, content, "application/json");
        String url = storage.presignedGetUrl(key, Duration.ofMinutes(5));

        HttpResponse<byte[]> response = get(url);
        assertThat(response.statusCode())
                .as("预签名 URL 必须被 MinIO 接受（200）—— 否则「签了」与「能用」是两回事")
                .isEqualTo(200);
        assertThat(response.body()).isEqualTo(content);
        assertThat(response.headers().firstValue("content-type")).hasValueSatisfying(
                ct -> assertThat(ct).startsWith("application/json"));
        assertThat(put.size()).isEqualTo(content.length);
    }

    @Test
    @DisplayName("★ 签名会到期：过期的 URL 被服务端拒绝（这条只有真机能证）")
    void expiredPresignedUrlIsRejected() throws Exception {
        String key = newKey(".txt");
        storage.put(key, bytes("expiring"), "text/plain");

        String url = storage.presignedGetUrl(key, Duration.ofSeconds(1));

        // 立刻取：应当成功 —— 先证明这个 URL 本身是好的，否则下面的拒绝可能只是"从来没好使过"。
        assertThat(get(url).statusCode()).isEqualTo(200);

        Thread.sleep(4000);   // 越过 1 秒有效期（留出时钟偏差余量）

        int afterExpiry = get(url).statusCode();
        assertThat(afterExpiry)
                .as("过期后的预签名 URL 必须是 4xx（MinIO 对过期签名返回 403 AccessDenied）")
                .isBetween(400, 403);
    }

    @Test
    void getMissingKeyReturnsEmpty() {
        assertThat(storage.get(newKey(".missing"))).isEmpty();
        assertThat(storage.stat("it/definitely-not-there-" + System.nanoTime())).isEmpty();
    }

    @Test
    void statReflectsMinioMetadata() {
        String key = newKey(".data");
        byte[] content = bytes("0123456789");

        storage.put(key, content, "application/octet-stream");
        StoredObject stat = storage.stat(key).orElseThrow();

        assertThat(stat.size()).isEqualTo(10);
        assertThat(stat.contentType()).startsWith("application/octet-stream");
        assertThat(stat.hasEtag()).isTrue();
    }

    @Test
    @DisplayName("覆盖同一个键是幂等的：内容与 etag 都以最后一次为准，桶里只有一个对象")
    void overwriteIsIdempotent() {
        String key = newKey(".json");
        storage.put(key, bytes("{\"v\":1}"), "application/json");
        StoredObject second = storage.put(key, bytes("{\"v\":2}"), "application/json");

        assertThat(storage.get(key).orElseThrow()).isEqualTo(bytes("{\"v\":2}"));
        assertThat(storage.stat(key).orElseThrow().etag()).isEqualTo(second.etag());
    }

    @Test
    @DisplayName("删除幂等：删两次都不算失败（S3 对不存在的键返回 204）")
    void deleteIsIdempotent() {
        String key = newKey(".tmp");
        storage.put(key, bytes("x"), "text/plain");

        storage.delete(key);
        storage.delete(key);   // 再删一次

        assertThat(storage.exists(key)).isFalse();
    }

    @Test
    @DisplayName("非法键在网络调用之前就被拒（真实现会再校验一次，契约不该能被绕过）")
    void invalidKeyIsRejectedBeforeNetwork() {
        assertThatThrownBy(() -> storage.put("it/../escape.json", bytes("x"), "text/plain"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> storage.presignedGetUrl("it\\x", Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
        // 上面两条若走到了网络，会得到 MinIO 的报错而不是 IllegalArgumentException。
    }

    @Test
    @DisplayName("观测计数：真实现问不到对象数（给 -1），其余计数如实累加")
    void countersReflectRealCalls() {
        String key = newKey(".txt");
        storage.put(key, bytes("counters"), "text/plain");
        storage.get(key);
        storage.presignedGetUrl(key, Duration.ofMinutes(1));

        StorageStats stats = storage.stats();
        assertThat(stats.puts()).isGreaterThanOrEqualTo(1);
        assertThat(stats.gets()).isGreaterThanOrEqualTo(1);
        assertThat(stats.presigned()).isGreaterThanOrEqualTo(1);
        assertThat(stats.knowsObjectCount())
                .as("S3 语义下列桶在大桶上不划算，所以真实现给 -1（不是「一个对象都没有」）")
                .isFalse();
        assertThat(stats.objects()).isEqualTo(StorageStats.OBJECT_COUNT_UNKNOWN);
    }
}
