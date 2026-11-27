package com.tradehub.app.stock;

import com.tradehub.app.config.StockSeedProperties;
import com.tradehub.domain.stock.StockGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import java.util.Map;

/**
 * 启动期把库存种子灌进闸门（预热）。
 *
 * <h2>为什么预热的数据源是<b>配置</b>而不是数据库</h2>
 * 因为存储层播种用的就是同一份 {@link StockSeedProperties}：内存装配在
 * {@code TradeOrderConfiguration#stockRepository} 里按它写入，JDBC 装配在
 * {@code TradeStorageConfiguration} 里按它写入。两边同源，所以"配置里写的就是库里有的"。
 *
 * <p>反过来（启动时去数据库列举一遍库存）需要一个"列出全部 SKU"的能力，
 * 而 {@code StockRepository} 这个端口<b>刻意没有</b>那个方法（见其类注释：
 * 端口是业务契约，不是存储能力清单）。为了一次预热把端口撑大，是把一次性需求
 * 变成永久契约 —— 这正是端口设计里最常见的一种腐蚀。
 *
 * <h2>为什么用 {@link ApplicationReadyEvent} 而不是 {@code @PostConstruct}</h2>
 * 预热必须发生在<b>存储层完成播种之后</b>。{@code @PostConstruct} 只保证"本 Bean 的依赖注入完了"，
 * 不保证"另一个 Bean 的 @Bean 方法已经跑完"—— 而本工程的播种恰好写在 {@code @Bean} 方法体里。
 * {@code ApplicationReadyEvent} 是"容器已经全部就绪"这个唯一可信的时点。
 *
 * <h2>为什么用 {@code warm}（不覆盖）而不是 {@code align}（覆盖）</h2>
 * Redis 里的影子可能已经跟着当天几百单走到了 {@code reserved=37}，
 * 而种子配置永远是 {@code reserved=0}。启动时覆盖，等于每次发版都凭空还回 37 件库存。
 * 详见 {@link StockGate#warm} 的注释。
 *
 * <h2>已知边界（必须写下来，否则会被当成 bug）</h2>
 * 若 {@code tradehub.storage.enabled=true} 且库里的库存已被真实订单消耗过，
 * 而 Redis 是被清空后重新预热的，那么影子会按种子值（{@code reserved=0}）偏乐观。
 * 后果不是超卖 —— 数据库行锁会把多放行的请求全部挡回来，闸门随即
 * {@code undoReserve} 自愈 —— 而是<b>这一小段时间里闸门白放行了几单</b>。
 * 判定方法是看自检端点上 {@code gate.bypassed} 与 {@code gate.errors} 是否异常增长。
 */
public class StockGateWarmer {

    private static final Logger log = LoggerFactory.getLogger(StockGateWarmer.class);

    private final StockGate stockGate;
    private final StockSeedProperties seedProperties;

    public StockGateWarmer(StockGate stockGate, StockSeedProperties seedProperties) {
        this.stockGate = stockGate;
        this.seedProperties = seedProperties == null ? new StockSeedProperties(Map.of()) : seedProperties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        if (!stockGate.active()) {
            // 闸门没开（默认形态）：一行日志都不该多打，否则每个日志阅读者都会以为它在工作。
            return;
        }
        Map<String, Integer> seed = seedProperties.seed();
        if (seed.isEmpty()) {
            log.warn("库存闸门已启用但没有任何库存种子（tradehub.stock.seed）—— "
                    + "闸门将全程旁路，下单由数据库行锁兜底");
            return;
        }

        int written = 0;
        for (Map.Entry<String, Integer> entry : seed.entrySet()) {
            // reserved 从 0 开始：种子描述的是"这批货刚上架"的状态。
            // 已在 Redis 里的 SKU 不会被覆盖（见 warm 的语义）。
            if (stockGate.warm(entry.getKey(), entry.getValue(), 0)) {
                written++;
            }
        }
        log.info("库存闸门预热完成：新写入 {} 个 SKU（种子共 {} 个，其余已存在未覆盖）",
                written, seed.size());
    }
}
