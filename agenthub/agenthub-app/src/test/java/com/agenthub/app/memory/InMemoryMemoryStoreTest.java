package com.agenthub.app.memory;

import com.agenthub.core.memory.ConversationMemory;
import com.agenthub.core.memory.TokenEstimator;
import com.agenthub.core.memory.Turn;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("进程内会话记忆存储：TTL / 删除 / 入参校验")
class InMemoryMemoryStoreTest {

    private static final long START = 1_700_000_000_000L;
    private static final Duration TTL = Duration.ofDays(7);

    /** 可推进的时钟：验证 TTL 不需要 sleep，也不需要改系统时间。 */
    private final AtomicLong now = new AtomicLong(START);

    private InMemoryMemoryStore store() {
        return new InMemoryMemoryStore(TTL, now::get);
    }

    private static ConversationMemory.State state(String question) {
        Turn turn = Turn.of(Turn.Role.USER, question, START, TokenEstimator.defaults());
        return new ConversationMemory.State(null, java.util.List.of(turn), java.util.List.of(),
                java.util.List.of(), 0, 0);
    }

    @Test
    @DisplayName("存取往返：状态逐字一致")
    void roundTrip() {
        InMemoryMemoryStore store = store();
        store.save("tenant-a/s1", state("年假上限是多少天？"));

        Optional<ConversationMemory.State> loaded = store.load("tenant-a/s1");

        assertThat(loaded).isPresent();
        assertThat(loaded.get().window()).hasSize(1);
        assertThat(loaded.get().window().get(0).content()).isEqualTo("年假上限是多少天？");
    }

    @Test
    @DisplayName("TTL 到期后读不到，且条目被清掉")
    void expiredEntryIsNotServed() {
        InMemoryMemoryStore store = store();
        store.save("tenant-a/s1", state("年假上限是多少天？"));

        now.addAndGet(TTL.toMillis() + 1);

        assertThat(store.load("tenant-a/s1")).isEmpty();
        assertThat(store.size()).as("过期条目应当在读取时被清掉，否则内存无界").isZero();
    }

    @Test
    @DisplayName("TTL 边界：恰好未到期仍然可读")
    void justBeforeExpiryStillReadable() {
        InMemoryMemoryStore store = store();
        store.save("tenant-a/s1", state("年假上限是多少天？"));

        now.addAndGet(TTL.toMillis() - 1);

        assertThat(store.load("tenant-a/s1")).isPresent();
    }

    @Test
    @DisplayName("删除幂等")
    void deleteIsIdempotent() {
        InMemoryMemoryStore store = store();
        store.save("tenant-a/s1", state("年假上限是多少天？"));

        store.delete("tenant-a/s1");
        store.delete("tenant-a/s1");
        store.delete(null);

        assertThat(store.load("tenant-a/s1")).isEmpty();
    }

    @Test
    @DisplayName("空键：读返回空、写直接拒绝")
    void blankKeys() {
        InMemoryMemoryStore store = store();

        assertThat(store.load(null)).isEmpty();
        assertThat(store.load("  ")).isEmpty();
        assertThatThrownBy(() -> store.save("  ", state("x")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.save("tenant-a/s1", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("TTL 必须在构造期为正")
    void invalidTtlFailsFast() {
        assertThatThrownBy(() -> new InMemoryMemoryStore(Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new InMemoryMemoryStore(null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
