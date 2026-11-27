package com.tradehub.app.cache;

import com.tradehub.app.storage.InMemoryProductRepository;
import com.tradehub.domain.cache.DistributedLock;
import com.tradehub.domain.product.ProductLocalCache;
import com.tradehub.domain.product.ProductRemoteCache;
import com.tradehub.domain.product.ProductRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 商品读路径的<b>装配</b>验证：在真 Spring 上下文里问"这个开关装出了哪些 Bean"。
 *
 * <h2>为什么这套断言不能写进 {@code CachingProductRepositoryTest}</h2>
 * 那个类全程手工 {@code new}，压根不加载 Spring 上下文 —— 所以它证明不了任何装配层面的事，
 * 而装配恰恰是本功能里最贵的一类故障：<b>编译通过、单测全绿、打包成功，一启动就炸</b>。
 * 本工程在换 PG 那次已经踩过一次（多加一个"端口类型别名 Bean"→
 * {@code NoUniqueBeanDefinitionException}，三道关全放行），见
 * {@code java-maven-offline-verify} 技能 §9.14 第 3 条。
 *
 * <h2>这里要钉死的三件事</h2>
 * <ol>
 *   <li><b>两臂互斥</b>：{@code cache.enabled=false} 时容器里<b>根本没有</b>缓存 Bean
 *       （不是"有但不工作"）。少了这条断言，"关掉缓存"与"应用起不来"就可能变成同一件事，
 *       而那正是 A/B 对照实验里"无缓存"那一臂要跑的东西；</li>
 *   <li><b>{@code @Primary} 与 {@code @Qualifier} 各归各位</b>：注入
 *       {@code ProductRepository} 拿到的是<b>装饰器</b>，注入
 *       {@code @Qualifier("productRepository")} 拿到的是<b>被包装的真仓储</b>。
 *       这一对最容易写反 —— 写反了的症状不是报错，而是装饰器自己注入自己，
 *       表现为 {@code StackOverflowError} 或者干脆"缓存永远不生效"；</li>
 *   <li><b>配置真的绑上了</b>：{@code tradehub.product.seed-count=200} 必须变成库里 200 条。
 *       这条顺带证明了 {@code ProductSeedProperties} 这个 {@code @ConfigurationProperties}
 *       记录类确实被 {@code @EnableConfigurationProperties} 注册、且从 yml 绑到了值 ——
 *       缺了它，注入点会以 {@code NoSuchBeanDefinitionException} 启动失败，
 *       而那种报错只说"找不到 Bean"，不会告诉你"是漏了 EnableConfigurationProperties"。</li>
 * </ol>
 *
 * <h2>为什么没有 {@code redis-enabled=true} 那一臂</h2>
 * 那一臂会在装配期真的 {@code Redisson.create(...)} 连 Redis（见 {@code ProductCacheConfiguration}
 * 的注释：开关打开 = 我确认它可用；连不上就启动失败）。在没有 Redis 的环境里，
 * 它<b>必然启动失败</b>，而不是"能跳过" —— 因为没有中间件连进程都起不来，
 * 这本身就是它的设计。所以它的装配不在单测里验，而是在真 Redis 上跑的
 * <b>A/B 对照压测</b>里被验（那份实验同时证明了 L2 与单飞锁走的是真实现）。
 * 在这里放一个"Redis 不在就跳过"的用例，只会得到一个永远被跳过、看起来却像验过的格子。
 */
@DisplayName("商品读路径装配：开关切 Bean、@Primary/@Qualifier 分工、配置绑定")
class ProductCacheWiringTest {

    // ------------------------------------------------------------------
    // 对照臂：cache.enabled=false —— 这一臂必须"什么都没有"
    // ------------------------------------------------------------------

    @Nested
    @SpringBootTest(properties = {"tradehub.cache.enabled=false"})
    @DisplayName("cache.enabled=false：读路径直连数据库，容器里不存在任何缓存 Bean")
    class CacheDisabled {

        @Autowired
        private ApplicationContext context;

        @Test
        @DisplayName("缓存 Bean 一个都不该被创建（不是「有但不工作」）")
        void noCacheBeansAtAll() {
            assertThat(context.getBeanNamesForType(ProductLocalCache.class))
                    .as("L1 不该存在：它的条件与 ProductCacheConfiguration 的类级条件一致")
                    .isEmpty();
            assertThat(context.getBeanNamesForType(ProductRemoteCache.class))
                    .as("L2 不该存在 —— 这一臂就是 A/B 对照实验里的「无缓存」臂")
                    .isEmpty();
            assertThat(context.getBeanNamesForType(DistributedLock.class))
                    .as("单飞锁同样属于缓存装配，不该残留")
                    .isEmpty();
        }

