package com.tradehub.app.config;

import com.tradehub.domain.mq.DelayLevel;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 订单超时关单相关配置。
 *
 * <h2>为什么这里要"配置非法就启动失败"，而不是回落到默认值</h2>
 * 延迟档位是一个<b>会被 broker 静默曲解</b>的参数：RocketMQ 4.9.x 只认 1..18，
 * 越界值不会报错，而是被当成 1 秒档 ——
 * 于是"30 分钟后关单"变成"下单 1 秒后关单"，用户刚下单就被取消，且日志里一切正常。
 *
 * <p>所以非法值必须在<b>装配期</b>炸掉。这与工程里其它地方"能兜就兜"的取向相反，
 * 但不是双标：兜底只在"兜得住、且兜出来的结果仍然正确"时才是对的。
 * 这里兜出来的结果（1 秒关单）是错的，那么"启动不起来"反而是更安全的失败方式 ——
 * 它把一次线上事故换成了一次部署失败。
 *
 * <p>另一个细节：字段用包装类型 {@link Integer} 而不是 {@code int}。
 * {@code record} 没有默认值，缺配置时 {@code int} 会直接拿到 0 ——
 * 而 0 恰好是一个"看起来像合法数字"的值（它只是不在 1..18 内），
 * 报错信息会变成"档位必须在 1..18 之间，实际传入 0"，
 * 完全看不出真正的原因是<b>这段上下文根本没有配置源</b>。
 */
@ConfigurationProperties(prefix = "tradehub.order")
public record OrderTimeoutProperties(Integer timeoutDelayLevel) {

    /**
     * 取出并校验延迟档位；未配置时用 {@link DelayLevel#MINUTES_30}。
     *
     * @throws IllegalStateException 档位非法（含显式配成 0 / 越界 / 负数）
     */
    public int requireValidDelayLevel() {
        int level = timeoutDelayLevel == null ? DelayLevel.MINUTES_30 : timeoutDelayLevel;
        if (!DelayLevel.isValid(level)) {
            throw new IllegalStateException(
                    "tradehub.order.timeout-delay-level 配置非法：" + DelayLevel.rangeError(level)
                            + "；未配置时会使用默认档位 " + DelayLevel.MINUTES_30
                            + "(" + DelayLevel.describe(DelayLevel.MINUTES_30) + ")，"
                            + "当前读到的是 " + timeoutDelayLevel + "。"
                            + "若这个值是 0，通常意味着这段上下文根本没有配置源（而不是配错了）。");
        }
        return level;
    }
}
