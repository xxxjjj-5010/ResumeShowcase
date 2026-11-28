package com.tradehub.app.product;

import com.tradehub.domain.product.ProductDetail;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 商品<b>展示素材</b>：品牌、评分、月销、服务标签、主图配色。
 *
 * <h2>它为什么不进 {@link ProductDetail}</h2>
 * 因为这两类数据变化的<B>节奏和责任人完全不同</B>：
 * <pre>
 *   ProductDetail   价格、标题、类目 —— 改动要过库存与订单校验，属于交易事实
 *   展示素材        评分、月销、主图、服务标签 —— 运营每天改，与下单链路无关
 * </pre>
 * 把后者塞进 {@code ProductDetail}，会让每一次装修都变成一次"商品数据变更"：
 * 走同一条缓存失效、同一条落库、同一个 {@code updatedAt}。而
 * {@code updatedAt} 一旦被装修污染，"这份缓存是哪一版"就再也说不清了
 * （见 {@code ProductDetail} 类注释里那段依赖时间戳的推理）。
 *
 * <p>所以它是一层<b>只读投影</b>：按标题查一张运营维护的表，
 * 查不到就返回空 —— 新上架但还没配素材的商品照常能被浏览和下单，
 * 只是卡片上没有评分与主图。这是真系统里最常见的一种降级。
 *
 * <h2>为什么按标题、而不是按 SKU 查</h2>
 * 同一款商品在压测配置下会被播种成多轮（{@code seed-count > 12} 时标题追加"（2）"），
 * 它们其实是<b>同一个型号</b>，评分与月销当然应该一样。
 * 按标题（去掉轮次后缀）查，天然把同一型号的多条 SKU 归到一起；
 * 按 SKU 查则要给每条都抄一份素材，且新增一条 SKU 就漏一份。
 */
public final class Merchandising {

    /**
     * 一件商品的展示素材。
     *
     * @param brand    品牌（卡片不单独占一行，详情弹层里显示）
     * @param rating   评分文本（保留一位小数；用字符串是因为前端不再做数值格式化）
     * @param reviews  累计评价数
     * @param sold30d  月销件数
     * @param tags     服务标签（包邮、免息这类，<b>不含</b>"直降 xx 元"—— 价格只能有一个来源）
     * @param accent   主图底色（卡片图块的浅色衬底）
     * @param keywords 搜索别名（"手表""运动表"这类口语词，标题里通常没有）
     */
    public record Merch(String brand,
                        String rating,
                        int reviews,
                        int sold30d,
                        List<String> tags,
                        String accent,
                        List<String> keywords) {

        public Merch {
            if (brand == null || brand.isBlank()) {
                throw new IllegalArgumentException("brand must not be blank");
            }
            if (rating == null || rating.isBlank()) {
                throw new IllegalArgumentException("rating must not be blank");
            }
            tags = tags == null ? List.of() : List.copyOf(tags);
            if (accent == null || accent.isBlank()) {
                accent = "#f2f4f7";
            }
            keywords = keywords == null ? List.of() : List.copyOf(keywords);
        }
    }

    /** 标题 -> 素材。键是 {@link #baseTitle} 归一化后的标题。 */
    private static final Map<String, Merch> BY_TITLE = Map.ofEntries(
            Map.entry("Apple iPhone 15 128GB 蓝色",
                    new Merch("Apple", "4.8", 128_400, 3_200,
                            List.of("顺丰包邮", "12期免息", "7天无理由"), "#e8eefb",
                            List.of("手机", "苹果手机", "5G 手机"))),
            Map.entry("小米 14 Ultra 16GB+512GB 黑色",
                    new Merch("小米", "4.7", 52_800, 1_800,
                            List.of("以旧换新", "顺丰包邮"), "#f4ece3",
                            List.of("手机", "安卓手机", "拍照手机", "徕卡"))),
            Map.entry("华为 MateBook X Pro 2026 微绒典藏版",
                    new Merch("华为", "4.8", 12_600, 420,
                            List.of("12期免息", "上门取送"), "#e6f0ec",
                            List.of("笔记本", "轻薄本", "电脑", "办公"))),
            Map.entry("Apple MacBook Air 13 英寸 M3 16GB+256GB 午夜色",
                    new Merch("Apple", "4.9", 23_400, 810,
                            List.of("正品保障", "以旧换新"), "#e7ebf3",
                            List.of("笔记本", "轻薄本", "电脑", "办公", "苹果"))),
            Map.entry("Apple iPad Pro 11 英寸 M4 256GB",
                    new Merch("Apple", "4.9", 76_300, 1_500,
                            List.of("教育优惠", "12期免息"), "#edf0f6",
                            List.of("平板", "平板电脑", "苹果平板", "画画"))),
            Map.entry("小米平板 6S Pro 12.4 英寸 8+256",
                    new Merch("小米", "4.6", 41_200, 2_100,
                            List.of("顺丰包邮", "价保 30 天"), "#f0f0f2",
                            List.of("平板", "平板电脑", "安卓平板", "追剧"))),
            Map.entry("索尼 WH-1000XM5 头戴式降噪耳机",
                    new Merch("索尼", "4.8", 96_400, 1_100,
                            List.of("7天无理由", "顺丰包邮"), "#eceff3",
                            List.of("耳机", "降噪耳机", "头戴耳机", "蓝牙耳机"))),
            Map.entry("Apple AirPods Pro 2 USB-C 版",
                    new Merch("Apple", "4.9", 231_000, 5_400,
                            List.of("12期免息", "顺丰包邮"), "#f2f4f7",
                            List.of("耳机", "无线耳机", "降噪耳机", "苹果耳机"))),
            Map.entry("韶音 OpenRun Pro 2 骨传导运动耳机",
                    new Merch("韶音", "4.6", 33_700, 900,
                            List.of("运动推荐", "顺丰包邮"), "#f6efe9",
                            List.of("耳机", "骨传导", "运动耳机", "跑步"))),
            Map.entry("Apple Watch Series 10 46mm GPS",
                    new Merch("Apple", "4.8", 58_900, 1_700,
                            List.of("12期免息", "以旧换新"), "#eef1f6",
                            List.of("手表", "智能手表", "运动手表", "苹果手表"))),
            Map.entry("华为 WATCH GT 5 Pro 46mm 钛金属",
                    new Merch("华为", "4.7", 44_100, 1_300,
                            List.of("顺丰包邮", "2年质保"), "#efece7",
                            List.of("手表", "智能手表", "运动手表", "长续航"))),
            Map.entry("佳明 Forerunner 265 音乐运动表",
                    new Merch("佳明", "4.7", 18_900, 380,
                            List.of("专业运动", "顺丰包邮"), "#e9f0f0",
                            List.of("手表", "运动手表", "跑步手表", "骑行"))));

