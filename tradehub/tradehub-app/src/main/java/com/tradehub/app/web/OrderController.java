package com.tradehub.app.web;

import com.tradehub.app.order.OrderLifecycleService;
import com.tradehub.app.order.OrderPlacementService;
import com.tradehub.app.order.PlaceOrderResult;
import com.tradehub.common.api.R;
import com.tradehub.common.exception.TradeErrorCode;
import com.tradehub.domain.order.OrderEvent;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderStateMachine;
import com.tradehub.domain.order.OrderStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Optional;

/**
 * 下单接口。
 *
 * <h2>为什么失败也返回 200</h2>
 * "库存不足"是一次<b>成功的请求处理</b>：系统正常运转、规则被正确执行、
 * 结论是"不能下单"。用 4xx 表达它会让网关、重试中间件、前端 SDK
 * 把一次业务结论当成传输故障 —— 而它们通常会重试，重试一千次结果还是库存不足。
 *
 * <p>所以这里遵循 {@link R} 的约定：HTTP 状态只表达"服务本身是否正常工作"，
 * 业务结论放在 {@code code} 里（A 段给用户看、B 段提示稍后重试）。
 * 只有参数校验失败、路由不存在这类"请求本身有问题"的情况才落到 4xx
 * （由 {@link GlobalExceptionHandler} 统一处理）。
 *
 * <h2>为什么不把 {@code accepted=false} 转成异常再统一处理</h2>
 * 因为下单的失败带着<b>与请求同样有价值的信息</b>（订单号、原因码、人类可读细节），
 * 把它们塞进异常的 message 里再解析出来，是把结构化数据扔掉又捡回来。
 */
