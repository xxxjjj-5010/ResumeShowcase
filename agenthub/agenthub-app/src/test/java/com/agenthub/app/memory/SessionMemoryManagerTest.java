package com.agenthub.app.memory;

import com.agenthub.core.memory.ConversationMemory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("会话记忆管理器：记录 / 取用 / 隔离 / 降级")
class SessionMemoryManagerTest {

    private static MemoryProperties props(boolean enabled) {
        return new MemoryProperties(enabled, Duration.ofDays(7), 360,
                ConversationMemory.Options.defaults());
    }

    private static SessionMemoryManager manager(MemoryStore store) {
        return new SessionMemoryManager(store, props(true), new ExtractiveSummarizer(360));
    }

    private static SessionMemoryManager manager(MemoryStore store, boolean enabled) {
        return new SessionMemoryManager(store, props(enabled), new ExtractiveSummarizer(360));
    }

    @Nested
    @DisplayName("记录与取用")
    class RecordAndRead {

        @Test
        @DisplayName("记一轮之后，同一会话的下一问能拿到历史")
        void historyBecomesVisibleOnTheNextQuestion() {
            SessionMemoryManager manager = manager(new InMemoryMemoryStore(Duration.ofDays(7)));

            manager.record("tenant-a", "s1", "年假上限是多少天？", "上限 15 天。");
            String context = manager.contextFor("tenant-a", "s1", "那出差住宿呢？");

            assertThat(context).contains("年假上限是多少天？").contains("上限 15 天。");
        }

        @Test
        @DisplayName("新会话的历史为空 —— 空串而不是 null，让调用方不必判空")
        void newSessionHasEmptyContext() {
            SessionMemoryManager manager = manager(new InMemoryMemoryStore(Duration.ofDays(7)));

            assertThat(manager.contextFor("tenant-a", "从未出现过", "年假上限是多少天？")).isEmpty();
        }

        @Test
        @DisplayName("没有答案的那一轮只记用户轮，不留一条空白记录")
        void answerlessTurnRecordsUserOnly() {
            SessionMemoryManager manager = manager(new InMemoryMemoryStore(Duration.ofDays(7)));

            manager.record("tenant-a", "s1", "年假上限是多少天？", null);
            manager.record("tenant-a", "s1", "那出差呢？", "   ");
            String context = manager.contextFor("tenant-a", "s1", "继续问");

            assertThat(context).contains("年假上限是多少天？").contains("那出差呢？");
            assertThat(context).as("助手轮不该出现").doesNotContain("助手");
        }

        @Test
        @DisplayName("会话之间互不影响")
        void sessionsAreIndependent() {
            SessionMemoryManager manager = manager(new InMemoryMemoryStore(Duration.ofDays(7)));

            manager.record("tenant-a", "s1", "只在 s1 里问过的问题", "答案");
            String other = manager.contextFor("tenant-a", "s2", "另一个会话");

            assertThat(other).isEmpty();
        }

        @Test
        @DisplayName("不同租户的同名会话互不影响 —— 会话 ID 是客户端可以指定的")
        void tenantsAreIsolatedEvenWithTheSameSessionId() {
            SessionMemoryManager manager = manager(new InMemoryMemoryStore(Duration.ofDays(7)));

            manager.record("tenant-a", "s1", "tenant-a 的私有问题", "答案");

            assertThat(manager.contextFor("tenant-b", "s1", "同一个会话 ID"))
                    .as("会话 ID 由客户端传入，两个租户撞上同一个 ID 完全可能；"
                            + "键里漏掉租户维度就是跨租户读到别人的对话历史")
                    .isEmpty();
        }

        @Test
        @DisplayName("缺租户时归入 anonymous，既不拒绝也不会与具名租户混淆")
        void missingTenantFallsBackToAnonymous() {
            SessionMemoryManager manager = manager(new InMemoryMemoryStore(Duration.ofDays(7)));

            manager.record(null, "s1", "匿名租户的问题", "答案");

            assertThat(manager.contextFor(null, "s1", "继续")).contains("匿名租户的问题");
            assertThat(manager.contextFor("tenant-a", "s1", "继续"))
                    .as("anonymous 不能与任何具名租户共享记忆")
                    .isEmpty();
        }

