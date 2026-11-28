package com.tradehub.app.web;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 超时关单的 HTTP 层端到端测试（真 Spring 上下文 + 真延迟、零中间件）。
 *
 * <h2>它比对象级测试多证明了什么</h2>
 * {@code OrderTimeoutDelayEndToEndTest} 已经证明了"服务 + 总线 + 消费者"这条链路的语义，
 * 但它是在测试里手工 {@code new} 出一串对象、手工 {@code register()} 订阅的。
 * 那样组出来的链路<b>不能证明装配是对的</b> —— 而"少装配一个消费者"恰恰是本轮最危险的静默故障：
 * 消息会被投递到一个没人订阅的主题上，日志里只有一条 WARN，
 * 表现为"订单到了 30 分钟还在待支付、库存一直被占着"，没有任何报错。
 *
 * <p>所以这一条刻意把延迟档位压到 1 秒（{@code tradehub.order.timeout-delay-level=1}，
 * 通过 {@code @SpringBootTest(properties=...)} 覆盖），然后<b>只用 HTTP 接口</b>下单、
 * 查询、看自检端点，全程不碰任何 Bean。它证明的是：
 * <pre>
 *   配置读到档位 → 下单成功 → 排延迟消息 → 消费者订阅生效 → 到期真的投递
 *   → 关单 → 归还库存 → 释放券占用 → 自检端点能看到这一切
 * </pre>
 *
 * <p>⚠️ 这条测试会真的等 1 秒以上。这是<b>有意</b>的：用"延迟被写成立即投递"来换取测试速度，
 * 就等于放弃了本测试唯一的独特价值（验证延迟语义在真实装配下成立）。
 */
@SpringBootTest(properties = "tradehub.order.timeout-delay-level=1")
@AutoConfigureMockMvc
class OrderTimeoutApiTest {

    /**
     * 这个上下文是独立的（properties 不同 → 独立的 context cache），用未被其它用例占用的 SKU。
     *
     * <p>取 {@code tradehub.stock.seed} 里库存 50 的那条：下面「归还后可用量」断言的就是 50，
     * 换 SKU 要连那个数字一起换。原来的 {@code SKU-IPHONE-15-PRO} 属于种子前缀改成
     * {@code SKU-P} 之前的命名，库里已经没有这件商品了。
     */
    private static final String SKU = "SKU-P0007";
    private static final int QTY = 3;

    @Autowired
    private MockMvc mockMvc;

