package com.agenthub.app.web;

import com.agenthub.common.api.R;
import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.stream.Collectors;

/**
 * 全局异常出口。
 *
 * <h2>为什么错误码不直接当 HTTP 状态码用</h2>
 * 两者服务的是不同的消费者：HTTP 状态码给网关、负载均衡、监控看
 * （它们只关心"是不是 5xx、要不要重试/熔断"），业务错误码给前端和排查的人看
 * （"B0101 该能力的全部工具均不可用"）。混成一个字段的结果是两边都不好用 ——
 * 网关因为一个 200 里藏着失败而漏掉告警，前端因为只拿到 500 而不知道该提示什么。
 *
 * <p>所以这里做一层<b>显式映射</b>：业务错误码保持原样透出，HTTP 状态码按"这个错误
 * 该由谁负责"归类。映射表写在一处，不散落到各个 Controller。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(AgentException.class)
    public ResponseEntity<R<Void>> handleAgentException(AgentException e) {
        HttpStatus status = httpStatusOf(e.getCode());
        if (status.is5xxServerError()) {
            log.error("业务异常 code={} retryable={} msg={}", e.getCode(), e.isRetryable(), e.getMessage(), e);
        } else {
            log.warn("业务异常 code={} msg={}", e.getCode(), e.getMessage());
        }
        return ResponseEntity.status(status).body(R.fail(e.getCode(), e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<R<Void>> handleValidation(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .collect(Collectors.joining("; "));
        log.warn("参数校验失败 {}", detail);
        return ResponseEntity.badRequest()
                .body(R.fail(AgentErrorCode.PARAM_INVALID.getCode(), detail));
    }

    // ------------------------------------------------------------------
    // 请求本身不合法：Spring MVC 内建异常
    // ------------------------------------------------------------------

    /**
     * 下面这组处理方法的共同理由，值得单独写清楚。
     *
     * <h2>为什么必须显式列出，不能靠兜底</h2>
     * Spring MVC 有一批内建异常专门表示"这个请求本身写错了"
     * （缺必填参数、请求体不是合法 JSON、参数类型对不上、URL 写错、方法用错、
     * 内容类型给错）。它们本来会被 Spring 自己的解析器映射成各种 4xx。
     *
     * <p>但本类里有一个 {@code @ExceptionHandler(Exception.class)} 兜底 ——
     * 而 {@code ExceptionHandlerExceptionResolver} 的优先级<b>高于</b> Spring 那些内建解析器。
     * 于是兜底会把上面这批异常<b>全部吸收</b>，统一变成 {@code 500 B9999}。
     * 实测过的四种表现：{@code /api/chat/stream} 少传一个查询参数、
     * 请求体里少一个引号、访问一个不存在的路径、用一个没定义的方法 ——
     * 全都返回 500"服务内部错误"。
     *
     * <h2>这不只是文案问题</h2>
     * 后果落在两个具体的消费者身上：
     * <ul>
     *   <li>网关与监控按"5xx = 我方故障"判断，于是一批客户端拼错 URL 的请求
     *       会把服务打成"不健康"，触发重试与告警 —— 而重试一个 URL 拼错的请求
     *       永远不会成功，只会放大流量。</li>
     *   <li>客户端拿到"服务内部错误，请稍后重试"，排查方向被彻底带偏：
     *       真正要做的是改请求，而不是等一会儿重试。</li>
     * </ul>
     * 这与本类开头定下的"按责任方归类"是同一条原则 ——
     * {@code A0xxx} 这一段本来就该落在 4xx。
     */
    @ExceptionHandler(ServletRequestBindingException.class)
    public ResponseEntity<R<Void>> handleBinding(ServletRequestBindingException e) {
        String detail = e instanceof MissingServletRequestParameterException missing
                ? "缺少必填参数: " + missing.getParameterName()
                : "请求缺少必填项";
        log.warn("请求绑定失败 {}", detail);
        return badRequest(detail);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<R<Void>> handleUnreadableBody(HttpMessageNotReadableException e) {
        // 刻意不把解析器原文透给客户端：Jackson 的异常里带着类名与报文分片位置，
        // 属于内部结构。日志里留全量，客户端只拿一句能指导行动的说明。
        log.warn("请求体无法解析: {}", e.getMessage());
        return badRequest("请求体不是合法的 JSON");
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<R<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        String detail = "参数 " + e.getName() + " 的取值类型不正确";
        log.warn("参数类型不匹配 {}", detail);
        return badRequest(detail);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<R<Void>> handleMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        log.warn("请求方法不支持: {}", e.getMethod());
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(R.fail(AgentErrorCode.METHOD_NOT_ALLOWED.getCode(),
                        "该资源不支持 " + e.getMethod() + " 方法"));
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<R<Void>> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException e) {
        log.warn("请求内容类型不支持: {}", e.getContentType());
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .body(R.fail(AgentErrorCode.MEDIA_TYPE_UNSUPPORTED.getCode(),
                        "不支持的内容类型，请使用 application/json"));
    }

    /**
     * 路径打错。
     *
     * <p>注意这条在 Spring Boot 3.2 以后才有：此前访问一个不存在的路径不会抛异常，
     * 现在会抛 {@link NoResourceFoundException}。而它一旦被兜底吸收，
     * 404 就变成了 500 —— 这会让 CDN、浏览器缓存、监控探针的错误语义全部失真。
     */
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<R<Void>> handleNoResource(NoResourceFoundException e) {
        log.warn("请求的资源不存在: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(R.fail(AgentErrorCode.RESOURCE_NOT_FOUND.getCode(), "请求的资源不存在"));
    }

    private static ResponseEntity<R<Void>> badRequest(String detail) {
        return ResponseEntity.badRequest()
                .body(R.fail(AgentErrorCode.PARAM_INVALID.getCode(), detail));
    }

    /**
     * 兜底。
     *
     * <p>刻意<b>不回传原始异常信息</b>给客户端：堆栈和 SQL 片段是最常见的
     * 信息泄漏途径。用户拿到的是 traceId，排查靠它去捞日志。
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<R<Void>> handleUnexpected(Exception e) {
        log.error("未预期异常", e);
        return ResponseEntity.internalServerError().body(R.fail(
                "B9999", "服务内部错误，请稍后重试，并在反馈时提供 traceId"));
    }

    /**
     * 业务错误码 → HTTP 状态码。
     *
     * <p>按"责任方"归类，而不是逐条写死：
     * <pre>
     *   A0xxx 用户端  参数/方法/路径/内容类型/认证/权限/配额  → 400 / 405 / 404 / 415 / 401 / 403 / 429
     *   B0xxx 系统    能力不可用、超时      → 5xx（网关应视为自身故障）
     *   C0xxx 第三方  上游供应商故障        → 502（网关可做熔断与重试）
     * </pre>
     */
    private static HttpStatus httpStatusOf(String code) {
        if (code == null) {
            return HttpStatus.INTERNAL_SERVER_ERROR;
        }
        return switch (code) {
            case "A0001" -> HttpStatus.BAD_REQUEST;
            case "A0002" -> HttpStatus.METHOD_NOT_ALLOWED;
            case "A0003" -> HttpStatus.NOT_FOUND;
            case "A0004" -> HttpStatus.UNSUPPORTED_MEDIA_TYPE;
            case "A0401" -> HttpStatus.UNAUTHORIZED;
            case "A0402", "A0403" -> HttpStatus.FORBIDDEN;
            case "A0404" -> HttpStatus.NO_CONTENT;
            // 限流与配额都归 429：对客户端而言行为一样（现在别发，等等再来），
            // 区别只在等待时长，那个由 message 与 Retry-After 表达。
            case "A0501", "A0502" -> HttpStatus.TOO_MANY_REQUESTS;
            case "C0101", "C0102" -> HttpStatus.BAD_GATEWAY;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
    }
}
