package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.order.OrderNoGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 订单分表搬家（#25-11）里<b>不依赖数据库</b>的那部分。
 *
 * <h2>为什么这部分值得单独一类测试</h2>
 * {@link OrderShardMigrator} 的两件核心事情是「搬什么」与「搬对没搬对」，
 * 而它们的判据全是纯函数：
 * <ul>
 *   <li><b>搬什么</b>由分片算术决定（{@code gene / 每库表数}）—— 规格改了它必须跟着改，
 *       而这可以被逐一规格地驱动，不需要两个 MySQL 实例；</li>
 *   <li><b>搬对没搬对</b>的判据是「行数 + 指纹」，其中指纹的<b>全部难点</b>在于
 *       「两批不同的数据不能撞同一个指纹」。那也可以用几个字符串精确地试出来。</li>
 * </ul>
 * 真库集成测试验的是「搬的过程在真 MySQL 上发生了什么」，它<b>跑不出</b>上面这些边界 ——
 * 因为要撞出一对「拼接后相同」的字段值，得先构造出那种数据，而真库里恰好有这种数据的概率约等于零。
 * 这也是本工程反复用到的分工：<b>逻辑用离线测试钉死，链路用真库测试钉死</b>。
 */
@DisplayName("订单分表搬家：纯逻辑（#25-11）")
class OrderShardMigratorOfflineTest {

    private static final Instant CREATED = Instant.parse("2026-10-08T03:17:09.123456Z");

    // ------------------------------------------------------------------
    // 1. 规范编码：不同数据不能撞
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 字段之间有分隔符：(ab,c) 与 (a,bc) 必须编成两个不同的串")
    void canonicalRowSplitsFieldsSoConcatenationCannotBeAmbiguous() {
        String left = OrderShardMigrator.canonicalRow(
                "ab", "c", "SKU-1", 1, 100L, "CREATED", CREATED);
        String right = OrderShardMigrator.canonicalRow(
                "a", "bc", "SKU-1", 1, 100L, "CREATED", CREATED);

        // 若实现是「直接拼字符串」，这两个必然相等 —— 于是两批不同的数据会拿到同一个指纹，
        // 而「校验通过」就成了一句假话。这条断言就是这个分隔符存在的全部理由。
        assertThat(left).isNotEqualTo(right);
        assertThat(left.replace("\u001f", "|")).isEqualTo("ab|c|SKU-1|1|100|CREATED|" + CREATED);
    }

    @Test
    @DisplayName("分隔符在数字字段之间同样生效：quantity=1/amount=23 与 quantity=12/amount=3 不撞")
    void canonicalRowSeparatesNumericFieldsToo() {
        String left = OrderShardMigrator.canonicalRow("o", "u", "s", 1, 23L, "CREATED", CREATED);
        String right = OrderShardMigrator.canonicalRow("o", "u", "s", 12, 3L, "CREATED", CREATED);

        assertThat(left).isNotEqualTo(right);
    }

    @Test
    @DisplayName("空时刻有独立的标记，不会被编成空串（否则它就和「字段缺失」长得一样）")
    void canonicalRowMarksNullInstantExplicitly() {
        String withNull = OrderShardMigrator.canonicalRow("o", "u", "s", 1, 1L, "CREATED", null);
        String withInstant = OrderShardMigrator.canonicalRow("o", "u", "s", 1, 1L, "CREATED", CREATED);
        String againNull = OrderShardMigrator.canonicalRow("o", "u", "s", 1, 1L, "CREATED", null);

        assertThat(withNull).isNotEqualTo(withInstant);
        assertThat(withNull).isEqualTo(againNull);
        // 收尾必须是一个非空的标记，而不是「什么都没有」：后者会让 null 与空串无法区分。
        assertThat(withNull).endsWith("\u0000NULL");
    }

