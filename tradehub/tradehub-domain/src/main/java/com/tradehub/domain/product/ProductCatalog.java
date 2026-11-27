package com.tradehub.domain.product;

import java.util.List;

/**
 * 商品<b>目录</b>（分页浏览）—— 与 {@link ProductRepository}（按 SKU 取详情）刻意分开的第二个读端口。
 *
 * <h2>为什么不是给 {@code ProductRepository} 加一个 {@code page()} 方法</h2>
 * 因为那会破坏那个端口存在的<b>唯一理由</b>：它被一个缓存装饰器包着
 * （{@code CachingProductRepository}），而装饰器能工作的前提是"每个方法都按 key 命中"。
 * 分页查询没有 key 可言（{@code offset=0,limit=20} 与 {@code offset=20,limit=20} 是不同的结果，
 * 且任何一次下单都会让后面所有页错位），把它塞进被缓存的端口，等于在缓存里放一堆
 * 永远不会再命中的 key —— 这正是 {@code ProductController} 类注释里那段
 * "这条路径为什么没有按条件查列表的接口"警告的东西。
 *
 * <p>分成两个端口之后，两件事各自成立：
 * <pre>
 *   /api/products/{skuId}   走多级缓存，热点隔离、单飞回源   ← 详情
 *   /api/catalog            永不缓存，直接读（或读内存快照）  ← 目录
 * </pre>
 * 目录页的访问频率远低于详情页，缓存它的收益本来也抵不过"缓存与真实列表不一致"的代价
 * （用户看到第 2 页有个商品，点进去却是"商品不存在"）。
 *
 * <h2>为什么返回 {@code total} 而不是只返回一页</h2>
 * 前端要渲染分页器，需要知道总条数。让它"多翻一页直到空"是一种常见的省事写法，
 * 但那样每翻一页都要多打一次请求，而且最后一页的边界在并发上架/下架时永远不稳定。
 */
public interface ProductCatalog {

    /**
     * 取一页商品。
     *
     * @param offset 从 0 开始
     * @param limit  每页条数（实现必须自行夹到上限，不能信任调用方）
     */
    Page page(int offset, int limit);

    /**
     * @param items  本页商品（按 SKU 升序，保证分页稳定）
     * @param offset 请求的偏移
     * @param limit  实际生效的每页条数（可能被实现夹小）
     * @param total  总条数
     */
    record Page(List<ProductDetail> items, int offset, int limit, long total) {

        public Page {
            items = items == null ? List.of() : List.copyOf(items);
            if (offset < 0) {
                throw new IllegalArgumentException("offset 不能为负，实际 " + offset);
            }
            if (limit <= 0) {
                throw new IllegalArgumentException("limit 必须为正，实际 " + limit);
            }
        }

        /** 是否还有下一页。前端据此决定"加载更多"按钮的状态。 */
        public boolean hasMore() {
            return (long) offset + items.size() < total;
        }
    }
}
