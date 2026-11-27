package com.agenthub.core.react;

import com.agenthub.core.tool.ToolDescriptor;

import java.util.List;

/**
 * 交给模型的一步推理上下文。
 *
 * <h2>为什么要抽成一个对象，而不是拼个字符串就传下去</h2>
 * 因为"模型看到了什么"必须可被断言。Agent 最难排查的问题不是报错，而是
 * <b>模型的表现莫名其妙地变差</b> —— 这时候你需要能回答"这一轮它到底看到了什么"。
 * 用对象承载，单测里可以直接断言"第 2 轮的历史里必须包含第 1 轮的失败记录"，
 * 换成裸字符串就只能靠 {@code contains} 猜。
 *
 * <p>{@link #render()} 给出的是生产可用的 prompt 骨架；单测里的假模型客户端
 * 也可以用同一份渲染结果做断言。渲染与拼装分离，是让两边不会漂移的关键。
 *
 * @param round       当前是第几轮（1-based）
 * @param request     原始请求
 * @param tools       本轮<b>该租户有权使用</b>的工具清单（已过滤，不含他人工具）
 * @param history     此前所有工具调用记录，按时间正序
 * @param memoryContext 来自会话记忆的三级上下文（摘要 / 召回 / 窗口），可为空
 * @param retrievedSnippets 来自 RAG 混合检索的知识片段，可为空
 */
public record ModelContext(int round,
                           AgentRequest request,
                           List<ToolDescriptor> tools,
                           List<StepRecord> history,
                           String memoryContext,
                           List<String> retrievedSnippets) {

    public ModelContext {
        tools = tools == null ? List.of() : List.copyOf(tools);
        history = history == null ? List.of() : List.copyOf(history);
        retrievedSnippets = retrievedSnippets == null ? List.of() : List.copyOf(retrievedSnippets);
    }

    /** 是否处于首轮 —— 首轮没有观察记录，prompt 里不该出现空的"已知观察"段。 */
    public boolean isFirstRound() {
        return history.isEmpty();
    }

    /** 渲染给模型看的完整输入。 */
    public String render() {
        StringBuilder sb = new StringBuilder(1_024);

        sb.append("你是一个企业级智能体。你可以直接回答，也可以先调用工具获取信息后再回答。\n")
          .append("调用工具的规则：\n")
          .append("1. 只能使用下面列出的 capability，不要编造不存在的工具；\n")
          .append("2. 同一个 capability 用相同参数重复调用不会得到新信息，禁止重复调用；\n")
          .append("3. 信息足够时就给出最终答案，不要为了凑步数而继续调工具。\n\n");

        sb.append("【可用能力】\n");
        if (tools.isEmpty()) {
            sb.append("(无可用工具，请直接回答)\n");
        } else {
            for (ToolDescriptor t : tools) {
                sb.append("- ").append(t.capability())
                  .append("  实现: ").append(t.name())
                  .append("  来源: ").append(t.source())
                  .append('\n')
                  .append("  用途: ").append(t.description()).append('\n');
                if (t.inputSchema() != null && !t.inputSchema().isBlank()) {
                    sb.append("  参数: ").append(t.inputSchema()).append('\n');
                }
            }
        }

        if (memoryContext != null && !memoryContext.isBlank()) {
            sb.append("\n【历史对话】\n").append(memoryContext.strip()).append('\n');
        }

        if (!retrievedSnippets.isEmpty()) {
            sb.append("\n【检索到的知识】\n");
            for (int i = 0; i < retrievedSnippets.size(); i++) {
                sb.append('[').append(i + 1).append("] ").append(retrievedSnippets.get(i)).append('\n');
            }
        }

        if (!history.isEmpty()) {
            sb.append("\n【已执行的动作与观察】\n");
            for (StepRecord s : history) {
                sb.append(s.render()).append('\n');
            }
        }

        sb.append("\n【本轮用户问题】\n").append(request.question()).append('\n');
        sb.append("\n请只输出一个 JSON 对象，不要加任何代码块标记：\n")
          .append("{\"thought\":\"你的推理\",\"toolCalls\":[{\"capability\":\"...\",\"argsJson\":\"{...}\",\"reason\":\"为什么调\"}],\"finalAnswer\":\"信息已足够时的最终答案\"}\n")
          .append("若本轮不需要调工具，toolCalls 给空数组。");

        return sb.toString();
    }
}