    @Test
    @DisplayName("★ 时刻保到微秒：截成毫秒会让「只差微秒」的两行被判成同一行")
    void canonicalRowKeepsSubMillisecondPrecision() {
        Instant later = CREATED.plusNanos(1_000); // +1 微秒

        String left = OrderShardMigrator.canonicalRow("o", null, "s", 1, 1L, "CREATED", CREATED);
        String right = OrderShardMigrator.canonicalRow("o", null, "s", 1, 1L, "CREATED", later);

        // MySQL 的 datetime(6) 与 PG 的 timestamptz 都保得住微秒，所以这条精度是真实的，
        // 不是「理论上可能」：迁移之后又被更新过的那一行，差的可能正是这一微秒。
        assertThat(left).isNotEqualTo(right);
    }

    // ------------------------------------------------------------------
    // 2. 指纹
    // ------------------------------------------------------------------

    @Test
    @DisplayName("指纹等价于「逐行喂进累加器」：两条路径必须是同一个实现")
    void fingerprintEqualsIncrementalAccumulation() {
        List<String> rows = List.of("a|1", "b|2", "c|3");

        // #25-13：累加器从 OrderShardMigrator 的私有嵌套类提成了顶层类 RowFingerprint
        // （两个迁移器共用同一份指纹契约）。这里只改类型名，<b>断言一个字没变</b>。
        RowFingerprint accumulator = new RowFingerprint();
        for (String row : rows) {
            accumulator.add(row);
        }

        // 这条断言防的是「批量版与流式版各写一遍」：迁移时用的是流式（内存 O(1)），
        // 离线驱动用的是批量。两者若漂移，「离线测过」就与「线上跑的」无关了。
        assertThat(OrderShardMigrator.fingerprintOf(rows)).isEqualTo(accumulator.hex());
    }

    @Test
    @DisplayName("指纹确定性：同一批行两次算出同一个值，且是 64 位十六进制")
    void fingerprintIsDeterministic() {
        List<String> rows = List.of("a|1", "b|2");

        String first = OrderShardMigrator.fingerprintOf(rows);
        String second = OrderShardMigrator.fingerprintOf(List.of("a|1", "b|2"));

        assertThat(first).isEqualTo(second).hasSize(64).matches("[0-9a-f]{64}");
    }

    @Test
    @DisplayName("指纹顺序敏感：同样的两行换个顺序必须算出不同的值")
    void fingerprintIsOrderSensitive() {
        assertThat(OrderShardMigrator.fingerprintOf(List.of("a|1", "b|2")))
                .isNotEqualTo(OrderShardMigrator.fingerprintOf(List.of("b|2", "a|1")));
    }

    @Test
    @DisplayName("★ 行的边界不能靠「拼起来一样」糊过去：一行 xy 与两行 x、y 必须不同")
    void fingerprintDistinguishesRowBoundaries() {
        // 这就是「逐行累加时忘了补行分隔符」会踩的坑：两行拼起来与它们本身
        // 拼出来是同一串字节，于是「少了一行、多了一行」会算出同一个指纹。
        assertThat(OrderShardMigrator.fingerprintOf(List.of("xy")))
                .isNotEqualTo(OrderShardMigrator.fingerprintOf(List.of("x", "y")));

        // 顺带把这条性质的**边界**也钉下来，而不是留给下一个人去踩：
        // 若某一行的内容里本来就含有行分隔符（0x1e），那它与「拆成两行」确实无法区分 ——
        // 这是分隔符方案的固有极限，而本工程接受它，因为订单的七个字段全是
        // 数字 / 字母 / 短横线 / ISO 时刻，都不含控制字符。
        // （本用例第一版就是在这里写错的：把 0x1e 当成行内字符去构造对照，
        //   结果两个输入字节相同、断言恒等 —— 一个不可能失败的对照。）
        assertThat(OrderShardMigrator.fingerprintOf(List.of("x\u001ey")))
                .as("行内含行分隔符时确实分不开：这是方案的极限，已知且被接受")
                .isEqualTo(OrderShardMigrator.fingerprintOf(List.of("x", "y")));
    }

