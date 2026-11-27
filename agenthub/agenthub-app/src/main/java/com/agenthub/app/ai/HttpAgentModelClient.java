package com.agenthub.app.ai;

import com.agenthub.core.react.AgentModelClient;
import com.agenthub.core.react.ModelContext;
import com.agenthub.core.react.ModelDecision;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * 真实对话模型客户端 —— OpenAI 兼容的 {@code POST /chat/completions}。
 *
 * <h2>严格按 {@link AgentModelClient} 的契约实现</h2>
 * 接口注释里写了两条硬约定，这里逐条落实：
 * <ol>
 *   <li><b>不吞异常</b>：传输层失败直接抛，编排层据此记为 {@code MODEL_ERROR}；</li>
 *   <li><b>JSON 解析失败也抛</b>：模型返回不可解析的 JSON 是常态，但正确的处理位置
 *       在编排层（它可以重试一次），在这里"兜底返回一个空决策"会把真实原因
 *       掩盖成 {@code MODEL_STALLED}——一个看起来像是"模型不发话"、
 *       实际是"我们解析不了"的误诊。</li>
 * </ol>
 *
 * <h2>三个刻意的协议选择</h2>
 * <ul>
 *   <li><b>temperature = 0</b>：本工程的每一次对话都会被评测集与标定脚本复核，
 *       而"同一个问题两次回答不同"会让所有跨运行对比失去意义。
 *       确定性不是模型质量的取舍，是测量装置的要求。</li>
 *   <li><b>不发 {@code response_format: json_object}</b>：OpenAI 有这个参数，
 *       但自建/网关的兼容端点未必支持，而发了不支持的参数会直接 400。
 *       只靠 prompt 里的格式指令 + 这一层的显式解析，兼容面最大。</li>
 *   <li><b>整段 prompt 作为一条 user 消息</b>：{@link ModelContext#render()} 已经把
 *       工具清单、历史观察、格式要求全部渲染好了，它本身就是一个自洽的输入契约。
 *       在这里再拆成 system/user 两段，等于把渲染逻辑复制一遍 ——
 *       而那份复制品不会随着 render() 的演进而更新。</li>
 * </ul>
 *
 * <h2>为什么保留 {@code describe()}</h2>
 * 诊断接口需要回答"现在跑的到底是真模型还是替身"。这个问题在排障时是第一个要问的：
 * 一次"回答质量突然下降"如果是发生在切换实现的当天，原因基本就在这里。
 */
public final class HttpAgentModelClient implements AgentModelClient {

    /** OpenAI 兼容端点路径。 */
    static final String PATH = "/chat/completions";

    private static final Logger log = LoggerFactory.getLogger(HttpAgentModelClient.class);

    private final RemoteModelOptions options;
    private final HttpModelTransport transport;
    private final ObjectMapper mapper = new ObjectMapper();

    public HttpAgentModelClient(RemoteModelOptions options, HttpModelTransport transport) {
        this.options = options;
        this.transport = transport;
    }

    @Override
    public ModelDecision decide(ModelContext context) {
        String response = transport.postJson(PATH, renderMessages(context));
        String content = extractContent(response);
        return parseDecision(content);
    }

    /** 组装请求体。 */
    private String renderMessages(ModelContext context) {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", options.chatModel());
        body.put("temperature", 0);
        ArrayNode messages = body.putArray("messages");
        ObjectNode system = messages.addObject();
        system.put("role", "system");
        system.put("content", "你是一个企业级智能体的决策模块。"
                + "严格按用户消息里的格式要求输出，只输出一个 JSON 对象。");
        ObjectNode user = messages.addObject();
        user.put("role", "user");
        user.put("content", context.render());
        return body.toString();
    }

    /**
     * 取出助手回复的文本。
     *
     * <p>{@code choices[0].message.content} 缺失、非字符串或为空白，都当作异常：
     * 这三种情况都意味着"没有可解析的决策"，而按端口契约它必须以上抛的形式
     * 让编排层识别为模型错误，而不是悄悄变成一个空决策。
     */
    private String extractContent(String response) {
        try {
            JsonNode root = mapper.readTree(response);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new IllegalStateException("响应里没有 choices 数组");
            }
            JsonNode first = choices.get(0);
            String finishReason = first.path("finish_reason").asText("");
            if ("length".equals(finishReason)) {
                throw new IllegalStateException(
                        "模型输出被 max_tokens 截断（finish_reason=length），JSON 必然不完整");
            }
            JsonNode content = first.path("message").path("content");
            if (!content.isTextual() || content.asText().isBlank()) {
                throw new IllegalStateException("choices[0].message.content 为空或非文本");
            }
            return content.asText();
        } catch (IllegalStateException e) {
            throw new IllegalStateException("解析对话响应失败（" + e.getMessage() + "）："
                    + abbreviate(response), e);
        } catch (Exception e) {
            throw new IllegalStateException("解析对话响应失败（" + e.getClass().getSimpleName()
                    + "）：" + abbreviate(response), e);
        }
    }

    /**
     * 把助手回复解析成决策。
     *
     * <p>裸 JSON 之外还要容忍一层 {@code ```json … ```} 代码块：prompt 里明确要求
     * "不要加任何代码块标记"，但模型加围栏的概率在真实流量里相当高，
     * 而因为一层围栏就把整轮对话判成模型错误，代价明显大于这里多剥一层的成本。
     * 注意只剥最外层、且只在它确实是围栏时才剥，不做"从任意位置截取第一个 { 到最后一个 }"
     * 这种更宽松的猜测 —— 那种做法会把"模型输出了一段解释文字 + 一个 JSON"
     * 也当成合法输入，从而掩盖 prompt 失控这个真问题。
     */
    private ModelDecision parseDecision(String content) {
        String json = stripFence(content);
        JsonNode root;
        try {
            root = mapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("模型输出不是合法 JSON（" + e.getClass().getSimpleName()
                    + "）：" + abbreviate(content), e);
        }
        if (!root.isObject()) {
            throw new IllegalStateException("模型输出的 JSON 不是对象：" + abbreviate(content));
        }
        String thought = text(root, "thought");
        String finalAnswer = text(root, "finalAnswer");
        List<ModelDecision.ToolCall> calls = parseToolCalls(root.path("toolCalls"));
        return new ModelDecision(thought, calls, finalAnswer);
    }

    private List<ModelDecision.ToolCall> parseToolCalls(JsonNode node) {
        List<ModelDecision.ToolCall> calls = new ArrayList<>();
        if (!node.isArray()) {
            return calls;
        }
        for (JsonNode item : node) {
            String capability = text(item, "capability");
            if (capability == null || capability.isBlank()) {
                // 缺 capability 的动作无法执行（ToolInvoker 不认识"没说要调什么"），
                // 丢掉它并留下证据。这里不抛：一个格式坏掉的动作不该让整轮对话失败，
                // 因为同一轮里可能还有可用的 finalAnswer。
                log.warn("模型给出了缺少 capability 的工具动作，已忽略：{}", abbreviate(item.toString()));
                continue;
            }
            String argsJson = text(item, "argsJson");
            String reason = text(item, "reason");
            calls.add(new ModelDecision.ToolCall(capability, argsJson == null ? "{}" : argsJson, reason));
        }
        return calls;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() ? value.asText() : null;
    }

    private static String stripFence(String content) {
        String trimmed = content == null ? "" : content.trim();
        if (!trimmed.startsWith("```")) {
            return trimmed;
        }
        int firstNewline = trimmed.indexOf('\n');
        if (firstNewline < 0) {
            return trimmed;
        }
        String body = trimmed.substring(firstNewline + 1);
        int closing = body.lastIndexOf("```");
        return (closing < 0 ? body : body.substring(0, closing)).trim();
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "(空)";
        }
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= 400 ? flat : flat.substring(0, 400) + "…(截断)";
    }

    /** 自述串，进启动日志与诊断接口。 */
    public String describe() {
        return "http-chat(" + options.chatModel() + ")";
    }
}
