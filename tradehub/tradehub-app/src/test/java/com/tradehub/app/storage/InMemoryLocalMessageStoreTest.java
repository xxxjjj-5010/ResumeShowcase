package com.tradehub.app.storage;

import com.tradehub.app.tx.InMemoryUnitOfWork;
import com.tradehub.domain.mq.DelayLevel;
import com.tradehub.domain.mq.LocalMessage;
import com.tradehub.domain.mq.LocalMessageState;
import com.tradehub.domain.mq.LocalMessageStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("InMemoryLocalMessageStore：本地消息表的内存契约")
class InMemoryLocalMessageStoreTest {

    private static final String TOPIC = "ORDER_TIMEOUT";
    private static final Instant T0 = Instant.parse("2026-09-28T00:00:00Z");

    private InMemoryLocalMessageStore store;

    @BeforeEach
    void setUp() {
        store = new InMemoryLocalMessageStore(Clock.fixed(T0, ZoneOffset.UTC));
    }

    private static LocalMessage init(String messageId, String bizKey, Instant at) {
        return LocalMessage.initial(messageId, TOPIC, bizKey, "body-" + bizKey,
                DelayLevel.MINUTES_30, 5, at);
    }

    private static LocalMessage immediate(String messageId, String bizKey, Instant at) {
        return LocalMessage.initial(messageId, TOPIC, bizKey, "body-" + bizKey,
                LocalMessage.NO_DELAY, 5, at);
    }

    @Nested
    @DisplayName("入队幂等：同 (topic, bizKey) 只可能有一条")
    class IdempotentEnqueue {

        @Test
        @DisplayName("重复入队返回既有记录，绝不覆盖（覆盖等于把已投出的记录打回待投递）")
        void sameBusinessKeyReturnsExistingWithoutOverwrite() {
            LocalMessage first = store.enqueue(init("msg-1", "SO-1", T0));
            LocalMessage second = store.enqueue(LocalMessage.initial("msg-2", TOPIC, "SO-1",
                    "another-body", DelayLevel.MINUTES_30, 5, T0.plusSeconds(30)));

            assertThat(second).isSameAs(first);
            assertThat(store.size()).isEqualTo(1);
            assertThat(store.find("msg-2")).isEmpty();
            assertThat(store.findByBizKey(TOPIC, "SO-1")).contains(first);
            assertThat(store.findByBizKey(TOPIC, "SO-1").orElseThrow().body()).isEqualTo("body-SO-1");
        }

        @Test
        @DisplayName("同一 id 重复入队也走幂等（业务键先命中，不是 PK 冲突）")
        void repeatedSameIdIsIdempotentNotConflict() {
            LocalMessage first = store.enqueue(init("msg-1", "SO-1", T0));
            assertThat(store.enqueue(init("msg-1", "SO-1", T0))).isSameAs(first);
            assertThat(store.size()).isEqualTo(1);
        }

        @Test
        @DisplayName("不同业务键各占一条")
        void differentBusinessKeysCoexist() {
            store.enqueue(init("msg-1", "SO-1", T0));
            store.enqueue(init("msg-2", "SO-2", T0));
            assertThat(store.size()).isEqualTo(2);
        }

