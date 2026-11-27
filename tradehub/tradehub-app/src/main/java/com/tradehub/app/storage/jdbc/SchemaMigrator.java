package com.tradehub.app.storage.jdbc;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * <b>整套换库</b>（#25-13）：把一个命名空间里的<b>全部表</b>从一种库搬到另一种库。
 *
 * <h2>它与 {@link OrderShardMigrator} 不是同一件事（这是本类的第一句话）</h2>
 * <table border="1">
 *   <caption>两个迁移器各自回答什么</caption>
 *   <tr><th></th><th>{@link OrderShardMigrator}（#25-11 / #25-12）</th><th>本类（#25-13）</th></tr>
 *   <tr><td>搬什么</td>
 *       <td>订单分表里<b>库下标 ≥ 1</b> 的那几张（表名由 {@code ShardSpec} 推导）</td>
 *       <td><b>目标库上有的全部表</b>（表名由目标库的元数据给出）</td></tr>
 *   <tr><td>行列固定吗</td>
 *       <td>写死订单那 7 列（{@code order_id … created_at}）</td>
 *       <td>任意列，列清单从元数据读出来</td></tr>
 *   <tr><td>为什么存在</td>
 *       <td>分表形态 → 真分库形态（<b>表名不变，换的是它落在哪个实例上</b>）</td>
 *       <td>数据库产品更换（<b>表名与库名都不变，换的是引擎</b>）</td></tr>
 *   <tr><td>典型触发</td>
 *       <td>打开 {@code tradehub.sharding.second-url} 之前</td>
 *       <td>把 PG 上的存量整体迁到 MySQL（本工程 {@code infra/README.md} §9.6 的第一条）</td></tr>
 * </table>
 *
 * <p>两者共用同一套<b>判据</b>（行数 + SHA-256 规范行指纹、表存在性也算判据、报告里复制计数与
 * 校验结论并排且不合并），共用的部件是 {@link RowFingerprint} 与 {@code OrderShardMigrator}
 * 里那几个值对象（{@code MigrationReport} / {@code TableVerification} / {@code CopyCounts} /
 * {@code ProgressListener}）。<b>共用判据是刻意的</b>：本轮之前"跨引擎"只在订单表上被证明过，
 * 而判据只写了一遍，所以两个工具不可能对"什么叫搬对了"给出不同的答案。
 *
 * <h2>★ 四条设计决定，每条都有代价</h2>
 *
 * <h3>① 要搬哪些表由<b>目标库</b>决定，不由源库决定</h3>
 * 直觉上"把源搬过去"应该以源为准，但换库的语义不是这样：目标是<b>已经用本工程的 DDL 建好</b>
 * 的那个库（{@link TradeSchemaInitializer} 建的），它定义"这个部署需要哪些表"。
 * 源上多出来的表是<b>历史形态的残留</b> —— 本工程的真实例子就摆在数据里：
 * PG 的 {@code tradehub} schema 上有一张 {@code trade_order}（不分片时代的那张），
 * 而 MySQL 侧根本没有它。若以源为准，这个工具会"贴心地"把那张表也建到 MySQL 上，
 * 于是换库完成之后，目标库里多出一张<b>永远没人读写的影子表</b>。
 * （这条与 {@code TradeSchemaInitializer#ddlForShard} 拒绝把规则外表建到第二个库上，
 * 是同一个判断：影子表比"少一张表"更危险，因为它会让"从库侧点名一个库去查"读到一份假数据。）
 *
 * <p>代价：<b>源独有且<b>有数据</b>的表必须被单独报出来</b>（否则那些行会静默地不被搬走）。
 * 所以本类把源独有表分两类处理：<b>空的</b>只是记一笔（它没有数据可丢），
 * <b>有数据的</b>进校验报告并让 {@code clean()} 为假。这条区分不是体贴，
 * 而是"报错要报真问题"——一个永远报警的工具有人学会忽略它。
 *
 * <h3>② 两侧的列集合必须相同，不同就<b>在写任何一行之前</b>当场拒绝</h3>
 * 指纹只覆盖<b>两侧共有的那个列集合</b>。若目标多了一列而它没在指纹里，
 * 那一列搬成什么样都「看不见」；若源多了一列，它会被整列丢掉而指纹照样相同。
 * 所以"列集合相同"不是整洁性要求，是<b>判据的适用前提</b>。
 * 本工程两侧的表由同一份 DDL 生成，这条前提天然成立 —— 而正因为天然成立，
 * 它一旦不成立（有人手工改过一侧的表）就会静默地不成立，所以要显式查。
 *
 * <h3>③ 分页游标与"能不能重跑"是<b>两件</b>事，分别由源与目标回答</h3>
 * 这两件事经常被混成一句"这张表有没有主键"，而它们问的根本不是同一个问题：
 * <ul>
 *   <li><b>分页游标</b>（{@link Paging}）问源表：有没有<b>单列</b>主键能当
 *       {@code WHERE k > ?} 的游标？没有就整表一次读完（{@code LIMIT}/{@code OFFSET} 都不用）。</li>
 *   <li><b>可重跑</b>（{@link #checkRerunSafe}）问目标表：有没有<b>任何</b>唯一约束
 *       （主键或唯一索引）能让 {@code INSERT IGNORE} 去重？</li>
 * </ul>
 * {@code stock_journal} 这张表正好把两者<b>同时</b>打掉（它的 DDL 里没有主键、也没有唯一索引，
 * 只有两个普通索引）：它既没有分页游标，也不能重跑。这不是工具的缺陷，
 * 是那张表的属性 —— <b>"重跑永远安全"这句话的主语是目标表，不是工具</b>。
 * {@link OrderShardMigrator} 可以那么说，只因为四张订单分表都以 {@code order_id} 为主键。
 *
 * <h3>④ 换库之后照样<b>不删源表</b>，理由与 #25-11 一样</h3>
 * 顺序仍然是「<b>复制 → 校验 → 切应用 → 清理</b>」，工具只做前两步。
 * 换库这次更明显：源库是整个回滚网，删它的时刻只能是"目标库跑稳了之后"，
 * 而那个时刻的判据（多跑几天的对账、几个真实业务日）本工具给不出来。所以不提供 {@code pruneSource()}。
 *
 * <h3>⑤ 一张表的内容是<b>行的多重集</b>，不是<b>行的序列</b>（真库逼出来的，见 {@link #scan}）</h3>
 * 最初这版按主键 {@code ORDER BY} 读出、再喂给顺序敏感的指纹，听起来更严 ——
 * 而真库让它当场报了一条纯误报：{@code sku_stock} 的三行主键是
 * {@code SKU-A} / {@code SKU-B} / {@code sku-a}，PG 与 MySQL 的排序规则不同，
 * 排出来的先后不同，于是"行数与数据都对"被报成"指纹 不同"。
 * 「顺序」不是数据的事实，是<b>库的事实</b>；跨引擎时它不可比，所以判据不能建立在它上面。
 * 代价是校验扫描的内存由 O(1) 变 O(n)，如实记下。
 *
 * <h2>它刻意不做的事</h2>
 * <ul>
 *   <li><b>不做"建表"。</b>目标库的表必须是<b>已经建好</b>的（跑一遍
 *       {@link TradeSchemaInitializer#initialize()}）。工具只搬行 ——
 *       自己造表意味着它在"目标形态该是什么样"上给出了第二份答案。</li>
 *   <li><b>不做并发搬运。</b>一张表一条源连接一条目标连接，一张接一张。
 *       并行是加速的正道（见 #25-11 决定 ④），不是这一轮要做的事。</li>
 *   <li><b>不接 Spring 装配、不做 CLI。</b>与 #25-11 同一条理由：谁触发、在哪台机器上跑、
 *       进度存哪，是三个需要人拍板的问题。</li>
 * </ul>
 *
 * <h2>用法</h2>
 * <pre>
 *   var migrator = new SchemaMigrator(
 *           pgPool,    "tradehub",   // 源：PG 里的 schema
 *           mysqlPool, "tradehub",   // 目标：MySQL 里的 database（先跑过建表器）
 *           SqlDialect.POSTGRES, SqlDialect.MYSQL, 500);
 *
 *   MigrationReport report = migrator.migrate();
 *   if (!report.clean()) { throw ... }   // ← 没通过校验就不要往下走
 * </pre>
 *
 * <h2>⚠️ 已知边界（不假装做了）</h2>
 * 没有 CDC / binlog 双写、没有并行分区扫描、没有断点续传；
 * <b>没有任何性能数字</b>（本工程那套表的量级是"几行"，毫秒数是测试自身耗时）。
 * 校验扫描把整张表的规范行先读进内存再排序（<b>O(n) 内存</b>，见决定 ⑤）——
 * 那是"判据不依赖库的排序"的代价，如实记下。
 * 另有一条曾经"离线测不了"的边界，本轮已由真库正面回答：{@code Instant} 的纳秒精度与两侧
 * 时间列的微秒精度之间的截断发生在<b>驱动写库那一刻</b>，而真库给出的答案是
 * PG {@code timestamptz} 与 MySQL {@code datetime(6)} <b>都截到微秒、且截法相同</b>
 * （截尾而不是四舍五入），所以它不会在跨引擎判据上造出 1 微秒的假漂移。
 */
public final class SchemaMigrator {

    private final DataSource sourceDataSource;
    private final String sourceNamespace;
    private final DataSource targetDataSource;
    private final String targetNamespace;
    private final SqlDialect sourceDialect;
    private final SqlDialect targetDialect;
    private final int pageSize;

    public SchemaMigrator(DataSource sourceDataSource, String sourceNamespace,
                          DataSource targetDataSource, String targetNamespace,
                          SqlDialect sourceDialect, SqlDialect targetDialect, int pageSize) {
        if (sourceDataSource == null || targetDataSource == null) {
            throw new IllegalArgumentException("源与目标数据源都必填");
        }
        if (sourceDataSource == targetDataSource) {
            // 与 OrderShardMigrator 同一条守卫：同一个池当成两个库用，每一行都会撞上自己，
            // 于是 inserted 恒为 0、校验恒为"一致"，而结论是假的。
            throw new IllegalArgumentException("源与目标是同一个数据源：那不是换库，是原地重放一遍。"
                    + "这次运行会以「插入 0 行 / 校验通过」收场，而那个结论毫无意义");
        }
        if (sourceNamespace == null || sourceNamespace.isBlank()
                || targetNamespace == null || targetNamespace.isBlank()) {
            throw new IllegalArgumentException("源与目标的命名空间都必填（可以不同："
                    + "PG 侧是 schema、MySQL 侧是 database，本类刻意不假设两者同名）");
        }
        if (sourceDialect == null || targetDialect == null) {
            throw new IllegalArgumentException("两侧方言都必填：读侧方言决定时刻列怎么取出来、"
                    + "缺表是哪个错误码、元数据的命名空间填在哪儿；写侧方言决定幂等插入怎么拼、"
                    + "时刻怎么绑进去。两者错配的症状是「扫描某一侧时报一条看不懂的类型转换错误」，"
                    + "而它指不出是方言接错了");
        }
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize 必须 >= 1，实际 " + pageSize);
        }
        this.sourceDataSource = sourceDataSource;
        this.sourceNamespace = sourceNamespace;
        this.targetDataSource = targetDataSource;
        this.targetNamespace = targetNamespace;
        this.sourceDialect = sourceDialect;
        this.targetDialect = targetDialect;
        this.pageSize = pageSize;
    }

    // ------------------------------------------------------------------
    // 范围：要搬哪些表（纯函数 + 元数据两半）
    // ------------------------------------------------------------------

    /**
     * 本次要搬运的表 —— <b>由目标库的元数据给出</b>，按表名排序。
     *
     * <p>排序是为了让报告与日志稳定可比：表之间的搬运顺序不该影响结论，
     * 而"两次运行的输出不一样"会让人怀疑工具本身不稳。
     */
    public List<String> tablesToMove() throws SQLException {
        return tableNames(targetDialect, targetDataSource, targetNamespace);
    }

    /**
     * 源上有、目标上没有的表（无论空不空）。
     *
     * <p>它们是<b>历史形态的残留</b>，本类不会搬它们（见类注释决定 ①）。
     * 分开报出来的理由是：残留与"要丢数据了"是两件事，而它们的名字看起来一样。
     */
    public List<String> sourceOnlyTables() throws SQLException {
        return sourceOnly(tableNames(sourceDialect, sourceDataSource, sourceNamespace), tablesToMove());
    }

    /**
     * 源独有、<b>而且有行</b>的表 —— 这些行不会被搬走，所以它们必须进校验报告。
     *
     * <p>与 {@link #sourceOnlyTables()} 分开，是因为两者的严重程度完全不同：
     * 空的历史表是一句笔记（没有数据可丢），有数据的历史表是一次真实的数据留存决定
     * —— 要么接受"这些行留在源库上"，要么先合并进目标形态再搬。工具不能替人决定，
     * 但必须让人看见。
     */
    public List<String> sourceOnlyTablesWithRows() throws SQLException {
        List<String> withRows = new ArrayList<>();
        for (String table : sourceOnlyTables()) {
            List<Column> columns = columnsOf(sourceDialect, sourceDataSource, sourceNamespace, table);
            if (scan(sourceDataSource, sourceNamespace, table, columns, sourceDialect).rows() > 0) {
                withRows.add(table);
            }
        }
        return List.copyOf(withRows);
    }

    /**
     * 纯函数：源独有表 = 源表名 − 目标表名。
     *
     * <p>名字<b>按字面比较</b>，不做大小写折叠。两侧的表名都来自同一份 DDL（全小写），
     * 所以折叠不折叠结果一样 —— 而这里刻意选择<b>不</b>折叠：MySQL 在 Linux 上表名大小写敏感、
     * 在 Windows 上不敏感，若工具替它折叠，同一个 schema 在两台机器上会得到不同的
     * "这些表是否存在"的答案，而那个差异会以"某张表没被搬"的形式出现。
     */
    static List<String> sourceOnly(List<String> sourceTables, List<String> targetTables) {
        Set<String> target = new HashSet<>(targetTables);
        Set<String> seen = new LinkedHashSet<>();
        for (String table : sourceTables) {
            if (!target.contains(table)) {
                seen.add(table);
            }
        }
        List<String> result = new ArrayList<>(seen);
        result.sort(String::compareTo);
        return List.copyOf(result);
    }

    /**
     * 纯函数：校验两侧的列集合相同，否则抛出<b>指出差在哪几列</b>的异常（见类注释决定 ②）。
     *
     * <p>比较的是集合而不是顺序：本类发出的每一条语句都<b>点名列出列</b>
     * （{@code INSERT INTO t (a, b) VALUES (?, ?)}、{@code SELECT a, b FROM t}），
     * 所以列的物理顺序不影响正确性 —— 一条"顺序不同就拒绝"的判据会把一个
     * 完全无害的差异升格成故障。判据只拦真正会让结论失真的那种差异：集合不同。
     */
    static void checkSameColumns(String table, List<String> sourceColumns, List<String> targetColumns) {
        Set<String> source = new HashSet<>(sourceColumns);
        Set<String> target = new HashSet<>(targetColumns);
        if (source.equals(target)) {
            return;
        }
        Set<String> onlySource = new LinkedHashSet<>(source);
        onlySource.removeAll(target);
        Set<String> onlyTarget = new LinkedHashSet<>(target);
        onlyTarget.removeAll(source);
        throw new IllegalStateException("表 " + table + " 的两侧列集合不同，拒绝搬运："
                + "只有源有的列=" + onlySource + "，只有目标有的列=" + onlyTarget + "。"
                + "列集合是判据的适用前提 —— 指纹只覆盖这个集合，"
                + "多一列会让「那一列搬错了」在判据上不可见，少一列会让整列数据静默丢掉。"
                + "两侧的表应当由同一份 DDL（TradeSchemaInitializer）建出来；"
                + "若某一侧被人手工改过，先把两侧对齐再搬");
    }

    /**
     * 纯函数：用不用 keyset 分页。
     *
     * <p>游标必须是一个<b>单列</b>的有序键。复合主键<b>能</b>去重（所以不影响重跑），
     * 但不能当单列游标 —— 元组比较（{@code (a, b) > (?, ?)}）在两种库上的写法不同，
     * 而它的收益（省一次全读）远小于"游标写错会漏行、而且不报错"的代价。
     * 索引（非唯一）同样不能当游标：它不保证有序更不保证唯一。
     */
    static Paging pagingFor(List<String> primaryKeyColumns) {
        return primaryKeyColumns != null && primaryKeyColumns.size() == 1
                ? Paging.KEYSET
                : Paging.ONE_STATEMENT;
    }

    /**
     * 纯函数：这张表<b>能不能重跑</b>（见类注释决定 ③）。
     *
     * @param deduplicable  目标表上有没有任何唯一约束（主键或唯一索引）
     * @param targetHasRows 目标表此刻有没有行
     */
    static void checkRerunSafe(String table, boolean deduplicable, boolean targetHasRows) {
        if (deduplicable || !targetHasRows) {
            return;
        }
        throw new IllegalStateException("表 " + table + " 在目标库上没有任何唯一约束（没有主键、"
                + "也没有唯一索引），而它已经有数据 —— 拒绝重跑。"
                + "复制用的 INSERT IGNORE / ON CONFLICT DO NOTHING 靠「唯一约束」去重；"
                + "没有唯一约束时，第二次运行会把整表再插一遍。"
                + "这不会被静默吞掉（校验会报行数不同），但那时数据已经脏了，而清理要靠人。"
                + "两条出路：把目标表清空之后重跑这一次；或者给目标表一个真正的主键 —— "
                + "append-only 的流水表同样需要主键，否则它连「哪一条是哪一条」都答不上来");
    }

    // ------------------------------------------------------------------
    // 复制 + 校验
    // ------------------------------------------------------------------

    /** 复制全部表并校验。等价于 {@code migrate(null)}。 */
    public OrderShardMigrator.MigrationReport migrate() throws SQLException {
        return migrate(null);
    }

    /**
     * 复制全部表，然后<b>独立重读两边</b>做校验。
     *
     * <h2>★ 先做飞行前检查，一个字节都不写</h2>
     * 复制之前先把每一张表的<b>资格</b>查一遍（表在不在源上、列集合是否相同、
     * 目标表能不能容忍重跑）。任何一条不过，<b>在写第一行之前</b>就抛出去。
     * 理由不是整洁：若检查放在复制过程中，"半途而废"的代价是运维必须自己搞清楚
     * <b>哪几张表已经搬过</b>了 —— 而这正是最难从日志里读出来的信息。
     * 资格检查放在前面，失败时"什么都没发生"就是一句可以被相信的话。
     *
     * <p>⚠️ 但它保证不了"整批原子"：跨库没有分布式事务（本工程 §1.26 实测过跨库写的残骸形状）。
     * 能保证的是"<b>要么全部够格、要么一行不写</b>"。
     */
    public OrderShardMigrator.MigrationReport migrate(OrderShardMigrator.ProgressListener listener)
            throws SQLException {
        List<TablePlan> plans = planAll();
        long startedAt = System.nanoTime();
        List<OrderShardMigrator.CopyCounts> copies = new ArrayList<>();
        for (TablePlan plan : plans) {
            OrderShardMigrator.CopyCounts outcome = copyTable(plan);
            copies.add(outcome);
            if (listener != null) {
                listener.afterTableCopied(plan.table(), outcome.scanned(), outcome.inserted());
            }
        }
        List<OrderShardMigrator.TableVerification> verifications = verify();
        return new OrderShardMigrator.MigrationReport(copies, verifications,
                (System.nanoTime() - startedAt) / 1_000_000L);
    }

    /**
     * 只校验：把范围内的表在两边各<b>全量重读一遍</b>，比行数与指纹。
     *
     * <p>范围 = 目标的全部表 + 源独有<b>且有数据</b>的表（后者一定会判成不一致，
     * 因为目标上没有这张表 —— 那是本类要报出来的真问题，见类注释决定 ①）。
     *
     * <p>与 {@code migrate()} 不同，它<b>不做</b>资格检查：它是只读的，
     * 而"诊断要比写入宽容"是刻意的 —— 一侧缺表、列集合不同，恰恰是要诊断出来的事，
     * 不应该在诊断开始之前就被拒绝。
     */
    public List<OrderShardMigrator.TableVerification> verify() throws SQLException {
        List<String> scope = new ArrayList<>(tablesToMove());
        scope.addAll(sourceOnlyTablesWithRows());
        List<OrderShardMigrator.TableVerification> verifications = new ArrayList<>(scope.size());
        for (String table : scope) {
            List<Column> sourceColumns = columnsOf(sourceDialect, sourceDataSource, sourceNamespace, table);
            List<Column> targetColumns = columnsOf(targetDialect, targetDataSource, targetNamespace, table);
            Scan source = scan(sourceDataSource, sourceNamespace, table, sourceColumns, sourceDialect);
            Scan target = scan(targetDataSource, targetNamespace, table, targetColumns, targetDialect);
            verifications.add(new OrderShardMigrator.TableVerification(table,
                    source.exists(), source.rows(), source.fingerprint(),
                    target.exists(), target.rows(), target.fingerprint()));
        }
        return List.copyOf(verifications);
    }

    /**
     * 一行形状描述，供日志/证据行引用。
     *
     * <p>与 {@code OrderShardMigrator} 里那条"读侧方言=… / 写侧方言=…"是同一个作用：
     * <b>把这次运行到底在问哪两个库写成一行可被搜索的证据</b>。
     * 没有它，"库名写反了但恰好还能跑"只能靠事后看数据分布才发现。
     */
    public String describeScope() throws SQLException {
        return "源 " + sourceDialect.id() + "(" + sourceNamespace + ")"
                + " → 目标 " + targetDialect.id() + "(" + targetNamespace + ")"
                + "；目标定义 " + tablesToMove().size() + " 张表，"
                + "源上另有 " + sourceOnlyTables().size() + " 张目标没有的表"
                + "（其中有数据的 " + sourceOnlyTablesWithRows().size() + " 张）";
    }

    // ------------------------------------------------------------------
    // 飞行前检查
    // ------------------------------------------------------------------

    private List<TablePlan> planAll() throws SQLException {
        List<String> tables = tablesToMove();
        if (tables.isEmpty()) {
            // ★ 这条守卫的存在理由：目标库上一张表都没有时，范围是空的，
            //   而空范围会让 clean() 平凡为真 —— 这次运行"成功"了，却什么都没搬。
            //   它最常见的成因是 schema/库名写错（PG 写成 schema、MySQL 写成 database，
            //   见 SqlDialect#jdbcNamespace），而元数据接口对"找不到"只会安静地返回空清单。
            throw new IllegalStateException("目标命名空间 " + targetDialect.id() + "("
                    + targetNamespace + ") 上一张表都没有，拒绝开始："
                    + "要么库名写错了，要么目标库还没跑建表器（TradeSchemaInitializer#initialize）。"
                    + "空范围会让「校验通过」变成一句什么都没做的事的总结");
        }
        List<TablePlan> plans = new ArrayList<>(tables.size());
        for (String table : tables) {
            List<Column> sourceColumns = columnsOf(sourceDialect, sourceDataSource, sourceNamespace, table);
            List<Column> targetColumns = columnsOf(targetDialect, targetDataSource, targetNamespace, table);
            if (targetColumns.isEmpty()) {
                // 不可能发生（表名就是从目标元数据读出来的），除非两次元数据调用之间被删了表。
                throw new IllegalStateException("表 " + table + " 刚还在目标库的元数据里，现在读不到列了 —— "
                        + "这张表在本次运行期间被改动过，请重新开始");
            }
            if (sourceColumns.isEmpty()) {
                throw new IllegalStateException("目标库上有 " + table + "，源库上没有："
                        + "换库搬运的前提是两侧是同一套逻辑表。先确认两个命名空间指的是同一个部署，"
                        + "或者先从目标侧把这张表删掉");
            }
            checkSameColumns(table, names(sourceColumns), names(targetColumns));

            List<String> primaryKey = primaryKeyOf(sourceDialect, sourceDataSource, sourceNamespace, table);
            Paging paging = pagingFor(primaryKey);
            checkRerunSafe(table,
                    hasUniqueKey(targetDialect, targetDataSource, targetNamespace, table),
                    hasAnyRow(targetDialect, targetDataSource, targetNamespace, table));
            plans.add(new TablePlan(table, sourceColumns, paging, orderByFor(primaryKey, sourceColumns)));
        }
        return plans;
    }

    // ------------------------------------------------------------------
    // 复制
    // ------------------------------------------------------------------

    private OrderShardMigrator.CopyCounts copyTable(TablePlan plan) throws SQLException {
        String insertSql = targetDialect.insertIgnoringAnyConflict(
                qualified(targetNamespace, plan.table()), columnCsv(plan.columns()),
                placeholders(plan.columns().size()));
        long scanned = 0;
        long inserted = 0;
        long ignored = 0;
        Object cursor = null;

        try (Connection source = sourceDataSource.getConnection();
             Connection target = targetDataSource.getConnection();
             PreparedStatement insert = target.prepareStatement(insertSql)) {
            while (true) {
                List<Row> page = readPage(source, plan, cursor);
                if (page.isEmpty()) {
                    break;
                }
                for (Row row : page) {
                    bindRow(insert, row.values(), plan, targetDialect);
                    int affected = insert.executeUpdate();
                    if (affected == 1) {
                        inserted++;
                    } else if (affected == 0) {
                        // ⚠️ 0 是两种事实：已存在，或被 INSERT IGNORE 静默吞掉。
                        //    分开它们只能靠 verify() 独立重读（见类注释决定 ③ 与 #25-11 决定 ②）。
                        ignored++;
                    } else {
                        throw new IllegalStateException("单行 INSERT 返回了 " + affected
                                + "（表 " + plan.table() + "）：这只可能是驱动或方言用法出了问题，"
                                + "而「插了几行」算不准的报告没有意义");
                    }
                }
                scanned += page.size();
                if (plan.paging() != Paging.KEYSET) {
                    break;   // 无游标可推进：整表已在这一次查询里读完
                }
                cursor = page.get(page.size() - 1).rawKey();
                if (page.size() < pageSize) {
                    break;
                }
            }
        }
        return new OrderShardMigrator.CopyCounts(plan.table(), scanned, inserted, ignored);
    }

    /**
     * 读一页（有游标时）或整表（没有游标时）。
     *
     * <p>两种 SQL 形态而不是 {@code WHERE (? IS NULL OR k > ?)}：后者让索引失效，
     * 而迁移读的是一张可能很大的表 —— 那点"少写一个分支"的便利不值一个全表扫描。
     */
    private List<Row> readPage(Connection source, TablePlan plan, Object cursor) throws SQLException {
        String qualified = qualified(sourceNamespace, plan.table());
        String select = "SELECT " + columnCsv(plan.columns()) + " FROM " + qualified;
        boolean paged = plan.paging() == Paging.KEYSET;
        String sql;
        if (!paged) {
            sql = select + " ORDER BY " + plan.orderBy();
        } else if (cursor == null) {
            sql = select + " ORDER BY " + plan.cursorColumn() + " LIMIT ?";
        } else {
            sql = select + " WHERE " + plan.cursorColumn() + " > ? ORDER BY " + plan.cursorColumn() + " LIMIT ?";
        }
        List<Row> page = new ArrayList<>(Math.min(pageSize, 256));
        try (PreparedStatement ps = source.prepareStatement(sql)) {
            int index = 1;
            if (paged && cursor != null) {
                // ★ 游标参数<b>从不跨方言</b>：它是在源库上读出来的原始值，又绑回源库的同一条查询。
                //   所以这里刻意用原始的 getObject/setObject，而不是走 readInstant/toDbInstant
                //   —— 后者是"跨库"才需要的规范化，用在同一条连接上只会引入一次无谓的转换。
                ps.setObject(index++, cursor);
            }
            if (paged) {
                ps.setInt(index, pageSize);
            }
            try (ResultSet rs = ps.executeQuery()) {
                int cursorIndex = paged ? indexOf(plan.columns(), plan.cursorColumn()) : -1;
                while (rs.next()) {
                    page.add(new Row(readValues(rs, plan.columns(), sourceDialect),
                            cursorIndex < 0 ? null : rs.getObject(cursorIndex + 1)));
                }
            }
        }
        return page;
    }

    /**
     * 从结果集取一行（泛型版）。
     *
     * <p>★ 时刻列必须走方言的 {@link SqlDialect#readInstant}，而"哪一列是时刻列"由
     * <b>元数据的 JDBC 类型</b>回答（{@link Types#TIMESTAMP} / {@link Types#TIMESTAMP_WITH_TIMEZONE}），
     * 不由列名回答。理由：PG 给的是 {@code OffsetDateTime}、MySQL 给的是 {@code LocalDateTime}，
     * 直接把驱动给的 {@code java.sql.Timestamp} 绑到另一侧会<b>差 8 小时</b>
     * （它是"某个瞬间"，而 MySQL 的 {@code datetime} 是裸墙上时间）——
     * 这类错误不报错，只在业务说"这单怎么早/晚了八小时"时才暴露。
     * 走 {@code Instant} 中转之后，两侧的规范编码是同一个东西。
     */
    private List<Object> readValues(ResultSet rs, List<Column> columns, SqlDialect reader) throws SQLException {
        List<Object> values = new ArrayList<>(columns.size());
        for (int i = 0; i < columns.size(); i++) {
            Column column = columns.get(i);
            values.add(column.timestamp() ? reader.readInstant(rs, column.name()) : rs.getObject(i + 1));
        }
        return values;
    }

    private void bindRow(PreparedStatement insert, List<Object> values, TablePlan plan, SqlDialect writer)
            throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            Object value = values.get(i);
            Column column = plan.columns().get(i);
            if (value == null) {
                // 显式给类型：两个驱动对 setObject(i, null) 的处理并不一致
                // （一个能自己推断，另一个要类型提示），而 null 在这套表里是常态
                // （local_message.last_error、local_tx_log.reason 都可空）。
                insert.setNull(i + 1, column.jdbcType());
            } else if (value instanceof Instant instant) {
                insert.setObject(i + 1, writer.toDbInstant(instant));
            } else {
                insert.setObject(i + 1, value);
            }
        }
    }

    // ------------------------------------------------------------------
    // 扫描（校验用）
    // ------------------------------------------------------------------

    /**
     * 全量扫描一张表：返回<b>行数</b>与<b>指纹</b>。
     *
     * <p>表不存在<b>不当异常</b>：它由列清单为空表示（元数据已经回答过），
     * 而"不存在"与"存在但是空的"对一个迁移的人来说含义相反 —— 见
     * {@code TableVerification#consistent()}（#25-12 缺陷 113 就是这一条漏掉存在性造成的）。
     *
     * <h2>★ 一张表的内容是<b>行的多重集</b>，不是<b>行的序列</b>（本轮真库发现的缺陷 115）</h2>
     * 本方法<b>不再</b>发 {@code ORDER BY}，而是把规范行读进内存后<b>在 Java 侧排序</b>，
     * 再交给顺序敏感的 {@link RowFingerprint}。这不是风格选择，是本轮真库逼出来的修法：
     * 拿到修法之前的实现按主键 {@code ORDER BY sku_id} 读，而 {@code sku_stock} 的三行是
     * {@code SKU-A} / {@code SKU-B} / {@code sku-a} —— <b>大小写不同的主键</b>。
     * PG 侧按它自己的默认排序规则排（大小写不敏感的那一类），MySQL 侧的表被钉在
     * {@code utf8mb4_bin}（见 {@link SqlDialect} 差异表第 3 条），两者排出的顺序
     * <b>不同</b>；于是"数据完全一样"被顺序敏感指纹报成了
     * <pre>
     *   sku_stock：★ 不一致 —— 源 3 行 / 目标 3 行，差 0 行，指纹 不同
     * </pre>
     * —— 行数与数据都对，只有"排出来的先后"不同。那是一条<b>纯误报</b>，而误报比漏报更贵：
     * 一个会说谎的校验器会被人学会忽略。
     *
     * <p>根子上，「顺序」不是数据的事实，是<b>库的事实</b>：它由排序规则决定，而跨引擎换库时
     * 两侧的排序规则是按各自产品默认值来的，本工程没有任何地方把 PG 侧的字符串排序规则钉住。
     * 因此对"两个库里是不是同一批行"这个问题，正确的判据是多重集（multiset），
     * 而不是序列。修法只有两条路：把两侧排序规则钉成同一个（那要在 SQL 里写
     * {@code COLLATE}，且仍然躲不开 MySQL {@code utf8mb4_bin} 的 PAD SPACE 与 PG {@code C}
     * 的 NO PAD 之争），或者<b>不依赖库的排序</b>。本类选后者 —— 它一次把排序规则、
     * 尾随空格、区域设置这一整类差异全部关掉。
     *
     * <p>⚠️ 代价如实记下：<b>校验扫描的内存从 O(1) 变成 O(n)</b>（要装下整张表的规范行）。
     * 这是刻意用内存换判据正确 —— 本工程这套表的量级是"几行"，而一条会说谎的判据
     * 在任何量级上都是错的。顺带失去的一条弱信号："目标侧少了某个索引导致读出顺序不同"
     * 不再被顺带发现；而"索引在不在"本来就该由元数据单独回答（本类已经在
     * {@link #primaryKeyOf} / {@link #hasUniqueKey} 里读它），不该靠一个排序副作用去猜。
     *
     * <p>⚠️ 与 {@link OrderShardMigrator} 的差异：那个工具<b>仍然</b>是顺序敏感的，
     * 也仍然发 {@code ORDER BY order_id}。它在这一点上没被改，理由有两条：它的表选择与列
     * 都是写死的七列订单列，而 {@code order_id} 由 {@link com.tradehub.domain.order.OrderNoGenerator}
     * 生成、是纯数字后缀，两侧排出的顺序不可能不同（#25-12 的跨引擎测试 5 例全绿即此）——
     * 也就是说那条隐患在它身上<b>不可触发</b>；以及它是上一轮已封版的路径，
     * 改它就要改一条已被验证过的判据。这条差异是<b>被记下来的</b>，不是被忽略的。
     */
    private Scan scan(DataSource dataSource, String namespace, String table,
                      List<Column> columns, SqlDialect reader) throws SQLException {
        if (columns.isEmpty()) {
            return new Scan(false, 0L, RowFingerprint.of(List.of()));
        }
        String sql = "SELECT " + columnCsv(columns) + " FROM " + qualified(namespace, table);
        List<String> canonicalRows = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                canonicalRows.add(canonicalRow(readValues(rs, columns, reader)));
            }
        } catch (SQLException e) {
            // ★ 判"表不存在"用的是读侧方言（#25-12 引入 isMissingTable 的同一理由）：
            //   一次运行里两侧会分别出现各自的错误码，所以"我在问哪个库"必须有唯一答案。
            if (reader.isMissingTable(e)) {
                return new Scan(false, 0L, RowFingerprint.of(List.of()));
            }
            throw e;
        }
        // 排序的 ties 是完全相同的行（规范编码逐字符相同），谁先谁后不可区分，
        // 所以排序之后的序列是唯一的 —— 这正是"多重集"能被写成一条指纹的原因。
        return new Scan(true, canonicalRows.size(), rowSetFingerprint(canonicalRows));
    }

    /**
     * 纯函数：一批规范行的<b>行集合</b>指纹 —— 先排序、再走顺序敏感的 {@link RowFingerprint}。
     *
     * <p>这是决定 ⑤ 的全部实现，也是它唯一该被验的地方。抽成纯函数不是为了好看：
     * "顺序不影响结论、但少一行/多一行必须影响结论"这两件事，真库测起来要起两个库，
     * 而它们是<b>判据本身</b>的性质 —— 判据必须能被离线精确驱动，否则"规格换一种形状时
     * 它还对吗"就没有答案（本工程从 #25-11 起一直按这条走）。
     *
     * <p>输入<b>不</b>被原地修改（先拷贝再排）：调用方 `scan` 里那份清单在排序之后还要
     * 用来取 {@code size()}，而"传进去的清单被改了"这种副作用在读到调用点之前是不可见的。
     */
    static String rowSetFingerprint(List<String> canonicalRows) {
        List<String> sorted = new ArrayList<>(canonicalRows);
        sorted.sort(String::compareTo);
        return RowFingerprint.of(sorted);
    }

    // ------------------------------------------------------------------
    // 规范编码（纯函数，离线可精确驱动）
    // ------------------------------------------------------------------

    /**
     * 一行的规范编码（泛型版）。
     *
     * <p>字段之间用 {@link RowFingerprint#FIELD_SEPARATOR} 隔开，空值一律用
     * {@link RowFingerprint#NULL_MARKER}，时刻用 {@link Instant#toString()}
     * （不用毫秒数：两侧的时间列都能保住微秒，截到毫秒会让"只差微秒的两行"被判成同一行）。
     *
     * <p>★ 它与 {@code OrderShardMigrator#canonicalRow} 是<b>两条彼此独立的编码路径</b>，
     * 而它们在同一张订单表上必须给出<b>逐字符相同</b>的结果 —— 那条断言在
     * {@code SchemaMigratorOfflineTest} 里，它防的是"两个迁移器对'同一行'的理解漂移"。
     * 两者唯一的已知差异是<b>空文本列</b>的写法（订单路径写 {@code "null"} 字面量、
     * 这里写 NULL 标记），而它在订单表上不可能触发（六个文本列全 {@code NOT NULL}），
     * 详见 {@link RowFingerprint#NULL_MARKER}。
     */
    static String canonicalRow(List<?> values) {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) {
                builder.append(RowFingerprint.FIELD_SEPARATOR);
            }
            builder.append(canonicalField(values.get(i)));
        }
        return builder.toString();
    }

    /**
     * 单个字段的规范文本。
     *
     * <p>非空、非时刻的值直接 {@code String.valueOf} —— 这是两侧能对齐的关键：
     * {@code varchar}/{@code text} 在两种驱动上都是 {@link String}，
     * {@code integer} 都是 {@link Integer}、{@code bigint} 都是 {@link Long}，
     * 所以九张表用到的那五个类型族里，只有时刻列需要中转。
     */
    static String canonicalField(Object value) {
        if (value == null) {
            return RowFingerprint.NULL_MARKER;
        }
        if (value instanceof Instant instant) {
            return instant.toString();
        }
        return String.valueOf(value);
    }

    // ------------------------------------------------------------------
    // 元数据（唯一需要方言的地方：命名空间填在哪个参数上）
    // ------------------------------------------------------------------

    private static List<String> tableNames(SqlDialect dialect, DataSource dataSource, String namespace)
            throws SQLException {
        SqlDialect.JdbcNamespace scope = dialect.jdbcNamespace(namespace);
        List<String> tables = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rs = connection.getMetaData().getTables(scope.catalog(), scope.schema(), "%",
                     new String[]{"TABLE"})) {
            while (rs.next()) {
                tables.add(rs.getString("TABLE_NAME"));
            }
        }
        tables.sort(String::compareTo);
        return List.copyOf(tables);
    }

    private static List<Column> columnsOf(SqlDialect dialect, DataSource dataSource,
                                          String namespace, String table) throws SQLException {
        SqlDialect.JdbcNamespace scope = dialect.jdbcNamespace(namespace);
        List<Column> columns = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rs = connection.getMetaData().getColumns(scope.catalog(), scope.schema(), table, "%")) {
            while (rs.next()) {
                int jdbcType = rs.getInt("DATA_TYPE");
                columns.add(new Column(rs.getString("COLUMN_NAME"), jdbcType, isTimestamp(jdbcType)));
            }
        }
        // JDBC 规定 getColumns 按 ORDINAL_POSITION 排序，两个驱动都遵守；
        // 列顺序影响绑定顺序与规范编码顺序，所以它是"两侧可比"的前提之一。
        return List.copyOf(columns);
    }

    /** 主键列，按 {@code KEY_SEQ} 排序（复合主键因此保持声明顺序）。没有主键时返回空清单。 */
    private static List<String> primaryKeyOf(SqlDialect dialect, DataSource dataSource,
                                             String namespace, String table) throws SQLException {
        SqlDialect.JdbcNamespace scope = dialect.jdbcNamespace(namespace);
        List<String[]> ordered = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rs = connection.getMetaData().getPrimaryKeys(scope.catalog(), scope.schema(), table)) {
            while (rs.next()) {
                ordered.add(new String[]{rs.getString("KEY_SEQ"), rs.getString("COLUMN_NAME")});
            }
        }
        ordered.sort((left, right) -> Integer.compare(Integer.parseInt(left[0]), Integer.parseInt(right[0])));
        List<String> columns = new ArrayList<>(ordered.size());
        for (String[] row : ordered) {
            columns.add(row[1]);
        }
        return List.copyOf(columns);
    }

    /**
     * 目标表上有没有任何唯一约束（主键或有唯一索引）—— 也就是"能不能重跑"。
     *
     * <p>注意这里问的是<b>目标</b>表：去重发生在写入那一侧（{@code INSERT IGNORE} 靠目标表的
     * 唯一约束生效）。源表有没有唯一键是另一个问题（见 {@link #pagingFor}）。
     */
    private static boolean hasUniqueKey(SqlDialect dialect, DataSource dataSource,
                                       String namespace, String table) throws SQLException {
        if (!primaryKeyOf(dialect, dataSource, namespace, table).isEmpty()) {
            return true;
        }
        SqlDialect.JdbcNamespace scope = dialect.jdbcNamespace(namespace);
        try (Connection connection = dataSource.getConnection();
             ResultSet rs = connection.getMetaData()
                     .getIndexInfo(scope.catalog(), scope.schema(), table, true, false)) {
            while (rs.next()) {
                // 统计信息行的 INDEX_NAME 是 null（JDBC 规定），要跳过 ——
                // 否则任何一张表都会被判成"有唯一索引"。
                if (rs.getString("INDEX_NAME") != null) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasAnyRow(SqlDialect dialect, DataSource dataSource,
                                     String namespace, String table) throws SQLException {
        String sql = "SELECT 1 FROM " + qualified(namespace, table) + " LIMIT 1";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            return rs.next();
        } catch (SQLException e) {
            if (dialect.isMissingTable(e)) {
                return false;
            }
            throw e;
        }
    }

    private static boolean isTimestamp(int jdbcType) {
        // 只认这两种：本工程的表里没有 date/time 列，而把 DATE 也塞进 readInstant
        // 会静默地给一个"日期"补上 00:00:00 —— 那正是本类要避免的那类沉默。
        return jdbcType == Types.TIMESTAMP || jdbcType == Types.TIMESTAMP_WITH_TIMEZONE;
    }

    private static String orderByFor(List<String> primaryKey, List<Column> columns) {
        List<String> key = primaryKey.size() == 1 ? primaryKey : names(columns);
        return String.join(", ", key);
    }

    private static String columnCsv(List<Column> columns) {
        return String.join(", ", names(columns));
    }

    private static List<String> names(List<Column> columns) {
        List<String> names = new ArrayList<>(columns.size());
        for (Column column : columns) {
            names.add(column.name());
        }
        return List.copyOf(names);
    }

    private static String placeholders(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static int indexOf(List<Column> columns, String name) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equals(name)) {
                return i;
            }
        }
        throw new IllegalStateException("游标列 " + name + " 不在本次的列清单里：" + names(columns));
    }

    private static String qualified(String namespace, String table) {
        return namespace + "." + table;
    }

    // ------------------------------------------------------------------
    // 值对象
    // ------------------------------------------------------------------

    /** 分页方式（见类注释决定 ③）。 */
    enum Paging {

        /** 有单列主键可当游标：{@code WHERE k > 上一页最后一个 ORDER BY k LIMIT ?}。 */
        KEYSET,

        /**
         * 没有可用的游标：<b>整表一次读完</b>，不用 {@code OFFSET}。
         *
         * <p>为什么不用 {@code OFFSET}：它在表还在长的时候会每页漏一行<b>而且不报错</b>
         * （见 {@code OrderShardMigrator#copyTable}）—— 一个"静默漏行"的分页比不分页差得多。
         * 代价是这次查询的结果集由驱动自己决定怎么缓冲：本工程那张无游标的表
         * （{@code stock_journal}，append-only 流水）量级很小，这条路可接受；
         * 换成千万行的无主键表，正确的修法是<b>给它一个主键</b>，不是让工具去猜一个游标。
         */
        ONE_STATEMENT
    }

    /** 一列：名字 + 驱动的 JDBC 类型 + 它是不是时刻列（决定读的时候走哪条路径）。 */
    record Column(String name, int jdbcType, boolean timestamp) {
    }

    /** 一张表的搬运计划：列、分页方式、读出顺序。 */
    private record TablePlan(String table, List<Column> columns, Paging paging, String orderBy) {

        /** 游标列就是 {@code orderBy} 在 KEYSET 形态下的那一列。 */
        String cursorColumn() {
            if (paging != Paging.KEYSET) {
                throw new IllegalStateException("表 " + table + " 没有游标，却来问游标列");
            }
            return orderBy;
        }
    }

    /** 读到的一行 + 它的游标原始值（未分页时游标为 {@code null}）。 */
    private record Row(List<Object> values, Object rawKey) {
    }

    /** 一张表的扫描结果。 */
    private record Scan(boolean exists, long rows, String fingerprint) {
    }
}
