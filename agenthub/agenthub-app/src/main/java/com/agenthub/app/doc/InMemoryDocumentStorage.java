package com.agenthub.app.doc;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 文档存储的<b>进程内替身</b>（默认装配，零中间件）。
 *
 * <h2>它存在的意义不是"让测试能跑"，而是让整条链路在本地可被观察</h2>
 * 归属校验、对象 key 的租户前缀、预签名有效期这几件事与"内容存在哪"无关，
 * 所以它们都能在内存装配下被完整验证。真 MinIO 上多出来的只有两件：
 * 网络往返、以及"URL 真的能下载"—— 后者由联调报告里的探针负责。
 *
 * <h2>{@code presignGet} 返回的是 {@code memory://} 地址</h2>
 * 它<b>不可下载</b>，这是刻意的：如果这里伪造一个能下载的地址，
 * 本地就会有一条"看起来能用"的下发路径，而它在生产上不存在 ——
 * 于是"预签名"这件事在本地永远得不到真实验证。
 * 返回一个一眼就能看出是替身的地址，比返回一个假的可下载地址诚实。
 */
public class InMemoryDocumentStorage implements DocumentStorage {

    private final Map<String, byte[]> objects = new ConcurrentHashMap<>();

    @Override
    public void put(String objectKey, byte[] content, String contentType) {
        objects.put(objectKey, content.clone());
    }

    @Override
    public String presignGet(String objectKey, Duration ttl) {
        return "memory://documents/" + objectKey + "?ttl=" + ttl.toSeconds();
    }

    @Override
    public boolean external() {
        return false;
    }

    @Override
    public String describe() {
        return "进程内替身（重启即丢，presignGet 返回不可下载的 memory:// 地址）";
    }

    /** 仅供测试断言"东西到底写进去了没有"。端口上没有它 —— 生产实现没法列举桶。 */
    public byte[] peek(String objectKey) {
        byte[] found = objects.get(objectKey);
        return found == null ? null : found.clone();
    }

    public int size() {
        return objects.size();
    }
}
