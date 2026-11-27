package com.agenthub.app.chat;

import com.agenthub.app.cache.ChatAnswerCache;
import com.agenthub.app.cache.SemanticCache;
import com.agenthub.core.react.AgentRequest;
import com.agenthub.core.react.AgentRun;
import com.agenthub.core.react.ProgressListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * 对话入口门面：在 {@link ChatService} 前面加一层语义缓存。
 *
 * <h2>为什么是一层门面，而不是把缓存塞进 ChatService</h2>
 * {@code ChatService.run} 的职责是"把一次对话跑完"，它的返回值 {@link AgentRun}
 * 描述的是<b>这次运行本身</b>（几轮、调了哪些工具、耗时多少）。
 * 缓存命中时这些量全部没有意义 —— 没有模型推理、没有工具调用。
 * 如果让 {@code ChatService} 自己返回一个"假的 AgentRun"，就等于让它的返回值
 * 同时承担两种语义，调用方看不出差别，日志里也会出现"0 轮 3 次工具调用"这种自相矛盾的记录。
 *
 * <p>所以缓存放在外面：命中时门面<b>构造</b>一个空步骤、0 轮的 AgentRun，
 * 并在 {@link Outcome} 里显式告诉调用方"这是缓存给的"。
 * 步骤留空而不是伪造，恰恰是让"这条是缓存"可被识别的方式。
 *
 * <h2>命中时为什么不推送任何进度事件</h2>
 * 缓存命中的耗时在毫秒级，没有任何"过程"可推送。硬造一个
 * "思考中 → 正在检索"的事件序列，是在欺骗前端：那会让前端把缓存命中渲染成
 * 一次完整的推理动画，用户等待时间反而变长，而这是我们唯一想省掉的东西。
 * 前端通过 {@code done} 事件里的 {@code cacheHit} 字段来区别呈现。
 */
@Component
public class ChatFacade {

    private static final Logger log = LoggerFactory.getLogger(ChatFacade.class);

    private final ChatService chatService;
    private final ChatAnswerCache cache;

    public ChatFacade(ChatService chatService, ChatAnswerCache cache) {
        this.chatService = chatService;
        this.cache = cache;
    }

    /**
     * 跑一次对话，优先走缓存。
     *
     * @param listener 进度监听器，缓存命中时不会被调用
     */
    public Outcome run(AgentRequest request, ProgressListener listener) {
        long startedAt = System.nanoTime();

        Optional<SemanticCache.Hit> hit = cache.lookup(request.tenantId(), request.question());
        if (hit.isPresent()) {
            SemanticCache.Hit cached = hit.get();
            long elapsed = (System.nanoTime() - startedAt) / 1_000_000L;
            log.info("语义缓存命中 session={} tenant={} 相似度={} 命中提问={} 耗时={}ms",
                    request.sessionId(), request.tenantId(),
                    String.format("%.4f", cached.similarity()), cached.matchedQuestion(), elapsed);
            AgentRun cachedRun = new AgentRun(
                    request.sessionId(),
                    request.tenantId(),
                    cached.answer(),
                    List.of(),
                    0,
                    AgentRun.TerminationReason.FINAL_ANSWER,
                    false,
                    elapsed);
            return new Outcome(cachedRun, true, cached.similarity());
        }

        AgentRun run = chatService.run(request, listener);
        boolean stored = cache.store(request.tenantId(), request.question(), run);
        if (stored) {
            log.debug("答案已写入语义缓存 session={} tenant={}", request.sessionId(), request.tenantId());
        }
        return new Outcome(run, false, 0d);
    }

    /**
     * 一次对话的结果。
     *
     * @param run        运行结果。缓存命中时步骤为空、轮数为 0，{@code reason} 为 {@code FINAL_ANSWER}
     * @param cacheHit   是否来自缓存
     * @param similarity 命中时的相似度；未命中为 0
     */
    public record Outcome(AgentRun run, boolean cacheHit, double similarity) {
    }
}
