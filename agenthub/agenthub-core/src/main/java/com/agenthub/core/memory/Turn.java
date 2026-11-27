package com.agenthub.core.memory;

/**
 * 会话中的一轮消息。
 *
 * <p>{@code tokens} 在构造时就定下来，而不是每次用的时候再算一遍：
 * 记忆裁剪是每轮对话都要走的路径，重复计算同一段文本的 token 是纯粹的浪费；
 * 更重要的是，估算器一旦可替换，"这条消息值多少 token"就会在替换前后不一致，
 * 导致预算账目对不上。
 *
 * @param role     角色
 * @param content  文本内容
 * @param atMillis 发生时间（毫秒），用于召回时的"新旧"裁决
 * @param tokens   估算 token 数，构造时由 {@link TokenEstimator} 算出
 */
public record Turn(Role role, String content, long atMillis, int tokens) {

    public Turn {
        if (role == null) {
            throw new IllegalArgumentException("role must not be null");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("content must not be blank");
        }
        if (tokens < 0) {
            throw new IllegalArgumentException("tokens must not be negative");
        }
    }

    /** 用指定估算器构造。 */
    public static Turn of(Role role, String content, long atMillis, TokenEstimator estimator) {
        return new Turn(role, content, atMillis, estimator.estimate(content));
    }

    /** 渲染成对话记录里的一行，供拼 prompt 使用。 */
    public String render() {
        return role.label() + ": " + content;
    }

    /** 角色。 */
    public enum Role {

        USER("用户"),
        ASSISTANT("助手"),
        /** 工具调用结果。它同样是对话历史的一部分，也会吃掉 token 预算。 */
        TOOL("工具");

        private final String label;

        Role(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }
}
