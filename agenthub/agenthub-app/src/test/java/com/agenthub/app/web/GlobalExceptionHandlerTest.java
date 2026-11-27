package com.agenthub.app.web;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 全局异常出口的归类规则。
 *
 * <h2>这个测试在防什么</h2>
 * {@link GlobalExceptionHandler} 里有一个 {@code @ExceptionHandler(Exception.class)} 兜底。
 * 它存在是必要的（未预期异常不能把堆栈吐给客户端），但它有一个很隐蔽的副作用：
 * {@code ExceptionHandlerExceptionResolver} 的优先级高于 Spring MVC 那些内建解析器，
 * 所以兜底会把"请求本身写错"的那一整类内建异常全部吸收，统一变成
 * {@code 500 B9999}。
 *
 * <p>这个缺陷的隐蔽之处在于：<b>服务不会报错，构建与单测全绿，接口也确实返回了结构化 JSON</b>。
 * 它只是把一批客户端错误说成了服务端故障。发现的路径只能是真发一次请求看状态码 ——
 * 所以这里把每一条都钉死，避免以后有人"顺手精简掉几个看着重复的 handler"。
 *
 * <p>用 standalone MockMvc（不起 Spring 上下文）：这里要验的是<b>异常到状态码的映射</b>，
 * 不需要真实的 Bean 装配，几百毫秒就能跑完。
 */
@DisplayName("全局异常出口：按责任方归类")
class GlobalExceptionHandlerTest {

