package com.tradehub.app.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * 启动时预置的库存种子数据。
 *
 * <h2>为什么库存种子走配置而不是硬编码在代码里</h2>
 * 「有哪些 SKU、各有多少件」是运营数据，不是业务规则。硬编码进 Java 之后，
 * 每次换一批测试数据都要改代码重新编译 —— 而改动它的动机与业务逻辑毫无关系。
 * 放进配置还有一个好处：联调报告里可以原样贴出当时用的 YAML，
 * 让"这次压测用的是多少库存"变成一个可复现的事实，而不是"大概是 100 件吧"。
 *
 * <p>{@code seed} 的键是 SKU 编码，值是<b>总量</b>（预扣量从 0 开始）。
 * 用 {@code Map} 而不是 {@code List<SeedItem>} 是因为 SKU 编码天然唯一，
 * 用 Map 能让 YAML 里写重复键时直接被绑定器拒绝（重复的 item 会静默覆盖，前者不会）。
 *
 * @param seed SKU 编码 -> 总量
 */
@ConfigurationProperties(prefix = "tradehub.stock")
public record StockSeedProperties(Map<String, Integer> seed) {

    public StockSeedProperties {
        seed = seed == null ? Map.of() : Map.copyOf(seed);
    }
}
