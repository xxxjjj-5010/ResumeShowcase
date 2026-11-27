package com.agenthub.app.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;

/**
 * OpenAI 兼容端点的 HTTP 传输层 —— 两个真实现（对话 / 向量）共用的那一层。
 *
 * <h2>抽出来的理由</h2>
 * 超时、重试、鉴权头、错误映射、密钥脱敏这五件事，在"调对话模型"和"调向量模型"里
 * 是<b>逐字相同</b>的。各写一遍的结果不是重复劳动，而是两份会漂移的策略：
 * 一处改了超时、另一处没改，而症状是"偶发超时只在问答路径出现、检索路径看不到"。
 *
 * <h2>用 JDK 自带的 HttpClient，不引任何 HTTP 客户端库</h2>
 * {@code java.net.http.HttpClient} 在 JDK 11 起是标准库，本工程是 Java 21。
 * 引 OkHttp / Apache HttpClient 要付出三样代价：多一个依赖面、多一次与 Spring 的
 * 版本对账、以及"到底谁的线程池在发包"这件事变得需要查文档。
 * 而这里需要的只是"发一个 JSON POST、拿回字符串、能设超时"。
 *
 * <h2>重试策略：只重试"大概没被处理"的失败</h2>
 * <table border="1">
 *   <tr><th>情况</th><th>重试</th><th>理由</th></tr>
 *   <tr><td>连接失败 / 连接超时 / 读超时</td><td>是</td>
 *       <td>请求很可能根本没到对端</td></tr>
 *   <tr><td>429 / 5xx</td><td>是</td>
 *       <td>对端明确说"我这边有问题"，且响应体里没有可用结果</td></tr>
 *   <tr><td>其它 4xx（400/401/403/404…）</td><td><b>否</b></td>
 *       <td>请求本身有问题，重试只会把同一个错误再犯一遍，
 *           而且会把"配置错了"掩盖成"偶发失败"</td></tr>
 * </table>
 *
 * <p><b>关于重复计费</b>：超时重试存在"对端其实已经算过费"的可能。
 * 这是刻意的取舍 —— 一次超时的代价（用户看到失败）通常高于一次重复的 token 费用。
 * 需要严格不重发就把 {@code max-attempts} 设为 1，这个旋钮是显式暴露的。
 *
 * <h2>密钥绝不进日志、也不进异常消息</h2>
 * 两处都要脱敏：请求头不可能被打印（我们不打印请求），但对端可能在响应体里
 * 回显 Key（某些网关会把请求原样放进 error 里）。所以错误消息<b>先脱敏再截断</b>，
 * 顺序不能反 —— 先截断会把 Key 截成一半，反而更难从日志里核对是否泄漏。
 */
public final class HttpModelTransport {

    private static final Logger log = LoggerFactory.getLogger(HttpModelTransport.class);

    /** 错误消息里保留的响应体长度。太长会把日志冲爆，太短看不出原因。 */
    private static final int BODY_EXCERPT_LIMIT = 500;

    private static final String REDACTED = "***";

    private final RemoteModelOptions options;
    private final HttpClient client;

