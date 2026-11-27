package com.agenthub.app.cache;

import com.agenthub.core.react.AgentRun;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("缓存用例层：准入规则 / scope / 故障降级")
class ChatAnswerCacheTest {

    private static final double THRESHOLD = 0.85d;

    private static CacheProperties props(boolean enabled) {
        return new CacheProperties(enabled, THRESHOLD, 128, Duration.ofHours(24), "v9");
    }

    private static AgentRun run(String answer, AgentRun.TerminationReason reason) {
        return new AgentRun("s1", "tenant-a", answer, List.of(), 1, reason, false, 3L);
    }

    @Nested
    @DisplayName("准入规则")
    class Admission {

        @Test
        @DisplayName("正常结束且有答案：可以缓存")
        void successfulRunIsAdmissible() {
            ChatAnswerCache cache = new ChatAnswerCache(new RecordingCache(), props(true));
            assertThat(cache.admissible(run("上限 15 天。", AgentRun.TerminationReason.FINAL_ANSWER))).isTrue();
        }

        @Test
        @DisplayName("模型报错：不缓存 —— 否则一次超时会变成持续故障")
        void modelErrorIsNotAdmissible() {
            ChatAnswerCache cache = new ChatAnswerCache(new RecordingCache(), props(true));
            assertThat(cache.admissible(run("抱歉，服务暂时不可用。", AgentRun.TerminationReason.MODEL_ERROR)))
                    .as("把降级话术缓存下来，之后所有问同一句话的人都会拿到它，且在 TTL 前不会自愈")
                    .isFalse();
        }

        @Test
        @DisplayName("达到轮数上限或死循环熔断：不缓存")
        void abnormalTerminationIsNotAdmissible() {
            ChatAnswerCache cache = new ChatAnswerCache(new RecordingCache(), props(true));
            assertThat(cache.admissible(run("还在思考…", AgentRun.TerminationReason.MAX_ROUNDS))).isFalse();
            assertThat(cache.admissible(run("卡住了", AgentRun.TerminationReason.LOOP_DETECTED))).isFalse();
            assertThat(cache.admissible(run("超时了", AgentRun.TerminationReason.DEADLINE))).isFalse();
        }

        @Test
        @DisplayName("没有答案：不缓存")
        void blankAnswerIsNotAdmissible() {
            ChatAnswerCache cache = new ChatAnswerCache(new RecordingCache(), props(true));
            assertThat(cache.admissible(run(null, AgentRun.TerminationReason.FINAL_ANSWER))).isFalse();
            assertThat(cache.admissible(run("   ", AgentRun.TerminationReason.FINAL_ANSWER))).isFalse();
        }

        @Test
        @DisplayName("答案过长（多半是工具原始输出或异常堆栈）：不缓存")
        void oversizedAnswerIsNotAdmissible() {
            ChatAnswerCache cache = new ChatAnswerCache(new RecordingCache(), props(true));
            String huge = "x".repeat(ChatAnswerCache.MAX_CACHEABLE_ANSWER_CHARS + 1);
            assertThat(cache.admissible(run(huge, AgentRun.TerminationReason.FINAL_ANSWER))).isFalse();
        }

        @Test
        @DisplayName("拒答答案可以缓存 —— 它同样是高频重复问法")
        void refusalAnswerIsAdmissible() {
            ChatAnswerCache cache = new ChatAnswerCache(new RecordingCache(), props(true));
            assertThat(cache.admissible(run("知识库中没有找到相关依据，无法给出有依据的回答。",
                    AgentRun.TerminationReason.FINAL_ANSWER)))
                    .as("语料更新靠 corpusVersion 换 scope 失效，不靠「不缓存拒答」兜底")
                    .isTrue();
        }

        @Test
        @DisplayName("写入时按规则拒绝的，不会调用存储层")
        void rejectedRunsNeverReachTheStore() {
            RecordingCache store = new RecordingCache();
            ChatAnswerCache cache = new ChatAnswerCache(store, props(true));

            assertThat(cache.store("tenant-a", "年假上限是多少天？",
                    run("boom", AgentRun.TerminationReason.MODEL_ERROR))).isFalse();
            assertThat(store.storedAnswer).isNull();
        }
    }

    @Nested
    @DisplayName("scope")
    class Scope {

