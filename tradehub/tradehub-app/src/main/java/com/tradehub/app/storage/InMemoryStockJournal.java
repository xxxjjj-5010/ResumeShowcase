package com.tradehub.app.storage;

import com.tradehub.domain.ledger.StockJournal;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 库存流水的内存实现（默认装配）。
 *
 * <h2>为什么用 {@link CopyOnWriteArrayList} 而不是 {@code ArrayList}</h2>
 * 流水是<b>只增不改</b>的（端口上没有 update / delete），这正是 copy-on-write 最合适的形态：
 * 写少读多、且读者要看到一个稳定的快照。用 {@code ArrayList} 加 {@code synchronized}
 * 也能跑，但那样对账任务（它要把整本流水抄进快照）会与下单线程抢锁，
 * 而流水只增这件事本来就允许"读到一个稍旧的、但内部完全一致的列表"。
 *
 * <h2>按订单建索引是必要的，不是优化</h2>
 * {@code findByOrder} 会在"逐笔对账"里被每个订单调用一次 —— 若每次都全表扫，
 * 对账的复杂度就是 O(订单 × 流水)，订单量一上来它自己就成了一个性能问题。
 * 更重要的是：索引让"某个订单一条流水都没有"这件事可以 O(1) 地回答，
 * 而它正是 {@code ORDER_STOCK_JOURNAL_MISMATCH} 最常见的形态。
 */
public class InMemoryStockJournal implements StockJournal {

    /** 全部流水（追加顺序即发生顺序）。 */
    private final List<Entry> all = new CopyOnWriteArrayList<>();

    /** 订单号 → 该订单的流水（同样是追加写）。 */
    private final Map<String, CopyOnWriteArrayList<Entry>> byOrder = new ConcurrentHashMap<>();

    @Override
    public void append(Entry entry) {
        if (entry == null) {
            throw new IllegalArgumentException("entry must not be null");
        }
        // 先入总账、再入索引。顺序不能反：索引里有而总账里没有，会让"逐笔对得上、
        // 全局对不上"这种最难查的不一致出现在内存实现里 —— 而它本该只在崩溃时出现。
        all.add(entry);
        byOrder.computeIfAbsent(entry.orderId(), key -> new CopyOnWriteArrayList<>()).add(entry);
    }

    @Override
    public List<Entry> findByOrder(String orderId) {
        CopyOnWriteArrayList<Entry> entries = byOrder.get(orderId);
        if (entries == null) {
            return List.of();
        }
        // 按发生时刻排序（同刻用"预扣在前"兜底）：对账要的是"这一单先后发生了什么"，
        // 而不是"内存里的插入顺序"。真 PG 上靠 ORDER BY at 得到同一件事。
        List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(Entry::at).thenComparing(e -> e.kind().ordinal()));
        return List.copyOf(sorted);
    }

    /** 全量快照（按发生时刻排序），仅供对账取数与观测接口使用。 */
    public List<Entry> snapshot() {
        List<Entry> sorted = new ArrayList<>(all);
        sorted.sort(Comparator.comparing(Entry::at).thenComparing(Entry::orderId).thenComparing(e -> e.kind().ordinal()));
        return List.copyOf(sorted);
    }

    public int size() {
        return all.size();
    }
}
