package com.tradehub.common.exception;

import java.io.Serial;

/**
 * 业务异常。
 *
 * <p>三条规则：
 * <ol>
 *   <li>不用异常做流程控制 —— try/catch 包裹正常分支是反模式；</li>
 *   <li>不吞异常 —— {@code catch (Exception e) {}} 是线上排查的头号杀手；</li>
 *   <li>捕获后要么处理，要么包装成 BizException 带上下文抛出，绝不原样 rethrow 丢失信息。</li>
 * </ol>
 *
 * <p>{@code retryable} 是给<b>上游</b>看的：库存扣减超时这类错误重试有意义，
 * 参数校验失败重试一万次也没用。上游凭这个字段决定是否投递到重试队列，
 * 而不是靠 catch 一个具体异常类型去猜。
 */
public class BizException extends RuntimeException {

    @Serial
    private static final long serialVersionUID = 1L;

    private final transient ErrorCode errorCode;
    private final boolean retryable;

    public BizException(ErrorCode errorCode) {
        this(errorCode, errorCode == null ? null : errorCode.getMessage(), false, null);
    }

    public BizException(ErrorCode errorCode, String detail) {
        this(errorCode, detail, false, null);
    }

    public BizException(ErrorCode errorCode, String detail, boolean retryable, Throwable cause) {
        super(detail, cause);
        this.errorCode = errorCode;
        this.retryable = retryable;
    }

    public static BizException of(ErrorCode errorCode) {
        return new BizException(errorCode);
    }

    public static BizException of(ErrorCode errorCode, String detail) {
        return new BizException(errorCode, detail);
    }

    public static BizException retryable(ErrorCode errorCode, String detail, Throwable cause) {
        return new BizException(errorCode, detail, true, cause);
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public String getCode() {
        return errorCode == null ? "-1" : errorCode.getCode();
    }

    public boolean isRetryable() {
        return retryable;
    }

    /**
     * 不打印调用栈：业务异常是"预期内的分支"，堆栈没有信息量。
     * 真正的意外（NPE 之类）由全局异常处理器兜底并打完整堆栈。
     */
    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
