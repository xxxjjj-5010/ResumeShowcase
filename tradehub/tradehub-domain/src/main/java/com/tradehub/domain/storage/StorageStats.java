package com.tradehub.domain.storage;

/**
 * 对象存储的观测计数（供自检端点判读）。
 *
 * <h2>为什么 {@code errors} 必须单独存在，而不是让读路径抛异常</h2>
 * 对象存储与缓存不同：缓存的失败可以"退化成直连数据库"，而对象存储没有可退化的东西 ——
 * 它是这些内容的<b>唯一</b>去处。所以错误的处置只有"让调用方看到"，
 * 计数在这里的作用不是"降级决策"，而是<b>事后归因</b>：一次"发票打不开"的排查，
 * 第一个要回答的问题是"是没存进去，还是存进去了但签不出 URL，还是下游取的时候签名过期了"。
 * 这三种在调用方看来都是"链接不好使"，只有这三个计数能分开它们。
 *
 * <h2>为什么 {@code objects} 会有 -1</h2>
 * 与缓存的 {@code entries} 同一条纪律：{@code -1} 表示<b>该实现问不到对象数</b>，
 * 而不是"一个对象都没有"。S3 语义下"数一数这个桶里有多少对象"要翻一整页列表，
 * 在大桶上不划算，所以真实现给 -1；进程内替身问得到，给真值。
 * 把这两种情况合并成 0，会让"还没存过东西"和"我问不到"看起来一样。
 *
 * @param puts      写入次数
 * @param gets      读取次数（含未命中）
 * @param hits      {@code get}/{@code stat} 命中的次数
 * @param misses    {@code get}/{@code stat} 未命中的次数
 * @param deletes   删除次数
 * @param presigned 签发预签名 URL 的次数
 * @param errors    上述操作抛错的次数
 * @param objects   对象总数；{@link #OBJECT_COUNT_UNKNOWN} 表示该实现问不到
 */
public record StorageStats(long puts, long gets, long hits, long misses,
                           long deletes, long presigned, long errors, long objects) {

    /** {@code objects} 的哨兵值：该实现问不到对象数。 */
    public static final long OBJECT_COUNT_UNKNOWN = -1L;

    public boolean knowsObjectCount() {
        return objects != OBJECT_COUNT_UNKNOWN;
    }
}
