package com.agenthub.app.ai;

import com.agenthub.app.kb.KbSearchTool;
import com.agenthub.core.react.AgentModelClient;
import com.agenthub.core.react.ModelContext;
import com.agenthub.core.react.ModelDecision;
import com.agenthub.core.react.StepRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 规则驱动的模型客户端 —— 真实 LLM 的<b>离线替身</b>。
 *
 * <h2>为什么需要它，以及它的边界在哪</h2>
 * ReAct 循环、工具降级、超时熔断、RRF 融合这些逻辑，正确性取决于
 * <b>模型给出各种不合预期的输出时系统怎么办</b>：它只思考不行动怎么办、
 * 它重复调同一个工具怎么办、它调一个越权能力怎么办、它连调三次都失败怎么办。
 *
 * <p>用真模型来测这些分支是不可能的 —— 你没法要求 GPT "这次请输出一个越权的能力名"，
 * 也没法让它稳定地在第 3 轮失败。所以测试里必然要有可控的假模型。
 * 与其让每个测试各写一个私有假实现，不如把它做成一个正式组件：
 * 它同时承担两个职责 —— <b>单测里的可控假模型</b>，以及<b>没有 API Key 时的本地可跑替身</b>。
 *
 * <p><b>它不是产品的一部分。</b>它是固定规则，不会理解问题，
 * 只做三件事：判断要不要查库 → 查一次 → 把检索结果复述成答案。
 * 上线时把 {@code agenthub.ai.provider} 切成 {@code openai} 就会换成真实模型，
 * 换掉的是这一个类，ReAct 循环、工具治理、权限校验一行都不用动 ——
 * 这也正是把模型抽象成 {@link AgentModelClient} 这个单方法接口的意义。
 */
public class OfflineRuleModelClient implements AgentModelClient {

    /** 判定为寒暄的问题长度上限（含），超过就当成真问题去查库。 */
    private static final int SMALL_TALK_MAX_LENGTH = 8;

    private static final Set<String> GREETINGS = Set.of(
            "你好", "您好", "hi", "hello", "hey", "在吗", "谢谢", "多谢", "thanks", "thank you");

    private final ObjectMapper mapper = new ObjectMapper();

    @Override
    public ModelDecision decide(ModelContext context) {
        String question = context.request().question();
        List<StepRecord> history = context.history() == null ? List.of() : context.history();

        // 第一轮：决定要不要查库。寒暄没必要付一次检索成本。
        if (history.isEmpty()) {
            if (isSmallTalk(question)) {
                return ModelDecision.answer("识别为寒暄，无需检索",
                        "你好，我是企业知识助手。可以问我差旅报销、年假、订单退款、接口限流这类问题。");
            }
            return ModelDecision.act("这个问题需要事实依据，先查企业知识库再回答",
                    new ModelDecision.ToolCall(KbSearchTool.CAPABILITY, argsJson(question),
                            "先取事实依据，避免凭记忆编造"));
        }

        StepRecord last = history.get(history.size() - 1);

        // 工具挂了就如实说 —— 这是 Agent 最容易被做坏的地方：模型倾向于"尽力回答"，
        // 于是在没有依据时开始编造。宁可拒答。
        if (!last.succeeded()) {
            return ModelDecision.answer("检索失败，如实告知而不是编造",
                    "知识检索当前不可用（" + last.failure() + "）。"
                            + "我无法给出有依据的回答，请稍后重试或联系管理员。");
        }

        List<String> snippets = extractSnippets(last.observation());
        if (snippets.isEmpty()) {
            return ModelDecision.answer("知识库无命中，明确拒答",
                    "企业知识库中没有找到与这个问题相关的内容。"
                            + "我不能凭猜测回答，建议补充关键词，或联系对应业务方确认。");
        }

        StringBuilder answer = new StringBuilder("根据企业知识库检索结果：\n");
        for (int i = 0; i < snippets.size(); i++) {
            answer.append(i + 1).append(". ").append(snippets.get(i)).append('\n');
        }
        answer.append("\n以上内容来自知识库原文，如需具体条款请告知文档名称。");
        return ModelDecision.answer("基于检索到的片段作答，并标注来源", answer.toString());
    }

    /** 从 {@code kb.search} 的结构化输出里取出可读片段。 */
    private List<String> extractSnippets(String observation) {
        List<String> snippets = new ArrayList<>();
        if (observation == null || observation.isBlank()) {
            return snippets;
        }
        try {
            JsonNode hits = mapper.readTree(observation).path("hits");
            if (!hits.isArray()) {
                return snippets;
            }
            for (JsonNode hit : hits) {
                String snippet = hit.path("snippet").asText("");
                if (!snippet.isEmpty()) {
                    snippets.add(snippet);
                }
            }
        } catch (Exception e) {
            // 工具返回了解析不了的东西：当作"没拿到可用信息"，而不是把异常抛出去中断整轮
            return List.of();
        }
        return snippets;
    }

    private String argsJson(String question) {
        ObjectNode node = mapper.createObjectNode();
        node.put("q", question);
        return node.toString();
    }

    private static boolean isSmallTalk(String question) {
        if (question == null) {
            return false;
        }
        String normalized = question.trim().toLowerCase();
        return normalized.length() <= SMALL_TALK_MAX_LENGTH && GREETINGS.contains(normalized);
    }
}
