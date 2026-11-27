package com.agenthub.app.chat;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 一次对话请求。
 *
 * @param tenantId  租户 ID。生产环境<b>不该由前端传</b>，而应从 JWT 解析后落到
 *                  {@code TenantContext}；这里留成入参是为了让本地不用签发 Token 就能验证
 * @param sessionId 会话 ID，用于关联历史与记忆；为空时按匿名会话处理
 * @param userId    用户 ID，用于配额与审计
 * @param question  用户问题
 */
public record ChatRequest(
        @NotBlank(message = "tenantId 不能为空")
        String tenantId,

        String sessionId,

        String userId,

        @NotBlank(message = "question 不能为空")
        @Size(max = 2000, message = "问题长度不能超过 2000 字")
        String question) {
}