    @Test
    @DisplayName("空表的指纹是稳定的，且与任何非空表都不同")
    void fingerprintOfEmptyTableIsStableAndDistinct() {
        String empty = OrderShardMigrator.fingerprintOf(List.of());

        assertThat(OrderShardMigrator.fingerprintOf(List.of()))
                .as("空表的指纹必须稳定，否则「两边都空」会被判成漂移").isEqualTo(empty);
        assertThat(OrderShardMigrator.fingerprintOf(List.of(""))).isNotEqualTo(empty);
        assertThat(OrderShardMigrator.fingerprintOf(List.of("a"))).isNotEqualTo(empty);
    }

    @Test
    @DisplayName("改动任意一个字段都会换指纹（这就是「校验能抓到脏数据」的最小证据）")
    void anyFieldChangeMovesTheFingerprint() {
        String base = OrderShardMigrator.canonicalRow("o", "u", "s", 2, 500L, "CREATED", CREATED);
        String otherOrderId = OrderShardMigrator.canonicalRow("o2", "u", "s", 2, 500L, "CREATED", CREATED);
        String otherStatus = OrderShardMigrator.canonicalRow("o", "u", "s", 2, 500L, "PAID", CREATED);
        String otherQuantity = OrderShardMigrator.canonicalRow("o", "u", "s", 3, 500L, "CREATED", CREATED);

        String fingerprint = OrderShardMigrator.fingerprintOf(List.of(base));

        assertThat(OrderShardMigrator.fingerprintOf(List.of(otherOrderId))).isNotEqualTo(fingerprint);
        assertThat(OrderShardMigrator.fingerprintOf(List.of(otherStatus))).isNotEqualTo(fingerprint);
        assertThat(OrderShardMigrator.fingerprintOf(List.of(otherQuantity))).isNotEqualTo(fingerprint);
    }

    // ------------------------------------------------------------------
    // 3. 要搬哪些表：由规格推导，不看表名后缀
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 2x2 规格：库下标 1 要搬的正好是 trade_order_1_0 与 trade_order_1_1")
    void tablesToMoveFollowsTheSpecForTwoByTwo() {
        OrderNoGenerator.ShardSpec spec = new OrderNoGenerator.ShardSpec(2, 2);

        assertThat(OrderShardMigrator.tablesToMoveFor(spec, 1))
                .containsExactly("trade_order_1_0", "trade_order_1_1");
        assertThat(OrderShardMigrator.tablesToMoveFor(spec, 0))
                .containsExactly("trade_order_0_0", "trade_order_0_1");
    }

    @Test
    @DisplayName("★ 规格一改，搬的清单跟着改：3x2 时库下标 1 与 2 各两张（这是「不写死表名」的判据）")
    void tablesToMoveScalesWithTheSpec() {
        OrderNoGenerator.ShardSpec threeDatabases = new OrderNoGenerator.ShardSpec(3, 2);

        assertThat(OrderShardMigrator.tablesToMoveFor(threeDatabases, 1))
                .containsExactly("trade_order_1_0", "trade_order_1_1");
        assertThat(OrderShardMigrator.tablesToMoveFor(threeDatabases, 2))
                .containsExactly("trade_order_2_0", "trade_order_2_1");
        // 若实现里写死了 trade_order_1_0/1_1，上面两条里必有一条会红 ——
        // 而在真实世界里它不会红，它只会安静地少搬一个库的表。
    }

