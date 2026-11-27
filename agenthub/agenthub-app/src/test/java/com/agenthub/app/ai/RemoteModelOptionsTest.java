package com.agenthub.app.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 远端模型配置项的守卫。
 *
 * <p>这些断言看起来琐碎，但每一条都对应一种"配错了却不会立刻报错"的形态：
 * 末尾多一个斜杠会拼出 {@code //embeddings}（有些网关 404、有些正常）；
 * 维度漏配会让 pgvector 的列宽变成一个猜出来的数；
 * 重试次数配得过大只是把"对端挂了"变成"我们挂得更慢"。
 */
@DisplayName("远端模型配置：默认值 / 校验 / 端点拼接 / 密钥自述")
class RemoteModelOptionsTest {

    private static RemoteModelOptions options(String baseUrl, String apiKey, int dimension, int attempts) {
        return new RemoteModelOptions(baseUrl, apiKey, "gpt-4o-mini",
                "text-embedding-3-small", dimension, Duration.ofSeconds(20), attempts);
    }

    @Test
    @DisplayName("末尾斜杠被规范化：不会拼出 //embeddings")
    void trailingSlashIsStripped() {
        assertThat(options("https://api.openai.com/v1/", "k", 8, 2).endpoint("/embeddings"))
                .isEqualTo("https://api.openai.com/v1/embeddings");
        assertThat(options("https://api.openai.com/v1", "k", 8, 2).endpoint("embeddings"))
                .as("参数少写一个斜杠也要能拼对")
                .isEqualTo("https://api.openai.com/v1/embeddings");
    }

    @Test
    @DisplayName("维度必须显式给出且为正 —— 它决定 pgvector 的列宽，不能靠猜")
    void dimensionIsMandatory() {
        assertThatThrownBy(() -> options("http://127.0.0.1:9", "k", 0, 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("embedding-dimension");
        assertThatThrownBy(() -> options("http://127.0.0.1:9", "k", -1, 2))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("尝试次数限制在 1..5：过大只是把'对端挂了'变成'我们挂得更慢'")
    void attemptsAreBounded() {
        assertThatThrownBy(() -> options("http://127.0.0.1:9", "k", 8, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-attempts");
        assertThatThrownBy(() -> options("http://127.0.0.1:9", "k", 8, 6))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(options("http://127.0.0.1:9", "k", 8, 1).maxAttempts()).isEqualTo(1);
        assertThat(options("http://127.0.0.1:9", "k", 8, 5).maxAttempts()).isEqualTo(5);
    }

    @Test
    @DisplayName("base-url / 模型名不能为空；超时必须为正")
    void requiredFieldsAreEnforced() {
        assertThatThrownBy(() -> options(" ", "k", 8, 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("base-url");
        assertThatThrownBy(() -> new RemoteModelOptions("http://x", "k", "", "m", 8,
                Duration.ofSeconds(5), 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("chat-model");
        assertThatThrownBy(() -> new RemoteModelOptions("http://x", "k", "c", "m", 8,
                Duration.ZERO, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout");
    }

    @Test
    @DisplayName("Key 可以为空（本机兼容端点不需要），此时不下发鉴权头")
    void blankApiKeyIsAllowedForKeylessEndpoints() {
        RemoteModelOptions keyless = options("http://127.0.0.1:11434/v1", "", 8, 1);
        assertThat(keyless.hasApiKey()).isFalse();
        assertThat(keyless.describe()).contains("key=未配置");
    }

    @Test
    @DisplayName("自述串只说明'已配置'与长度，不含密钥内容")
    void describeNeverContainsTheKey() {
        RemoteModelOptions withKey = options("http://127.0.0.1:9", "sk-abcdef0123456789", 8, 1);
        assertThat(withKey.describe())
                .contains("key=已配置(len=19)")
                .doesNotContain("sk-abcdef0123456789")
                .doesNotContain("sk-abc");
    }
}
