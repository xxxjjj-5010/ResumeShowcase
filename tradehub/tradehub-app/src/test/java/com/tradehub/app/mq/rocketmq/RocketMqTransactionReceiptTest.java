package com.tradehub.app.mq.rocketmq;

import com.tradehub.app.mq.inprocess.InProcessMessageBus;
import com.tradehub.domain.mq.LocalTransactionExecutor;
import com.tradehub.domain.mq.SendReceipt;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.client.producer.TransactionSendResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真 MQ 发布器把 {@link TransactionSendResult} 翻译成 {@link SendReceipt} 的契约测试。
 *
 * <h2>为什么这个类必须存在（它守卫的是一次真实缺陷）</h2>
 * 2026-09-28 的压测（并发 64 抢 1 件库存）抓到：库存已售罄，下单接口却回
 * <pre>
 * {"code":0,"accepted":true,"messageId":"7F00...","success":true,
 *  "detail":"事务消息已投递，本地事务=ROLLBACK_MESSAGE"}
 * </pre>
 * 也就是说——<b>本地事务回滚了，接口却告诉用户"下单成功"</b>，而那一单在库里一个字节都没有。
 * 根因是把两个不同的问题当成了一个：{@code sendStatus}（半消息有没有被 broker 收下）
 * 与 {@code localTransactionState}（本地事务裁决成什么）。
 * {@code SEND_OK + ROLLBACK_MESSAGE} 是完全正常的组合。
 *
 * <h2>为什么原有测试没抓到，以及这个类怎么补上</h2>
 * 缺陷只在<b>真 MQ 适配器</b>里，而执行器与编排逻辑的测试全部跑在替身
 * {@link InProcessMessageBus} 上 —— 那个替身是直接拿领域裁决去拼回执的
 * （{@code COMMIT -> accepted} / {@code ROLLBACK -> rejected}），所以它天然是对的。
 * 换句话说：<b>替身比真实现更诚实，契约在替换实现的那一刻才被打破。</b>
 *
 * <p>所以这里不只断言真适配器自己的行为，还断言 <b>两个实现给出完全相同的回执</b>
 * —— 把那句"它们应当一致"从注释变成一条会失败的断言。
 *
 * <p>能这样测，是因为判定被抽成了纯函数 {@link RocketMqMessagePublisher#receiptOf}：
 * 构造 {@link TransactionSendResult} 只需要 setter，不需要真 broker
 * （而 {@code producer} 是构造器里 new 出来的，注入不了替身）。
 *
 * <p>端到端的那一半（真 broker + 真 PG 下确实不再谎报成功）由压测报告承载，
 * 单测只负责把这条判定钉死。
 */
class RocketMqTransactionReceiptTest {

    /** 构造一个 broker 客户端的应答。{@code SendResult} 与 {@code TransactionSendResult} 都有无参构造器。 */
    private static TransactionSendResult answer(SendStatus sendStatus, LocalTransactionState txState) {
        TransactionSendResult r = new TransactionSendResult();
        r.setSendStatus(sendStatus);
        r.setMsgId("7F00000182C41A6C5A9E8E2D682F05E1");
        r.setLocalTransactionState(txState);
        return r;
    }

    // ------------------------------------------------------------------
    // 缺陷本身
    // ------------------------------------------------------------------

    @Test
    @DisplayName("本地事务回滚：绝不能因为 sendStatus=SEND_OK 就报成功（缺陷回归守卫）")
    void rollbackIsNeverAccepted() {
        SendReceipt receipt = RocketMqMessagePublisher.receiptOf(
                answer(SendStatus.SEND_OK, LocalTransactionState.ROLLBACK_MESSAGE));

        assertThat(receipt.accepted())
                .as("半消息送达后又被显式丢弃，订单不存在。"
                        + "这里若为 true，用户会看到 code=0『success』，而库里没有订单 —— 就是那次压测抓到的缺陷")
                .isFalse();
        assertThat(receipt.messageId())
                .as("失败回执不带 messageId：上层据此判定『要去本地事务日志里找原因』"
                        + "（OrderPlacementService 正是这么用的）")
                .isNull();
    }

    @Test
    @DisplayName("本地事务回滚压过任何传输状态：即使半消息没被确认收下，理由也要说回滚")
    void rollbackOutranksTransportStatus() {
        SendReceipt receipt = RocketMqMessagePublisher.receiptOf(
                answer(SendStatus.FLUSH_DISK_TIMEOUT, LocalTransactionState.ROLLBACK_MESSAGE));

        assertThat(receipt.accepted()).isFalse();
        assertThat(receipt.detail())
                .as("本地事务回滚是更强的结论：订单确定不存在，理由应当是这个而不是刷盘超时，"
                        + "否则排障方向会被引到存储层")
                .contains("已回滚");
    }

    // ------------------------------------------------------------------
    // 另外三支
    // ------------------------------------------------------------------

    @Test
    @DisplayName("本地事务提交且半消息被确认收下：成功，并保留 messageId 供排障")
    void committedAndSentIsAccepted() {
        SendReceipt receipt = RocketMqMessagePublisher.receiptOf(
                answer(SendStatus.SEND_OK, LocalTransactionState.COMMIT_MESSAGE));

        assertThat(receipt.accepted()).isTrue();
        assertThat(receipt.messageId()).isEqualTo("7F00000182C41A6C5A9E8E2D682F05E1");
        assertThat(receipt.detail()).contains("本地事务已提交");
    }

    @Test
    @DisplayName("半消息没被确认收下（刷盘/同步副本超时）：判失败交给补偿重投，不宣称成功")
    void notConfirmedIsRejected() {
        for (SendStatus status : new SendStatus[]{
                SendStatus.FLUSH_DISK_TIMEOUT, SendStatus.FLUSH_SLAVE_TIMEOUT, SendStatus.SLAVE_NOT_AVAILABLE}) {
            SendReceipt receipt = RocketMqMessagePublisher.receiptOf(
                    answer(status, LocalTransactionState.COMMIT_MESSAGE));

            assertThat(receipt.accepted())
                    .as("%s：broker 没确认收下就不能算成功（宁可重投，重复由消费方幂等兜住）", status)
                    .isFalse();
            assertThat(receipt.detail()).contains(status.name());
        }
    }

    @Test
    @DisplayName("本地事务状态未知（UNKNOW）：半消息既没投递也没丢弃，保持『等回查』语义")
    void unknownStaysPending() {
        SendReceipt receipt = RocketMqMessagePublisher.receiptOf(
                answer(SendStatus.SEND_OK, LocalTransactionState.UNKNOW));

        assertThat(receipt.accepted())
                .as("未知不是失败：真 broker 会在 transactionCheckInterval 后回查裁决。"
                        + "这与进程内总线替身的 UNKNOWN 分支是同一语义，必须保持一致")
                .isTrue();
        assertThat(receipt.detail()).contains("回查");    }

    // ------------------------------------------------------------------
    // 与替身的契约一致性（防止"两个实现各自演化"）
    // ------------------------------------------------------------------

    /**
     * 替身与真实现在同一输入下必须给出同样的回执。
     *
     * <p>替身拿的是领域裁决（{@code COMMIT}/{@code ROLLBACK}），真实现拿的是 broker 客户端
     * 对同一次裁决的副本（{@code COMMIT_MESSAGE}/{@code ROLLBACK_MESSAGE}），
     * 所以两者本就该一一对应。这条断言的价值在于：它会在任何一侧单独改动时立刻变红 ——
     * 而这次缺陷恰恰发生在"替身对了、真实现错了"却没有任何断言覆盖的空白处。
     */
    @Test
    @DisplayName("与进程内总线替身逐字段一致：同样的裁决必须给出同样的回执")
    void matchesInProcessBusForTheSameVerdict() {
        assertSameReceipt("COMMIT",
                com.tradehub.domain.mq.LocalTransactionState.COMMIT,
                answer(SendStatus.SEND_OK, LocalTransactionState.COMMIT_MESSAGE));

        assertSameReceipt("ROLLBACK",
                com.tradehub.domain.mq.LocalTransactionState.ROLLBACK,
                answer(SendStatus.SEND_OK, LocalTransactionState.ROLLBACK_MESSAGE));

        assertSameReceipt("UNKNOWN",
                com.tradehub.domain.mq.LocalTransactionState.UNKNOWN,
                answer(SendStatus.SEND_OK, LocalTransactionState.UNKNOW));
    }

    private static void assertSameReceipt(String verdict,
                                          com.tradehub.domain.mq.LocalTransactionState stubVerdict,
                                          TransactionSendResult brokerAnswer) {
        InProcessMessageBus bus = new InProcessMessageBus(stubExecutor(stubVerdict), 3, 20L, 3);
        try {
            SendReceipt fromStub = bus.sendInTransaction("T", "KEY", "{}", new Object());
            SendReceipt fromReal = RocketMqMessagePublisher.receiptOf(brokerAnswer);

            assertThat(fromReal.accepted())
                    .as("%s：真实现与替身对『是否成功』的判断必须一致（本次缺陷正是两者不一致）", verdict)
                    .isEqualTo(fromStub.accepted());
            assertThat(fromReal.detail())
                    .as("%s：连文案也保持一致，『两个实现给出同一个回执』才是一个可断言的事实，"
                            + "而不是一份需要靠人记住的约定", verdict)
                    .isEqualTo(fromStub.detail());
        } finally {
            bus.destroy();
        }
    }

    /** 恒定返回某个裁决的本地事务执行器替身。 */
    private static LocalTransactionExecutor stubExecutor(com.tradehub.domain.mq.LocalTransactionState verdict) {
        return new LocalTransactionExecutor() {
            @Override
            public com.tradehub.domain.mq.LocalTransactionState execute(Object arg) {
                return verdict;
            }

            @Override
            public com.tradehub.domain.mq.LocalTransactionState check(String bizKey) {
                return verdict;
            }
        };
    }
}
