package com.agenthub.app.ai;

import com.agenthub.core.react.AgentRequest;
import com.agenthub.core.react.ModelContext;
import com.agenthub.core.react.ModelDecision;
import com.agenthub.core.tool.ToolDescriptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 真对话模型的线级取证。
 *
 * <h2>重点验的是"端口契约"有没有被遵守</h2>
 * {@code AgentModelClient} 的注释里写了两条硬约定：不吞异常、解析失败也抛。
 * 这两条看起来像"实现细节"，实际上是编排层<b>能否正确归因</b>的前提 ——
 * 违反了它们的结果不是报错，而是把"我们解析不了模型的输出"误诊成
 * "模型不说话了"（{@code MODEL_STALLED}），于是一整类问题会指向错误的方向。
 * 所以它们必须有断言守住，而不是靠注释。
 */
@DisplayName("真对话模型客户端：请求形状 / 决策解析 / 失败契约")
class HttpAgentModelClientTest {

    private FakeOpenAiServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    private HttpAgentModelClient client(int attempts) {
        RemoteModelOptions options = new RemoteModelOptions(server.baseUrl(), "sk-test-0123456789abcdef",
                "gpt-4o-mini", "text-embedding-3-small", 8, Duration.ofSeconds(5), attempts);
        return new HttpAgentModelClient(options, new HttpModelTransport(options));
    }

    private static ModelContext context() {
        return new ModelContext(1,
                new AgentRequest("s-1", "tenant-a", "u-1", "夜班津贴每小时补贴多少元？"),
                List.of(new ToolDescriptor("kb-local", "kb.search", "检索企业知识库",
                        "{\"type\":\"object\"}", ToolDescriptor.ToolSource.LOCAL, 3000L, 100)),
                List.of(),
                "",
                List.of());
    }

