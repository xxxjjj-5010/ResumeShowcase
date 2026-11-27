package com.agenthub.app.web;

import com.agenthub.common.api.R;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

/**
 * 追踪 ID 过滤器。
 *
 * <p>为什么 Agent 平台比普通业务系统更需要它：一次对话会扇出成模型调用、
 * 多次工具调用、向量检索、可能还有跨进程的 MCP 请求，日志分散在十几个地方。
 * 用户能提供的只有一句"它答错了"，唯一能把整条链路串起来的锚点就是这个 traceId。
 *
 * <p>同时把它写回响应头，前端可以在报错弹窗里直接带上它 —— 让用户截图时
 * 顺手带上一个能定位问题的 ID，比事后追问"你当时问的是什么"可靠得多。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    private static final String HEADER = "X-Trace-Id";

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String traceId = request.getHeader(HEADER);
        if (traceId == null || traceId.isBlank()) {
            traceId = UUID.randomUUID().toString();
        }
        MDC.put(R.MDC_TRACE_ID, traceId);
        response.setHeader(HEADER, traceId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(R.MDC_TRACE_ID);
        }
    }

    /**
     * SSE 的异步派发不再重复设置。
     *
     * <p>返回 {@code true} 表示"异步派发时跳过本过滤器"。异步阶段跑的是
     * {@code AsyncContext} 的回调，此时响应头早已发出，再写一次没有意义，
     * 而 MDC 在那个线程上也已经是另一份了。
     */
    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return true;
    }
}
