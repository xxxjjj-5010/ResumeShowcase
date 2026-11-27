package com.tradehub.app.web;

import com.tradehub.app.order.OrderLifecycleService;
import com.tradehub.app.order.OrderTransactionExecutor;
import com.tradehub.common.api.R;
import com.tradehub.domain.stock.StockGate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 库存闸门与订单生命周期的自检端点。
 *
 * <h2>为什么单独开一个端点，而不是塞进 {@code /api/trade/diagnostics}</h2>
 * 那个端点的职责是"这次部署的配置与装配对不对"，它读的是<b>装配形态</b>
 * （用的是哪个仓储、有没有 broker、扫描器开没开）。而这里回答的是
 * <b>运行期的计数</b>：闸门挡下了多少请求、有多少次旁路、订单事件成功了几次。
 *
 * <p>两者混在一起的实际后果是：{@code diagnostics} 的响应体会随着业务量变化，
 * 于是它不能再被当成"配置快照"来比对（压测前后各打一次、diff 一下就变了）。
 * 分开之后，前者可以在任意时刻被 diff，后者专门用来看趋势。
 *
 * <h2>{@code active=false} 时的读法</h2>
 * 所有计数都是 0，而 {@code bypassed} 也是 0 —— 这不是"闸门在挡但没挡住"，
 * 而是"闸门根本没参与"（默认装配就是这样）。所以 {@code active} 必须与计数一起返回：
 * 只报一个 {@code rejected=0}，看的人会以为闸门工作正常且没有超卖请求。
 */
@RestController
@RequestMapping("/api/stock-gate")
public class StockGateController {

    private final StockGate stockGate;
    private final OrderTransactionExecutor transactionExecutor;
    private final OrderLifecycleService lifecycleService;

    public StockGateController(StockGate stockGate,
                               OrderTransactionExecutor transactionExecutor,
                               OrderLifecycleService lifecycleService) {
        this.stockGate = stockGate;
        this.transactionExecutor = transactionExecutor;
        this.lifecycleService = lifecycleService;
    }

    @GetMapping("/stats")
    public R<GateView> stats() {
        StockGate.Stats gate = stockGate.stats();
        return R.ok(new GateView(stockGate.active(),
                gate.admitted(), gate.rejected(), gate.bypassed(),
                gate.released(), gate.committed(), gate.errors(), gate.rejectRatio(),
                // 执行器侧的计数与闸门侧的 rejected 语义相同、来源不同：
                // 前者是"本地事务执行器决定回滚"的次数，后者是"Lua 脚本返回拒绝"的次数。
                // 正常情况下两者相等；不等就说明闸门放行了、数据库拒了（影子偏乐观）。
                transactionExecutor.gateRejected(),
                lifecycleService.stats()));
    }

    /**
     * @param active       闸门是否真的在工作
     * @param admitted     放行次数
     * @param rejected     拒绝次数
     * @param bypassed     旁路次数（Redis 不可用 / 未预热）
     * @param released     业务归还次数
     * @param committed    预扣转实扣次数
     * @param errors       闸门内部故障次数（不为 0 说明 Redis 侧有问题，但下单没受影响）
     * @param rejectRatio  拒绝占比（0..1）
     * @param executorRejected 执行器侧因闸门拒绝而回滚的次数（应与 {@code rejected} 相等）
     * @param lifecycle    订单生命周期统计（支付/取消/发货/确认收货各自的结局计数）
     */
    public record GateView(boolean active, long admitted, long rejected, long bypassed,
                           long released, long committed, long errors, double rejectRatio,
                           long executorRejected, OrderLifecycleService.Stats lifecycle) {
    }
}
