package com.tradehub.app.storage.jdbc;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 跨方言搬家（#25-12）里<b>不依赖数据库</b>的那部分。
 *
 * <h2>为什么这一个"跨库"的性质能被离线测</h2>
 * 因为跨方言的难点<b>不在真库里</b>，而在两处纯逻辑上：
 * <ol>
 *   <li><b>规范编码是不是方言中立的</b> —— 也就是"同一个 UTC 时刻，从 PG 读出来与从
 *       MySQL 读出来，编成的是不是同一个串"。这件事只取决于
 *       {@link SqlDialect#toDbInstant} / {@code readInstant} 给出的 Java 类型，
 *       而那两个类型在离线就能拿到（{@code OffsetDateTime} / {@code LocalDateTime}）。</li>
 *   <li><b>"表不存在"由哪个错误码判定</b> —— 现在由读侧方言回答
 *       （{@link SqlDialect#isMissingTable}），于是可以拿一个手造的
 *       {@link SQLException} 精确驱动它。这条判据在跨方言之前<b>根本没法被这样驱动</b>：
 *       它当时写在工具类里、认两个错误码，而真库上一次运行只可能出现其中一个码。</li>
 * </ol>
 * 真库集成测试（{@code OrderShardMigratorCrossEngineIntegrationTest}）验的是
 * "PG 里的一行搬到 MySQL 之后，表里到底是什么" —— 它跑不出上面这些边界，
 * 因为它没法让两串文本相等或不等。这是本工程反复用到的分工：
 * <b>逻辑用离线测试钉死，链路用真库测试钉死</b>。
 */
@DisplayName("跨方言搬家：纯逻辑（#25-12）")
class OrderShardMigratorCrossDialectTest {

    /** 刻意带微秒：微秒是两侧时间列都能存住的最小精度。 */
    private static final Instant CREATED = Instant.parse("2026-10-08T03:17:09.123456Z");

    // ------------------------------------------------------------------
    // 1. ★ 真正的坑：驱动给的文本不同，而规范编码必须相同
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 陷阱本身：同一个 UTC 时刻在两种方言里 toString 出的文本不同，而规范编码必须相同")
    void driverTextDiffersBetweenDialectsWhileCanonicalEncodingDoesNot() {
        Object pgValue = SqlDialect.POSTGRES.toDbInstant(CREATED);
        Object myValue = SqlDialect.MYSQL.toDbInstant(CREATED);

        assertThat(pgValue).as("PG 的 timestamptz 在中转时是带时区的类型").isInstanceOf(OffsetDateTime.class);
        assertThat(myValue).as("MySQL 的 datetime(6) 是不带时区的类型").isInstanceOf(LocalDateTime.class);

        // ★ 这就是那个坑本身。两串文本不一样：一个带 Z，一个不带。
        //   如果规范行是"拿驱动渲染出来的文本去拼"的，那么跨方言的指纹**永远不可能相等** ——
        //   而且它不会报错，它只会让每一次跨方言迁移都以"校验不通过"收场，
        //   看上去像"数据真的不一致"。
        assertThat(pgValue.toString()).isEqualTo("2026-10-08T03:17:09.123456Z");
        assertThat(myValue.toString()).isEqualTo("2026-10-08T03:17:09.123456");
        assertThat(pgValue.toString()).isNotEqualTo(myValue.toString());

        // 而本工程的规范编码不是从文本出发的：两侧都先回到 Instant（见 SqlDialect#readInstant，
        // 它是唯一把结果集读成时刻的地方），于是同一个时刻编出同一个串 ——
        // 这就是"跨方言校验能成立"的全部理由，而不是"两种库碰巧一样"。
        Instant fromPg = ((OffsetDateTime) pgValue).toInstant();
        Instant fromMy = ((LocalDateTime) myValue).toInstant(ZoneOffset.UTC);

        assertThat(fromPg).as("PG 侧回到同一个 Instant").isEqualTo(CREATED);
        assertThat(fromMy).as("MySQL 侧回到同一个 Instant（裸值按 UTC 解释）").isEqualTo(CREATED);
        assertThat(canonical(fromPg))
                .as("同一个时刻，两个方言的规范行必须逐字符相同")
                .isEqualTo(canonical(fromMy));
    }

    // ------------------------------------------------------------------
    // 2. 两侧的往返都是无损的
    // ------------------------------------------------------------------

    @Test
    @DisplayName("两侧的 toDbInstant 都是无损的 UTC 表示：整秒 / 毫秒 / 微秒与当天边界都原样回来")
    void bothDialectsRoundTripTheSameInstant() {
        List<Instant> samples = List.of(
                Instant.parse("2026-10-08T03:17:09Z"),           // 整秒：没有小数部分
                Instant.parse("2026-10-08T03:17:09.123Z"),       // 毫秒
                Instant.parse("2026-10-08T03:17:09.123456Z"),    // 微秒
                Instant.parse("2026-10-08T23:59:59.999999Z"));   // 当天最后一微秒

        for (Instant instant : samples) {
            assertThat(((OffsetDateTime) SqlDialect.POSTGRES.toDbInstant(instant)).toInstant())
                    .as("PG 往返 %s", instant).isEqualTo(instant);
            assertThat(((LocalDateTime) SqlDialect.MYSQL.toDbInstant(instant)).toInstant(ZoneOffset.UTC))
                    .as("MySQL 往返 %s", instant).isEqualTo(instant);
        }

        // 可空列：两侧都给 null，而不是各给一个"零时刻"。
        assertThat(SqlDialect.POSTGRES.toDbInstant(null)).isNull();
        assertThat(SqlDialect.MYSQL.toDbInstant(null)).isNull();
    }

    // ------------------------------------------------------------------
    // 3. 为什么两侧会一致：Instant.toString 的输出是确定的
    // ------------------------------------------------------------------

    @Test
    @DisplayName("两个方言之所以编出同一个串，是因为它们编的是同一个 Instant —— 而 Instant 的文本是确定的")
    void theOutputOfInstantToStringIsWhatMakesBothSidesAgree() {
        // 小数位按 0 / 3 / 6 / 9 分组，而不是"保留原样"：
        // 于是 .120000 与 .120 编出来是同一个串（都是 .120）。
        // 这条性质正是跨方言能成立的原因 —— 两侧的列精度都是微秒，
        // 都被 Instant 归一之后进入同一个分组，不会出现"一边 .120、一边 .120000"。
        assertThat(Instant.parse("2026-10-08T03:17:09Z").toString())
                .isEqualTo("2026-10-08T03:17:09Z");
        assertThat(Instant.parse("2026-10-08T03:17:09.120Z").toString())
                .isEqualTo("2026-10-08T03:17:09.120Z");
        assertThat(Instant.parse("2026-10-08T03:17:09.120000Z").toString())
                .as("毫秒能表示的纳秒不会被写成 6 位")
                .isEqualTo("2026-10-08T03:17:09.120Z");
        assertThat(Instant.parse("2026-10-08T03:17:09.123456Z").toString())
                .isEqualTo("2026-10-08T03:17:09.123456Z");

        // ⚠️ 已知边界：Instant 本身能到纳秒，两侧的时间列都不能。
        //    这一条<b>离线测不了</b>（截断发生在写库那一刻），所以它被记在这里、
        //    由真库用例去回答"微秒有没有被原样越过"。
        assertThat(Instant.parse("2026-10-08T03:17:09.123456789Z").toString())
                .as("纳秒会原样出现在文本里 —— 而 datetime(6) / timestamptz 都存不住它")
                .isEqualTo("2026-10-08T03:17:09.123456789Z");
    }

    // ------------------------------------------------------------------
    // 4. 精度真的进了指纹
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 跨方言下 1 微秒仍然分得开：规范行不同，指纹也不同")
    void oneMicrosecondIsStillDistinguishableAcrossDialects() {
        Instant plusOneMicrosecond = CREATED.plusNanos(1_000);

        // 故意一个走 PG 的往返、一个走 MySQL 的往返 —— 也就是真的"跨方言比"。
        String fromPg = canonical(((OffsetDateTime) SqlDialect.POSTGRES.toDbInstant(CREATED)).toInstant());
        String fromMy = canonical(
                ((LocalDateTime) SqlDialect.MYSQL.toDbInstant(plusOneMicrosecond)).toInstant(ZoneOffset.UTC));

        assertThat(fromPg).as("1 微秒的差必须体现在规范编码里").isNotEqualTo(fromMy);
        assertThat(OrderShardMigrator.fingerprintOf(List.of(fromPg)))
                .as("也必须体现在指纹里 —— 否则「行数一样、内容不同」就抓不到了")
                .isNotEqualTo(OrderShardMigrator.fingerprintOf(List.of(fromMy)));
    }

    // ------------------------------------------------------------------
    // 5. ★ 缺表判据由读侧方言回答
    // ------------------------------------------------------------------

    @Test
    @DisplayName("★ 缺表判据由读侧方言回答：PG 认 42P01、MySQL 认 1146，且互不越界")
    void missingTableIsDecidedByTheReaderDialect() {
        // 两个异常的值都来自真容器实测（2026-10-08）：
        //   PG 16      :  ERROR:  42P01: relation "public.nope" does not exist
        //   MySQL 8.4  :  ERROR 1146 (42S02) at line 1: Table 'tradehub.nope' doesn't exist
        SQLException pgMissing = new SQLException("relation does not exist", "42P01");
        SQLException myMissing = new SQLException("table does not exist", "42S02", 1146);

        assertThat(SqlDialect.POSTGRES.isMissingTable(pgMissing)).isTrue();
        assertThat(SqlDialect.MYSQL.isMissingTable(myMissing)).isTrue();

        // ★ 反向必须为 false。若实现是"把两个错误码都认上，保险一点"，这两条会红。
        //   而它们在真库上<b>永远不会红</b> —— 一次运行只可能出现一个码。
        //   也就是说：这条判据过去只能靠"读代码"确认，现在可以离线钉死。
        assertThat(SqlDialect.POSTGRES.isMissingTable(myMissing))
                .as("PG 侧不该把 MySQL 的错误码当成自己的").isFalse();
        assertThat(SqlDialect.MYSQL.isMissingTable(pgMissing))
                .as("MySQL 侧不该把 PG 的 SQLState 当成自己的").isFalse();

        // 也都不该把"42 类里的别的错"当成缺表。
        // 两个库的缺表码本身就在 42 类里（42P01 / 42S02），所以"按 SQLState 前缀判"会把
        // 语法错误一起吞掉 —— 而"表不存在"与"语句写错了"在排障上指向完全相反的方向。
        assertThat(SqlDialect.POSTGRES.isMissingTable(new SQLException("syntax error", "42601")))
                .as("PG 的 42 类里还有别的错，不能一并算作缺表").isFalse();
        assertThat(SqlDialect.MYSQL.isMissingTable(new SQLException("syntax error", "42000", 1064)))
                .as("MySQL 的 42 类里还有别的错，不能一并算作缺表").isFalse();
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    /** 七列全给定值，只让时刻变化 —— 这样两条规范行的差只可能来自时刻。 */
    private static String canonical(Instant createdAt) {
        return OrderShardMigrator.canonicalRow(
                "202610080317091200", "u-cross", "SKU-CROSS", 1, 100L, "CREATED", createdAt);
    }
}