    @Test
    @DisplayName("1x1 规格：库下标 0 就是全部；而问库下标 1 必须抛，不能返回空清单")
    void singleDatabaseSpecHasNoSecondShardIndex() {
        OrderNoGenerator.ShardSpec single = new OrderNoGenerator.ShardSpec(1, 1);

        // 只有一个库时，库下标 0 就是"全部" —— 这与"要搬的是库下标 >= 1 的表"
        // 是两件事：本函数回答的是"哪些表的库下标等于这个数"，不是"该不该搬"。
        // 「不该搬进 0 号库」由迁移工具的构造期挡住（它拒绝 targetDataSourceIndex < 1）。
        assertThat(OrderShardMigrator.tablesToMoveFor(single, 0)).containsExactly("trade_order_0_0");

        // 1x1 规格下"库下标 1"根本不存在。这里必须抛，而不是回一张空清单 ——
        // 后者会让「这个规格没有第二个库」与「第二个库上恰好没有表」长得一模一样。
        assertThatThrownBy(() -> OrderShardMigrator.tablesToMoveFor(single, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("越界");
    }

    @Test
    @DisplayName("库下标越界必须当场抛：安静地返回空清单会让「没有表要搬」与「这个库不存在」长得一样")
    void tablesToMoveRejectsOutOfRangeIndex() {
        OrderNoGenerator.ShardSpec spec = new OrderNoGenerator.ShardSpec(2, 2);

        assertThatThrownBy(() -> OrderShardMigrator.tablesToMoveFor(spec, 2))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("越界");
        assertThatThrownBy(() -> OrderShardMigrator.tablesToMoveFor(spec, -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("越界");
        assertThatThrownBy(() -> OrderShardMigrator.tablesToMoveFor(null, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("分片规格必填");
    }

    // ------------------------------------------------------------------
    // 4. 判据本身（校验结论怎么算）
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 一致要两个条件同时成立：行数相同 且 指纹相同")
    void verificationNeedsBothRowCountAndFingerprint() {
        OrderShardMigrator.TableVerification same = new OrderShardMigrator.TableVerification(
                "t", true, 5, "aaa", true, 5, "aaa");
        // 行数相同但内容不同 —— 这是「漏搬一行 + 多搬一行」的形状，
        // 一个只看行数的校验会把它判成通过。
        OrderShardMigrator.TableVerification sameCountDifferentRows = new OrderShardMigrator.TableVerification(
                "t", true, 5, "aaa", true, 5, "bbb");
        // 指纹相同而行数不同在现实中不会出现（指纹是逐行累加的），这里刻意造出来，
        // 是为了钉死判据是「与」而不是「或」。
        OrderShardMigrator.TableVerification sameFingerprintDifferentCount =
                new OrderShardMigrator.TableVerification("t", true, 5, "aaa", true, 6, "aaa");

        assertThat(same.consistent()).isTrue();
        assertThat(same.rowDelta()).isZero();
        assertThat(same.describe()).contains("一致");

        assertThat(sameCountDifferentRows.consistent()).isFalse();
        assertThat(sameCountDifferentRows.describe()).contains("不一致");

        assertThat(sameFingerprintDifferentCount.consistent()).isFalse();
        // 判据是「与」而不是「或」：指纹相同、行数不同 → 仍然不一致。
        // 断言里刻意不写「指纹 相同」这种带空格的片段 —— 那句话是给人看的措辞，
        // 把它的排版钉进断言，改一个空格就会红，而"判据对不对"一点没变。
        assertThat(sameFingerprintDifferentCount.describe()).contains("不一致").contains("差 1 行");
    }

    @Test
    @DisplayName("目标少一行时报的差值是负数（差值的符号就是修复方向）")
    void verificationReportsSignedDelta() {
        OrderShardMigrator.TableVerification targetBehind = new OrderShardMigrator.TableVerification(
                "t", true, 10, "aaa", true, 8, "bbb");

        assertThat(targetBehind.rowDelta()).isEqualTo(-2L);
    }

    @Test
    @DisplayName("目标库上表根本不存在：如实报 exists=false，而不是把它当成 0 行")
    void verificationDistinguishesMissingTableFromEmptyTable() {
        OrderShardMigrator.TableVerification missing = new OrderShardMigrator.TableVerification(
                "t", true, 3, "aaa", false, 0, OrderShardMigrator.fingerprintOf(List.of()));
        OrderShardMigrator.TableVerification presentButEmpty = new OrderShardMigrator.TableVerification(
                "t", true, 3, "aaa", true, 0, OrderShardMigrator.fingerprintOf(List.of()));

        // 两者行数都是 0、指纹都是空摘要 —— 一个只看这两个数的校验分不开它们，
        // 而「没建表」与「建了但还没搬」要采取的动作完全不同。
        assertThat(missing.consistent()).isFalse();
        assertThat(presentButEmpty.consistent()).isFalse();
        assertThat(missing.describe()).contains("表不存在");
        assertThat(presentButEmpty.describe()).contains("0 行");
    }

    @Test
    @DisplayName("★ 源表不存在、而目标表是空的：两边都是 0 行、指纹也一样，但绝不许判「一致」（缺陷 113）")
    void aMissingSourceTableIsNeverConsistentEvenWhenBothSidesAreEmpty() {
        String emptyFingerprint = OrderShardMigrator.fingerprintOf(List.of());
        // 源缺表：扫出来 0 行、空摘要。目标空表：也是 0 行、空摘要。
        OrderShardMigrator.TableVerification sourceMissing = new OrderShardMigrator.TableVerification(
                "t", false, 0, emptyFingerprint, true, 0, emptyFingerprint);
        // 对照：两边都在、都是空的 —— 这才是真正的一致（一张空表搬成一张空表）。
        OrderShardMigrator.TableVerification bothEmpty = new OrderShardMigrator.TableVerification(
                "t", true, 0, emptyFingerprint, true, 0, emptyFingerprint);

        // 先把"这两个对象在前两个判据上完全一样"钉住，否则下面的断言可能是在证别的事。
        assertThat(sourceMissing.sourceRows()).isEqualTo(sourceMissing.targetRows());
        assertThat(sourceMissing.sourceFingerprint()).isEqualTo(sourceMissing.targetFingerprint());

        // ★ 唯一不同的是"源表在不在"。若判据只比行数与指纹，这里会返回 true ——
        //   于是 clean() 为真、运维读到一句"校验通过"，而"你要搬的东西根本不在源库上"就此消失。
        //   这个组合是跨引擎测试第一次真实走到的（同方言的用例都在删目标表，
        //   行数之差先把不一致兜住了），见 OrderShardMigratorCrossEngineIntegrationTest。
        assertThat(sourceMissing.consistent()).isFalse();
        assertThat(bothEmpty.consistent()).as("两边都在且都为空，这才是真正的一致").isTrue();

        assertThat(sourceMissing.describe()).contains("不一致").contains("表不存在");
        assertThat(sourceMissing.describe())
                .as("存在性不同时必须明写出来，否则「差 0 行」会被读成没问题")
                .contains("存在性不同");

        OrderShardMigrator.MigrationReport report = new OrderShardMigrator.MigrationReport(
                List.of(), List.of(sourceMissing), 1L);
        assertThat(report.clean()).as("有一张源表根本不存在时，整份报告绝不能是 clean").isFalse();
        assertThat(report.driftedTables()).containsExactly("t");
    }

    @Test
    @DisplayName("只要有一张表漂移，整份报告就不是 clean —— 并指出是哪一张")
    void reportIsCleanOnlyWhenEveryTableIsConsistent() {
        OrderShardMigrator.TableVerification ok = new OrderShardMigrator.TableVerification(
                "trade_order_1_0", true, 3, "aaa", true, 3, "aaa");
        OrderShardMigrator.TableVerification drifted = new OrderShardMigrator.TableVerification(
                "trade_order_1_1", true, 4, "ccc", true, 3, "ddd");

        OrderShardMigrator.MigrationReport clean = new OrderShardMigrator.MigrationReport(
                List.of(), List.of(ok), 12L);
        OrderShardMigrator.MigrationReport dirty = new OrderShardMigrator.MigrationReport(
                List.of(), List.of(ok, drifted), 12L);

        assertThat(clean.clean()).isTrue();
        assertThat(clean.driftedTables()).isEmpty();
        assertThat(clean.describe()).contains("校验通过").contains("12 ms");

        assertThat(dirty.clean()).isFalse();
        assertThat(dirty.driftedTables()).containsExactly("trade_order_1_1");
        assertThat(dirty.describe()).contains("校验未通过").contains("trade_order_1_1");
    }
}
