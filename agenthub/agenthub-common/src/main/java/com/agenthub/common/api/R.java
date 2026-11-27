package com.agenthub.common.api;

import com.agenthub.common.exception.AgentErrorCode;
import org.slf4j.MDC;

import java.io.Serializable;

/**
 * 统一返回结构。{@code code == "0"} 表示成功。
 *
 * <p>{@code traceId} 在 Agent 场景的价值比普通业务系统更高：一次对话可能牵扯
 * 模型调用、多次工具调用、向量检索、MCP 远端服务，出问题时用户只会说"它答错了"。
 * 让前端把 traceId 一起报上来，才能把整条链路捞出来。
 *
 * <h2>为什么 code 是字符串而不是数字</h2>
 * 错误码的字母前缀承载的是<b>责任方</b>（A=用户端 / B=系统 / C=第三方，见
 * {@link AgentErrorCode}），前端据此决定提示文案，网关据此决定要不要熔断。
 * 一旦把前缀剥掉只留数字，{@code B0101}（工具全不可用）和 {@code C0101}
 * （MCP 服务端不可达）会一起塌成 {@code 101} —— 两个完全不同的处置动作
 * 变成同一个信号，而且这种冲突是静默的，加新错误码时才会以"偶发判断错"的形式暴露。
 */
public record R<T>(String code, String message, T data, String traceId, long timestamp) implements Serializable {

    public static final String MDC_TRACE_ID = "traceId";

    /** 成功码。用字符串 "0" 与业务码的形态保持一致，避免前端做类型判断。 */
    public static final String SUCCESS_CODE = "0";

    private static String currentTraceId() {
        return MDC.get(MDC_TRACE_ID);
    }

    public static <T> R<T> ok() {
        return ok(null);
    }

    public static <T> R<T> ok(T data) {
        return new R<>(SUCCESS_CODE, "success", data, currentTraceId(), System.currentTimeMillis());
    }

    public static <T> R<T> fail(AgentErrorCode ec) {
        return fail(ec.getCode(), ec.getMessage());
    }

    public static <T> R<T> fail(AgentErrorCode ec, String detail) {
        String msg = (detail == null || detail.isBlank()) ? ec.getMessage() : ec.getMessage() + ": " + detail;
        return fail(ec.getCode(), msg);
    }

    public static <T> R<T> fail(String code, String message) {
        return new R<>(code == null ? "UNKNOWN" : code, message, null,
                currentTraceId(), System.currentTimeMillis());
    }

    public boolean isSuccess() {
        return SUCCESS_CODE.equals(code);
    }
}
