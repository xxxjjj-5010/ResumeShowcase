package com.tradehub.common.api;

import com.tradehub.common.exception.ErrorCode;
import org.slf4j.MDC;

import java.io.Serializable;

/**
 * 统一返回结构。
 *
 * <p>约定：{@code code == 0} 表示成功，非 0 表示失败。前端报错时直接上报 {@code traceId}，
 * 服务端凭它定位整条调用链，避免"用户说报错了但我们查不到"。
 *
 * <p>用 record 而非 Lombok POJO：不可变、无反射、序列化行为确定。
 */
public record R<T>(int code, String message, T data, String traceId, long timestamp) implements Serializable {

    /** 全局链路 ID 在 MDC 中的 key，与日志 pattern 中的 %X{traceId} 对应。 */
    public static final String MDC_TRACE_ID = "traceId";

    private static final int SUCCESS_CODE = 0;

    private static String currentTraceId() {
        return MDC.get(MDC_TRACE_ID);
    }

    public static <T> R<T> ok() {
        return ok(null);
    }

    public static <T> R<T> ok(T data) {
        return new R<>(SUCCESS_CODE, "success", data, currentTraceId(), System.currentTimeMillis());
    }

    public static <T> R<T> fail(ErrorCode ec) {
        return fail(ec.getCode(), ec.getMessage());
    }

    /**
     * 失败时带一段只给研发看的细节，例如下游返回的原始报文。
     * 注意：这段 detail 面向研发，不直接展示给终端用户，避免内部信息泄露。
     */
    public static <T> R<T> fail(ErrorCode ec, String detail) {
        String msg = (detail == null || detail.isBlank()) ? ec.getMessage() : ec.getMessage() + ": " + detail;
        return fail(ec.getCode(), msg);
    }

    public static <T> R<T> fail(String code, String message) {
        return new R<>(parseCode(code), message, null, currentTraceId(), System.currentTimeMillis());
    }

    public boolean isSuccess() {
        return code == SUCCESS_CODE;
    }

    /**
     * 错误码是形如 "A0301" 的字符串，但返回体里用 int 更省空间，取其中全部数字位：A0301 -> 301。
     * 无法解析时兜底成 -1，绝不抛异常 —— 统一返回体的构造过程本身不能再失败。
     */
    private static int parseCode(String code) {
        if (code == null) {
            return -1;
        }
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c >= '0' && c <= '9') {
                digits.append(c);
            }
        }
        if (digits.isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(digits.toString());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
