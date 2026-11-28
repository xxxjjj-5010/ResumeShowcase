package com.tradehub.app.product;

import com.tradehub.domain.product.ProductDetail;

import java.time.Instant;

/**
 * 商品种子生成器。
 *
 * <p>内置 12 件商品，标题、价格、卖点都是可读的真实型号；超过 12 件时按模循环并追加编号，
 * 用于把商品数调到 200 条做读路径压测。
 *
 * <p>种子必须是下标的纯函数（同一组参数永远生成同一批商品），
 * 否则压测报告里的数字无法复现。
 */
public final class ProductSeed {

    /** 一件商品的静态规格。 */
    private record Spec(String title, String categoryId, long priceCents, String description) {
    }

    private static final Spec[] CATALOG = {
            new Spec("Apple iPhone 15 128GB 蓝色", "phone", 599900L,
                    "A16 仿生芯片，6.1 英寸超视网膜屏，4800 万像素主摄。支持双卡双待与 IP68 防水。"),
            new Spec("小米 14 Ultra 16GB+512GB 黑色", "phone", 649900L,
                    "骁龙 8 Gen3，徕卡四摄，2K 全等深微曲屏。支持 90W 有线快充。"),
            new Spec("华为 MateBook X Pro 2026 微绒典藏版", "laptop", 1099900L,
                    "14.2 英寸 3.1K 原色屏，整机 980g，酷睿 Ultra 9 处理器，双风扇散热。"),
            new Spec("Apple MacBook Air 13 英寸 M3 16GB+256GB 午夜色", "laptop", 899900L,
                    "M3 芯片，13.6 英寸液态视网膜显示屏，1.24kg 轻薄机身，最长 18 小时续航。"),
            new Spec("Apple iPad Pro 11 英寸 M4 256GB", "tablet", 799900L,
                    "M4 芯片，超精视网膜 XDR 显示屏，支持 Apple Pencil Pro 与妙控键盘。"),
            new Spec("小米平板 6S Pro 12.4 英寸 8+256", "tablet", 329900L,
                    "12.4 英寸 3K 屏，144Hz 刷新率，10000mAh 电池，支持 120W 快充。"),
            new Spec("索尼 WH-1000XM5 头戴式降噪耳机", "audio", 239900L,
                    "双芯降噪，30 小时续航，支持 LDAC 与多点连接。可折叠收纳。"),
            new Spec("Apple AirPods Pro 2 USB-C 版", "audio", 189900L,
                    "主动降噪，自适应通透模式，支持个性化空间音频与助听功能。"),
            new Spec("韶音 OpenRun Pro 2 骨传导运动耳机", "audio", 129800L,
                    "骨传导不入耳，IP55 防尘防水，10 小时续航，适合跑步与骑行。"),
            new Spec("Apple Watch Series 10 46mm GPS", "wearable", 319900L,
                    "更大更薄的机身，全天候视网膜屏，支持睡眠呼吸暂停检测与水上运动。"),
            new Spec("华为 WATCH GT 5 Pro 46mm 钛金属", "wearable", 248800L,
                    "蓝宝石玻璃表镜，14 天长续航，支持专业跑步与高尔夫模式。"),
            new Spec("佳明 Forerunner 265 音乐运动表", "wearable", 298000L,
                    "AMOLED 触屏，多频 GPS，训练准备度与跑步动态分析，13 天续航。"),
    };

    /** 更新时间的基准点。用固定值而不是 {@code Instant.now()}：种子必须逐字节可复现。 */
    private static final Instant BASE = Instant.parse("2026-01-01T00:00:00Z");

    private ProductSeed() {
    }

    /**
     * 生成第 {@code index} 个商品。下标超过 12 时循环取规格并追加编号后缀。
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
        Spec spec = CATALOG[index % CATALOG.length];
        String skuId = prefix + String.format("%04d", index);
        int round = index / CATALOG.length;
        String title = round == 0 ? spec.title() : spec.title() + "（" + (round + 1) + "）";
        return new ProductDetail(skuId, title, spec.priceCents(), spec.categoryId(), spec.description(),
                BASE.plusSeconds(index * 60L));
    }

    /** 商品总数（展示信息按下标轮转时需要它）。 */
    public static int size() {
        return CATALOG.length;
    }
}