    @Test
    @DisplayName("请求形状：POST /chat/completions，temperature=0，prompt 来自 ModelContext.render()")
    void sendsProtocolCorrectRequest() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(
                FakeOpenAiServer.chatResponse("{\"thought\":\"直接回答\",\"toolCalls\":[],\"finalAnswer\":\"你好\"}")));

        client(1).decide(context());

        FakeOpenAiServer.Request request = server.lastRequest();
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/chat/completions");
        assertThat(request.header("Authorization")).isEqualTo("Bearer sk-test-0123456789abcdef");
        assertThat(request.body())
                .contains("\"model\":\"gpt-4o-mini\"")
                .contains("\"temperature\":0")
                .contains("\"role\":\"system\"")
                .contains("\"role\":\"user\"");
        // prompt 必须是 render() 的产物：工具清单与用户问题都要在里面。
        assertThat(request.body())
                .contains("kb.search")
                .contains("夜班津贴每小时补贴多少元？");
    }

    @Test
    @DisplayName("解析出完整决策：thought / toolCalls / finalAnswer")
    void parsesFullDecision() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(FakeOpenAiServer.chatResponse(
                "{\"thought\":\"需要查库\",\"toolCalls\":[{\"capability\":\"kb.search\","
                        + "\"argsJson\":\"{\\\"q\\\":\\\"夜班津贴\\\"}\",\"reason\":\"取事实依据\"}],"
                        + "\"finalAnswer\":null}")));

        ModelDecision decision = client(1).decide(context());

        assertThat(decision.thought()).isEqualTo("需要查库");
        assertThat(decision.hasAnswer()).isFalse();
        assertThat(decision.toolCalls()).hasSize(1);
        assertThat(decision.toolCalls().get(0).capability()).isEqualTo("kb.search");
        assertThat(decision.toolCalls().get(0).reason()).isEqualTo("取事实依据");
        assertThat(decision.toolCalls().get(0).fingerprint()).contains("kb.search");
    }

    @Test
    @DisplayName("裸 JSON 之外的 ```json 围栏要被剥掉")
    void stripsMarkdownFence() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(FakeOpenAiServer.chatResponse(
                "```json\n{\"thought\":\"t\",\"toolCalls\":[],\"finalAnswer\":\"答案\"}\n```")));

        ModelDecision decision = client(1).decide(context());

        assertThat(decision.finalAnswer()).isEqualTo("答案");
    }

    @Test
    @DisplayName("缺少 capability 的动作被丢弃并留证，同轮的 finalAnswer 仍然可用")
    void malformedToolCallIsDroppedWithoutKillingTheRound() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(FakeOpenAiServer.chatResponse(
                "{\"thought\":\"t\",\"toolCalls\":[{\"argsJson\":\"{}\"},"
                        + "{\"capability\":\"kb.search\",\"argsJson\":\"{}\"}],\"finalAnswer\":\"答案\"}")));

        ModelDecision decision = client(1).decide(context());

        assertThat(decision.toolCalls()).hasSize(1);
        assertThat(decision.finalAnswer()).isEqualTo("答案");
    }

    @Test
    @DisplayName("缺 argsJson 的动作补成 {} —— 与 ToolCall 的归一化口径一致")
    void missingArgsJsonBecomesEmptyObject() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(FakeOpenAiServer.chatResponse(
                "{\"thought\":\"t\",\"toolCalls\":[{\"capability\":\"kb.search\"}],\"finalAnswer\":null}")));

        ModelDecision decision = client(1).decide(context());

        assertThat(decision.toolCalls().get(0).argsJson()).isEqualTo("{}");
    }

    @Test
    @DisplayName("输出不是 JSON → 抛异常（不能返回空决策，那会被误诊为 MODEL_STALLED）")
    void unparseableOutputThrows() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(
                FakeOpenAiServer.chatResponse("我认为可以查一下知识库。")));

        assertThatThrownBy(() -> client(1).decide(context()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("不是合法 JSON");
    }

    @Test
    @DisplayName("finish_reason=length：明确说是被截断，而不是报一个笼统的解析失败")
    void truncatedOutputIsReportedAsTruncation() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(
                FakeOpenAiServer.chatResponse("{\"thought\":\"被截", "length")));

        assertThatThrownBy(() -> client(1).decide(context()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max_tokens");
    }

    @Test
    @DisplayName("content 为空 → 抛异常")
    void emptyContentThrows() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(
                FakeOpenAiServer.chatResponse("   ")));

        assertThatThrownBy(() -> client(1).decide(context()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("为空或非文本");
    }

    @Test
    @DisplayName("choices 为空数组 → 抛异常")
    void emptyChoicesThrows() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(
                "{\"id\":\"x\",\"choices\":[]}"));

        assertThatThrownBy(() -> client(1).decide(context()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("choices 数组");
    }

    @Test
    @DisplayName("连接层失败 → 抛 Failure（不吞异常，编排层据此记 MODEL_ERROR）")
    void transportFailurePropagates() {
        server = new FakeOpenAiServer(req -> new FakeOpenAiServer.Reply(200, "{}", 2_000));
        RemoteModelOptions options = new RemoteModelOptions(server.baseUrl(), "k",
                "gpt-4o-mini", "m", 8, Duration.ofMillis(250), 1);

        assertThatThrownBy(() -> new HttpAgentModelClient(options, new HttpModelTransport(options))
                .decide(context()))
                .isInstanceOf(HttpModelTransport.Failure.class);
    }

    @Test
    @DisplayName("含 thought 但不含任何动作与答案：原样返回，交给编排层判 MODEL_STALLED")
    void stalledDecisionIsReturnedAsIs() {
        server = new FakeOpenAiServer(req -> FakeOpenAiServer.Reply.ok(FakeOpenAiServer.chatResponse(
                "{\"thought\":\"我再想想\"}")));

        ModelDecision decision = client(1).decide(context());

        assertThat(decision.thought()).isEqualTo("我再想想");
        assertThat(decision.hasAction()).isFalse();
        assertThat(decision.hasAnswer()).isFalse();
    }

    @Test
    @DisplayName("500 之后成功：对话路径同样能恢复")
    void transientErrorRecovers() {
        AtomicInteger hits = new AtomicInteger();
        server = new FakeOpenAiServer(req -> hits.incrementAndGet() == 1
                ? FakeOpenAiServer.Reply.status(502, "{\"error\":\"bad gateway\"}")
                : FakeOpenAiServer.Reply.ok(FakeOpenAiServer.chatResponse(
                        "{\"thought\":\"t\",\"toolCalls\":[],\"finalAnswer\":\"答案\"}")));

        ModelDecision decision = client(2).decide(context());

        assertThat(decision.finalAnswer()).isEqualTo("答案");
        assertThat(server.requestCount()).isEqualTo(2);
    }
}
