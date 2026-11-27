package com.tradehub.app.web;

import com.tradehub.app.product.Merchandising;
import com.tradehub.common.api.R;
import com.tradehub.domain.product.ProductCatalog;
import com.tradehub.domain.product.ProductDetail;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/**
 * 商品目录读接口 —— 前端首页 / 商品列表页的唯一数据源。
 *
 * <h2>它与 {@code /api/products/{skuId}} 是两条<b>互不相干</b>的读路径</h2>
 * <pre>
 *   GET /api/catalog?page=0&size=20   目录：分页、永不缓存、可承受"翻页时数据在变"
 *   GET /api/products/{skuId}         详情：单条、多级缓存、被单飞回源与热点隔离保护
 * </pre>
 * 为什么不合成一个"既能列表又能详情"的接口：缓存只能按 key 命中，而分页查询没有 key。
 * 合在一起之后，缓存装饰器只能对其中一半生效，于是"缓存命中率"这个指标
 * 会变成一个说不清含义的数。拆开之后，两条路径各自的性能特征都能被单独量出来。
 *
 * <h2>分页参数为什么是 {@code page/size} 而不是 {@code offset/limit}</h2>
 * 因为这是给浏览器用的接口，而浏览器（以及所有分页器组件）想的是"第几页、每页几条"。
 * 让前端自己算 {@code offset = page * size} 意味着这个乘法在两个地方各写一次，
 * 而两边的取整规则一旦不同就会出现"第 3 页和第 4 页看到同样内容"。
 * 领域端口那一层仍然收 {@code offset/limit}（它对"页"这个概念一无所知），
 * 换算只发生在<b>这一个</b>地方。
 *
 * <h2>为什么 size 有上限</h2>
 * 一个前端传 {@code size=100000} 就足以把一次浏览变成一次全表扫描 ——
 * 而这类请求通常不是恶意的，是某次调试时手滑。夹到 200 比在文档里写"请勿超过 200"可靠。
 *
 * <h2>为什么返回 {@link Item} 而不是直接返回 {@code ProductDetail}</h2>
 * 目录是唯一需要"卡片长什么样"的页面：主图、评分、月销、服务标签。
 * 这些是运营素材（见 {@link Merchandising}），与交易事实分开维护；
 * 合并只发生在<b>出口这一层</b>，不让它污染领域记录，也不让它进缓存。
 * 合并是纯内存操作（一次查表），没有额外 IO。
 */
@RestController
@RequestMapping("/api/catalog")
public class CatalogController {

    /** 单页上限。与 {@link ProductCatalog.Page} 的"实现必须自行夹住"约定配合使用。 */
    private static final int MAX_SIZE = 200;

    private final ProductCatalog productCatalog;

    public CatalogController(ProductCatalog productCatalog) {
        this.productCatalog = productCatalog;
    }

    /**
     * @param page 页码，从 0 开始（负数会被夹到 0，而不是报错 —— 排障时手输参数很常见）
     * @param size 每页条数（1..{@value #MAX_SIZE}）
     */
    @GetMapping
    public R<Page> page(@RequestParam(defaultValue = "0") int page,
                        @RequestParam(defaultValue = "20") int size) {
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(size, MAX_SIZE));
        // 用 long 算偏移：page 是 int，page * size 在 page 很大时会溢出成负数，
        // 而负数偏移在 SQL 里是语法错误、在内存实现里会被夹成 0 —— 两种表现都不像"参数错了"。
        long offset = (long) safePage * safeSize;
        ProductCatalog.Page raw =
                productCatalog.page((int) Math.min(offset, Integer.MAX_VALUE), safeSize);

        List<Item> items = new ArrayList<>(raw.items().size());
        for (ProductDetail p : raw.items()) {
            items.add(Item.of(p));
        }
        return R.ok(new Page(items, raw.offset(), raw.limit(), raw.total(), raw.hasMore()));
    }

    /**
     * 目录卡片。
     *
     * <p>素材缺失时 {@code brand/rating/tags} 给中性值而不是 {@code null}：
     * 前端少一个判空分支，卡片也仍然能正常排版（只是没有评分行）。
     */
    public record Item(String skuId,
                       String title,
                       long priceCents,
                       String categoryId,
                       String description,
                       String brand,
                       String rating,
                       int reviews,
                       int sold30d,
                       List<String> tags,
                       String accent,
                       List<String> keywords,
                       String image) {

        static Item of(ProductDetail p) {
            String image = Merchandising.imageUrl(p);
            return Merchandising.of(p)
                    .map(m -> new Item(p.skuId(), p.title(), p.priceCents(), p.categoryId(),
                            p.description(), m.brand(), m.rating(), m.reviews(), m.sold30d(),
                            m.tags(), m.accent(), m.keywords(), image))
                    .orElseGet(() -> new Item(p.skuId(), p.title(), p.priceCents(),
                            p.categoryId(), p.description(), "", "", 0, 0,
                            List.of(), "#f2f4f7", List.of(), image));
        }
    }

    /** 一页目录。{@code hasMore} 与 {@link ProductCatalog.Page#hasMore()} 同义，前端据此决定翻页按钮状态。 */
    public record Page(List<Item> items, int offset, int limit, long total, boolean hasMore) {
    }
}
