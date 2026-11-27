package com.tradehub.app.web;

import com.tradehub.common.api.R;
import com.tradehub.common.exception.TradeErrorCode;
import com.tradehub.domain.product.ProductDetail;
import com.tradehub.domain.product.ProductRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 商品详情读接口 —— 多级缓存与热点隔离挂在这条路径上。
 *
 * <h2>⚠️ 它注入的是端口，不是"带缓存的仓储"</h2>
 * 缓存是一个装饰器（{@code CachingProductRepository}），它在缓存打开时被注册为
 * {@code ProductRepository} 的 {@code @Primary} 实现。所以这个类<b>完全不知道缓存存在</b>。
 *
 * <p>这一点是压测可解释性的前提：A/B 两臂跑的是<b>同一份字节码</b>，
 * 区别只在容器里注册的是装饰器还是裸仓储。若这里写成"先查缓存、未命中再查库"，
 * 那么"关掉缓存"就需要另一条代码分支，两臂的差值里就会混着代码路径差异 ——
 * 而那种差值无法归因。
 *
 * <h2>为什么"商品不存在"也返回 HTTP 200</h2>
 * 与下单接口同一条约定（见 {@link OrderController}）：这是一次<b>成功的请求处理</b>，
 * 结论是"这个商品不存在"。用 404 表达会让网关与前端 SDK 把一次业务结论当成路由错误 ——
 * 而 404 通常还会被 CDN / 网关缓存，于是"刚上架的商品看不到"会持续到缓存过期。
 *
 * <h2>这条路径为什么没有"按条件查列表"的接口</h2>
 * 因为那类查询无法被"按 SKU 精确缓存"覆盖，接上缓存反而会变成
 * "缓存里放了一堆查不中的 key"。留一个不可缓存的查询口子在那里，
 * 迟早会有人用它来回答"首页要显示什么" —— 那是一个完全不同的问题
 * （需要的是排行榜缓存，不是详情缓存）。
 */
@RestController
@RequestMapping("/api/products")
public class ProductController {

    private final ProductRepository productRepository;

    public ProductController(ProductRepository productRepository) {
        this.productRepository = productRepository;
    }

    @GetMapping("/{skuId}")
    public R<ProductDetail> get(@PathVariable String skuId) {
        return productRepository.findBySkuId(skuId)
                .map(R::ok)
                .orElseGet(() -> R.fail(TradeErrorCode.PRODUCT_NOT_FOUND, "skuId=" + skuId));
    }
}