@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderPlacementService orderPlacementService;

    /**
     * 生命周期用例（支付 / 取消 / 发货 / 确认收货）。
     *
     * <p>它在一个控制器里被用到，而不是新开一个 {@code PaymentController}：
     * 四条事件都作用在<b>同一个资源</b>（{@code /api/orders/{orderId}}）上，
     * 分开之后"这笔订单到底有哪些操作"就需要读两个类才能回答。
     * 而真正该分开的边界是"有没有钱进来"—— 那件事由 {@link OrderLifecycleService}
     * 内部的 {@code PAY_SUCCESS} 分支表达，藏在另一个 URL 前缀里并不会更安全。
     */
    private final OrderLifecycleService orderLifecycleService;

    public OrderController(OrderPlacementService orderPlacementService,
                           OrderLifecycleService orderLifecycleService) {
        this.orderPlacementService = orderPlacementService;
        this.orderLifecycleService = orderLifecycleService;
    }

    @PostMapping
    public R<PlaceOrderResult> place(@Valid @RequestBody PlaceOrderRequest request) {
        PlaceOrderResult result = orderPlacementService.place(
                request.userId(), request.skuId(), request.quantity(), request.amountCents());
        if (result.accepted()) {
            return R.ok(result);
        }
        return R.fail(result.errorCode(), result.detail());
    }

    @GetMapping("/{orderId}")
    public R<OrderRecord> get(@PathVariable String orderId) {
        Optional<OrderRecord> found = orderPlacementService.find(orderId);
        return found.map(R::ok)
                .orElseGet(() -> R.fail(TradeErrorCode.ORDER_NOT_FOUND, "orderId=" + orderId));
    }

    // ------------------------------------------------------------------
    // 状态推进：支付 / 取消 / 发货 / 确认收货
    //
    // 四个端点形状完全一致（无请求体、只有订单号），因为它们的差别只在"哪个事件"，
    // 而事件的全部语义都在 OrderStateMachine 的转移表里。让每个端点各自带一套参数，
    // 就等于把状态机的规则复制到四个地方 —— 将来加一个"部分退款"就会有人问
    // "金额要不要传"，而答案其实是"状态机不关心金额"。
    //
    // ⚠️ 四个都用 POST 而不是 PUT/PATCH：它们不是"把订单改成某个状态"，
    // 而是"申请发生某件事"。差别在于 —— PUT 语义下客户端得自己算出目标状态，
    // 那正好绕过了状态机这个唯一的裁决点。
    // ------------------------------------------------------------------

    /** 支付成功。会触发库存「预扣转实扣」。 */
    @PostMapping("/{orderId}/pay")
    public R<OrderLifecycleService.LifecycleReport> pay(@PathVariable String orderId) {
        return respond(orderLifecycleService.apply(orderId, OrderEvent.PAY_SUCCESS));
    }

    /** 用户主动取消。会归还预扣库存（若状态允许）。 */
    @PostMapping("/{orderId}/cancel")
    public R<OrderLifecycleService.LifecycleReport> cancel(@PathVariable String orderId) {
        return respond(orderLifecycleService.apply(orderId, OrderEvent.USER_CANCEL));
    }

    /** 发货。仅已支付可发。 */
    @PostMapping("/{orderId}/ship")
    public R<OrderLifecycleService.LifecycleReport> ship(@PathVariable String orderId) {
        return respond(orderLifecycleService.apply(orderId, OrderEvent.SHIP));
    }

    /** 确认收货。仅已发货可确认。 */
    @PostMapping("/{orderId}/confirm")
    public R<OrderLifecycleService.LifecycleReport> confirm(@PathVariable String orderId) {
        return respond(orderLifecycleService.apply(orderId, OrderEvent.CONFIRM_RECEIPT));
    }

    /**
     * 这笔订单当前允许触发哪些事件 —— <b>给前端决定展示哪些按钮</b>。
     *
     * <p>为什么必须由服务端回答，而不是让前端写一份 {@code status -> buttons} 的表：
     * 那份表就是状态机的第二份副本，而状态机是<b>全站唯一</b>的流转裁决点
     * （见 {@link com.tradehub.domain.order.OrderStateMachine} 的类注释）。
     * 两份副本一旦漂移，用户会看到一个按下去必然报错的按钮 ——
     * 而"按了才知道不能按"是最伤体验的一种交互。
     *
     * <p>返回值用 {code, label} 而不是裸枚举名：标签是给人看的文案，
     * 它属于服务端（与错误码的 message 同源），不该由每个客户端各翻一遍。
     */
    @GetMapping("/{orderId}/actions")
    public R<List<ActionView>> actions(@PathVariable String orderId) {
        Optional<OrderRecord> found = orderPlacementService.find(orderId);
        if (found.isEmpty()) {
            return R.fail(TradeErrorCode.ORDER_NOT_FOUND, "orderId=" + orderId);
        }
        OrderStatus status = found.get().status();
        // allowedEvents 已经处理了终态与未知状态（返回空集），这里不需要再判一次。
        List<ActionView> actions = OrderStateMachine.allowedEvents(status).stream()
                .map(event -> new ActionView(event.name(), event.getLabel()))
                .toList();
        return R.ok(actions);
    }

    /** @param event 事件名（前端回传给 {@code POST /{orderId}/pay|cancel|ship|confirm} 时用它判断） */
    public record ActionView(String event, String label) {
    }

    /**
     * 把四种结局映射成业务码。
     *
     * <p>用穷尽 {@code switch}（表达式、无 {@code default}）而不是 {@code if-else}：
     * 将来给 {@link OrderLifecycleService.Outcome} 加一个结局时，<b>这里会编译失败</b>，
     * 而不是静默地把它当成成功返回 200 —— 一个"未知结局被当成功"的资金接口，
     * 是这类代码里最贵的一种默认值。
     */
    private R<OrderLifecycleService.LifecycleReport> respond(OrderLifecycleService.LifecycleReport report) {
        return switch (report.outcome()) {
            case APPLIED -> R.ok(report);
            case ORDER_MISSING -> R.fail(TradeErrorCode.ORDER_NOT_FOUND, report.detail());
            case STATUS_ILLEGAL -> R.fail(TradeErrorCode.ORDER_STATUS_ILLEGAL, report.detail());
            case CAS_LOST -> R.fail(TradeErrorCode.ORDER_STATE_CONFLICT, report.detail());
        };
    }

    /**
     * 下单请求体。
     *
     * <p>校验注解全部落在<b>入参</b>而不是服务里：这是"垃圾进、垃圾出"的第一道闸门。
     * 服务层仍然会自行校验（{@code PlaceOrderCommand} 的紧凑构造器），
     * 因为服务不只被 HTTP 调用 —— 真正的不变量必须由领域对象自己守。
     * 两层校验不是重复劳动：Web 层负责给用户友好的错误信息，
     * 领域层负责在任何人绕过 Web 层时仍然不产生脏数据。
     *
     * <p>⚠️ 这里的 message 里<b>不写字段名</b>。{@code GlobalExceptionHandler} 会把字段名
     * 拼在消息前面，两边都写就会出现"quantity quantity 必须为正数"这种重复 ——
     * 它在真进程联调时一眼就能看到（见 rocketmq 联调探针），但在只断言 {@code code} 的测试里
     * 永远发现不了。所以测试里刻意断言了 message 的内容。
     */
    public record PlaceOrderRequest(@NotBlank(message = "不能为空") String userId,
                                    @NotBlank(message = "不能为空") String skuId,
                                    @Positive(message = "必须为正数") int quantity,
                                    @PositiveOrZero(message = "不能为负") long amountCents) {
    }
}
