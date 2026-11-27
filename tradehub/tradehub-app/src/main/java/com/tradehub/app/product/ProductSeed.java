package com.tradehub.app.product;

import com.tradehub.domain.product.ProductDetail;

import java.time.Instant;

/**
 * 商品种子的<b>确定性生成器</b>。
 *
 * <h2>为什么不把商品数据写在 application.yml 里（而库存种子是写在那里的）</h2>
 * 两者对"可复现"的要求不同：
 * <pre>
 *   库存种子   3 条，每条一个数字     —— 写进配置能让"这次压测用了多少库存"直接被贴进报告
 *   商品种子   几百条，每条一整行文本  —— 写进配置会让那一节有几千行，没人会去读，也就没人会去核对
 * </pre>
 * 所以商品改成"数量 + 前缀"两个参数 + 一个确定性工厂：同一组参数<b>永远生成同一批商品</b>
 * （编号、标题、价格、描述、更新时间全部是下标的纯函数）。
 * 于是"这次压测用的语料"仍然可以只靠两行配置复现，同时报告里不必贴几千行 YAML。
 *
 * <h2>描述刻意造到约 300 字节</h2>
 * 因为这条读路径要回答的是"缓存挡掉了多少<b>数据库工作量</b>"。若商品行小到几十字节，
 * 一行可能落在同一个数据页上，回源的代价被页缓存掩盖，量出来的"降幅"就会虚高 ——
 * 那是测量装置在替被测对象说话。把行造到与真实目录数据同一量级，
 * 之后的数字才有可比性。
 */
public final class ProductSeed {

    private static final String[] CATEGORIES = {"phone", "laptop", "tablet", "audio", "wearable"};

    /** 更新时间的基准点。用固定值而不是 {@code Instant.now()}：种子必须逐字节可复现。 */
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    private ProductSeed() {
    }

    /**
     * 生成第 {@code index} 个商品。
     *
     * @param prefix SKU 前缀（配置项 {@code tradehub.product.seed-prefix}）
     * @param index  下标，从 0 开始
     */
    public static ProductDetail at(String prefix, int index) {
        if (prefix == null || prefix.isBlank()) {
            throw new IllegalArgumentException("prefix must not be blank");
        }
        if (index < 0) {
            throw new IllegalArgumentException("index 不能为负，实际 " + index);
        }
        String skuId = prefix + String.format("%04d", index);
        String category = CATEGORIES[index % CATEGORIES.length];
        String title = "商品 " + skuId + "（" + category + "）";
        // 价格按 100 分（1 元）递增并取模，让价格也有区分度，便于断言"缓存没有把两个 SKU 串起来"。
        long priceCents = 9900L + (index % 500) * 100L;

        StringBuilder description = new StringBuilder(320);
        for (int segment = 0; segment < 4; segment++) {
            description.append("第").append(segment + 1).append("段说明：该商品属于")
                    .append(category).append("类目，规格与包装以实物为准，")
                    .append("支持七天无理由退换，商品编号 ").append(skuId)
                    .append("，售后服务以随货说明为准。 ");
        }
        return new ProductDetail(skuId, title, priceCents, category, description.toString(),
                BASE.plusSeconds(index * 60L));
    }
}
