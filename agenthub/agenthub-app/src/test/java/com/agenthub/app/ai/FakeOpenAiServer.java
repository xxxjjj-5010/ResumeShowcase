package com.agenthub.app.ai;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * 一个真实监听 TCP 端口的 <b>OpenAI 兼容端点替身</b>，只用于测试。
 *
 * <h2>为什么不是 mock，而是真起一个 HTTP 服务</h2>
 * 这一层要验证的东西<b>恰好都是"在进程边界上"的事</b>：
 * <ul>
 *   <li>请求真的发到了 {@code /embeddings} 而不是别的路径；</li>
 *   <li>{@code Authorization} 头到底带没带、格式对不对；</li>
 *   <li>超时是不是在配置的时间内抛出来；</li>
 *   <li>5xx 之后有没有真的重发、4xx 之后有没有真的不重发；</li>
 *   <li>中文经 JSON 编码再解码之后还是不是原来的字。</li>
 * </ul>
 * 这些用 mock 框架去"验证某个方法被调用了"是验不到的 —— mock 能告诉你
 * "我们调了 transport.postJson"，但告诉不了你"发出去的字节长什么样、
 * 对端回 500 之后我们的行为是什么"。用 JDK 自带的 {@code HttpServer} 起一个
 * 本地端口，上面每一件都变成可断言的事实，而且不需要任何第三方依赖、不联网。
 *
 * <h2>用的是 JDK 自带的服务器</h2>
 * {@code com.sun.net.httpserver} 自 JDK 6 起随 JDK 发布。测试期引 mockito 或
 * wiremock 都能做同一件事，但前者给不了"真端口"，后者是一个新的依赖面
 * —— 而这里的全部需求就是"收一个请求、按脚本回一个响应"。
 *
 * <p>处理函数由调用方给出（{@link Reply} 里可以带延迟），所以同一份替身能演
 * "正常返回"、"401"、"500 后成功"、"慢到超时"这几种剧本。
 * 每一次请求都会被记下来（{@link #requests()}），重试次数因此可断言。
 */
public final class FakeOpenAiServer implements AutoCloseable {

    /** 收到的一次请求。 */
    public record Request(String method, String path, String body, Map<String, String> headers) {

        /** 头名大小写不敏感（HTTP 头本身就是大小写不敏感的，别在测试里赌。）。 */
        public String header(String name) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name)) {
                    return e.getValue();
                }
            }
            return null;
        }
    }

    /** 要回的响应。{@code delayMillis} 用来制造超时。 */
    public record Reply(int status, String body, long delayMillis) {

        public static Reply ok(String body) {
            return new Reply(200, body, 0);
        }

        public static Reply status(int status, String body) {
            return new Reply(status, body, 0);
        }
    }

    private final HttpServer server;
    private final List<Request> recorded = Collections.synchronizedList(new ArrayList<>());

    public FakeOpenAiServer(Function<Request, Reply> script) {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException("无法在本机起测试用 HTTP 服务", e);
        }
        server.createContext("/", exchange -> handle(exchange, script));
        // 显式给一个<b>守护线程</b>池，理由有两条：
        //  1) 超时用例的处理函数会刻意 sleep 到超过客户端超时。若用默认执行器
        //     （单线程、非守护），那个 sleep 会拖住测试 JVM 的退出；
        //  2) 守护线程 + 线程池让"服务已 close 但仍有 handler 在睡"不构成残留。
        server.setExecutor(Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "fake-openai");
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
    }

    private void handle(HttpExchange exchange, Function<Request, Reply> script) throws IOException {
        Map<String, String> headers = new LinkedHashMap<>();
        exchange.getRequestHeaders().forEach((k, v) -> {
            if (!v.isEmpty()) {
                headers.put(k, v.get(0));
            }
        });
        String body = readBody(exchange);
        Request request = new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                body, headers);
        recorded.add(request);

        Reply reply = script.apply(request);
        if (reply.delayMillis() > 0) {
            try {
                Thread.sleep(reply.delayMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        byte[] payload = reply.body() == null ? new byte[0] : reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(reply.status(), payload.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(payload);
        }
    }

    private static String readBody(HttpExchange exchange) throws IOException {
        try (InputStream in = exchange.getRequestBody()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** 服务地址，可直接作为 {@code agenthub.model.remote.base-url}。 */
    public URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    public String baseUrl() {
        return uri().toString();
    }

    /** 迄今为止收到的全部请求，按到达顺序。 */
    public List<Request> requests() {
        synchronized (recorded) {
            return List.copyOf(recorded);
        }
    }

    public int requestCount() {
        return recorded.size();
    }

    public Request lastRequest() {
        List<Request> all = requests();
        if (all.isEmpty()) {
            throw new IllegalStateException("还没有收到任何请求");
        }
        return all.get(all.size() - 1);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ------------------------------------------------------------------
    // 两个"模型"的响应构造器 —— 供向量与对话两侧共用
    // ------------------------------------------------------------------

    /** 拼一个 OpenAI 形状的向量响应。 */
    public static String embeddingResponse(float[] vector) {
        StringBuilder sb = new StringBuilder("{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,\"embedding\":[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        return sb.append("]}],\"model\":\"toy\"}").toString();
    }

    /** 拼一个 OpenAI 形状的对话响应。{@code finishReason} 用来演"被截断"。 */
    public static String chatResponse(String content, String finishReason) {
        return "{\"id\":\"chatcmpl-toy\",\"object\":\"chat.completion\",\"choices\":[{\"index\":0,"
                + "\"message\":{\"role\":\"assistant\",\"content\":"
                + quote(content)
                + "},\"finish_reason\":" + quote(finishReason) + "}]}";
    }

    public static String chatResponse(String content) {
        return chatResponse(content, "stop");
    }

    /**
     * 玩具向量：<b>只有单字、没有二元组</b>，维度由调用方指定。
     *
     * <p>它不是"另一个生产可用模型"，而是刻意造出来的<b>另一个向量空间</b>，
     * 用于回答一个问题：把同一批语料放进另一个空间，标定出来的阈值还是原来那个数吗？
     *
     * <p>为什么用"去掉二元组"来代表另一个空间：它改变的是<b>模型的判别力</b>，
     * 而这正是阈值赖以存在的东西 —— 组内相似度整体抬高，原本靠词序区分开的
     * 两条不同提问会变得更像。真实的换模型（256 维哈希 → 1536 维商用 embedding）
     * 同样会整体改变相似度的分布，只是方向与幅度不可预知；
     * 这里用一个可复现、离线、无依赖的方式把那个"不可预知"具体化。
     */
    public static float[] toyUnigramEmbedding(String text, int dim) {
        float[] vector = new float[dim];
        if (text == null || text.isEmpty()) {
            return vector;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            int hash = Character.toLowerCase(c) * 31 + 7;
            int index = Math.floorMod(hash, dim);
            float sign = ((hash >>> 8) & 1) == 0 ? 1f : -1f;
            vector[index] += sign;
        }
        double sum = 0d;
        for (float v : vector) {
            sum += v * (double) v;
        }
        if (sum > 0d) {
            float norm = (float) Math.sqrt(sum);
            for (int i = 0; i < dim; i++) {
                vector[i] /= norm;
            }
        }
        return vector;
    }

    private static String quote(String value) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
