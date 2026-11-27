package com.agenthub.app.doc;

import io.minio.MinioClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * MinIO 实现的用例 —— <b>一条网络请求都不发</b>，也不需要真的 MinIO。
 *
 * <h2>能离线验的三件事</h2>
 * <ol>
 *   <li><b>构造期不连接</b>。这是"没中间件也能起进程"这条硬约束在文档模块上的具体落点：
 *       构造 MinioClient 只记录地址与密钥。用例把 endpoint 指向一个必然关闭的端口
 *       （{@code 127.0.0.1:1}），构造加 describe 都不该抛 —— 一旦有人"顺手"在构造里
 *       加一句 bucketExists 做自检，这条用例立刻变红。</li>
 *   <li><b>TTL 上限 7 天</b>，且必须<b>报错而不是静默截断</b>。截断的症状是
 *       "配了 30 天，链接却提前失效"，只有等用户投诉才会暴露。</li>
 *   <li><b>7 天整要放行</b>。边界写错成 {@code >=} 是最容易犯的差一错误，
 *       而它只影响"恰好配成上限"的那一种配置。</li>
 * </ol>
 *
 * <h2>不能离线验的那件事，写在哪</h2>
 * "签出来的 URL 真的能下载、且带正确的 Content-Disposition"必须有真 MinIO 才能验，
 * 步骤见 {@code docs/VERIFY.md}。这里不伪造它 —— 伪造的代价是本地出现一条
 * "看起来能用"的下发路径，而它在生产上不存在。
 */
class MinioDocumentStorageTest {

    /** 端口 1 必然没人监听：任何真实的网络调用都会立刻失败，于是"不发请求"这件事可被证伪。 */
    private static MinioClient unconnectedClient() {
        return MinioClient.builder()
                .endpoint("http://127.0.0.1:1")
                .credentials("test-access-key", "test-secret-key")
                .build();
    }

    @Test
    @DisplayName("构造期不连接：endpoint 指向关闭的端口也能构造、能 describe")
    void constructionDoesNotTouchNetwork() {
        MinioDocumentStorage storage = new MinioDocumentStorage(unconnectedClient(), "agenthub-docs", true);

        assertTrue(storage.external(), "真实现必须自报 external=true，前端据此判断地址能不能直接打开");
        assertTrue(storage.describe().contains("agenthub-docs"), "自检要能看出桶名：" + storage.describe());
    }

    @Test
    @DisplayName("构造参数校验：client 为 null、bucket 为空白都拒绝")
    void constructorRejectsInvalidArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> new MinioDocumentStorage(null, "b", true));
        assertThrows(IllegalArgumentException.class,
                () -> new MinioDocumentStorage(unconnectedClient(), null, true));
        assertThrows(IllegalArgumentException.class,
                () -> new MinioDocumentStorage(unconnectedClient(), "  ", true));
    }

    @Test
    @DisplayName("TTL 超过 7 天：报错，不静默截断")
    void ttlOverSevenDaysIsRejected() {
        MinioDocumentStorage storage = new MinioDocumentStorage(unconnectedClient(), "b", true);

        IllegalArgumentException tooLong = assertThrows(IllegalArgumentException.class,
                () -> storage.presignGet("documents/t/a.pdf", Duration.ofDays(8)));
        assertTrue(tooLong.getMessage().contains("7 天"),
                "错误消息要写出人能直接看懂的上限（不是 PT168H），实际=" + tooLong.getMessage());

        assertThrows(IllegalArgumentException.class,
                () -> storage.presignGet("documents/t/a.pdf", Duration.ofDays(7).plusSeconds(1)),
                "7 天 + 1 秒也必须拒绝");
    }

    @Test
    @DisplayName("TTL 为 0 或负数：拒绝")
    void nonPositiveTtlIsRejected() {
        MinioDocumentStorage storage = new MinioDocumentStorage(unconnectedClient(), "b", true);

        assertThrows(IllegalArgumentException.class, () -> storage.presignGet("k", Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> storage.presignGet("k", Duration.ofMinutes(-5)));
        assertThrows(IllegalArgumentException.class, () -> storage.presignGet("k", null));
    }

    @Test
    @DisplayName("TTL 恰好 7 天：通过 TTL 校验（不是差一错误地拒掉）")
    void exactlySevenDaysPassesTtlGuard() {
        MinioDocumentStorage storage = new MinioDocumentStorage(unconnectedClient(), "b", true);
        try {
            storage.presignGet("documents/t/a.pdf", Duration.ofDays(7));
            // 本机若真有 MinIO 监听 127.0.0.1:1（不可能，但留个解释）：签名成功也是合法结果
        } catch (IllegalArgumentException tooStrict) {
            fail("7 天是硬上限本身，不应被 TTL 校验拒绝：" + tooStrict.getMessage());
        } catch (RuntimeException expectedWithoutServer) {
            // 没有 MinIO 时的正常结果：已经走到"签名"这一步才失败，
            // 恰好证明 TTL 校验放行了（失败发生在更后面，异常类型是 IllegalStateException）。
        }
    }
}