    @Test
    @DisplayName("下单 → 1 秒后自动关单 → 库存与券占用双归位（全程只走 HTTP）")
    void orderIsClosedAfterTheDelayAndEverythingIsReturned() throws Exception {
        MvcResult placed = mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"userId":"U-TIMEOUT-1","skuId":"%s","quantity":%d,"amountCents":29900}
                                """.formatted(SKU, QTY)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andReturn();

        String orderId = JsonPath.read(
                placed.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.orderId");

        // 1) 先确认即时那条链路通了（订单可查、券占用已写下）。
        //    这一步是"前置条件成立"的验证：若它没成立，下面等到的 CANCELLED 可能来自别的原因。
        assertThat(awaitUntil(() -> promoHandled(orderId), 8000))
                .as("营销侧必须在关单之前就把券占用写下来（否则关单时没东西可还）").isTrue();
        assertThat(holdStateOf(orderId))
                .as("下单后占用应当是 HELD").isEqualTo("HELD");

        // 2) 等 1 秒档的延迟消息到期，把订单关掉。
        assertThat(awaitUntil(() -> "CANCELLED".equals(orderStatus(orderId)), 20000))
                .as("延迟消息到期后订单必须变成 CANCELLED —— "
                        + "没变就说明消费者没订阅上，或延迟档位没被真正透传到总线")
                .isTrue();

        // 3) 关单的收尾动作：库存归还 + 券释放，必须都能在自检端点上看到。
        assertThat(awaitUntil(() -> "RELEASED".equals(holdStateOf(orderId)), 5000))
                .as("券占用必须被释放；停在 HELD 就是资损（券被永久占住）").isTrue();

        String diagnostics = diagnosticsJson();
        assertThat(stockReserved(diagnostics))
                .as("库存必须归还：reserved 回到 0、可售量回到全量")
                .isZero();
        assertThat(stockAvailable(diagnostics)).isEqualTo(50);
        assertThat(holdStateOf(orderId)).isEqualTo("RELEASED");

        Integer scheduled = JsonPath.read(diagnostics, "$.data.orderTimeout.schedule.timeoutScheduled");
        Integer closed = JsonPath.read(diagnostics, "$.data.orderTimeout.close.closed");
        Integer stockReleased = JsonPath.read(diagnostics, "$.data.orderTimeout.close.stockReleased");
        Integer couponReleased = JsonPath.read(diagnostics, "$.data.orderTimeout.close.couponReleased");
        Integer stockFailures = JsonPath.read(diagnostics, "$.data.orderTimeout.close.stockReleaseFailures");
        Integer couponFailures = JsonPath.read(diagnostics, "$.data.orderTimeout.close.couponReleaseFailures");
        Integer received = JsonPath.read(diagnostics, "$.data.consumers.timeout.received");
        Integer unparsable = JsonPath.read(diagnostics, "$.data.consumers.timeout.unparsable");
        String delayLabel = JsonPath.read(diagnostics, "$.data.orderTimeout.delayLabel");

        assertThat(delayLabel)
                .as("档位必须被配置读成 1 秒，且日志口径是文案而不是裸数字")
                .isEqualTo("1s");
        assertThat(scheduled)
                .as("下单时确实排了延迟关单消息（排单失败数为 0 说明没有'永远不会被关单'的订单）")
                .isGreaterThanOrEqualTo(1);
        assertThat(received)
                .as("延迟消息必须真的被消费者收到").isGreaterThanOrEqualTo(1);
        assertThat(unparsable)
                .as("发送方与消费方的契约必须一致").isZero();
        assertThat(closed).isGreaterThanOrEqualTo(1);
        assertThat(stockReleased).isGreaterThanOrEqualTo(1);
        assertThat(couponReleased)
                .as("券的释放计数必须走'真的释放了'这一支，而不是被当成'本来就沒占用'静默跳过")
                .isGreaterThanOrEqualTo(1);
        assertThat(stockFailures)
                .as("库存泄漏计数器必须为 0；非 0 意味着有订单的库存永远还不回来").isZero();
        assertThat(couponFailures).isZero();
    }

    @Test
    @DisplayName("自检端点必须暴露排单失败数，否则'关单消息没排上'这件事无法被发现")
    void diagnosticsExposeScheduleFailures() throws Exception {
        String diagnostics = diagnosticsJson();
        assertThat(JsonPath.<Integer>read(diagnostics,
                "$.data.orderTimeout.schedule.timeoutScheduleFailures"))
                .as("排单失败数为 0 是本轮的验收判据之一；这个字段存在本身也很重要 —— "
                        + "已知缺口必须可观测，而不是只写在注释里")
                .isZero();
    }

    // ------------------------------------------------------------------

    private String diagnosticsJson() throws Exception {
        return mockMvc.perform(get("/api/trade/diagnostics"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String orderStatus(String orderId) {
        try {
            String json = mockMvc.perform(get("/api/orders/{orderId}", orderId))
                    .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            return JsonPath.read(json, "$.data.status");
        } catch (Exception e) {
            return null;
        }
    }

    private boolean promoHandled(String orderId) {
        try {
            List<String> handled = JsonPath.read(diagnosticsJson(), "$.data.consumers.promo.orderIds");
            return handled.contains(orderId);
        } catch (Exception e) {
            return false;
        }
    }

    /** 读某单的券占用状态；占用记录还不存在时返回 null。 */
    private String holdStateOf(String orderId) {
        try {
            String diagnostics = diagnosticsJson();
            List<String> ids = JsonPath.read(diagnostics, "$.data.couponHolds.all[*].orderId");
            if (!ids.contains(orderId)) {
                return null;
            }
            List<String> states = JsonPath.read(diagnostics, "$.data.couponHolds.all[*].state");
            return states.get(ids.indexOf(orderId));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 按 SKU 取库存字段。
     *
     * <p>刻意<b>不</b>用 {@code $.data.stock[?(@.skuId=='X')].reserved[0]} 这种过滤式 JSONPath：
     * 过滤器返回的是一个"不定长路径"，Jayway 对它的下标语义在不同版本下并不稳定，
     * 而且写错了会静默返回 null（被当成"字段不存在"），比直接解析失败更难查。
     * 这里读整个数组、在 Java 里按下标对齐，虽然多几行，但错的时候会立刻抛出来。
     */
    private int stockField(String diagnostics, String field) throws Exception {
        List<String> skus = JsonPath.read(diagnostics, "$.data.stock[*].skuId");
        int index = skus.indexOf(SKU);
        assertThat(index)
                .as("自检端点里必须能找到 SKU=%s（找不到说明库存种子没生效或端点漏了这个字段）", SKU)
                .isNotNegative();
        return JsonPath.read(diagnostics, "$.data.stock[" + index + "]." + field);
    }

    private int stockReserved(String diagnostics) throws Exception {
        return stockField(diagnostics, "reserved");
    }

    private int stockAvailable(String diagnostics) throws Exception {
        return stockField(diagnostics, "available");
    }

    private static boolean awaitUntil(java.util.function.BooleanSupplier condition, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return condition.getAsBoolean();
    }
}