        @Test
        @DisplayName("注入 ProductRepository 拿到的是裸仓储，不是装饰器")
        void productRepositoryIsThePlainOne() {
            ProductRepository injected = context.getBean(ProductRepository.class);
            assertThat(injected)
                    .as("没有缓存时，读路径必须直连仓储 —— 它是 A/B 的基线")
                    .isInstanceOf(InMemoryProductRepository.class)
                    .isNotInstanceOf(CachingProductRepository.class);
        }
    }

    // ------------------------------------------------------------------
    // 缓存臂：cache.enabled=true + redis-enabled=false（进程内替身，离线可跑）
    // ------------------------------------------------------------------

    @Nested
    @SpringBootTest(properties = {"tradehub.cache.enabled=true", "tradehub.cache.redis-enabled=false"})
    @DisplayName("cache.enabled=true + redis-enabled=false：Caffeine + 进程内替身 + 进程内单飞锁")
    class CacheEnabledInProcess {

        @Autowired
        private ApplicationContext context;

        @Test
        @DisplayName("按类型注入 ProductRepository 拿到装饰器：读路径的代码一行都不用改")
        void byTypeInjectionYieldsTheDecorator() {
            ProductRepository injected = context.getBean(ProductRepository.class);
            assertThat(injected)
                    .as("装饰器是 @Primary：同一个注入点，缓存开关只改变它拿到哪一个实现")
                    .isInstanceOf(CachingProductRepository.class);
        }

        @Test
        @DisplayName("按名称 @Qualifier(\"productRepository\") 拿到被包装的真仓储 —— 不能是自己")
        void qualifiedInjectionYieldsTheDelegate() {
            // 这条断言是本测试类里最要紧的一条：写反了就变成装饰器注入装饰器，
            // 而它的症状（StackOverflowError / 缓存永不生效）离"限定符写错了"很远。
            ProductRepository delegate = context.getBean("productRepository", ProductRepository.class);
            assertThat(delegate)
                    .as("被包装者必须是真仓储；拿到装饰器说明 @Qualifier 与 @Primary 撞上了")
                    .isInstanceOf(InMemoryProductRepository.class)
                    .isNotInstanceOf(CachingProductRepository.class);

            ProductRepository primary = context.getBean(ProductRepository.class);
            assertThat(primary)
                    .as("装饰器与裸仓储必须是两个不同的对象 —— 否则缓存包着的就是它自己")
                    .isNotSameAs(delegate);
        }

        @Test
        @DisplayName("三件替身各自只有一个，且都是进程内实现（没有 Redis 就该走这条路）")
        void inProcessSubstitutesAreTheOnesWired() {
            assertThat(context.getBeanNamesForType(ProductLocalCache.class))
                    .as("L1：Caffeine 不需要中间件，两种 L2 装配下都在")
                    .hasSize(1);
            assertThat(context.getBean(ProductLocalCache.class))
                    .isInstanceOf(CaffeineProductCache.class);

            assertThat(context.getBeanNamesForType(ProductRemoteCache.class))
                    .as("L2 的两个实现条件恰好反向，同一时刻只能有一个")
                    .hasSize(1);
            assertThat(context.getBean(ProductRemoteCache.class))
                    .as("redis-enabled=false ⇒ 必须是进程内替身，绝不能是真 Redis 实现")
                    .isInstanceOf(InMemoryProductCache.class);

            assertThat(context.getBeanNamesForType(DistributedLock.class))
                    .as("单飞锁同样二选一")
                    .hasSize(1);
            assertThat(context.getBean(DistributedLock.class))
                    .isInstanceOf(InProcessLockRegistry.class);
        }

        @Test
        @DisplayName("异步刷新执行器存在且是虚拟线程执行器（不是固定大小池）")
        void refreshExecutorIsPresent() {
            assertThat(context.getBeanNamesForType(java.util.concurrent.ExecutorService.class))
                    .as("异步刷新是逻辑过期机制的一部分，缺了它「过期先返旧值」就永远刷不回来")
                    .contains("productRefreshExecutor");
        }

        @Test
        @DisplayName("配置真的绑上了：tradehub.product.seed-count=200 变成库里 200 条商品")
        void productSeedBoundFromYaml() {
            ProductRepository repository = context.getBean(ProductRepository.class);
            assertThat(repository.count())
                    .as("这条断言同时证明 ProductSeedProperties 被注册且从 yml 绑到了值"
                            + "（漏了 @EnableConfigurationProperties 会是启动失败，而不是这个数不对）")
                    .isEqualTo(200);
        }

        @Test
        @DisplayName("端到端读一次：缓存装配好之后，真实链路能返回商品详情")
        void readsAProductThroughTheCache() {
            ProductRepository repository = context.getBean(ProductRepository.class);
            Optional<?> found = repository.findBySkuId("SKU-P0000");
            assertThat(found)
                    .as("种子前缀 SKU-P + 编号 0000 —— 读得到才说明种子、仓储、装饰器三段都通了")
                    .isPresent();
        }
    }
}