    private Merchandising() {
    }

    /**
     * 标题 -> 主图文件名（不含扩展名）。文件放在 {@code static/products/<slug>.jpg}。
     *
     * <p>单独一张表而不是塞进 {@link Merch}：主图是"资源有没有准备好"的问题，
     * 缺失时前端退回线稿即可，不该让评分、标签这些结构化数据跟着一起空掉。
     *
     * <p>键用标题（已归一化轮次后缀）而不是 SKU：SKU 前缀是配置项
     * （{@code tradehub.product.seed-prefix}），换个前缀图就全 404 了。
     */
    private static final Map<String, String> IMAGE_BY_TITLE = Map.ofEntries(
            Map.entry("Apple iPhone 15 128GB 蓝色", "iphone-15"),
            Map.entry("小米 14 Ultra 16GB+512GB 黑色", "xiaomi-14-ultra"),
            Map.entry("华为 MateBook X Pro 2026 微绒典藏版", "matebook-x-pro"),
            Map.entry("Apple MacBook Air 13 英寸 M3 16GB+256GB 午夜色", "macbook-air-13"),
            Map.entry("Apple iPad Pro 11 英寸 M4 256GB", "ipad-pro-11"),
            Map.entry("小米平板 6S Pro 12.4 英寸 8+256", "xiaomi-pad-6s-pro"),
            Map.entry("索尼 WH-1000XM5 头戴式降噪耳机", "wh-1000xm5"),
            Map.entry("Apple AirPods Pro 2 USB-C 版", "airpods-pro-2"),
            Map.entry("韶音 OpenRun Pro 2 骨传导运动耳机", "openrun-pro-2"),
            Map.entry("Apple Watch Series 10 46mm GPS", "watch-series-10"),
            Map.entry("华为 WATCH GT 5 Pro 46mm 钛金属", "watch-gt-5-pro"),
            Map.entry("佳明 Forerunner 265 音乐运动表", "forerunner-265"));

    /**
     * 商品主图的站内地址；没有配图时返回空串（前端退回线稿）。
     *
     * <p>返回站内相对路径而不是外链：外链会被防盗链、会被广告拦截插件挡、
     * 离线演示时直接变破图。图跟着仓库走，一份静态资源就够了。
     */
    public static String imageUrl(ProductDetail product) {
        if (product == null) {
            return "";
        }
        String slug = IMAGE_BY_TITLE.get(baseTitle(product.title()));
        return slug == null ? "" : "/products/" + slug + ".jpg";
    }

    /** 查一件商品的展示素材；没配过（新上架 / 自定义 SKU）就返回空。 */
    public static Optional<Merch> of(ProductDetail product) {
        if (product == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_TITLE.get(baseTitle(product.title())));
    }

    /**
     * 去掉播种时追加的轮次后缀："（2）"、"（3）"……
     *
     * <p>只吃全角括号 + 纯数字，且必须在结尾 —— 商品标题里本来就可能有"（国行）"这种括号，
     * 用宽松的正则会把品牌名啃掉一半。
     */
    static String baseTitle(String title) {
        if (title == null) {
            return "";
        }
        String t = title.trim();
        int open = t.lastIndexOf("（");
        if (open <= 0 || !t.endsWith("）")) {
            return t;
        }
        String inner = t.substring(open + 1, t.length() - 1);
        if (inner.isEmpty() || !inner.chars().allMatch(Character::isDigit)) {
            return t;
        }
        return t.substring(0, open).trim();
    }
}
