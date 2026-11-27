package com.agenthub.app.ai;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真向量模型的线级取证 —— 对端是一个真监听端口的本地服务。
 *
 * <h2>这个测试要证明的是"协议这一层真的对"，而不是"我们写了这段代码"</h2>
 * 没有 API Key 也能把这一层验完：把对端换成本地起的一个 OpenAI 兼容端点，
 * 凡是"在进程边界上"的事实就都变成可断言的 —— 请求路径、鉴权头、
 * 重试次数、超时、错误映射、密钥脱敏。剩下真正依赖真模型的只有一件事：
 * <b>向量的语义质量</b>（同义不同词能不能靠近），那本来就不是客户端代码的职责。
 */
@DisplayName("真向量模型客户端：请求形状 / 归一化 / 维度校验 / 重试与脱敏")
class HttpEmbeddingModelTest {

    private FakeOpenAiServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    private static RemoteModelOptions options(String baseUrl, int dimension, Duration timeout, int attempts) {
        return new RemoteModelOptions(baseUrl, "sk-test-0123456789abcdef", "gpt-4o-mini",
                "text-embedding-3-small", dimension, timeout, attempts);
    }

    @Test
    @DisplayName("请求形状：POST /embeddings，带 Bearer 头，体里是模型名与原文")
    void sendsProtocolCorrectRequest() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(
                FakeOpenAiServer.embeddingResponse(new float[]{1f, 0f})));
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofSeconds(5), 1),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofSeconds(5), 1)));

        float[] vector = model.embed("夜班津贴每小时补贴多少元");

        assertThat(vector).hasSize(2);
        FakeOpenAiServer.Request request = server.lastRequest();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/embeddings");
        assertThat(request.header("Authorization")).isEqualTo("Bearer sk-test-0123456789abcdef");
        assertThat(request.header("Content-Type")).contains("application/json");
        assertThat(request.body()).contains("\"model\":\"text-embedding-3-small\"");
        // 中文经 JSON 编码再解码必须原样回来。这一条是"序列化用 Jackson 而不是拼字符串"的验收。
        assertThat(request.body()).contains("夜班津贴每小时补贴多少元");
    }

    @Test
    @DisplayName("归一化：对端返回非单位长度向量时，出口必须是单位长度")
    void normalizesWhateverTheProviderReturns() {
        // [3,4] 是模长 5 的经典向量：归一化后必须是 [0.6, 0.8]。
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(
                FakeOpenAiServer.embeddingResponse(new float[]{3f, 4f})));
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofSeconds(5), 1),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofSeconds(5), 1)));

        float[] vector = model.embed("任意文本");

        assertThat(vector[0]).isCloseTo(0.6f, org.assertj.core.data.Offset.offset(1e-5f));
        assertThat(vector[1]).isCloseTo(0.8f, org.assertj.core.data.Offset.offset(1e-5f));
        assertThat(com.agenthub.core.rag.EmbeddingModel.cosine(vector, vector))
                .as("自余弦必须为 1 —— 它是'已归一化'的定义")
                .isCloseTo(1d, org.assertj.core.data.Offset.offset(1e-5d));
    }

    @Test
    @DisplayName("维度不符必须立刻失败，且消息里点出是配置项的问题")
    void dimensionMismatchFailsFastAndLoudly() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(
                FakeOpenAiServer.embeddingResponse(new float[]{1f, 0f, 0f})));
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofSeconds(5), 1),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofSeconds(5), 1)));

        assertThatThrownBy(() -> model.embed("任意文本"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("返回 3 维")
                .hasMessageContaining("声明 2 维")
                .hasMessageContaining("embedding-dimension");
    }

    @Test
    @DisplayName("响应里没有 data 数组：给出能定位的错误，而不是 NullPointerException")
    void malformedResponseIsReportedReadably() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok("{\"object\":\"list\"}"));
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofSeconds(5), 1),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofSeconds(5), 1)));

        assertThatThrownBy(() -> model.embed("任意文本"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("data 数组");
    }

    @Test
    @DisplayName("空文本不发请求：返回零向量，请求计数为 0")
    void blankTextDoesNotHitTheNetwork() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(
                FakeOpenAiServer.embeddingResponse(new float[]{1f, 0f})));
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofSeconds(5), 1),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofSeconds(5), 1)));

        float[] vector = model.embed("   ");

        assertThat(vector).containsExactly(0f, 0f);
        assertThat(server.requestCount())
                .as("空白文本不该产生一次计费的远端调用")
                .isZero();
    }

    @Test
    @DisplayName("401 不重试：请求只发一次 —— 重试不会把配置错误变成成功")
    void unauthorizedIsNotRetried() {
        AtomicInteger hits = new AtomicInteger();
        server = new FakeOpenAiServer(req -> {
            hits.incrementAndGet();
            return FakeOpenAiServer.Reply.status(401, "{\"error\":{\"message\":\"invalid api key\"}}");
        });
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofSeconds(5), 3),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofSeconds(5), 3)));

        assertThatThrownBy(() -> model.embed("任意文本"))
                .isInstanceOf(HttpModelTransport.Failure.class)
                .hasMessageContaining("status=401");
        assertThat(hits.get()).isEqualTo(1);
        assertThat(server.requestCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("500 会按 max-attempts 重发；耗尽后抛出，请求次数等于配置值")
    void serverErrorIsRetriedUntilAttemptsExhausted() {
        server = new FakeOpenAiServer(
                req -> FakeOpenAiServer.Reply.status(500, "{\"error\":\"upstream boom\"}"));
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofSeconds(5), 3),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofSeconds(5), 3)));

        assertThatThrownBy(() -> model.embed("任意文本"))
                .isInstanceOf(HttpModelTransport.Failure.class);
        assertThat(server.requestCount())
                .as("5xx 属于'对端自己有问题'，应当重发到次数用完")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("500 之后成功：第一次失败、第二次成功，调用方拿到正常结果")
    void transientServerErrorRecovers() {
        AtomicInteger hits = new AtomicInteger();
        server = new FakeOpenAiServer(req -> hits.incrementAndGet() == 1
                ? FakeOpenAiServer.Reply.status(503, "{\"error\":\"try later\"}")
                : FakeOpenAiServer.Reply.ok(FakeOpenAiServer.embeddingResponse(new float[]{1f, 0f})));
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofSeconds(5), 3),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofSeconds(5), 3)));

        float[] vector = model.embed("任意文本");

        assertThat(vector).hasSize(2);
        assertThat(server.requestCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("429 也重试：限流属于'再试一次可能就好了'")
    void rateLimitIsRetried() {
        AtomicInteger hits = new AtomicInteger();
        server = new FakeOpenAiServer(req -> hits.incrementAndGet() == 1
                ? FakeOpenAiServer.Reply.status(429, "{\"error\":\"rate limited\"}")
                : FakeOpenAiServer.Reply.ok(FakeOpenAiServer.embeddingResponse(new float[]{1f, 0f})));
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofSeconds(5), 2),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofSeconds(5), 2)));

        assertThat(model.embed("任意文本")).hasSize(2);
        assertThat(server.requestCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("超时会抛出，且请求次数受 max-attempts 约束")
    void timeoutIsRaisedNotSwallowed() {
        server = new FakeOpenAiServer(
                req -> new FakeOpenAiServer.Reply(200, "{}", 2_000));
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofMillis(300), 1),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofMillis(300), 1)));

        assertThatThrownBy(() -> model.embed("任意文本"))
                .isInstanceOf(HttpModelTransport.Failure.class)
                .hasMessageContaining("读超时");
        assertThat(server.requestCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("密钥脱敏：对端把 Key 回显在错误体里，异常消息里也不能出现它")
    void apiKeyNeverLeaksIntoErrorText() {
        String key = "sk-test-0123456789abcdef";
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.status(400,
                "{\"error\":{\"message\":\"bad request\",\"received_key\":\"" + key + "\"}}"));
        HttpEmbeddingModel model = new HttpEmbeddingModel(
                options(server.baseUrl(), 2, Duration.ofSeconds(5), 1),
                new HttpModelTransport(options(server.baseUrl(), 2, Duration.ofSeconds(5), 1)));

        assertThatThrownBy(() -> model.embed("任意文本"))
                .isInstanceOf(HttpModelTransport.Failure.class)
                .hasMessageContaining("***")
                .hasMessageNotContaining(key);
    }

    @Test
    @DisplayName("无 Key 时不下发 Authorization 头（本机部署的兼容端点不需要它）")
    void noAuthorizationHeaderWhenKeyAbsent() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(
                FakeOpenAiServer.embeddingResponse(new float[]{1f, 0f})));
        RemoteModelOptions keyless = new RemoteModelOptions(server.baseUrl(), "", "gpt-4o-mini",
                "local-embed", 2, Duration.ofSeconds(5), 1);
        HttpEmbeddingModel model = new HttpEmbeddingModel(keyless, new HttpModelTransport(keyless));

        model.embed("任意文本");

        assertThat(server.lastRequest().header("Authorization")).isNull();
    }

    @Test
    @DisplayName("自述里不含密钥明文，只说明'已配置'")
    void optionsDescribeDoesNotLeakKey() {
        RemoteModelOptions options = options("http://127.0.0.1:9", 2, Duration.ofSeconds(5), 1);
        assertThat(options.describe())
                .contains("key=已配置(len=24)")
                .doesNotContain("sk-test-0123456789abcdef");
    }
}
