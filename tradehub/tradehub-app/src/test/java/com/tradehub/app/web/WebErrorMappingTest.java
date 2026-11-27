package com.tradehub.app.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 出口映射回归守卫：<b>"请求本身写错"必须落在 4xx，而不是 500</b>。
 *
 * <h2>它为什么必须存在</h2>
 * 这个缺陷（2026-09-28 实测抓到）在引入它的那天是<b>完全隐形</b>的：
 * 所有业务用例都绿，因为业务用例永远发<b>合法</b>的请求。只有当有人真的发了一个
 * 少引号的 JSON、打错的 URL、用错的方法时，才会看到 500 —— 而那时你多半正在排查
 * "为什么下单接口挂了"，于是先去查下单逻辑，方向从一开始就错了。
 *
 * <p>本轮就是被它咬到的：压测前手工打第一单，shell 把 JSON 里的引号吃掉了，
 * 应用返回 {@code 500 / code=2 系统繁忙}。若不是顺手翻了应用日志，就会得出
 * "真 PG + 真 RocketMQ 装配下下单链路不通"这个<b>完全错误</b>的结论 ——
 * 而正确的结论是"我的请求体不是合法 JSON"。
 *
 * <h2>两层，各管一段</h2>
 * <ol>
 *   <li>真上下文（{@code @SpringBootTest} + MockMvc）：证明这套映射在<b>本应用的实际装配</b>
 *       下生效。这一层不可省，因为 404 那一条的异常类型取决于静态资源映射是否开启，
 *       standalone 里根本没有那个处理器；</li>
 *   <li>standalone（一次性控制器）：驱动<b>当前应用里没有端点能产生的</b>两条
 *       （参数类型不匹配、缺必填参数）。没有这一层，那两个 handler 就是死代码 ——
 *       而死代码的特点正是"注释在说谎、永远不被执行"。</li>
 * </ol>
 *
 * <p><b>关于断言的形状</b>：以 HTTP 状态为主判据，{@code code} 为辅。
 * 理由是 {@code R} 出网时丢掉了段位字母（{@code A0002} 与 {@code B0002} 都是 {@code 2}，
 * 见 {@link com.tradehub.common.exception.ErrorCode} 里的缺陷说明），
 * 所以全新的这四个码刻意编号在 {@code A0011..A0015}，避开已被 B 段占掉的 1/2/3。
 * 断言里写的是数字（11..15），因为那才是客户端真正看到的东西。
 */
@SpringBootTest
@AutoConfigureMockMvc
class WebErrorMappingTest {

    /** A0011_REQUEST_UNREADABLE */
    private static final int REQUEST_UNREADABLE = 11;
    /** A0012_METHOD_NOT_ALLOWED */
    private static final int METHOD_NOT_ALLOWED = 12;
    /** A0013_RESOURCE_NOT_FOUND */
    private static final int RESOURCE_NOT_FOUND = 13;
    /** A0014_MISSING_REQUEST_PARAM */
    private static final int MISSING_REQUEST_PARAM = 14;
    /** A0015_MEDIA_TYPE_UNSUPPORTED */
    private static final int MEDIA_TYPE_UNSUPPORTED = 15;
    /** B0002_SYSTEM_BUSY（兜底分支） */
    private static final int SYSTEM_BUSY = 2;

    @Autowired
    private MockMvc mockMvc;

    // ------------------------------------------------------------------
    // 第一层：真上下文
    // ------------------------------------------------------------------

