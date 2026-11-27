package com.tradehub.app.web;

import com.tradehub.common.api.R;
import com.tradehub.common.exception.BizException;
import com.tradehub.common.exception.TradeErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.stream.Collectors;

/**
 * 全局异常收敛点。
 *
 * <h2>它存在的唯一理由：让"统一返回结构"这句话没有例外</h2>
 * 没有这个类时，接口的成功响应是 {@code R}，而参数校验失败会走 Spring 默认的
 * {@code /error}，返回一个完全不同的 JSON（{@code timestamp/status/error/path}）。
 * 于是前端必须写两套解析逻辑，而且第二套通常在联调后期才发现 ——
 * 因为测试用例很少故意传错参数。
 *
 * <p>所以这里把"框架自己抛的异常"也全部翻译成 {@link R}：
 * <ul>
 *   <li>{@link BizException} —— 业务异常，<b>仍返回 200</b>，业务结论放在 {@code code} 里。
 *       与 {@code OrderController} 里"库存不足也返回 200"是同一条约定：
 *       HTTP 状态只表达"服务本身是否正常工作"，不表达业务结论 ——
 *       否则网关和重试中间件会把一次业务裁决当成传输故障去重试；</li>
 *   <li>{@link MethodArgumentNotValidException} —— 参数校验，400；</li>
 *   <li>下面那一组"请求本身有问题"的内建异常 —— 400 / 404 / 405 / 415，
 *       每一条都有独立错误码（见 {@link TradeErrorCode} 的 A0002..A0006）。</li>
 *   <li>{@link Exception} —— 兜底，500，<b>但不把异常信息返回给用户</b>。</li>
 * </ul>
 *
 * <h2>为什么必须把内建异常一条条列出来（本次实测抓到的缺陷）</h2>
 * 兜底那个 {@code @ExceptionHandler(Exception.class)} 是必要的，但它有一个隐蔽到极点的
 * 副作用：{@code ExceptionHandlerExceptionResolver} 的优先级<b>高于</b> Spring MVC 自己的
 * 内建解析器，所以它会把"请求本身写错"的那一整类内建异常<b>全部吸收</b>，统一变成 500。
 *
 * <p>实测证据（2026-09-28，本工程压测轮：手工打第一单时 {@code curl -d} 的引号被 shell 吃掉，
 * 发出去的报文成了 {@code {userId:...}}）：应用返回
 * {@code 500 / code=2 系统繁忙，请稍后重试}，而正确结论是"你的请求体不是合法 JSON"（400）。
 * 更贵的是它的连带后果：
 * <pre>
 *   网关/监控按"5xx = 我方故障"判定 → 一批调用方拼错报文的请求会把服务打成"不健康"；
 *   客户端拿到"请稍后重试"→ 它会重试，而重试一个语法错误的报文永远不会成功，只会放大流量；
 *   排障方向被彻底带偏 —— 该改的是请求，不是重试。
 * </pre>
 *
 * <p>⚠️ 不要改成 {@code extends ResponseEntityExceptionHandler}：那会和本类已声明的
 * {@code MethodArgumentNotValidException} 处理器撞成 ambiguous，症状是启动期报
 * "ambiguous mapping" 且看不出与"补齐内建异常"有关。保持"兜底 + 显式列出"的写法。
 *
 * <h2>为什么兜底分支要吞掉异常信息</h2>
 * 未预期异常的 message 里经常带着 SQL 片段、类名、文件路径甚至连接串。
 * 这些对攻击者是免费的侦察情报。返回给用户的是"系统繁忙"，原始信息完整打进日志 ——
 * 排障靠日志关联，不靠把堆栈塞进响应体。
 * 这与 {@code R} 里"失败时带 detail 只给研发看"的注释是同一个原则的两面。
 * 上面那五条"请求本身有问题"的映射同样<b>不回吐解析器原文</b>：
 * Jackson 的异常带类名与报文分片位置，属于内部结构。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BizException.class)
    public R<Void> handleBiz(BizException e) {
        // 业务异常是"预期内的分支"，不打堆栈（BizException 本身也重写了 fillInStackTrace）。
        log.warn("业务异常 code={} retryable={} detail={}", e.getCode(), e.isRetryable(), e.getMessage());
        return R.fail(e.getErrorCode(), e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleValidation(MethodArgumentNotValidException e) {
        // 把所有字段错误拼起来而不是只报第一个：一次请求就能看到全部问题，
        // 省掉"改一个、重发一次"的来回。
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(err -> err.getField() + " " + err.getDefaultMessage())
                .collect(Collectors.joining("; "));
        log.warn("参数校验失败：{}", detail);
        return R.fail(TradeErrorCode.PARAM_INVALID, detail);
    }

    // ------------------------------------------------------------------
    // "请求本身有问题"的内建异常：必须在兜底之前被显式接住，否则一律变成 500。
    // 每一条的判据只有两个：HTTP 状态该是几（决定网关怎么归类），
    // 以及错误码该是几（决定调用方的第一反应）。
    // ------------------------------------------------------------------

    /**
     * 报文压根解析不出对象（少引号、多逗号、编码不对）。
     *
     * <p>刻意<b>不</b>把解析器原文拼进 detail：Jackson 的 message 里带类名与报文分片位置。
     * 用户需要知道的只有"你的 JSON 不合法"，定位靠他自己看请求。研发要看原文时，
     * 上面那行 WARN 里是有的（保留完整异常）。
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleUnreadable(HttpMessageNotReadableException e) {
        log.warn("请求报文不可解析（Content-Type={}，长度={}）：请检查 JSON 语法",
                e.getHttpInputMessage() == null ? "?" : e.getHttpInputMessage().getHeaders().getContentType(),
                e.getHttpInputMessage() == null ? -1 : safeLength(e));
        return R.fail(TradeErrorCode.REQUEST_UNREADABLE, "报文不是合法 JSON，请检查引号 / 逗号 / 编码");
    }

    /** 缺 {@code @RequestParam} / {@code @RequestHeader} 这类必填输入。 */
    @ExceptionHandler(ServletRequestBindingException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleBinding(ServletRequestBindingException e) {
        log.warn("请求绑定失败（缺必填参数或请求头）：{}", e.getMessage());
        return R.fail(TradeErrorCode.MISSING_REQUEST_PARAM, "请检查必填参数与请求头是否齐全");
    }

    /**
     * 参数类型对不上（把 {@code "abc"} 传给一个 int 参数）。
     *
     * <p>当前没有端点带类型化参数，所以这条映射暂时驱动不到 —— 但它<b>不是</b>死代码：
     * 下一个人给端点加一个 {@code int page} 的瞬间它就会生效，而那时若落到兜底，
     * 表现是"翻页参数写错 → 500"，排障又要从错误方向开始。
     * 它由 {@code WebErrorMappingTest} 里的一次性控制器驱动，确保映射本身被验过。
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public R<Void> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        log.warn("参数类型不匹配：name={} value={} 期望类型={}", e.getName(), e.getValue(),
                e.getRequiredType() == null ? "?" : e.getRequiredType().getSimpleName());
        return R.fail(TradeErrorCode.PARAM_INVALID,
                e.getName() + " 类型不合法，期望 " + (e.getRequiredType() == null ? "?" : e.getRequiredType().getSimpleName()));
    }

    /** 方法用错。405 与 404 的区别对网关很重要：一个是"资源在但方法不对"，一个是"资源没有"。 */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
    public R<Void> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        log.warn("请求方法不支持：method={} 支持={}", e.getMethod(), e.getSupportedHttpMethods());
        return R.fail(TradeErrorCode.METHOD_NOT_ALLOWED, e.getMethod() + " 不被该资源支持");
    }

    /** Content-Type 不受支持（把 JSON 端点当表单提交）。 */
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    @ResponseStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
    public R<Void> handleMediaTypeUnsupported(HttpMediaTypeNotSupportedException e) {
        log.warn("请求内容类型不支持：contentType={} 支持={}", e.getContentType(), e.getSupportedMediaTypes());
        return R.fail(TradeErrorCode.MEDIA_TYPE_UNSUPPORTED, "Content-Type 应为 application/json");
    }

    /**
     * 路径打错。
     *
     * <p>这条在 Spring Boot 里<b>必须显式声明</b>才守得住：静态资源映射
     * （{@code spring.web.resources.add-mappings=true}）会把未匹配的路径交给
     * {@code ResourceHttpRequestHandler}，找不到资源时它抛的是
     * {@link NoResourceFoundException}（Spring 6.1 起），而不是 {@code NoHandlerFoundException}。
     * 少了这条，一个 URL 拼错的请求会得到 500 并被算进"我方故障"。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public R<Void> handleNoResource(NoResourceFoundException e) {
        log.warn("资源不存在：path={}", e.getResourcePath());
        return R.fail(TradeErrorCode.RESOURCE_NOT_FOUND, "没有这个接口：" + e.getResourcePath());
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public R<Void> handleUnexpected(Exception e) {
        // 这里必须打完整堆栈 —— 这是它唯一的用途。
        log.error("未预期异常，已按系统错误返回（原始信息仅在日志中）", e);
        return R.fail(TradeErrorCode.SYSTEM_BUSY, "请凭日志中的堆栈定位");
    }

    /** 只在打日志时数一下报文长度，读流失败绝不能让"报告失败"这件事本身失败。 */
    private static long safeLength(HttpMessageNotReadableException e) {
        try {
            return e.getHttpInputMessage().getBody().available();
        } catch (Exception ignored) {
            return -1;
        }
    }
}
