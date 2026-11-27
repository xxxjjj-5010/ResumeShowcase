package com.tradehub.app.storage.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 整套换库（#25-13）的<b>纯逻辑</b>：能脱离数据库被精确驱动的那几件事。
 *
 * <h2>为什么这些判据必须能被离线驱动</h2>
 * {@link SchemaMigrator} 里那一半"要搬哪些表 / 列能不能搬 / 能不能重跑"的决定，
 * 全部是<b>元数据的函数</b>，与数据无关。真库测试能证明"这一次搬对了"，
 * 但证明不了"规格换一种形状时判据还对不对" —— 而后面那件事恰恰是换库最容易出错的维度
 * （表集合变了、列集合差了、某张表没有唯一键）。
 *
 * <p>本类里最要紧的一条是 {@link #canonicalEncodingAgreesWithTheOrderPath()}：
 * 两个迁移器<b>各写了一遍</b>规范编码，而它们必须对同一批订单列给出逐字符相同的结果。
 * 这条断言防的不是"某一边写错了"，而是<b>"得出了不同的结论却看不出来"</b>——
 * 那才是两个工具各自报"校验通过"、而它们说的其实不是同一件事的那天。
 */
@DisplayName("整套换库的纯逻辑（#25-13）")
class SchemaMigratorOfflineTest {

    private static final Instant CREATED = Instant.parse("2026-10-08T03:17:09.123456Z");

    // ------------------------------------------------------------------
    // 1. ★ 两条独立的规范编码路径必须给出同一个答案
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 泛型编码与订单编码在同一批订单列上逐字符相同（两个实现，一个判据）")
    void canonicalEncodingAgreesWithTheOrderPath() {
        // 同一行数据，两条路径各编一遍：
        //   订单路径：七个强类型参数，写死 order_id … created_at
        //   泛型路径：一个值列表，列清单来自元数据
        String viaOrderPath = OrderShardMigrator.canonicalRow(
                "2026010100000000123001", "u-1", "sku-1", 2, 1999L, "CREATED", CREATED);
        String viaGenericPath = SchemaMigrator.canonicalRow(List.of(
                "2026010100000000123001", "u-1", "sku-1", 2, 1999L, "CREATED", CREATED));

        assertThat(viaGenericPath)
                .as("两条编码路径若漂移，两个迁移器就会对「什么叫同一行」给出不同答案")
                .isEqualTo(viaOrderPath);
        assertThat(RowFingerprint.of(List.of(viaGenericPath)))
                .isEqualTo(OrderShardMigrator.fingerprintOf(List.of(viaOrderPath)))
                .isEqualTo(RowFingerprint.of(List.of(viaOrderPath)));
    }

    @Test
    @DisplayName("时刻经 Instant 规范化：同一瞬间的不同表示不产生不同编码，微秒之差必须产生")
    void timestampsAreNormalizedThroughInstant() {
        // 两侧驱动给的对象不同（PG 的 OffsetDateTime / MySQL 的 LocalDateTime），
        // 但它们在读出来时都已经过 readInstant 变成 Instant —— 泛型编码器只认 Instant。
        String atMicros = SchemaMigrator.canonicalField(CREATED);
        assertThat(atMicros).isEqualTo("2026-10-08T03:17:09.123456Z");

        // 1 微秒必须能被看出来（两侧时间列都保得住微秒；截到毫秒就会把这行漏判）
        String plusOneMicro = SchemaMigrator.canonicalField(CREATED.plusNanos(1_000));
        assertThat(plusOneMicro).isNotEqualTo(atMicros);
        // ★ 但真正要紧的不是"字段编码不同"，而是"整行编码不同"：
        //   指纹是按<b>行</b>算的，所以"只有 1 微秒之差的两行"必须在整行这一级就被分开。
        //   （直接比 canonicalField 只能证明字段编码器认得纳秒，证明不了指纹判据认得。）
        assertThat(SchemaMigrator.canonicalRow(List.of("sku-1", CREATED.plusNanos(1_000))))
                .as("同一行的其余列完全相同、只有时刻差 1 微秒 —— 整行编码必须不同")
                .isNotEqualTo(SchemaMigrator.canonicalRow(List.of("sku-1", CREATED)));

        // 同一瞬间的另一种构造方式（epoch 毫秒 + 余数）必须编出同一个串
        assertThat(SchemaMigrator.canonicalField(Instant.ofEpochSecond(
                CREATED.getEpochSecond(), CREATED.getNano()))).isEqualTo(atMicros);
    }

    @Test
    @DisplayName("空值一律用 NULL 标记：它不与字面量「null」相撞（订单路径上没有这条区分）")
    void everyNullUsesTheMarkerSoItCannotCollideWithTheLiteralNull() {
        assertThat(SchemaMigrator.canonicalField(null)).isEqualTo(RowFingerprint.NULL_MARKER);
        assertThat(SchemaMigrator.canonicalField("null"))
                .as("真的叫 null 的字符串必须与空值分开 —— 订单路径那六个文本列全 NOT NULL，"
                        + "所以那条歧义在订单表上不可能触发，但它在这里是真的")
                .isNotEqualTo(RowFingerprint.NULL_MARKER);

        // ⚠️ 这里必须用 Arrays.asList 不能用 List.of：List.of 不接受 null 元素
        //    （它会抛 NPE —— 而那条 NPE 会伪装成"泛型编码器不支持空值"）。
        //    本用例报的恰恰就是"空值怎么编"，所以装置本身不能因为空值而崩。
        assertThat(SchemaMigrator.canonicalRow(Arrays.asList("a", null, "b")))
                .isNotEqualTo(SchemaMigrator.canonicalRow(Arrays.asList("a", "null", "b")));
        assertThat(SchemaMigrator.canonicalRow(Arrays.asList("a", null, "b")))
                .isEqualTo("a" + RowFingerprint.FIELD_SEPARATOR + RowFingerprint.NULL_MARKER
                        + RowFingerprint.FIELD_SEPARATOR + "b");
    }

    @Test
    @DisplayName("字段分隔符是必需的：(a,bc) 与 (ab,c) 必须不同；行内含分隔符这条极限如实断言下来")
    void separatorKeepsDistinctRowsApartAndTheBoundaryIsExplicit() {
        assertThat(SchemaMigrator.canonicalRow(List.of("ab", "c")))
                .isNotEqualTo(SchemaMigrator.canonicalRow(List.of("a", "bc")));
        assertThat(SchemaMigrator.canonicalRow(List.of(1, 23)))
                .as("数值列之间也要有分隔符：1,23 与 12,3 不能被拼成同一个串")
                .isNotEqualTo(SchemaMigrator.canonicalRow(List.of(12, 3)));
        assertThat(SchemaMigrator.canonicalRow(List.of("a", "b")))
                .isNotEqualTo(SchemaMigrator.canonicalRow(List.of("a")));

        // 已知且被接受的极限（与 #25-11 那条"行内含行分隔符分不开"是同一类）：
        // 单个字段本身含字段分隔符时，它与"两个字段"分不开。本工程那九个表的列里
        // 不会有 0x1f —— 而这条断言的作用正是把它记成"已知"，而不是留给下一个人去踩。
        assertThat(SchemaMigrator.canonicalRow(List.of("a\u001fb")))
                .isEqualTo(SchemaMigrator.canonicalRow(List.of("a", "b")));
    }

    // ------------------------------------------------------------------
    // 2. 表范围
    // ------------------------------------------------------------------

    @Test
    @DisplayName("源独有表 = 源表名 − 目标表名：与输入顺序无关、去重、按表名排序")
    void sourceOnlyIsASetDifference() {
        assertThat(SchemaMigrator.sourceOnly(
                List.of("trade_order", "sku_stock", "local_message"),
                List.of("sku_stock", "local_message")))
                .containsExactly("trade_order");

        assertThat(SchemaMigrator.sourceOnly(
                List.of("b", "a", "b"), List.of("c")))
                .as("去重且排序：报告要稳定可比，表的顺序不该影响结论")
                .containsExactly("a", "b");

        assertThat(SchemaMigrator.sourceOnly(List.of("a"), List.of("a", "b")))
                .as("目标独有的表不是「源独有」：那是另一回事（它会被校验报成源侧缺表）")
                .isEmpty();

        assertThat(SchemaMigrator.sourceOnly(List.of(), List.of("a"))).isEmpty();
    }

    // ------------------------------------------------------------------
    // 3. 列集合：判据的适用前提
    // ------------------------------------------------------------------

    @Test
    @DisplayName("列集合相同就放行（不看顺序）；不同就拒绝，并且指出差在哪几列")
    void columnsMustMatchAsASetAndTheFailureNamesTheDifference() {
        // 顺序不同是允许的：本类每条语句都点名列出列，物理顺序不影响正确性
        SchemaMigrator.checkSameColumns("t",
                List.of("a", "b", "c"), List.of("c", "b", "a"));

        assertThatThrownBy(() -> SchemaMigrator.checkSameColumns("product_detail",
                List.of("sku_id", "title", "price_cents"),
                List.of("sku_id", "price_cents")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("product_detail")
                .hasMessageContaining("title")
                .hasMessageContaining("列集合");

        assertThatThrownBy(() -> SchemaMigrator.checkSameColumns("t",
                List.of("a"), List.of("a", "b")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("b");
    }

    // ------------------------------------------------------------------
    // 4. 分页游标 vs 能不能重跑（两件事）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("游标必须是单列键：没有主键、或复合主键，都退化成整表一次读")
    void pagingNeedsASingleColumnKey() {
        assertThat(SchemaMigrator.pagingFor(List.of("order_id")))
                .isEqualTo(SchemaMigrator.Paging.KEYSET);
        assertThat(SchemaMigrator.pagingFor(List.of()))
                .as("stock_journal 就是这一种：没有主键 → 没有游标")
                .isEqualTo(SchemaMigrator.Paging.ONE_STATEMENT);
        assertThat(SchemaMigrator.pagingFor(List.of("a", "b")))
                .as("复合主键能去重，但当不了单列游标（元组比较在两种库上写法不同）")
                .isEqualTo(SchemaMigrator.Paging.ONE_STATEMENT);
        assertThat(SchemaMigrator.pagingFor(null)).isEqualTo(SchemaMigrator.Paging.ONE_STATEMENT);
    }

    @Test
    @DisplayName("能不能重跑只看两件事：目标有没有唯一约束、目标有没有数据")
    void rerunSafetyDependsOnTheTargetNotOnTheTool() {
        // 有唯一约束：随便重跑（四张订单分表都是这一种，order_id 是主键）
        SchemaMigrator.checkRerunSafe("trade_order_1_0", true, true);
        SchemaMigrator.checkRerunSafe("trade_order_1_0", true, false);
        // 没唯一约束但目标还是空的：这一次可以搬
        SchemaMigrator.checkRerunSafe("stock_journal", false, false);

        assertThatThrownBy(() -> SchemaMigrator.checkRerunSafe("stock_journal", false, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("stock_journal")
                .hasMessageContaining("唯一约束")
                .hasMessageContaining("重跑");
    }

    // ------------------------------------------------------------------
    // 5. 指纹本身：空范围与顺序
    // ------------------------------------------------------------------

    @Test
    @DisplayName("空范围的指纹是稳定且确定的 64 位十六进制（空表也要有指纹）")
    void emptyScopeFingerprintIsStable() {
        String empty = new RowFingerprint().hex();
        assertThat(empty).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(new RowFingerprint().hex()).isEqualTo(empty);
        assertThat(RowFingerprint.of(List.of())).isEqualTo(empty);
        assertThat(SchemaMigrator.rowSetFingerprint(List.of()))
                .as("空表的两侧必须同指纹 —— 否则「两边都是空的」会被报成漂移")
                .isEqualTo(empty);
        assertThat(RowFingerprint.of(List.of(""))).isNotEqualTo(empty);
    }

    // ------------------------------------------------------------------
    // 6. ★ 行集合指纹：顺序不算事实，内容才算（缺陷 115 的判据）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 行集合指纹：换顺序不变、少一行/多一行/改一个值必变（跨引擎判据的依据）")
    void rowSetIgnoresOrderButNotContent() {
        // 真库上这条误报的原文是：[sku_stock：★ 不一致 —— 源 3 行 / 目标 3 行，差 0 行，指纹 不同]
        // 三行数据完全一样，只有两侧库排出来的先后不同（PG 默认排序规则 vs MySQL utf8mb4_bin）。
        List<String> pgOrder = List.of("SKU-A|10|2", "SKU-B|5|0", "sku-a|1|0");
        List<String> myOrder = List.of("SKU-A|10|2", "sku-a|1|0", "SKU-B|5|0");

        assertThat(SchemaMigrator.rowSetFingerprint(pgOrder))
                .as("同一批行的两种读出顺序必须同指纹 —— 这正是缺陷 115 修掉的那条误报")
                .isEqualTo(SchemaMigrator.rowSetFingerprint(myOrder));

        // 但宽松只在"顺序"这一个维度上，内容维度一个都不能松：
        assertThat(SchemaMigrator.rowSetFingerprint(List.of("a", "b")))
                .as("少一行必须变")
                .isNotEqualTo(SchemaMigrator.rowSetFingerprint(List.of("a")));
        assertThat(SchemaMigrator.rowSetFingerprint(List.of("a", "a")))
                .as("多一行重复必须变 —— 多重集不是集合，重数要算进去")
                .isNotEqualTo(SchemaMigrator.rowSetFingerprint(List.of("a")));
        assertThat(SchemaMigrator.rowSetFingerprint(List.of("a", "b")))
                .as("改一个值必须变")
                .isNotEqualTo(SchemaMigrator.rowSetFingerprint(List.of("a", "c")));

        // 传入的清单不被原地修改（`scan` 之后还要用它的 size()）
        List<String> mutable = new java.util.ArrayList<>(List.of("b", "a"));
        SchemaMigrator.rowSetFingerprint(mutable);
        assertThat(mutable).as("纯函数不该有副作用").containsExactly("b", "a");
    }
}