    private static MockMvc mvc() {
        return MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Nested
    @DisplayName("请求本身写错 —— 必须落 4xx，不能被兜底吞成 5xx")
    class CallerMistakes {

        @Test
        @DisplayName("缺必填查询参数 → 400，且指明缺的是哪个")
        void missingRequiredParameter() throws Exception {
            mvc().perform(get("/probe/echo"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(AgentErrorCode.PARAM_INVALID.getCode()))
                    .andExpect(jsonPath("$.message").value("缺少必填参数: q"))
                    .andExpect(jsonPath("$.success").value(false));
        }

        @Test
        @DisplayName("请求体不是合法 JSON → 400，且不回吐解析器原文")
        void unreadableBody() throws Exception {
            mvc().perform(post("/probe/body")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{not-json"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(AgentErrorCode.PARAM_INVALID.getCode()))
                    // 关键：不能把 Jackson 的原文（含类名、报文分片位置）透出去
                    .andExpect(jsonPath("$.message").value("请求体不是合法的 JSON"));
        }

        @Test
        @DisplayName("参数类型对不上 → 400")
        void typeMismatch() throws Exception {
            mvc().perform(get("/probe/count").param("n", "abc"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(AgentErrorCode.PARAM_INVALID.getCode()));
        }

        @Test
        @DisplayName("方法用错 → 405，而不是 500")
        void methodNotAllowed() throws Exception {
            mvc().perform(delete("/probe/echo"))
                    .andExpect(status().isMethodNotAllowed())
                    .andExpect(jsonPath("$.code").value(AgentErrorCode.METHOD_NOT_ALLOWED.getCode()));
        }

        @Test
        @DisplayName("内容类型给错 → 415")
        void mediaTypeNotSupported() throws Exception {
            mvc().perform(post("/probe/body")
                            .contentType(MediaType.TEXT_PLAIN)
                            .content("plain text"))
                    .andExpect(status().isUnsupportedMediaType())
                    .andExpect(jsonPath("$.code").value(AgentErrorCode.MEDIA_TYPE_UNSUPPORTED.getCode()));
        }

        @Test
        @DisplayName("路径打错 → 404，而不是 500")
        void noResourceFound() throws Exception {
            mvc().perform(get("/probe/vanished"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value(AgentErrorCode.RESOURCE_NOT_FOUND.getCode()));
        }
    }

    @Nested
    @DisplayName("业务异常的既有归类不能被这次改动带偏")
    class BusinessErrors {

        @Test
        @DisplayName("Bean 校验失败 → 400，字段名与原因都在")
        void beanValidation() throws Exception {
            mvc().perform(post("/probe/validated")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"tenantId\":\"  \"}"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(AgentErrorCode.PARAM_INVALID.getCode()))
                    .andExpect(jsonPath("$.message").value("tenantId: tenantId 不能为空"));
        }

        @Test
        @DisplayName("A 段（调用方责任）→ 401")
        void callerFaultStaysClientError() throws Exception {
            mvc().perform(get("/probe/fail").param("code", "A0401"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value(AgentErrorCode.AUTH_REQUIRED.getCode()));
        }

        @Test
        @DisplayName("C 段（第三方）→ 502，网关据此熔断")
        void thirdPartyFaultBecomesBadGateway() throws Exception {
            mvc().perform(get("/probe/fail").param("code", "C0101"))
                    .andExpect(status().isBadGateway())
                    .andExpect(jsonPath("$.code").value(AgentErrorCode.MCP_SERVER_UNREACHABLE.getCode()));
        }

        @Test
        @DisplayName("B 段（系统自身）→ 500")
        void systemFaultStaysServerError() throws Exception {
            mvc().perform(get("/probe/fail").param("code", "B0001"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value(AgentErrorCode.MODEL_UNAVAILABLE.getCode()));
        }

        @Test
        @DisplayName("真正未预期的异常 → 500，且不泄露堆栈，只给 traceId 提示")
        void unexpectedIsStillFiveHundred() throws Exception {
            mvc().perform(get("/probe/boom"))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value("B9999"))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("traceId")));
        }
    }

    /**
     * 只为触发各类异常而存在的最小控制器。
     *
     * <p>404 那条得显式抛 {@link NoResourceFoundException}：standalone 装配里没有静态资源
     * 处理器，访问不存在的路径不会自动产生这个异常。这里验的是"这个异常类型到了出口
     * 会被映射成什么"，所以手动抛即可 —— 真实路径下的表现已由端到端请求验证过。
     */
    @RestController
    static class ProbeController {

        @GetMapping("/probe/echo")
        String echo(@RequestParam String q) {
            return q;
        }

        @GetMapping("/probe/count")
        String count(@RequestParam int n) {
            return String.valueOf(n);
        }

        @PostMapping(value = "/probe/body", consumes = MediaType.APPLICATION_JSON_VALUE)
        String body(@RequestBody PlainBody raw) {
            // 必须是 POJO 而不是 String：@RequestBody String 走的是 StringHttpMessageConverter，
            // 它把任意内容都当纯文本读进来，压根不解析 JSON —— 于是脏报文会一路 200 通过，
            // 测不到 HttpMessageNotReadableException。换成 POJO 才会真正进 Jackson。
            return raw.text();
        }

        @PostMapping("/probe/validated")
        String validated(@Valid @RequestBody TinyRequest request) {
            return request.tenantId();
        }

        @GetMapping("/probe/fail")
        String fail(@RequestParam String code) {
            throw AgentException.of(AgentErrorCode.fromCode(code).orElseThrow(), "测试用异常");
        }

        @GetMapping("/probe/vanished")
        String vanished() throws Exception {
            // 注意：NoResourceFoundException 继承自 jakarta.servlet.ServletException，
            // 是<b>受检</b>异常 —— 这也是它容易被兜底吸收却没人察觉的原因之一。
            throw new NoResourceFoundException(HttpMethod.GET, "probe/vanished");
        }

        @GetMapping("/probe/boom")
        String boom() {
            throw new IllegalStateException("boom");
        }
    }

    record TinyRequest(@NotBlank(message = "tenantId 不能为空") String tenantId) {
    }

    /** 无任何校验注解的载荷：只想测"报文解析失败"，不要让 Bean 校验混进来。 */
    record PlainBody(String text) {
    }
}
