package com.agenthub.app.doc;

import java.time.Duration;

/**
 * 文档对象存储（窄端口）—— 真实现是 MinIO / S3，替身是进程内 Map。
 *
 * <h2>为什么端口上只有"写"和"签一个下载地址"，没有"读"</h2>
 * 因为文件下发<b>不经过应用服务器</b>：应用只负责签发一个带签名的 URL，
 * 浏览器拿着它直连对象存储。这条链路的好处是应用不再为文件流量付带宽与线程，
 * 坏处是它改变了"鉴权发生在哪"这件事：
 * <pre>
 *   经应用读取：  每次下载都会经过鉴权代码  → 令牌失效立刻生效
 *   预签名直连：  鉴权只发生在签发那一刻    → URL 一旦签发，谁拿着都能下，直到过期
 * </pre>
 * 所以端口上<b>不提供 {@code get()}</b>：只要存在一个"直接从存储读内容"的方法，
 * 就一定会有调用点绕过归属校验（因为那条路更短），而它的后果是
 * "任何登录用户都能下载别人的文件" —— 这类越权不会报错，只会安静地发生。
 *
 * <h2>归属校验因此必须发生在签发之前</h2>
 * 见 {@link DocumentService#presignDownload}。这不是"顺手加一个 if"，
 * 而是"预签名"这个机制的必然要求：签名之后应用就失去了对这次访问的控制权。
 *
 * <h2>过期时间有硬上限</h2>
 * S3 SigV4 的预签名最长 7 天。实现必须在构造期就拒绝超过上限的配置，
 * 而不是在签发时静默截断 —— 截断会让"我明明配了 30 天"变成一个
 * 只有用户投诉"链接怎么提前失效了"才会暴露的现象。
 */
public interface DocumentStorage {

    /** 写入一个对象。 */
    void put(String objectKey, byte[] content, String contentType);

    /**
     * 签发一个<b>只读、限时</b>的下载地址。
     *
     * <p>调用方必须<b>先</b>完成归属校验再调它（见类注释）。
     */
    String presignGet(String objectKey, Duration ttl);

    /** 是否真的接上了外部存储。{@code false} 时 {@link #presignGet} 返回的是本地地址，仅供联调。 */
    boolean external();

    /** 一句话描述当前实现（进日志与自检端点）。 */
    String describe();
}
