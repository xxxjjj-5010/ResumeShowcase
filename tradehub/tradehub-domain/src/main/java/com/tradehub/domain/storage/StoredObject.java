package com.tradehub.domain.storage;

import java.time.Instant;

/**
 * 一个已存储对象的<b>白描</b>（描述它，但不含它的内容）。
 *
 * <h2>为什么写入结果与读取结果共用同一个类型</h2>
 * {@code put} 之后调用方想知道的是"它存进去了、多大、什么类型、能不能被别处引用"，
 * {@code stat} 想知道的是同一件事。分成 {@code PutResult} / {@code ObjectMeta} 两个类型，
 * 会让"写入返回的 etag"与"查询返回的 etag"变成两个字段名相同、却可能不一致的东西 ——
 * 而它们本来就该是同一个值（同一次写入的产物）。
 *
 * <h2>为什么 {@code etag} 是字符串而不是长期缓存里的"版本号"</h2>
 * 它由存储侧计算（S3 语义下是内容的 MD5 / 分片校验和），本工程只透传、不解释。
 * 把它当成"版本号"来比较是危险的：不同实现的 etag 算法不同，
 * 同一份内容换一个实现就可能得到不同的 etag。它唯一的可靠用途是
 * <b>同一次会话内</b>比对"我拿到的还是不是我刚才存的那份"。
 *
 * @param key          对象键（已通过 {@link ObjectKeys#validate} 校验，不含前导斜杠）
 * @param size         字节数
 * @param contentType  MIME 类型（写入时由调用方给出，读取时由存储侧回显）
 * @param etag         存储侧的内容标识；实现不提供时为空串（<b>不是</b> {@code null}）
 * @param lastModified 最后修改时刻
 */
public record StoredObject(String key, long size, String contentType, String etag, Instant lastModified) {

    public StoredObject {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("key must not be blank");
        }
        if (size < 0) {
            throw new IllegalArgumentException("size must not be negative, actual " + size);
        }
        if (contentType == null || contentType.isBlank()) {
            // 空 MIME 会让浏览器下载时退化成 application/octet-stream（"另存为"而不是"预览"），
            // 而"下载下来的对账文件在浏览器里是乱码还是正常显示"完全取决于这个字段。
            throw new IllegalArgumentException("contentType must not be blank");
        }
        if (lastModified == null) {
            throw new IllegalArgumentException("lastModified must not be null");
        }
        if (etag == null) {
            etag = "";
        }
    }

    /** 存储侧是否为这份内容提供了 etag。 */
    public boolean hasEtag() {
        return !etag.isEmpty();
    }
}