    public HttpModelTransport(RemoteModelOptions options) {
        this.options = options;
        this.client = HttpClient.newBuilder()
                .connectTimeout(options.timeout())
                // 不跟随重定向：Authorization 头会随重定向被转发，而对端可以用一个 302
                // 把 Bearer 令牌引到另一台主机上。这里宁可让重定向变成一次可见的失败
                // （非 2xx 会带着状态码抛出来），也不要静默地把 Key 发到别处。
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * 发一个 JSON POST，返回响应体。
     *
     * @param path     以 {@code /} 开头的路径
     * @param jsonBody 请求体（已是 JSON 文本）
     * @return 响应体文本
     * @throws Failure 所有尝试都失败，或对端返回非 2xx
     */
    public String postJson(String path, String jsonBody) {
        String url = options.endpoint(path);
        Failure last = null;

        for (int attempt = 1; attempt <= options.maxAttempts(); attempt++) {
            try {
                HttpResponse<String> response =
                        client.send(buildRequest(url, jsonBody), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    return response.body();
                }
                boolean retryable = status == 429 || status >= 500;
                Failure failure = new Failure(status, url, excerpt(response.body()), retryable);
                if (!retryable) {
                    throw failure;
                }
                last = failure;
                log.warn("远端模型返回 {}（第 {}/{} 次），{}", status, attempt, options.maxAttempts(),
                        attempt < options.maxAttempts() ? "将重试" : "不再重试");
            } catch (HttpTimeoutException e) {
                last = new Failure(-1, url, "读超时（" + options.timeout() + "）", true);
                log.warn("远端模型读超时（第 {}/{} 次）", attempt, options.maxAttempts());
            } catch (IOException e) {
                last = new Failure(-1, url, describe(e), true);
                log.warn("远端模型连接失败（第 {}/{} 次）：{}", attempt, options.maxAttempts(), describe(e));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new Failure(-1, url, "调用被中断", false);
            }
        }
        // maxAttempts ≥ 1（构造期已校验），所以循环至少执行一次；
        // 走到这里必然是"每一次都以可重试失败告终"，last 一定非 null。
        // 仍写出兜底分支：把不可能发生的情况变成一个可读的错误，而不是 NPE。
        throw last != null ? last : new Failure(-1, url, "未发起任何尝试", false);
    }

    private HttpRequest buildRequest(String url, String jsonBody) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(options.timeout())
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        if (options.hasApiKey()) {
            builder.header("Authorization", "Bearer " + options.apiKey());
        }
        return builder.build();
    }

    /**
     * 脱敏：把 Key 的任何出现替换成 {@code ***}。
     *
     * <p>长度阈值保护：太短的 Key（例如本机端点的 {@code "x"}）在正文里随机出现的概率
     * 不低，无脑替换会把正常内容打成马赛克。所以只在 Key 长度 ≥ 8 时才做替换 ——
     * 真实密钥远长于此，而短到会误伤的"密钥"本身也不构成秘密。
     */
    String redact(String text) {
        if (text == null || !options.hasApiKey() || options.apiKey().length() < 8) {
            return text;
        }
        return text.replace(options.apiKey(), REDACTED);
    }

    private String excerpt(String body) {
        String safe = redact(body);
        if (safe == null) {
            return "";
        }
        String flat = safe.replaceAll("\\s+", " ").trim();
        return flat.length() <= BODY_EXCERPT_LIMIT ? flat : flat.substring(0, BODY_EXCERPT_LIMIT) + "…(截断)";
    }

    private static String describe(IOException e) {
        return e.getClass().getSimpleName() + ": " + e.getMessage();
    }

    /**
     * 一次调用失败。
     *
     * <p>刻意继承 {@code RuntimeException} 而不是受检异常：{@code AgentModelClient}
     * 的契约就是"抛出的异常被编排层识别为 MODEL_ERROR"，受检异常会迫使每个调用点
     * 写一遍没有信息量的 {@code catch/rethrow}。
     *
     * <p>消息里<b>只有</b>状态码、URL 与脱敏后的响应体摘录。构造时即完成脱敏，
     * 而不是靠调用方记得处理 —— 异常一旦被抛出，就没法保证它会被怎么打印。
     */
    public static final class Failure extends RuntimeException {

        private final int status;
        private final String url;
        private final String detail;
        private final boolean retryable;

        Failure(int status, String url, String detail, boolean retryable) {
            super("远端模型调用失败: status=" + status + " url=" + url + " detail=" + detail);
            this.status = status;
            this.url = url;
            this.detail = detail;
            this.retryable = retryable;
        }

        public int status() {
            return status;
        }

        public String url() {
            return url;
        }

        public String detail() {
            return detail;
        }

        /** 是否属于"再试一次可能就好了"的类别。已重试用尽，这里只用于诊断与告警分级。 */
        public boolean retryable() {
            return retryable;
        }
    }
}
