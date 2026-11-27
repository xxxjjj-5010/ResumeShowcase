package com.agenthub.app.chat;

import com.agenthub.app.cache.CacheProperties;
import com.agenthub.app.cache.ChatAnswerCache;
import com.agenthub.app.cache.InMemorySemanticCache;
import com.agenthub.core.react.AgentRequest;
import com.agenthub.core.react.AgentRun;
import com.agenthub.core.react.ProgressListener;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("对话门面：缓存命中必须真的省掉一次模型运行")
class ChatFacadeTest {

    private static final double THRESHOLD = 0.85d;

    /**
     * 用假的 {@link ChatService} 数调用次数。
     *
     * <p>继承而不是 mock 框架：{@code ChatService} 的构造器只是赋值，
     * 传 null 就能建出一个"只用来被覆写"的实例。少引一个 mock 库，
     * 而这里真正要断言的东西（"模型被调用了几次"）本来就是一个计数器就能表达的。
     */
    private static final class CountingChatService extends ChatService {

        private final AtomicInteger calls = new AtomicInteger();
        private volatile AgentRun.TerminationReason reason = AgentRun.TerminationReason.FINAL_ANSWER;

        CountingChatService() {
            // 构造器只是赋值，传 null 就能建出一个"只用来被覆写"的实例。
            // 第 6 个参数（会话记忆）在这里用不到 —— 本测试关心的是缓存，
            // 而 run 被整个覆写掉了，记忆永远不会被触发。
            super(null, null, null, null, null, null);
        }

        @Override
        public AgentRun run(AgentRequest request, ProgressListener listener) {
            int n = calls.incrementAndGet();
            return new AgentRun(request.sessionId(), request.tenantId(), "第 " + n + " 次运行的答案",
                    List.of(), 1, reason, false, 7L);
        }
    }

    private static ChatFacade facadeOf(CountingChatService service) {
        CacheProperties properties = new CacheProperties(true, THRESHOLD, 128, Duration.ofHours(24), "v1");
        return new ChatFacade(service, new ChatAnswerCache(new InMemorySemanticCache(properties), properties));
    }

    private static AgentRequest request(String tenantId, String question) {
        return new AgentRequest("s-" + tenantId, tenantId, "u1", question);
    }

    @Test
    @DisplayName("首次提问：未命中，走模型，并把答案写进缓存")
    void firstTimeGoesToTheModel() {
        CountingChatService service = new CountingChatService();
        ChatFacade facade = facadeOf(service);

        ChatFacade.Outcome outcome = facade.run(request("tenant-a", "年假上限是多少天？"), ProgressListener.NOOP);

        assertThat(outcome.cacheHit()).isFalse();
        assertThat(outcome.similarity()).isZero();
        assertThat(outcome.run().answer()).isEqualTo("第 1 次运行的答案");
        assertThat(service.calls).hasValue(1);
    }

    @Test
    @DisplayName("同一句话再问：命中缓存，模型调用次数不增加")
    void secondTimeSkipsTheModel() {
        CountingChatService service = new CountingChatService();
        ChatFacade facade = facadeOf(service);
        AgentRequest request = request("tenant-a", "年假上限是多少天？");

        facade.run(request, ProgressListener.NOOP);
        ChatFacade.Outcome second = facade.run(request, ProgressListener.NOOP);

        assertThat(second.cacheHit()).isTrue();
        assertThat(second.run().answer()).as("缓存必须逐字返回原答案").isEqualTo("第 1 次运行的答案");
        assertThat(second.run().rounds()).as("命中缓存没有模型推理轮次").isZero();
        assertThat(second.run().steps()).as("命中缓存没有工具调用").isEmpty();
        assertThat(second.run().reason()).isEqualTo(AgentRun.TerminationReason.FINAL_ANSWER);
        assertThat(second.similarity()).isGreaterThanOrEqualTo(THRESHOLD);
        assertThat(service.calls).as("命中缓存后不该再调用模型").hasValue(1);
    }

    @Test
    @DisplayName("失败的运行不进缓存：第二次仍然走模型")
    void failedRunsAreNotCached() {
        CountingChatService service = new CountingChatService();
        service.reason = AgentRun.TerminationReason.MODEL_ERROR;
        ChatFacade facade = facadeOf(service);
        AgentRequest request = request("tenant-a", "年假上限是多少天？");

        facade.run(request, ProgressListener.NOOP);
        ChatFacade.Outcome second = facade.run(request, ProgressListener.NOOP);

        assertThat(second.cacheHit())
                .as("把一次模型故障的降级回答缓存下来，会让偶发故障变成持续故障")
                .isFalse();
        assertThat(service.calls).hasValue(2);
    }

    @Test
    @DisplayName("换租户问同一句话：不命中（缓存键含租户）")
    void otherTenantDoesNotHit() {
        CountingChatService service = new CountingChatService();
        ChatFacade facade = facadeOf(service);

        facade.run(request("tenant-a", "出差住宿费标准是多少？"), ProgressListener.NOOP);
        ChatFacade.Outcome other = facade.run(request("tenant-b", "出差住宿费标准是多少？"), ProgressListener.NOOP);

        assertThat(other.cacheHit()).isFalse();
        assertThat(service.calls).hasValue(2);
    }

    @Test
    @DisplayName("命中时不推送任何进度事件 —— 没有过程就不该编一个")
    void cacheHitEmitsNoProgressEvents() {
        CountingChatService service = new CountingChatService();
        ChatFacade facade = facadeOf(service);
        AgentRequest request = request("tenant-a", "年假上限是多少天？");
        facade.run(request, ProgressListener.NOOP);

        AtomicInteger events = new AtomicInteger();
        ProgressListener counting = new ProgressListener() {
            @Override
            public void onRoundStart(int round) {
                events.incrementAndGet();
            }

            @Override
            public void onStep(com.agenthub.core.react.StepRecord step) {
                events.incrementAndGet();
            }
        };
        facade.run(request, counting);

        assertThat(events).hasValue(0);
    }
}
