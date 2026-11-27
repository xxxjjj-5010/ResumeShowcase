package com.tradehub.app.storage.jdbc;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * 规范行指纹：把一批"规范编码过的行"累加成一个 SHA-256 十六进制串（#25-13 从
 * {@link OrderShardMigrator} 里提出来的）。
 *
 * <h2>为什么它值得从订单工具里搬出来单独一个类</h2>
 * #25-11 它住在 {@code OrderShardMigrator} 里，形态是一个私有嵌套类 —— 那时只有
 * 一个迁移器用它，放哪儿都无所谓。本轮有了第二个迁移器（{@link SchemaMigrator}，
 * 整套换库），于是出现一个必须当场决定的问题：<b>这套指纹契约要写两遍吗？</b>
 *
 * <p>不能。分隔符与摘要算法是<b>判据本身</b>，不是某个工具的实现细节：
 * 两个迁移器各写一份的那天起，它们的 diff 就有两种可能的含义 ——
 * "两批数据真的不一样"，或者"两边的分隔符不一样了"。而第二种会伪装成第一种，
 * 让一条本该指向数据问题的告警指向工具自身。本工程已经有一处吃过同类亏
 * （{@code ShardSpec#locate} 之外的第三份分片算术，见 {@code TradeSchemaInitializer} 的类注释），
 * 所以这里直接提类，而不是复制。
 *
 * <h2>它只负责"怎么把行拼起来"，不负责"一行长什么样"</h2>
 * 把<b>字段值</b>渲染成文本是各迁移器自己的事（订单工具吃七个强类型参数，
 * 整套换库工具吃一个任意长度的值列表）—— 两者的<b>渲染约定</b>在本轮被一条测试钉住了：
 * 同一张订单表、同一批行，两条彼此独立的编码路径必须给出<b>逐字符相同</b>的规范行
 * 与相同的指纹（见 {@code SchemaMigratorOfflineTest}）。所以"不复制"不等于"不交叉验证"。
 *
 * <h2>为什么用"规范编码 + 累加"而不是"把整表读出来再算"</h2>
 * 指纹需要的只是"跑一遍"。一张千万行的表读成 {@code List<String>} 会直接吃掉几个 GB，
 * 而流式累加是 O(1) 内存 —— 见 {@link OrderShardMigrator} 里 {@code scan} 的用法。
 */
final class RowFingerprint {

    /**
     * 指纹里的<b>字段</b>分隔符（ASCII US，0x1f）。
     *
     * <p>为什么不能直接拼字符串：{@code ("ab", "c")} 与 {@code ("a", "bc")} 拼出来都是
     * {@code "abc"}，于是两批<b>不同</b>的数据会得到同一个指纹 —— 而校验的全部价值就在
     * "不同必须能被看出来"。这不是理论问题：本工程的 {@code sku_id} 与 {@code user_id}
     * 都是变长字符串，长度组合随便一撞就能造出一对。
     */
    static final char FIELD_SEPARATOR = '\u001f';

    /** 指纹里的<b>行</b>分隔符（ASCII RS，0x1e）。与字段分隔符必须不同。 */
    static final byte ROW_SEPARATOR = 0x1e;

    /**
     * 行里某个字段为 {@code null} 时的占位。
     *
     * <p>用一个不可能出现在 id/状态里的串，而不是 {@code "null"} —— 后者会被
     * 一个真的叫 {@code null} 的字符串命中，于是"空值"与"字面量 null"变成同一行。
     * 那条歧义在订单表上不可能触发（六个文本列全是 {@code NOT NULL}），
     * 所以本轮<b>没有</b>顺手去改订单路径的写法（改它就是改一条已封版路径的编码）；
     * {@link SchemaMigrator} 的泛型编码器对所有 {@code null} 一律用本标记。
     */
    static final String NULL_MARKER = "\u0000NULL";

    private final MessageDigest digest;

    RowFingerprint() {
        try {
            this.digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // JDK 必须提供 SHA-256。真走到这里说明运行环境坏了，
            // 而不是"这个算法不可用"，所以包成 IllegalStateException 上抛。
            throw new IllegalStateException("JDK 未提供 SHA-256", e);
        }
    }

    /** 累加一行（行尾补一个行分隔符，避免"把两行拼成一行"的歧义）。 */
    void add(String canonicalRow) {
        digest.update(canonicalRow.getBytes(StandardCharsets.UTF_8));
        digest.update(ROW_SEPARATOR);
    }

    /** 64 位十六进制摘要。 */
    String hex() {
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * 一批规范行的指纹。
     *
     * <p>刻意<b>顺序敏感</b>：两侧的读出语句都带同一个 {@code ORDER BY}，
     * 所以"顺序"本身也是一条可被校验的事实 —— 如果目标侧少了某个索引导致读出顺序不同，
     * 那是一个值得当场知道的问题，而不是一个该被"排序不敏感"抹平的细节。
     */
    static String of(List<String> canonicalRows) {
        RowFingerprint fingerprint = new RowFingerprint();
        for (String row : canonicalRows) {
            fingerprint.add(row);
        }
        return fingerprint.hex();
    }
}
