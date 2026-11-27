package com.agenthub.common.exception;

import java.io.Serial;

/**
 * Agent 平台业务异常。
 *
 * <p>{@code retryable} 对 Agent 场景尤其重要：工具失败时上游要判断
 * "换个工具重试"还是"直接告诉模型这条路走不通"。把它做成字段而不是让调用方 catch 具体异常类型，
 * 是为了让降级逻辑保持数据驱动。
 */
public class AgentException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final String code;
    private final boolean retryable;

    public AgentException(AgentErrorCode errorCode) {
        this(errorCode, errorCode.getMessage(), false, null);
    }

    public AgentException(AgentErrorCode errorCode, String detail) {
        this(errorCode, detail, false, null);
    }

    public AgentException(AgentErrorCode errorCode, String detail, boolean retryable, Throwable cause) {
        super(detail, cause);
        this.code = errorCode.getCode();
        this.retryable = retryable;
    }

    public static AgentException of(AgentErrorCode errorCode) {
        return new AgentException(errorCode);
    }

    public static AgentException of(AgentErrorCode errorCode, String detail) {
        return new AgentException(errorCode, detail);
    }

    public static AgentException retryable(AgentErrorCode errorCode, String detail, Throwable cause) {
        return new AgentException(errorCode, detail, true, cause);
    }

    public String getCode() {
        return code;
    }

    public boolean isRetryable() {
        return retryable;
    }

    /**
     * 这次失败的责任方是不是调用方（错误码 {@code A} 段）。
     *
     * <p>与 {@link #isRetryable()} 是<b>两个正交的维度</b>，别混用：
     * {@code retryable} 回答"换个实现/等一会儿再试有没有用"，
     * 而这个方法回答"这次失败的账该记在谁头上"。
     * 一个失败可以既不重试也不是调用方的错（例如参数非法属于前者，模型超时属于后者）。
     *
     * <p>调用方责任的失败必须与原样上抛、且不计入工具健康度，理由见
     * {@link AgentErrorCode#isCallerFault()}。
     */
    public boolean isCallerFault() {
        return AgentErrorCode.isCallerFault(code);
    }
}