        @Test
        @DisplayName("同一 id 换业务键 → 拒绝（等价于真库的 PK 冲突，不能静默变成两条）")
        void sameIdWithDifferentBusinessKeyIsRejected() {
            store.enqueue(init("msg-1", "SO-1", T0));
            assertThatThrownBy(() -> store.enqueue(init("msg-1", "SO-2", T0)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("消息 ID 已存在");
        }

        @Test
        @DisplayName("对象本身不可变：改不了已经入表的记录")
        void readsAreImmutable() {
            LocalMessage stored = store.enqueue(init("msg-1", "SO-1", T0));
            LocalMessage read = store.find("msg-1").orElseThrow();
            assertThat(read).isSameAs(stored);
            assertThat(read.body()).isEqualTo("body-SO-1");
        }
    }

    @Nested
    @DisplayName("选取判据：到期 + 未到终点 + 还有预算")
    class Selection {

        @Test
        @DisplayName("到期即被选中")
        void dueMessageIsSelected() {
            store.enqueue(init("msg-1", "SO-1", T0));
            assertThat(store.selectDue(T0, 10)).extracting(LocalMessage::messageId)
                    .containsExactly("msg-1");
        }

        @Test
        @DisplayName("退避未到期的不被提前捞出")
        void notYetDueIsSkipped() {
            LocalMessage pending = store.enqueue(init("msg-1", "SO-1", T0))
                    .deliveryRejected(T0, T0.plusSeconds(5), "broker 未受理");
            store.advance("msg-1", LocalMessageState.INIT, pending);

            assertThat(store.selectDue(T0.plusSeconds(4), 10)).isEmpty();
            assertThat(store.selectDue(T0.plusSeconds(5), 10)).hasSize(1);
        }

        @Test
        @DisplayName("已到终点的一律不再选中（CONFIRMED 与 FAILED 都是）")
        void terminalRecordsAreNeverSelected() {
            store.enqueue(init("msg-done", "SO-DONE", T0));
            store.advance("msg-done", LocalMessageState.INIT,
                    store.find("msg-done").orElseThrow().acceptedByBroker(T0, T0));

            store.enqueue(immediate("msg-dead", "SO-DEAD", T0));
            store.advance("msg-dead", LocalMessageState.INIT,
                    store.find("msg-dead").orElseThrow().deliveryFailed(T0, "不可重试"));

            assertThat(store.selectDue(T0.plusSeconds(3600), 10)).isEmpty();
        }

        @Test
        @DisplayName("预算已空却还活着：不选中（防御性判据，宁可让它躺着等人发现）")
        void recordWithoutBudgetIsNotSelected() {
            store.enqueue(new LocalMessage("msg-stall", TOPIC, "SO-STALL", "body",
                    LocalMessage.NO_DELAY, LocalMessageState.INIT, 5, 5, T0, null, T0, T0));
            assertThat(store.selectDue(T0.plusSeconds(3600), 10)).isEmpty();
            assertThat(store.size()).isEqualTo(1);
        }

        @Test
        @DisplayName("按到期时刻升序，同刻按 messageId 兜底（顺序必须可复盘）")
        void orderedByDueThenId() {
            store.enqueue(init("msg-c", "SO-C", T0.plusSeconds(3)));
            store.enqueue(init("msg-a", "SO-A", T0.plusSeconds(1)));
            store.enqueue(init("msg-b", "SO-B", T0.plusSeconds(1)));
            assertThat(store.selectDue(T0.plusSeconds(10), 10)).extracting(LocalMessage::messageId)
                    .containsExactly("msg-a", "msg-b", "msg-c");
        }

        @Test
        @DisplayName("limit 限制单批规模（一次扫描必须有界）")
        void limitBoundsTheBatch() {
            store.enqueue(init("msg-a", "SO-A", T0));
            store.enqueue(init("msg-b", "SO-B", T0));
            store.enqueue(init("msg-c", "SO-C", T0));
            assertThat(store.selectDue(T0, 2)).extracting(LocalMessage::messageId)
                    .containsExactly("msg-a", "msg-b");
        }

        @Test
        @DisplayName("limit < 1 被拒（空转与「真的没有到期消息」在日志上无法分辨）")
        void rejectsNonPositiveLimit() {
            assertThatThrownBy(() -> store.selectDue(T0, 0))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("limit");
        }
    }

    @Nested
    @DisplayName("CAS 推进：读与写之间的窗口必须由期望状态兜住")
    class CompareAndSet {

        @Test
        @DisplayName("期望状态匹配 → 写入成功")
        void matchingExpectationWrites() {
            store.enqueue(init("msg-1", "SO-1", T0));
            LocalMessage next = store.find("msg-1").orElseThrow().acceptedByBroker(T0, T0);
            assertThat(store.advance("msg-1", LocalMessageState.INIT, next)).isTrue();
            assertThat(store.find("msg-1").orElseThrow().state()).isEqualTo(LocalMessageState.CONFIRMED);
        }

        @Test
        @DisplayName("期望状态不匹配 → 不写、返回 false、内容一个字节不变")
        void staleExpectationIsRefused() {
            store.enqueue(immediate("msg-1", "SO-1", T0));
            LocalMessage before = store.find("msg-1").orElseThrow();
            LocalMessage next = before.acceptedByBroker(T0, T0.plusSeconds(30));

            // 用 SENT 去匹配一个还是 INIT 的记录：模拟"两个中继只有一个该赢"
            assertThat(store.advance("msg-1", LocalMessageState.SENT, next)).isFalse();
            assertThat(store.find("msg-1").orElseThrow()).isSameAs(before);
            assertThat(store.find("msg-1").orElseThrow().state()).isEqualTo(LocalMessageState.INIT);
        }

        @Test
        @DisplayName("记录不存在 → false（不是异常：这是并发的正常结局）")
        void missingRecordYieldsFalse() {
            assertThat(store.advance("nobody", LocalMessageState.INIT, init("nobody", "SO-X", T0))).isFalse();
        }

        @Test
        @DisplayName("写入版本与目标记录不是同一条 → 拒绝（这是一个编程错误，必须炸）")
        void mismatchedMessageIdIsProgramError() {
            store.enqueue(init("msg-1", "SO-1", T0));
            assertThatThrownBy(() -> store.advance("msg-1", LocalMessageState.INIT, init("msg-2", "SO-2", T0)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不是同一条");
        }

        @Test
        @DisplayName("终态冻结：CONFIRMED 上的任何推进都返回 false，且记录原样不动")
        void terminalRecordIsFrozen() {
            store.enqueue(init("msg-1", "SO-1", T0));
            store.advance("msg-1", LocalMessageState.INIT,
                    store.find("msg-1").orElseThrow().acceptedByBroker(T0, T0));
            LocalMessage confirmed = store.find("msg-1").orElseThrow();

            // 第一道闸门在领域对象上：它自己就拒绝降级，所以这里连"候选版本"都造不出来。
            assertThatThrownBy(() -> confirmed.deliveryRejected(T0, T0, "假装失败"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("终态不可降级");

            // 第二道闸门在存储层：手工构造一个被外部改写过的版本（等价于有人直接改库），
            // 存储层也必须拒绝写入，而不是让终态被覆盖。
            LocalMessage tampered = new LocalMessage("msg-1", TOPIC, "SO-1", "body-SO-1",
                    DelayLevel.MINUTES_30, LocalMessageState.INIT, 0, 5, T0, null, T0, T0);
            assertThat(store.advance("msg-1", LocalMessageState.CONFIRMED, tampered)).isFalse();
            assertThat(store.find("msg-1").orElseThrow()).isSameAs(confirmed);
            assertThat(store.find("msg-1").orElseThrow().state()).isEqualTo(LocalMessageState.CONFIRMED);
        }
    }

    @Nested
    @DisplayName("消费端确认")
    class Confirmation {

        @Test
        @DisplayName("SENT 上确认成功，时间戳取注入的时钟（不碰墙钟）")
        void confirmsSentUsingInjectedClock() {
            store.enqueue(immediate("msg-1", "SO-1", T0.minusSeconds(100)));
            store.advance("msg-1", LocalMessageState.INIT,
                    store.find("msg-1").orElseThrow().acceptedByBroker(T0.minusSeconds(60), T0.plusSeconds(60)));

            assertThat(store.confirm(TOPIC, "SO-1")).isTrue();
            LocalMessage after = store.find("msg-1").orElseThrow();
            assertThat(after.state()).isEqualTo(LocalMessageState.CONFIRMED);
            assertThat(after.updatedAt()).isEqualTo(T0);
        }

        @Test
        @DisplayName("重复确认幂等返回 true")
        void repeatedConfirmationIsIdempotent() {
            store.enqueue(immediate("msg-1", "SO-1", T0));
            store.advance("msg-1", LocalMessageState.INIT,
                    store.find("msg-1").orElseThrow().acceptedByBroker(T0, T0.plusSeconds(30)));
            assertThat(store.confirm(TOPIC, "SO-1")).isTrue();
            assertThat(store.confirm(TOPIC, "SO-1")).isTrue();
        }

        @Test
        @DisplayName("INIT 上确认返回 false（还没投出去，谁也不可能确认它）")
        void confirmingInitReturnsFalse() {
            store.enqueue(immediate("msg-1", "SO-1", T0));
            assertThat(store.confirm(TOPIC, "SO-1")).isFalse();
            assertThat(store.find("msg-1").orElseThrow().state()).isEqualTo(LocalMessageState.INIT);
        }

        @Test
        @DisplayName("FAILED 上确认返回 false（判死的记录不悄悄改活）")
        void confirmingFailedReturnsFalse() {
            store.enqueue(immediate("msg-1", "SO-1", T0));
            store.advance("msg-1", LocalMessageState.INIT,
                    store.find("msg-1").orElseThrow().deliveryFailed(T0, "不可重试"));
            assertThat(store.confirm(TOPIC, "SO-1")).isFalse();
        }

        @Test
        @DisplayName("记录不存在返回 false")
        void confirmingUnknownReturnsFalse() {
            assertThat(store.confirm(TOPIC, "SO-NOBODY")).isFalse();
        }
    }

    @Nested
    @DisplayName("存量统计（告警看的就是这里）")
    class Counts {

        @Test
        @DisplayName("空表：四个状态都是 0，而不是缺键")
        void emptyTableCountsZeroForEveryState() {
            assertThat(store.countByState())
                    .containsEntry(LocalMessageState.INIT, 0L)
                    .containsEntry(LocalMessageState.SENT, 0L)
                    .containsEntry(LocalMessageState.CONFIRMED, 0L)
                    .containsEntry(LocalMessageState.FAILED, 0L);
        }

        @Test
        @DisplayName("混合状态下各归各的桶")
        void countsLandInTheRightBuckets() {
            store.enqueue(init("msg-init", "SO-1", T0));

            store.enqueue(immediate("msg-sent", "SO-2", T0));
            store.advance("msg-sent", LocalMessageState.INIT,
                    store.find("msg-sent").orElseThrow().acceptedByBroker(T0, T0.plusSeconds(30)));

            store.enqueue(init("msg-confirmed", "SO-3", T0));
            store.advance("msg-confirmed", LocalMessageState.INIT,
                    store.find("msg-confirmed").orElseThrow().acceptedByBroker(T0, T0));

            store.enqueue(immediate("msg-failed", "SO-4", T0));
            store.advance("msg-failed", LocalMessageState.INIT,
                    store.find("msg-failed").orElseThrow().deliveryFailed(T0, "不可重试"));

            assertThat(store.countByState())
                    .containsEntry(LocalMessageState.INIT, 1L)
                    .containsEntry(LocalMessageState.SENT, 1L)
                    .containsEntry(LocalMessageState.CONFIRMED, 1L)
                    .containsEntry(LocalMessageState.FAILED, 1L);
            assertThat(store.countOf(LocalMessageState.FAILED)).isEqualTo(1L);
        }

        @Test
        @DisplayName("快照按入表时刻排序，便于排障时按时间线复盘")
        void snapshotIsOrderedByCreation() {
            store.enqueue(init("msg-late", "SO-L", T0.plusSeconds(10)));
            store.enqueue(init("msg-early", "SO-E", T0));
            assertThat(store.snapshot()).extracting(LocalMessage::messageId)
                    .containsExactly("msg-early", "msg-late");
        }

        @Test
        @DisplayName("业务键拼接用不可见分隔符，避免 (a:b, c) 与 (a, b:c) 撞键")
        void businessKeySeparatorCannotCollide() {
            assertThat(LocalMessageStore.businessKey("a:b", "c"))
                    .isNotEqualTo(LocalMessageStore.businessKey("a", "b:c"));

            store.enqueue(LocalMessage.initial("msg-1", "a:b", "c", "body", 0, 5, T0));
            store.enqueue(LocalMessage.initial("msg-2", "a", "b:c", "body", 0, 5, T0));
            assertThat(store.size()).isEqualTo(2);
            assertThat(store.selectDue(T0, 10)).hasSize(2);
        }
    }

    @Nested
    @DisplayName("未实现真事务：这一点必须能被外界读到")
    class Honesty {

        @Test
        @DisplayName("内存表不假装支持回滚：它只是几个 Map，回滚撤不掉已发生的写入")
        void inMemoryStoreDoesNotPretendToBeTransactional() {
            InMemoryUnitOfWork unitOfWork = new InMemoryUnitOfWork();
            assertThat(unitOfWork.atomic()).isFalse();
            assertThat(unitOfWork.describe()).contains("透传");

            assertThatThrownBy(() -> unitOfWork.inTransaction(() -> {
                store.enqueue(init("msg-1", "SO-1", T0));
                throw new IllegalStateException("业务炸了");
            })).isInstanceOf(IllegalStateException.class);

            // 关键断言：「回滚」之后记录还在。这不是 bug，是这份实现的公开语义。
            assertThat(store.size()).isEqualTo(1);
            assertThat(unitOfWork.stats().rollbackAttempts()).isEqualTo(1);
        }

        @Test
        @DisplayName("正常路径下事务计数与结果一致")
        void unitOfWorkCountsBothOutcomes() {
            InMemoryUnitOfWork unitOfWork = new InMemoryUnitOfWork();
            assertThat(unitOfWork.inTransaction(() -> "ok")).isEqualTo("ok");
            unitOfWork.runInTransaction(() -> store.enqueue(init("msg-1", "SO-1", T0)));
            assertThat(unitOfWork.stats()).isEqualTo(new InMemoryUnitOfWork.Stats(2, 2, 0));
        }
    }

    @Nested
    @DisplayName("接口契约：selectDue 返回的是不可变列表")
    class Immutability {

        @Test
        @DisplayName("返回的列表不可被修改（改它等于绕过 CAS 直接改库）")
        void returnedListIsUnmodifiable() {
            store.enqueue(init("msg-1", "SO-1", T0));
            List<LocalMessage> due = store.selectDue(T0, 10);
            assertThatThrownBy(() -> due.add(init("msg-9", "SO-9", T0)))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }
}
