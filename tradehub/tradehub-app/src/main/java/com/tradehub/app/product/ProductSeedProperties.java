package com.tradehub.app.product;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 商品种子的配置（{@code tradehub.product.*}）。
 *
 * @param seedCount  启动时预置多少个商品（0 = 不预置，此时读接口会全部返回"商品不存在"）
 * @param seedPrefix SKU 前缀，实际编号为 {@code <prefix>0000}、{@code <prefix>0001}……
 */
@ConfigurationProperties(prefix = "tradehub.product")
public record ProductSeedProperties(Integer seedCount, String seedPrefix) {

    /** 默认不预置：一个会自己造数据的默认值，会让"表里为什么有东西"变成一个要翻代码才能回答的问题。 */
    public static final int DEFAULT_SEED_COUNT = 0;

    /** 默认前缀。给默认值是因为它单独出现（漏配 count）时无害，而 count 漏配时什么都播种不了。 */
    public static final String DEFAULT_SEED_PREFIX = "SKU-P";

    public int countOrDefault() {
        int value = seedCount == null ? DEFAULT_SEED_COUNT : seedCount;
        if (value < 0) {
            throw new IllegalStateException("tradehub.product.seed-count 不能为负，实际 " + value);
        }
        return value;
    }

    public String prefixOrDefault() {
        String value = seedPrefix;
        return value == null || value.isBlank() ? DEFAULT_SEED_PREFIX : value.trim();
    }
}
