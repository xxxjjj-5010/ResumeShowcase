package com.tradehub.domain.promo;

import java.util.Optional;

/**
 * 优惠占用仓储（窄端口）。
 *
 * <p>只有"写进去"和"按订单号读出来"两个方法 —— 与
 * {@link com.tradehub.domain.order.OrderRepository} 保持同一个尺度。
 * 占用记录是<b>一单一存</b>（主键就是订单号），所以不需要列表查询、不需要条件筛选：
 * 超时关单只有一个问题要问它 ——"这一单占了多少、还在占着吗"。
 *
 * <h2>为什么 {@code find} 返回 {@code Optional} 而不是"没有就返回 0 元"</h2>
 * "查不到占用"有两层完全不同的含义，必须让调用方能分辨：
 * <ul>
 *   <li>这一单<b>本来就没用券</b>（正常，什么都不用做）；</li>
 *   <li>这一单用了券，但占用记录<b>丢了</b>（异常，要么是写占用失败，
 *       要么是存储出问题）—— 意味着存在一笔"还回去的钱"找不到账。</li>
 * </ul>
 * 如果这里用 {@code amountCents == 0} 来表达"查不到"，这两种情况就都变成"0 元"，
 * 第二种会被永久吞掉。而它恰恰是对账（#25-6）需要捞出来的那一类。
 */
public interface CouponHoldRepository {

    /** 写入/更新占用记录（整快照写，与 {@code StockRepository#save} 同一语义）。 */
    void save(CouponHold hold);

    /** 按订单号读取占用记录。 */
    Optional<CouponHold> find(String orderId);
}