    @Test
    @DisplayName("报文不是合法 JSON：400 + A0011，而不是 500「系统繁忙」")
    void malformedBodyIsBadRequest() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        // 就是本轮真实踩到的那个形状：字段名没有引号。
                        .content("{userId:\"U-WEB-1\",\"skuId\":\"SKU-IPHONE-15\",\"quantity\":1,\"amountCents\":1}"))
                .andExpect(status().isBadRequest())
                // 显式钉住"真应用的错误响应是 JSON"。这一条不是装饰：
                // 2026-09-29 实测过 Content-Type 会随类路径漂移 —— 只要类路径上多一个
                // jackson-dataformat-xml，默认转换器列表里 XML 就会排到 JSON 前面。
                // 真应用因为有 Boot 自动配置的重排而仍是 JSON，但"显式断言"比
                // "因为 jsonPath 恰好能解析所以推断它是 JSON"更清楚。
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                // 关键判据：报文仍是 R 的形状。若退回 Spring 默认错误报文
                // （{timestamp,status,error,path}），这里就没有 code 字段。
                .andExpect(jsonPath("$.code").value(REQUEST_UNREADABLE))
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    @DisplayName("方法用错：405 + A0012（网关按 4xx 与 5xx 做的统计意义完全不同）")
    void wrongMethodIsMethodNotAllowed() throws Exception {
        mockMvc.perform(delete("/api/orders"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value(METHOD_NOT_ALLOWED));
    }

    @Test
    @DisplayName("路径打错：404 + A0013 —— 静态资源映射会把未匹配路径变成 NoResourceFoundException")
    void unknownPathIsNotFound() throws Exception {
        mockMvc.perform(get("/api/definitely-not-a-real-endpoint"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(RESOURCE_NOT_FOUND));
    }

    @Test
    @DisplayName("内容类型给错：415 + A0015")
    void unsupportedContentTypeIs415() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("{\"userId\":\"U-WEB-2\"}"))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value(MEDIA_TYPE_UNSUPPORTED));
    }

    @Test
    @DisplayName("反向守卫：新增这些 handler 之后，成功与业务拒绝的语义一个字没变")
    void businessPathsUnchanged() throws Exception {
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"U-WEB-3\",\"skuId\":\"SKU-IPHONE-15\",\"quantity\":1,\"amountCents\":9900}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));

        // 库存不足仍是 200 + A0201：绝不能因为"把异常映射得更细"而被顺手归到 4xx ——
        // 那会让网关和重试中间件把一次业务裁决当成传输故障去重试。
        mockMvc.perform(post("/api/orders")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"userId\":\"U-WEB-4\",\"skuId\":\"SKU-IPHONE-15-MINI\",\"quantity\":4,\"amountCents\":100}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(201))
                .andExpect(jsonPath("$.message").value(containsString("库存不足")));
    }

    // ------------------------------------------------------------------
    // 第二层：standalone —— 驱动"应用里暂时没有端点能产生"的三条
    // ------------------------------------------------------------------

    /**
     * 一次性控制器。
     *
     * <p>它<b>只</b>长得像真端点，不接任何业务 —— 存在的唯一目的是让那两条
     * "本应用当前无法产生"的异常真的被执行一次：本应用既没有类型化参数，也没有必填参数。
     * 第三个方法专门抛未预期异常，用来证明兜底分支仍然守得住（且不泄漏内部信息）。
     */
    @RestController
    static class ProbeController {

        @GetMapping("/probe/typed")
        String typed(@RequestParam int page) {
            return "page=" + page;
        }

        @GetMapping("/probe/required")
        String required(@RequestParam String q) {
            return "q=" + q;
        }

        @GetMapping("/probe/boom")
        String boom() {
            throw new IllegalStateException("内部细节：jdbc:postgresql://hub:secret@db/x");
        }
    }

    @Nested
    class StandaloneMapping {

        /**
         * 显式钉住转换器。
         *
         * <p>这不是多此一举：standalone <b>不走 Boot 自动配置</b>，它的默认转换器列表
         * 由"类路径上有什么"决定。2026-09-29 实测到的形状 —— 只要类路径上出现
         * {@code jackson-dataformat-xml}（当时是 shardingsphere-jdbc 的传递依赖带进来的），
         * Spring 6.1.14 的默认列表里 XML 转换器就排在 JSON 转换器<b>之前</b>，
         * 于是这里三个用例全部拿到 {@code <R><code>1</code>...</R>}，
         * 断言报的却是"找不到 $.code" —— 一个 web 包的用例被数据库层的依赖判红。
         *
         * <p>本层的目的是验证"advice 把异常翻译成 {@link com.tradehub.common.api.R}"，
         * 而不是验证内容协商（那是真应用层 {@code mockMvc} 的事，它用的是 Boot 装配好的
         * 转换器链）。把转换器钉死，恰恰是把断言对准被测对象。
         */
        private MockMvc standalone() {
            return MockMvcBuilders.standaloneSetup(new ProbeController())
                    .setControllerAdvice(new GlobalExceptionHandler())
                    .setMessageConverters(
                            new MappingJackson2HttpMessageConverter(),
                            new StringHttpMessageConverter(StandardCharsets.UTF_8))
                    .build();
        }

        @Test
        @DisplayName("参数类型对不上：400 + A0001（不是 500）")
        void typeMismatchIsBadRequest() throws Exception {
            standalone().perform(get("/probe/typed").param("page", "abc"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(1))
                    .andExpect(jsonPath("$.message").value(containsString("page")));
        }

        @Test
        @DisplayName("缺必填参数：400 + A0014（不是 500）")
        void missingRequiredParamIsBadRequest() throws Exception {
            standalone().perform(get("/probe/required"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(MISSING_REQUEST_PARAM));
        }

        @Test
        @DisplayName("兜底仍然守得住：未预期异常是 500，且绝不回吐异常原文")
        void unexpectedExceptionStaysFiveHundredAndLeaksNothing() throws Exception {
            standalone().perform(get("/probe/boom"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value(SYSTEM_BUSY))
                    // 这条断言是"吞掉内部信息"这条设计的唯一守卫：
                    // 异常 message 里通常带着连接串、类名、SQL 片段。
                    .andExpect(content().string(not(containsString("secret"))))
                    .andExpect(content().string(not(containsString("jdbc:postgresql"))))
                    .andExpect(content().string(not(containsString("IllegalStateException"))));
        }
    }
}
