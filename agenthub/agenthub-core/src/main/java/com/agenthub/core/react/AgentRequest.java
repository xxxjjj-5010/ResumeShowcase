package com.agenthub.core.react;

import java.util.List;
import java.util.Map;

/**
 * 一次 Agent 请求。
 *
 * @param sessionId 会话 ID，用于记忆隔离；同一会话的并发请求应由上层串行化
 * @param tenantId  租户 ID，所有工具调用与检索都必须带上它做隔离
 * @param userId    用户 ID，用于权限判定与审计
 * @param question  用户问题原文
 */
public record AgentRequest(String sessionId, String tenantId, String userId, String question) {

    public AgentRequest {
        if (sessionId == null || sessionId.isBlank()) {
            throw new IllegalArgumentException("sessionId must not be blank");
        }
        if (tenantId == null || tenantId.isBlank()) {
            throw new IllegalArgumentException("tenantId must not be blank");
        }
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question must not be blank");
        }
    }

    /** 便于测试与日志的短描述。 */
    public String describe() {
        String q = question.length() > 40 ? question.substring(0, 40) + "…" : question;
        return "session=" + sessionId + ", tenant=" + tenantId + ", q=" + q;
    }

    /** 工具调用时透传给工具实现的上下文，避免工具签名里塞一堆散参数。 */
    public Map<String, String> attributes() {
        return Map.of("tenantId", tenantId, "userId", userId == null ? "" : userId,
                "sessionId", sessionId);
    }

    /** 供上层做审计日志的字段列表。 */
    public List<String> auditKeys() {
        return List.of("sessionId", "tenantId", "userId");
    }
}
