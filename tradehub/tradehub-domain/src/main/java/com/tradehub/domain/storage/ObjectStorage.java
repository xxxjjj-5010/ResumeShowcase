package com.tradehub.domain.storage;

import java.time.Duration;
import java.util.Optional;

/**
 * 对象存储（窄端口）。真实现是 MinIO，替身是进程内的表。
 *
 * <h2>它为什么是一个端口，而不是直接调 SDK</h2>
 * 与本工程其它中间件同一条纪律：业务代码依赖的是<b>能力</b>（"把这份内容存起来、
 * 给我一个有期限的下载链接"），而不是某个 SDK 的类型。这样"没有 MinIO 也要能起进程、
 * 能跑测试"这条硬约束才成立 —— 关掉开关时装配的是替身，业务代码一行不改。
 *
 * <h2>为什么没有"列目录"</h2>
 * 列出桶里的对象不属于业务契约（它是排障动作，见自检端点对"内存实现可列举"的能力探测）。
 * 一个端口上的 {@code list} 会诱使业务代码写出"遍历所有发票"这种在大桶上必然出事的写法。
 *
 * <h2>键的合法性由 {@link ObjectKeys} 负责，端口不重复表达</h2>
 * 端口这里只说"键"，不说它的形状。真实现会再校验一次（契约不该能被绕过），
 * 但业务代码要看到的规则只有一处。
 */
public interface ObjectStorage {

    /**
     * 写入一份内容（覆盖同名键）。返回存储侧对该内容的描述。
     *
     * <p><b>覆盖是幂等的</b>：同一个键写两次，结果与写一次相同（内容以最后一次为准）。
     * 这也是没有 {@code append} 的原因 —— "往一个对象上追加"在对象存储里不是一个原子动作，
     * 实现它的唯一方式是"读出来、拼上、写回去"，而那正是本工程一直在避免的读改写竞态。
     *
     * @param key         对象键（须满足 {@link ObjectKeys#validate}）
     * @param content     内容字节
     * @param contentType MIME 类型；决定浏览器是"直接预览"还是"另存为"
     */
    StoredObject put(String key, byte[] content, String contentType);

    /** 取一份内容；不存在时为空。 */
    Optional<byte[]> get(String key);

    /** 查一份内容的描述（不取内容本身）；不存在时为空。 */
    Optional<StoredObject> stat(String key);

    /**
     * 键是否存在。
     *
     * <p>默认实现基于 {@link #stat}。之所以留在端口上而不是让调用方自己写
     * {@code stat(key).isPresent()}：存在性检查会被调用点用来<b>决定是否签发链接</b>，
     * 而这个判断需要能单独被测试断言（"不存在的对象不该签出链接"）。
     */
    default boolean exists(String key) {
        return stat(key).isPresent();
    }

    /** 删除一个键。<b>删除不存在的键不算失败</b>（幂等）。 */
    void delete(String key);

    /**
     * 签发一个<b>只读、有时效</b>的预签名 URL。
     *
     * <h2>为什么这个能力在端口上，而不是"由业务层拼 URL"</h2>
     * 预签名 URL 的签名必须由持有密钥的一方计算 —— 也就是存储侧。业务层见过密钥
     * 就意味着密钥要出现在业务代码的调用栈里，而"什么时候该签、签给谁看"是业务问题、
     * "怎么签"是存储问题，这两件事不该在同一个方法里。
     *
     * <h2>它为什么是"受控下发"的技术底座</h2>
     * 有它，"把对账文件给用户"就不需要让应用成为文件流的中转（既省带宽，也不需要在
     * 应用里处理分片下载 / Range 请求）。而<b>控制</b>体现在两处：
     * <ol>
     *   <li>签发<b>之前</b>由业务层校验调用方有没有资格拿这个键（订单归属）；</li>
     *   <li>链接带 {ttl} 到期即失效 —— 一次误发（贴进聊天记录、被爬虫抓到）的影响面
     *       被限制在这段时间内，而不是"永久可访问"。</li>
     * </ol>
     *
     * @param ttl 有效期。上限 {@value #MAX_PRESIGN_TTL_SECONDS} 秒（S3 SigV4 的硬限制），
     *            超过它会被拒绝而不是被截断 —— 静默截断会让"我明明签了 30 天"
     *            变成一个查不出来的现象。
     */
    String presignedGetUrl(String key, Duration ttl);

    /** S3 SigV4 对预签名 URL 有效期上限（7 天）。超过即拒绝签发。 */
    long MAX_PRESIGN_TTL_SECONDS = Duration.ofDays(7).toSeconds();

    /** 观测计数（供自检端点判读）。 */
    StorageStats stats();
}