        @Test
        @DisplayName("会话 ID 缺失时什么都不做")
        void blankSessionIdIsIgnored() {
            InMemoryMemoryStore store = new InMemoryMemoryStore(Duration.ofDays(7));
            SessionMemoryManager manager = manager(store);

            manager.record("tenant-a", null, "问题", "答案");
            manager.record("tenant-a", "  ", "问题", "答案");

            assertThat(store.size()).isZero();
            assertThat(manager.contextFor("tenant-a", null, "问题")).isEmpty();
        }

        @Test
        @DisplayName("forget 之后历史清空")
        void forgetClearsHistory() {
            SessionMemoryManager manager = manager(new InMemoryMemoryStore(Duration.ofDays(7)));
            manager.record("tenant-a", "s1", "年假上限是多少天？", "上限 15 天。");

            manager.forget("tenant-a", "s1");

            assertThat(manager.contextFor("tenant-a", "s1", "继续")).isEmpty();
        }
    }

    @Nested
    @DisplayName("降级")
    class Degradation {

        @Test
        @DisplayName("存储写入失败：record 不抛异常，只是这一轮没被记住")
        void saveFailureIsSwallowed() {
            SessionMemoryManager manager = manager(new ExplodingStore());

            manager.record("tenant-a", "s1", "年假上限是多少天？", "上限 15 天。");
        }

        @Test
        @DisplayName("存储读取失败：取上下文退化为空串，而不是把异常抛给编排层")
        void loadFailureDegradesToEmptyContext() {
            SessionMemoryManager manager = manager(new ExplodingStore());

            assertThat(manager.contextFor("tenant-a", "s1", "年假上限是多少天？")).isEmpty();
        }

        @Test
        @DisplayName("forget 失败也不抛")
        void deleteFailureIsSwallowed() {
            SessionMemoryManager manager = manager(new ExplodingStore());

            manager.forget("tenant-a", "s1");
        }

        @Test
        @DisplayName("总开关关闭时完全不碰存储")
        void disabledNeverTouchesStore() {
            AtomicLong touches = new AtomicLong();
            MemoryStore counting = new RecordingStore(touches);
            SessionMemoryManager manager = manager(counting, false);

            manager.record("tenant-a", "s1", "年假上限是多少天？", "上限 15 天。");

            assertThat(manager.contextFor("tenant-a", "s1", "继续")).isEmpty();
            assertThat(manager.enabled()).isFalse();
            // forget 是 void：这里断言的是"它没有抛异常"，而关闭状态下它也不该碰存储。
            manager.forget("tenant-a", "s1");
            assertThat(touches).as("关闭状态下连读取都不该发起").hasValue(0);
        }
    }

    // ------------------------------------------------------------------

    /** 每个方法都抛。用来验证"记忆坏了只是记性差，不是不能用"。 */
    private static final class ExplodingStore implements MemoryStore {

        @Override
        public Optional<ConversationMemory.State> load(String sessionKey) {
            throw new IllegalStateException("模拟存储不可用");
        }

        @Override
        public void save(String sessionKey, ConversationMemory.State state) {
            throw new IllegalStateException("模拟存储不可用");
        }

        @Override
        public void delete(String sessionKey) {
            throw new IllegalStateException("模拟存储不可用");
        }
    }

    /** 只记触碰次数的空实现。 */
    private static final class RecordingStore implements MemoryStore {

        private final AtomicLong touches;

        RecordingStore(AtomicLong touches) {
            this.touches = touches;
        }

        @Override
        public Optional<ConversationMemory.State> load(String sessionKey) {
            touches.incrementAndGet();
            return Optional.empty();
        }

        @Override
        public void save(String sessionKey, ConversationMemory.State state) {
            touches.incrementAndGet();
        }

        @Override
        public void delete(String sessionKey) {
            touches.incrementAndGet();
        }
    }
}