        @Test
        @DisplayName("scope = 租户 + 语料版本，版本变化即整体失效")
        void scopeCarriesCorpusVersion() {
            ChatAnswerCache cache = new ChatAnswerCache(new RecordingCache(), props(true));
            assertThat(cache.scopeOf("tenant-a")).isEqualTo("tenant-a@v9");
        }

        @Test
        @DisplayName("同租户不同用户共享缓存 —— 这是设计决定，不是疏忽")
        void cacheIsSharedWithinTenant() {
            RecordingCache store = new RecordingCache();
            ChatAnswerCache cache = new ChatAnswerCache(store, props(true));

            cache.store("tenant-a", "年假上限是多少天？", run("上限 15 天。", AgentRun.TerminationReason.FINAL_ANSWER));

            // 参数里没有 userId，所以两个用户天然共享同一个 scope。
            // 这条断言的作用是"把设计决定钉住"：一旦编排层开始用用户级数据，
            // 必须来这里把它改成包含 userId，而不是让它悄悄泄漏。
            assertThat(store.storedScope).isEqualTo("tenant-a@v9");
        }
    }

    @Nested
    @DisplayName("故障降级")
    class Degradation {

        @Test
        @DisplayName("缓存层抛异常时：查询降级为未命中、写入返回 false，异常不得外传")
        void cacheFailuresAreSwallowed() {
            ChatAnswerCache cache = new ChatAnswerCache(new ExplodingCache(), props(true));

            assertThat(cache.lookup("tenant-a", "年假上限是多少天？")).isEmpty();
            assertThat(cache.store("tenant-a", "年假上限是多少天？",
                    run("上限 15 天。", AgentRun.TerminationReason.FINAL_ANSWER))).isFalse();
        }

        @Test
        @DisplayName("总开关关闭时：连查询都不发起")
        void disabledCacheNeverTouchesTheStore() {
            RecordingCache store = new RecordingCache();
            ChatAnswerCache cache = new ChatAnswerCache(store, props(false));

            assertThat(cache.lookup("tenant-a", "年假上限是多少天？")).isEmpty();
            assertThat(cache.store("tenant-a", "年假上限是多少天？",
                    run("上限 15 天。", AgentRun.TerminationReason.FINAL_ANSWER))).isFalse();
            assertThat(store.lookups).isZero();
            assertThat(store.storedAnswer).isNull();
        }

        @Test
        @DisplayName("空白入参不触发任何存储调用")
        void blankInputsAreIgnoredEarly() {
            RecordingCache store = new RecordingCache();
            ChatAnswerCache cache = new ChatAnswerCache(store, props(true));

            assertThat(cache.lookup("", "年假上限是多少天？")).isEmpty();
            assertThat(cache.lookup("tenant-a", "  ")).isEmpty();
            assertThat(cache.store("tenant-a", "",
                    run("上限 15 天。", AgentRun.TerminationReason.FINAL_ANSWER))).isFalse();
            assertThat(store.lookups).isZero();
            assertThat(store.storedAnswer).isNull();
        }
    }

    // ------------------------------------------------------------------

    /** 只记录调用，不做判定。用来观察用例层把什么交给了存储层。 */
    private static final class RecordingCache implements SemanticCache {

        String storedScope;
        QuestionSignature storedSignature;
        String storedAnswer;
        long lookups;

        @Override
        public Optional<Hit> lookup(String scope, QuestionSignature signature) {
            lookups++;
            return Optional.empty();
        }

        @Override
        public void store(String scope, QuestionSignature signature, String answer) {
            this.storedScope = scope;
            this.storedSignature = signature;
            this.storedAnswer = answer;
        }

        @Override
        public Stats stats() {
            return new Stats(lookups, 0, 0, 0, 0, 0, 0);
        }

        @Override
        public void clear() {
            storedScope = null;
            storedSignature = null;
            storedAnswer = null;
        }
    }

    /** 两个方法都抛。用来验证"缓存坏了只是变慢，不是变错"。 */
    private static final class ExplodingCache implements SemanticCache {

        @Override
        public Optional<Hit> lookup(String scope, QuestionSignature signature) {
            throw new IllegalStateException("模拟存储不可用");
        }

        @Override
        public void store(String scope, QuestionSignature signature, String answer) {
            throw new IllegalStateException("模拟存储不可用");
        }

        @Override
        public Stats stats() {
            throw new IllegalStateException("模拟存储不可用");
        }

        @Override
        public void clear() {
            throw new IllegalStateException("模拟存储不可用");
        }
    }
}
