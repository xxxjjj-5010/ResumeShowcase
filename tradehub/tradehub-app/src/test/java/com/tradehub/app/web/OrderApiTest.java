package com.tradehub.app.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 下单 HTTP 接口测试（真 Spring 上下文 + 真进程内总线，零中间件）。
 *
 * <h2>这一层测的是"装配"和"契约"，不是业务规则</h2>
 * 业务规则（三分支、幂等、补偿）已经由 {@code OrderTransactionExecutorTest} 和
 * {@code OrderPlacementTransactionTest} 在对象层面钉死了。这里回答的是另外三个问题，
 * 而它们<b>只有把上下文真正起起来才能回答</b>：
 * <ol>
 *   <li>Bean 装配对不对 —— 端口拿到的是不是进程内实现、消费者有没有注册上订阅；</li>
 *   <li>错误码映射对不对 —— 库存不足最终是不是变成了用户能看懂的 A 段错误码，
 *       而不是 500 或者一个 B 段的"稍后重试"；</li>
 *   <li>统一返回结构有没有例外 —— 参数校验失败是不是也走了 {@code R}，
 *       而不是 Spring 默认的那个 {@code timestamp/status/error} 报文。</li>
 * </ol>
 * 第 3 条尤其值得钉住：它只在"有人传错参数"时才暴露，而联调时几乎没人会故意传错参数，
 * 所以这个不一致通常会一直留到前端对接阶段才被发现。
 *
 * <h2>测试之间为什么必须互不依赖</h2>
 * 库存是<b>共享可变状态</b>（内存仓储在上下文里是单例）。JUnit 5 的方法执行顺序
 * 是按方法名哈希决定的既定顺序（可复现但看不出规律），所以任何"依赖上一条测试留下的库存"
 * 的写法都会在某次无关注释改动后莫名变红。这里所有用例都刻意选用
 * 数量上互不影响的 SKU 与数量：成功用例用 100 件的 SKU，失败用例用 2 件的 SKU 下 4 件
 * （即使没人动过它也必然失败）。
 */
@SpringBootTest
@AutoConfigureMockMvc
class OrderApiTest {

    /**
     * 库存 100 件，专门给成功用例用。
     *
     * <p>取 {@code tradehub.stock.seed} 里现有的 SKU，而不是自造一个 ——
     * 这两个常量以前写的是 {@code SKU-IPHONE-15} / {@code SKU-IPHONE-15-MINI}，
     * 那是种子前缀还是 {@code SKU-IPHONE} 时的名字。前缀改成 {@code SKU-P} 接前端之后，
     * 它们就变成了"库里不存在的 SKU"，于是三条用例一起红在 {@code code=1 SKU 不存在}
     * 上，而 {@code -DskipTests} 让这件事一直没被看见。
     */
    private static final String SKU_PLENTY = "SKU-P0000";

    /** 库存 2 件（{@code tradehub.stock.seed} 里刻意只给 2 件的那条）：下 4 件必然触发"库存不足 → 半消息回滚"。 */
    private static final String SKU_SCARCE = "SKU-P0006";

    @Autowired
    private MockMvc mockMvc;

    // ------------------------------------------------------------------

    @Test
    @DisplayName("下单成功：R.code=0，返回订单号与已受理标记")
    void placeSucceeds() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"userId":"U-API-1","skuId":"%s","quantity":2,"amountCents":19900}
                                """.formatted(SKU_PLENTY)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andExpect(jsonPath("$.data.orderId").isNotEmpty())
                .andExpect(jsonPath("$.data.messageId").isNotEmpty());
    }

    @Test
    @DisplayName("库存不足：HTTP 仍是 200，但 code 是可直译给用户的 A0201")
    void insufficientStockMapsToBusinessCode() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"userId":"U-API-2","skuId":"%s","quantity":4,"amountCents":19900}
                                """.formatted(SKU_SCARCE)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(201))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("库存不足")))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("仅剩 2 件")))
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    @DisplayName("参数非法（quantity=0）：走 400 且同样是 R 结构，不留默认错误报文")
    void invalidQuantityUsesUnifiedEnvelope() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"userId":"U-API-3","skuId":"%s","quantity":0,"amountCents":100}
                                """.formatted(SKU_PLENTY)))
                .andExpect(status().isBadRequest())
                // 关键：仍然是 R 的形状。若这里退化成 Spring 默认的
                // {timestamp,status,error,path} 报文，前端就必须为"参数错"单独写一套解析逻辑，
                // 而它通常要到前端对接阶段才被发现。
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("quantity")))
                .andExpect(jsonPath("$.timestamp").isNumber());
    }

    @Test
    @DisplayName("查不存在的订单：A0101，而不是空 200 或 500")
    void unknownOrderReturnsNotFoundCode() throws Exception {
        mockMvc.perform(get("/api/orders/{orderId}", "0000000000000000000000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(101))
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    @DisplayName("下单成功后能查到订单，且两个消费组最终都收到消息、可见性违规为 0")
    void orderQueryableAndDeliveredDownstream() throws Exception {
        MvcResult placed = mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"userId":"U-API-4","skuId":"%s","quantity":1,"amountCents":9900}
                                """.formatted(SKU_PLENTY)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andReturn();

        String orderId = com.jayway.jsonpath.JsonPath.read(
                placed.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8),
                "$.data.orderId");

        mockMvc.perform(get("/api/orders/{orderId}", orderId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.orderId").value(orderId))
                .andExpect(jsonPath("$.data.status").value("CREATED"));

        // 投递是异步的：轮询自检端点直到两个消费组都到账。
        // 这一步同时验证了自检端点本身可用 —— 否则"排障时打不开的工具"等于没有。
        assertThat(awaitUntilHandled(orderId, 5000))
                .as("下单成功后，库存侧与营销侧都应当在超时前处理完这条消息").isTrue();
    }

    // ------------------------------------------------------------------

    /**
     * 轮询自检端点，直到两个消费组都处理过这条订单。
     *
     * <p>刻意<b>不</b>去断言"处理次数恰好等于 1"：这个上下文里的库存是共享的，
     * 其它用例也会下单，计数只会往上走。断言"我们的订单号出现在两个消费组的幂等表里"
     * 才是与执行顺序无关的判据 —— 用总数做断言会让测试在别人加了一条用例之后莫名变红。
     */
    private boolean awaitUntilHandled(String orderId, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            String json = mockMvc.perform(get("/api/trade/diagnostics"))
                    .andReturn().getResponse()
                    .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
            java.util.List<String> stockIds = com.jayway.jsonpath.JsonPath.read(
                    json, "$.data.consumers.stock.orderIds");
            java.util.List<String> promoIds = com.jayway.jsonpath.JsonPath.read(
                    json, "$.data.consumers.promo.orderIds");
            Integer violations = com.jayway.jsonpath.JsonPath.read(
                    json, "$.data.consumers.stock.visibilityViolations");
            if (stockIds.contains(orderId) && promoIds.contains(orderId) && violations == 0) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }
}
