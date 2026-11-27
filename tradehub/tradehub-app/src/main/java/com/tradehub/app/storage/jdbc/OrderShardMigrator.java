package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.order.OrderNoGenerator;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * 订单分表<b>按库下标搬家</b>（#25-11）：把默认形态里"全在一个库"的 4 张分表，
 * 按库下标拆到两个物理实例上 —— 也就是 {@code ShardingDataSourceConfiguration}
 * 从 #25-7 起就承诺的那一步里，最后没有兑现的那一段。
 *
 * <h2>它补的是哪一条边界</h2>
 * 第二十八轮把"真分库"跑通了，但分库形态的数据是<b>从空库开始由测试写进去的</b>。
 * 存量怎么办，当时如实写成了"未做"。本类就是那个"未做"。
 *
 * <h2>★ 四条设计决定，每条都有代价，而且都是刻意选的</h2>
 *
 * <h3>① 只搬 {@code 库下标 >= 1} 的表，且表名由 {@link OrderNoGenerator.ShardSpec} 推导</h3>
 * 目标形态下每条库只留自己的那几张表，所以"要搬哪些"= "谁的 {@code locate(gene).dataSourceIndex()}
 * 等于目标库下标"。<b>不写死表名列表</b>：手抄一份 {@code trade_order_1_0 / 1_1} 的后果是
 * 规格从 2×2 改成 2×3 之后，工具还在搬旧的两张，而且<b>照样不报错</b>（那两张表确实存在）。
 * 这与 {@code TradeSchemaInitializer#orderTableNames} 是同一条纪律的两处实现。
 *
 * <h3>② 校验不复用复制阶段的计数 —— 它是<b>独立重读</b>两边全表</h3>
 * 复制阶段能拿到 {@code executeUpdate()} 的返回值，看起来"行数已经有了，不用再读一遍"。
 * 但那两个数回答的是两个不同的问题：一个说"<b>我以为</b>我插进去了几行"，
 * 另一个说"<b>库里此刻</b>有什么"。{@code INSERT IGNORE} 恰好会把重复键以外的错误
 * 也降级成 warning（这条代价见 {@link SqlDialect#insertIgnoringAnyConflict}），
 * 于是 {@code affected=0} 既可能是"已存在"、也可能是"被静默吞掉了"——
 * <b>只有独立重读才能把这两件事分开</b>。校验因此是 O(n) 的第二次全读，
 * 这份开销是买"结论可被相信"的，不省。
 *
 * <h3>③ 幂等插入 ⇒ "从零重跑"永远是对的，所以<b>不做断点续传</b></h3>
 * 复制用 {@code targetDialect.insertIgnoringAnyConflict}（PG 是 {@code ON CONFLICT DO NOTHING}、
 * MySQL 是 {@code INSERT IGNORE}），于是同一行搬两次的第二次是空操作。
 * 这条性质带来一个比"快"更重要的东西：<b>"重跑"这种修复手段总是安全的</b>——
 * 搬漏了重跑、搬到一半崩了重跑、不确定搬没搬完也是重跑。
 * 而一个持久化的断点（"上次读到 order_id=X"）会引入一个<b>新的失败模式</b>：
 * 断点比数据新（比如拷贝期间有并发写、而断点已经前移）→ 那一段永远不搬，
 * 且它<b>看起来</b>像"已经搬完了"。既然校验无论如何都要跑，本工具就不引入这条。
 * 表大到"重扫一遍太贵"时，要加的不是断点，是<b>并行 + 分区扫描</b>。
 *
 * <h3>④ 搬完<b>不删源表</b> —— 这是本工具唯一一处"留着脏东西"的地方</h3>
 * 四步的顺序是：<b>复制 → 校验 → 切应用 → 清理</b>。删源只能在"切应用"之后，
 * 而且它一旦删错就没有退路；源表留着则是最便宜的回滚网。
 * 代价要如实说清：搬完之后主库上仍然留着那两张"已经搬走"的表，
 * 于是"每台库只有自己的表"这个干净形态<b>在清理之前是不成立的</b> ——
 * 它是一句运维事实，不是工具能替你决定的事。所以本类<b>不提供</b> {@code pruneSource()}。
 *
 * <h2>它刻意不做的事</h2>
 * <ul>
 *   <li><b>不批处理。</b>{@code executeBatch()} 在部分驱动上对成功的语句返回
 *       {@code SUCCESS_NO_INFO(-2)}，于是"插了几行"要么算不准、要么得多写一层探测。
 *       迁移工具最需要的性质恰恰是"每一行可精确归因"，所以这里一排一排插。
 *       慢是这份取舍的价格，而加速的正道是并行分片，不是把计数变糊。</li>
 *   <li><b>不假设两侧库名相同。</b>生产里它们相同（本工程刻意让两个实例同名，见
 *       {@code infra/README.md} 第十一节），但"从另一套环境搬过来"是迁移的真实形态之一；
 *       更重要的是：<b>假设同名会让"源与目标其实是两个库"这件事在测试里被藏起来</b>。</li>
 *   <li><b>不处理"非订单表"。</b>规则之外的 6 张表（库存 / 本地消息 / 流水…）在分片规则里
 *       被声明为单表、只能落在一个数据源上，因此它们<b>不参与搬家</b>。
 *       这不是遗漏，是 {@code singleTableRule(String)} 已经决定的事。</li>
 *   <li><b>不接 Spring 装配、不做 CLI。</b>接上去要先定三件事：谁触发（接口？启动参数？）、
 *       在哪台机器上跑（它要同时连两个库）、进度存哪。那是三个需要人拍板的问题，
 *       本类只保证"这三个问题定下来之后，搬的过程是对的、且能被校验"。
 *       直接给一个能被误触发的自动装配端点，比不给更危险。</li>
 * </ul>
 *
 * <h2>用法（就四步，第三步是人做的）</h2>
 * <pre>
 *   var migrator = new OrderShardMigrator(
 *           primaryPool, "tradehub",      // 源：默认形态，4 张分表都在这里
 *           secondPool,  "tradehub",      // 目标：真分库的第二个实例
 *           1,                            // 目标库下标
 *           spec, SqlDialect.MYSQL, 500); // 规格 / 方言 / 每页行数
 *
 *   // #25-12：两侧不同方言 —— 读侧 PG、写侧 MySQL，其余参数一个不变
 *   var crossEngine = new OrderShardMigrator(
 *           pgPool,    "tradehub_src",    // 源：PG（默认形态，分表都在这个 schema 里）
 *           mysqlPool, "tradehub_dst",    // 目标：MySQL（库名刻意不同，本工具不假设同名）
 *           1, spec,
 *           SqlDialect.POSTGRES,          // ← 读侧方言
 *           SqlDialect.MYSQL,             // ← 写侧方言
 *           500);
 *
 *   MigrationReport report = migrator.migrate();
 *   if (!report.clean()) { throw ... }   // ← 没通过校验就不要往下走
 *   // 然后：切应用 → 运维显式清理源表（本类不做）
 * </pre>
 *
 * <p>⚠️ <b>换库的完整形态仍然不做</b>（见文末）：本类的表选择语义是"按库下标搬分表"
 * （{@code targetDataSourceIndex >= 1}），而"把一整套库搬去另一个引擎"要的是
 * "同名 1:1 全搬"。那是<b>表选择策略</b>的差异，不是方言的差异。
 *
 * <h2>★ 两侧可以是不同方言（#25-12）：那三个"独立问题"的答案</h2>
 * #25-11 时本类明确写着"只对两侧同一种方言负责"，并把跨方言列为
 * 「类型映射 / 排序规则 / {@code timestamptz} ↔ {@code datetime(6)} 精度」三个独立问题。
 * 本轮把这条边界推掉，而推掉它的方式<b>不是</b>加一层类型映射表 —— 是发现那三个问题里
 * 有两个<b>本来就不存在</b>，第三个则需要真的去量：
 *
 * <ol>
 *   <li><b>类型映射不需要。</b>七列里唯一有方言差异的是 {@code created_at}，
 *       而两侧都走 {@link SqlDialect#readInstant} / {@link SqlDialect#toDbInstant} ——
 *       也就是它在 Java 侧的<b>中转类型是 {@link Instant}</b>，
 *       不是驱动给的那个 {@code OffsetDateTime} / {@code LocalDateTime}。
 *       于是"类型映射"这件事在 #25-9 引入方言枚举时就做完了；
 *       本类缺的只是<b>把读侧方言与写侧方言分开</b>（原来一个字段两用）。</li>
 *   <li><b>排序规则不影响判据。</b>指纹建立在两件事上：读出顺序按 {@code order_id}，
 *       以及字段值在 Java 侧按 {@code String} 比较（字节，不经过数据库的比较器）。
 *       而"顺序一致"本身就在判据里 —— {@link #fingerprintOf} 刻意<b>顺序敏感</b>，
 *       两侧顺序若不同指纹必然不同；实测相同（见 {@code OrderShardMigratorCrossEngineIntegrationTest}）。
 *       <br>⚠️ 但这只保证「判据不受影响」，<b>不保证大小写不会被中间某层抹平</b>。
 *       后者必须由集成测试直接断言<b>落到目标库里的值</b>：若两侧都被抹平，
 *       指纹照样相同 —— 那正是一个指纹抓不到的静默错误。</li>
 *   <li><b>精度是真的，而且必须真的进指纹。</b>两侧的时间列都是微秒级
 *       （PG {@code timestamptz} / MySQL {@code datetime(6)}），
 *       而 {@link Instant#toString()} 保留到微秒。这条不是"应该没问题"：
 *       集成测试把目标库某一行的 {@code created_at} 改掉<b>1 微秒</b>，
 *       校验必须报不一致 —— 改 1 毫秒能报不算数，那可能是毫秒精度在兜底。</li>
 * </ol>
 *
 * <p>于是改动只有一处：<b>读侧用源方言、写侧用目标方言</b>。
 * 八参构造原样保留（两侧同一个方言），单方言路径因此<b>逐字节不变</b> ——
 * 它既有的 23 例测试一行没改，就是这条承诺的回归网。
 */
public final class OrderShardMigrator {

    /** 订单表的全部列，顺序即绑定顺序；与 {@code TradeSchemaInitializer#orderTableDdl} 同一份真值。 */
    private static final String COLUMNS =
            "order_id, user_id, sku_id, quantity, amount_cents, status, created_at";

    /** 七个占位符，与 {@link #COLUMNS} 逐项对齐。 */
    private static final String PLACEHOLDERS = "?, ?, ?, ?, ?, ?, ?";

    // 指纹的三个"魔法字节"（字段分隔符 / 行分隔符 / 空值占位）与摘要算法本身，
    // 从 #25-13 起住在 {@link RowFingerprint} 里 —— 本轮多了一个迁移器
    // （{@link SchemaMigrator}，整套换库），而"指纹契约"不能有两个实现：
    // 分隔符若各写一份，两个工具 diff 出来的差异就有两种含义（数据不同 / 工具不同），
    // 而后者会伪装成前者。搬走的是三个常量与累加器，<b>本类的编码与判据一个字没改</b>。

    private final DataSource sourceDataSource;
    private final String sourceSchema;
    private final DataSource targetDataSource;
    private final String targetSchema;
    private final int targetDataSourceIndex;
    private final OrderNoGenerator.ShardSpec spec;

    /**
     * 读侧方言（#25-12）。
     *
     * <p>源库是哪种库，就用它读 —— 它回答两件事：{@code created_at} 怎么从
     * {@link ResultSet} 里取出来（PG 是 {@code OffsetDateTime}、MySQL 是
     * {@code LocalDateTime}），以及"表不存在"是哪个错误码。
     */
    private final SqlDialect sourceDialect;

    /**
     * 写侧方言（#25-12）。
     *
     * <p>目标库是哪种库，就用它写 —— 它回答两件事：幂等插入怎么拼
     * （PG {@code ON CONFLICT DO NOTHING} / MySQL {@code INSERT IGNORE}），
     * 以及 {@link Instant} 怎么绑进去（{@code OffsetDateTime} / {@code LocalDateTime}）。
     */
    private final SqlDialect targetDialect;

    private final int pageSize;

    /**
     * 单方言形态的构造（#25-11）：两侧是同一种库。
     *
     * <p>它委托给九参构造（两侧传同一个方言），所以<b>"两侧同方言"这条路径的行为逐字节不变</b>。
     * #25-11 那 23 例测试一行没改仍然全绿，就是这条承诺的回归网 ——
     * 一个"加能力"的改动若能悄悄改掉旧路径，那它加的不是能力，是风险。
     */
    public OrderShardMigrator(DataSource sourceDataSource, String sourceSchema,
                              DataSource targetDataSource, String targetSchema,
                              int targetDataSourceIndex,
                              OrderNoGenerator.ShardSpec spec,
                              SqlDialect dialect, int pageSize) {
        this(sourceDataSource, sourceSchema, targetDataSource, targetSchema, targetDataSourceIndex,
                spec, dialect, dialect, pageSize);
    }

    /**
     * 跨方言形态的构造（#25-12）：<b>读侧用 {@code sourceDialect}、写侧用 {@code targetDialect}</b>。
     *
     * <h2>为什么必须是两个方言而不是一个</h2>
     * 一个方言字段<b>两用</b>（既描述源怎么读、也描述目标怎么写）这件事，两侧同库时看不出来；
     * 一旦两侧是 PG 与 MySQL，它就是唯一的错处 —— 而它的症状很会骗人：
     * 用 MySQL 的读法去读 PG 的 {@code timestamptz}，那一列取不出来，
     * 失败出现在<b>校验阶段扫描源表</b>的那一遍，看起来像"源库坏了"，
     * 完全指不出是"方言接错了"。
     *
     * <p>反过来，把两个方言拆开之后，这条错配在<b>构造期</b>就不存在了 ——
     * 不是靠校验，是靠"根本写不出一个没有读侧方言的对象"。
     *
     * @param sourceDataSource      源实例
     * @param sourceSchema          源库名。{@code targetDataSourceIndex} 对应的那几张分表都在这个库里
     * @param targetDataSource      目标实例（<b>必须与源不是同一个数据源</b>）
     * @param targetSchema          目标库名。表名与源侧<b>逐字相同</b>（这正是"表名一个都不用改"）
     * @param targetDataSourceIndex 目标库下标，必须 {@code >= 1}：搬进 0 号库等于没搬，
     *                              而允许它会让"工具跑了一次什么都没发生"变成一个静默的成功
     * @param spec                  分片规格。它是"要搬哪几张表"的唯一真值源
     * @param sourceDialect         读侧方言（源库）
     * @param targetDialect         写侧方言（目标库）
     * @param pageSize              每页行数（keyset 分页）。必须 {@code >= 1}
     */
    public OrderShardMigrator(DataSource sourceDataSource, String sourceSchema,
                              DataSource targetDataSource, String targetSchema,
                              int targetDataSourceIndex,
                              OrderNoGenerator.ShardSpec spec,
                              SqlDialect sourceDialect, SqlDialect targetDialect, int pageSize) {
        if (sourceDataSource == null || targetDataSource == null) {
            throw new IllegalArgumentException("源与目标数据源都必填");
        }
        if (sourceDataSource == targetDataSource) {
            // 同一个池当成两个库用：搬出来的每一行都会撞上自己，于是 inserted 恒为 0、
            // 校验恒为"一致"，而结论是假的。这种配置错必须当场炸，不能"跑完看起来没事"。
            throw new IllegalArgumentException("源与目标是同一个数据源：那不是在搬家，"
                    + "是在原地重放一遍。这次运行会以 inserted=0 / 校验通过收场，而结论毫无意义");
        }
        if (sourceSchema == null || sourceSchema.isBlank()
                || targetSchema == null || targetSchema.isBlank()) {
            throw new IllegalArgumentException("源与目标的库名都必填（可以不同 —— "
                    + "本工具刻意不假设两侧同名，理由见类注释）");
        }
        if (spec == null || sourceDialect == null || targetDialect == null) {
            throw new IllegalArgumentException("分片规格与两侧方言都必填："
                    + "规格决定要搬哪几张表（不写死表名）；读侧方言决定时刻怎么从结果集里取出来，"
                    + "写侧方言决定幂等插入怎么拼、时刻怎么绑进去 —— 两者错配的症状是"
                    + "「扫描源表时报一条看不懂的类型转换错误」，它指不出是方言接错了");
        }
        if (targetDataSourceIndex < 1 || targetDataSourceIndex >= spec.dataSourceCount()) {
            throw new IllegalArgumentException("目标库下标 " + targetDataSourceIndex
                    + " 越界：它必须落在 [1, " + spec.dataSourceCount() + ") 里。"
                    + "取 0 意味着「搬回源库」，那不是这个工具做的事；"
                    + "上界由分片规格决定（规格 " + spec.dataSourceCount() + " 条库）");
        }
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize 必须 >= 1，实际 " + pageSize);
        }
        this.sourceDataSource = sourceDataSource;
        this.sourceSchema = sourceSchema;
        this.targetDataSource = targetDataSource;
        this.targetSchema = targetSchema;
        this.targetDataSourceIndex = targetDataSourceIndex;
        this.spec = spec;
        this.sourceDialect = sourceDialect;
        this.targetDialect = targetDialect;
        this.pageSize = pageSize;
    }

    // ------------------------------------------------------------------
    // 要搬哪些表
    // ------------------------------------------------------------------

    /**
     * 需要搬家的表名，按库下标筛选后<b>去重且按表名排序</b>。
     *
     * <p>排序是为了让报告与日志稳定可比：一张表的搬动顺序不该影响结论，
     * 而"两次运行的输出不一样"会让人怀疑工具本身不稳。
     */
    public List<String> tablesToMove() {
        return tablesToMoveFor(spec, targetDataSourceIndex);
    }

    /**
     * {@link #tablesToMove()} 的<b>纯函数</b>形态：只吃规格与库下标，不碰任何连接。
     *
     * <p>抽成 {@code static} 不只是为了好写测试 —— 这条推导是"要搬哪些表"的<b>唯一实现</b>，
     * 而它的正确性完全由分片算术决定（{@code gene / 每库表数}）。让它能脱离数据库被
     * 逐一规格地驱动，才谈得上"规格改了它跟着改"。
     *
     * @param dataSourceIndex 目标库下标，取值 {@code [0, spec.dataSourceCount())}
     */
    static List<String> tablesToMoveFor(OrderNoGenerator.ShardSpec spec, int dataSourceIndex) {
        if (spec == null) {
            throw new IllegalArgumentException("分片规格必填：表名由它推导，不写死");
        }
        if (dataSourceIndex < 0 || dataSourceIndex >= spec.dataSourceCount()) {
            throw new IllegalArgumentException("库下标 " + dataSourceIndex + " 越界（规格 "
                    + spec.dataSourceCount() + " 条库）：越界时不报错才是危险的 —— "
                    + "它会安静地返回一张空清单，于是「没有表要搬」与「这个库根本不存在」长得一样");
        }
        List<String> tables = new ArrayList<>();
        for (int gene = 0; gene < spec.shardCount(); gene++) {
            OrderNoGenerator.ShardLocation location = spec.locate(gene);
            if (location.dataSourceIndex() != dataSourceIndex) {
                continue;
            }
            String table = location.tableName(TradeSchemaInitializer.TABLE_ORDER);
            if (!tables.contains(table)) {
                tables.add(table);
            }
        }
        tables.sort(String::compareTo);
        return List.copyOf(tables);
    }

    // ------------------------------------------------------------------
    // 复制 + 校验
    // ------------------------------------------------------------------

    /** 复制并校验。等价于 {@code migrate(null)}。 */
    public MigrationReport migrate() throws SQLException {
        return migrate(null);
    }

    /**
     * 复制全部待搬的表，然后<b>独立重读两边</b>做校验。
     *
     * <p>{@code listener} 在<b>每一张表复制完、且它的两条连接都已归还之后</b>被调用，
     * 所以它里面可以安全地借用同一个池（本工程的集成测试正是用它来模拟
     * "迁移还没结束、应用还在写"这个窗口）。传 {@code null} 表示不关心进度。
     *
     * <p>⚠️ 一次 {@code migrate()} <b>不保证</b>在"有并发写"时收工干净 ——
     * 那不是缺陷，是"迁移期间应用还在写"这件事的必然结果。工具在这里的职责是
     * <b>把漂移报出来</b>，而不是假装没发生。收工的正确姿势是：把写停掉（或切了应用）之后
     * <b>再跑一次</b>，直到 {@link MigrationReport#clean()} 为真。
     */
    public MigrationReport migrate(ProgressListener listener) throws SQLException {
        long startedAt = System.nanoTime();
        List<CopyCounts> copies = new ArrayList<>();
        for (String table : tablesToMove()) {
            CopyCounts outcome = copyTable(table);
            copies.add(outcome);
            if (listener != null) {
                listener.afterTableCopied(table, outcome.scanned(), outcome.inserted());
            }
        }
        List<TableVerification> verifications = verify();
        return new MigrationReport(copies, verifications, (System.nanoTime() - startedAt) / 1_000_000L);
    }

    /**
     * 只校验：把待搬的表在两边各<b>全量重读一遍</b>，比行数与指纹。
     *
     * <p>独立于 {@link #migrate} 存在，是因为"搬完之后过一段时间再核一次"是真实需求：
     * 切应用之前、切之后、第二天早上，问的都是同一句话。它有副作用吗？没有 ——
     * 全是 {@code SELECT}，可以在生产上随时跑。
     */
    public List<TableVerification> verify() throws SQLException {
        List<TableVerification> verifications = new ArrayList<>();
        for (String table : tablesToMove()) {
            // ★ 两侧各用自己的方言读（#25-12）：源可能是 PG、目标可能是 MySQL。
            //   这里若两边都用同一个方言，"跨方言"就只剩下一句注释 —— 而它不会报错，
            //   它会安静地把另一侧的某一列读成错的东西。
            Scan source = scan(sourceDataSource, sourceSchema, table, sourceDialect);
            Scan target = scan(targetDataSource, targetSchema, table, targetDialect);
            verifications.add(new TableVerification(table,
                    source.exists(), source.rows(), source.fingerprint(),
                    target.exists(), target.rows(), target.fingerprint()));
        }
        return List.copyOf(verifications);
    }

    /**
     * 搬一张表：keyset 分页读源、逐行幂等插目标。
     *
     * <p>keyset（{@code WHERE order_id > 上一页最后一个}）而不是 {@code OFFSET}：
     * 迁移期间表<b>可能还在长</b>，而 {@code OFFSET} 在那种情形下会漏行 ——
     * 一页插入一行，翻页时整页后移，于是每页都刚好跳过一行，<b>而且不报错</b>。
     * 这不是性能取舍，是正确性。
     */
    private CopyCounts copyTable(String table) throws SQLException {
        String insertSql = targetDialect.insertIgnoringAnyConflict(
                qualified(targetSchema, table), COLUMNS, PLACEHOLDERS);
        long scanned = 0;
        long inserted = 0;
        long ignored = 0;
        String lastKey = null;

        try (Connection source = sourceDataSource.getConnection();
             Connection target = targetDataSource.getConnection();
             PreparedStatement insert = target.prepareStatement(insertSql)) {
            while (true) {
                List<OrderRow> page = readPage(source, table, lastKey, sourceDialect);
                if (page.isEmpty()) {
                    break;
                }
                for (OrderRow row : page) {
                    bindRow(insert, row, targetDialect);
                    int affected = insert.executeUpdate();
                    if (affected == 1) {
                        inserted++;
                    } else if (affected == 0) {
                        // ⚠️ 0 是**两种**事实：已存在，或被 INSERT IGNORE 静默吞掉。
                        //    想分开它们只能靠 scan() 独立重读 —— 见类注释 ②。
                        ignored++;
                    } else {
                        // 单行 INSERT 不该返回别的数。宁可当场红，也不要把一个
                        // "不知道插了几行"的运行记进报告。
                        throw new IllegalStateException("单行 INSERT 返回了 " + affected
                                + "（表 " + table + "）：这只可能是驱动或方言用法出了问题，"
                                + "而「插了几行」算不准的报告没有意义");
                    }
                }
                scanned += page.size();
                lastKey = page.get(page.size() - 1).orderId();
                if (page.size() < pageSize) {
                    break;
                }
            }
        }
        return new CopyCounts(table, scanned, inserted, ignored);
    }

    /**
     * 读一页。
     *
     * <p>两段 SQL 而不是 {@code WHERE (? IS NULL OR order_id > ?)}：后者让索引失效，
     * 而迁移读的是一张可能很大的表 —— 那点"少写一个分支"的便利不值一个全表扫描。
     *
     * @param reader 读侧方言。它<b>只</b>影响 {@code created_at} 怎么取出来（#25-12）——
     *               其余六列都是 {@code String}/{@code int}/{@code long}，两种驱动给的东西一样
     */
    private List<OrderRow> readPage(Connection source, String table, String lastKey, SqlDialect reader)
            throws SQLException {
        String qualified = qualified(sourceSchema, table);
        String sql = lastKey == null
                ? "SELECT " + COLUMNS + " FROM " + qualified + " ORDER BY order_id LIMIT ?"
                : "SELECT " + COLUMNS + " FROM " + qualified
                        + " WHERE order_id > ? ORDER BY order_id LIMIT ?";
        List<OrderRow> page = new ArrayList<>(Math.min(pageSize, 256));
        try (PreparedStatement ps = source.prepareStatement(sql)) {
            int index = 1;
            if (lastKey != null) {
                ps.setString(index++, lastKey);
            }
            ps.setInt(index, pageSize);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    page.add(readRow(rs, reader));
                }
            }
        }
        return page;
    }

    /**
     * 从结果集取一行。
     *
     * <p>★ 七列里<b>只有 {@code created_at} 与方言有关</b> —— 而它偏偏是最容易出错的一列：
     * PG 给的是 {@code OffsetDateTime}（带时区）、MySQL 给的是 {@code LocalDateTime}（不带）。
     * 两者经 {@link SqlDialect#readInstant} 之后都变成 {@link Instant}，
     * 也就是<b>规范编码的输入类型是方言无关的</b> —— 这正是跨方言指纹能相等的原因（#25-12）。
     */
    private OrderRow readRow(ResultSet rs, SqlDialect reader) throws SQLException {
        return new OrderRow(
                rs.getString("order_id"),
                rs.getString("user_id"),
                rs.getString("sku_id"),
                rs.getInt("quantity"),
                rs.getLong("amount_cents"),
                rs.getString("status"),
                reader.readInstant(rs, "created_at"));
    }

    private void bindRow(PreparedStatement insert, OrderRow row, SqlDialect writer) throws SQLException {
        insert.setString(1, row.orderId());
        insert.setString(2, row.userId());
        insert.setString(3, row.skuId());
        insert.setInt(4, row.quantity());
        insert.setLong(5, row.amountCents());
        insert.setString(6, row.status());
        // 时刻必须走<b>写侧</b>方言：PG 是 OffsetDateTime、MySQL 是 LocalDateTime，
        // 两者都在"不让驱动做隐式时区换算"的前提下表达同一个 UTC 裸值。
        // 用错一侧的症状不是报错，是**差 8 小时**（见 SqlDialect 差异表第 9 条）。
        insert.setObject(7, writer.toDbInstant(row.createdAt()));
    }

    /**
     * 全量扫描一张表：返回<b>行数</b>与<b>指纹</b>。
     *
     * <p>流式累加指纹而不是先把整表读进内存：一张千万行的表读成 {@code List<String>}
     * 会直接吃掉几个 GB，而指纹需要的只是"跑一遍"。内存 O(1)。
     *
     * <p>表不存在<b>不当异常</b>：目标库上还没建这张表时，"它不存在"与"它是空的"
     * 对一个迁移的人来说含义相反，所以本方法把它作为 {@code exists=false} 如实报出来，
     * 让 {@link TableVerification} 去呈现，而不是在这里抛掉一条能说明问题的证据。
     *
     * <p>★ 判"表不存在"用的是<b>读侧方言</b>（#25-12，见 {@link SqlDialect#isMissingTable}）。
     * 同方言时这条判据从来没被证伪过：一次运行里只可能出现一个错误码，
     * 于是"把两个码都认上"看起来无害、甚至像保险。跨方言之后两个码会真的分别出现 ——
     * 而那时"这段代码在问哪个库"必须有一个答案，答案就是 {@code reader}。
     *
     * @param reader 读侧方言：既决定 {@code created_at} 怎么取出来，也决定"缺表"是哪个错误码
     */
    private Scan scan(DataSource dataSource, String schema, String table, SqlDialect reader)
            throws SQLException {
        String sql = "SELECT " + COLUMNS + " FROM " + qualified(schema, table) + " ORDER BY order_id";
        RowFingerprint fingerprint = new RowFingerprint();
        long rows = 0;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                fingerprint.add(readRow(rs, reader).canonical());
                rows++;
            }
        } catch (SQLException e) {
            if (reader.isMissingTable(e)) {
                return new Scan(false, 0L, fingerprint.hex());
            }
            throw e;
        }
        return new Scan(true, rows, fingerprint.hex());
    }

    private static String qualified(String schema, String table) {
        return schema + "." + table;
    }

    // ------------------------------------------------------------------
    // 指纹（纯函数，离线可精确驱动）
    // ------------------------------------------------------------------

    /**
     * 一行的规范编码。
     *
     * <p>字段顺序与 {@link #COLUMNS} 一致；字段之间用 {@link #FIELD_SEPARATOR} 隔开，
     * 保证"不同数据不撞同一个指纹"（理由见该常量的注释）。
     * 时刻用 {@link Instant#toString()} 而不是毫秒数：MySQL 的 {@code datetime(6)}
     * 与 PG 的 {@code timestamptz} 都保得住微秒，截成毫秒会让两行只差微秒的数据
     * 被判成同一行 —— 而"上一轮迁移之后又更新过"恰恰可能只差这么点。
     */
    static String canonicalRow(String orderId, String userId, String skuId, int quantity,
                               long amountCents, String status, Instant createdAt) {
        return String.valueOf(orderId) + RowFingerprint.FIELD_SEPARATOR
                + String.valueOf(userId) + RowFingerprint.FIELD_SEPARATOR
                + String.valueOf(skuId) + RowFingerprint.FIELD_SEPARATOR
                + quantity + RowFingerprint.FIELD_SEPARATOR
                + amountCents + RowFingerprint.FIELD_SEPARATOR
                + String.valueOf(status) + RowFingerprint.FIELD_SEPARATOR
                + (createdAt == null ? RowFingerprint.NULL_MARKER : createdAt.toString());
    }

    /**
     * 一批规范行（必须已按 {@code order_id} 排序）的指纹。
     *
     * <p>刻意<b>顺序敏感</b>：两侧的读出语句都带 {@code ORDER BY order_id}，
     * 所以"顺序"本身也是一条可被校验的事实 —— 如果目标侧少了某个索引导致读出顺序不同，
     * 那是一个值得当场知道的问题，而不是一个该被"排序不敏感"抹平的细节。
     */
    static String fingerprintOf(List<String> canonicalRows) {
        return RowFingerprint.of(canonicalRows);
    }

    // ------------------------------------------------------------------
    // 值对象
    // ------------------------------------------------------------------

    /** 一行订单（本工具眼里只有这七列 —— 与 {@link #COLUMNS} 同一份真值）。 */
    private record OrderRow(String orderId, String userId, String skuId, int quantity,
                            long amountCents, String status, Instant createdAt) {

        String canonical() {
            return canonicalRow(orderId, userId, skuId, quantity, amountCents, status, createdAt);
        }
    }

    /** 一张表的扫描结果。 */
    private record Scan(boolean exists, long rows, String fingerprint) {
    }

    /**
     * 一张表的<b>复制计数</b>。
     *
     * <p>{@code inserted} 与 {@code ignored} 都来自 {@code executeUpdate()} 的返回值，
     * 也就是说它们记录的是"<b>语句报告</b>了什么"，不是"库里有什么"。
     * 结论请用 {@link TableVerification}，不要用这两个数。
     */
    public record CopyCounts(String table, long scanned, long inserted, long ignored) {

        /** 报告用的一句话。 */
        String describe() {
            return table + "：扫过 " + scanned + " 行，插入 " + inserted
                    + " 行，被忽略（已存在或错误被降级）" + ignored + " 行";
        }
    }

    /**
     * 一张表的<b>校验结论</b>：两边各全量重读一遍之后的对比。
     *
     * @param sourceExists      源库上这张表在不在（{@code false} 与"在但是空的"含义相反）
     * @param targetExists      目标库上这张表在不在
     * @param sourceFingerprint 源侧全表指纹（空表也有指纹，是空输入的摘要）
     */
    public record TableVerification(String table,
                                    boolean sourceExists, long sourceRows, String sourceFingerprint,
                                    boolean targetExists, long targetRows, String targetFingerprint) {

        /**
         * 判定一致：<b>两侧的表都存在</b>，且行数相同、指纹相同。
         *
         * <h2>★ 为什么"表存在"也是判据的一部分（#25-12 发现的缺陷 113）</h2>
         * 原来这里只比行数与指纹，于是有一个组合会被判成一致：
         * <pre>
         *   源：表不存在（扫出来 0 行、空摘要）
         *   目标：表存在、0 行、空摘要
         * </pre>
         * 这两个"0 行 + 空指纹"<b>一模一样</b>，而它们的含义完全相反 ——
         * 前者是"你要搬的东西根本不在源库上"（源形态不对、schema 指错了、或者源已经被动过），
         * 后者是"目标库建好了，还没开始搬"。只比行数与指纹，前一种会被判"一致"，
         * 于是 {@link MigrationReport#clean()} 为真、运维读到一句"校验通过"。
         *
         * <p>这个组合是<b>跨引擎测试第一次真实走到</b>的：同方言时用例都是删<b>目标</b>表
         * （源有 2 行 vs 目标 0 行，行数之差先把不一致兜住了），
         * 所以"删源表"这条路径上的判据从来没被验过。
         *
         * <p>注意它与"两边都在、都是 0 行"是两件事：后者确实是一致的（一张空表搬成一张空表），
         * 所以这里要的是 {@code sourceExists && targetExists}，不是"行数不能为 0"。
         */
        public boolean consistent() {
            return sourceExists && targetExists
                    && sourceRows == targetRows && sourceFingerprint.equals(targetFingerprint);
        }

        /** 目标比源多/少几行（负数 = 少了）。 */
        public long rowDelta() {
            return targetRows - sourceRows;
        }

        String describe() {
            if (consistent()) {
                return table + "：一致（" + sourceRows + " 行，指纹 " + brief(sourceFingerprint) + "）";
            }
            return table + "：★ 不一致 —— 源 " + rows(sourceExists, sourceRows)
                    + " / 目标 " + rows(targetExists, targetRows)
                    // 存在性不同时"差几行"会误导人（两边都 0 行时差值是 0），所以明写出来。
                    + (sourceExists == targetExists ? "" : "（两侧的表存在性不同）")
                    + "，差 " + rowDelta() + " 行，指纹 "
                    + (sourceFingerprint.equals(targetFingerprint) ? "相同" : "不同");
        }

        /**
         * 指纹的前 12 位（够人眼比对），短于 12 位时原样返回。
         *
         * <h2>为什么要写这个而不是直接 {@code substring(0, 12)}</h2>
         * 真指纹是 SHA-256 的 64 位十六进制，所以 {@code substring(0, 12)} 在线上永远成立 ——
         * 于是它会一直"看起来没问题"，直到有一天有人拿一份手造的、或者被截断过的指纹
         * 去调 {@code describe()}（排障时把指纹贴来贴去，这是最常见的动作），
         * 那时报的是 {@code StringIndexOutOfBoundsException}：<b>一条与"指纹对不上"毫无关系的报错</b>，
         * 而且它出现在本该只用来说明的 {@code describe()} 里。
         * 本轮这条就是被离线测试抓出来的（缺陷 108）—— 它正是"判据要能被离线精确驱动"
         * 那条纪律的收益：真库测试永远不会喂给它一个 3 位指纹。
         */
        private static String brief(String fingerprint) {
            if (fingerprint == null) {
                return "null";
            }
            return fingerprint.length() <= 12 ? fingerprint : fingerprint.substring(0, 12) + "…";
        }

        private static String rows(boolean exists, long count) {
            return exists ? (count + " 行") : "表不存在";
        }
    }

    /**
     * 一次运行的报告：<b>复制计数</b>与<b>校验结论</b>并排放着，不做合并。
     *
     * <p>故意不提供一个"总共搬了多少行"的单一数字 —— 那个数字要么来自复制计数
     * （不可信）、要么来自两边行数之差（在有并发写时没有意义）。分开报，
     * 让读的人自己看到"我以为的"与"实际是的"可能不一致。
     */
    public record MigrationReport(List<CopyCounts> copies,
                                  List<TableVerification> verifications,
                                  long elapsedMillis) {

        /** 全部表都通过校验。只有它为真时，"搬完了"才是一句成立的话。 */
        public boolean clean() {
            return verifications.stream().allMatch(TableVerification::consistent);
        }

        /** 校验不通过的表名（空 = 干净）。 */
        public List<String> driftedTables() {
            return verifications.stream()
                    .filter(v -> !v.consistent())
                    .map(TableVerification::table)
                    .toList();
        }

        /** 报告用的一句话判读。 */
        public String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append(clean() ? "校验通过" : "★ 校验未通过（" + driftedTables() + "）");
            sb.append("，耗时 ").append(elapsedMillis).append(" ms；");
            for (CopyCounts copy : copies) {
                sb.append('[').append(copy.describe()).append("] ");
            }
            for (TableVerification verification : verifications) {
                sb.append('[').append(verification.describe()).append("] ");
            }
            return sb.toString().trim();
        }
    }

    /**
     * 每一张表复制完（且连接已归还）之后的回调。
     *
     * <p>它是一个<b>实</b>功能（迁移大表时需要进度），不是为测试加的钩子 ——
     * 本工程的集成测试恰好用它来制造"迁移期间应用还在写"这个窗口，
     * 因为那是唯一一个能让那个窗口<b>确定性</b>出现的时刻。
     */
    @FunctionalInterface
    public interface ProgressListener {

        /**
         * @param table    刚复制完的表
         * @param scanned  这张表扫过的行数
         * @param inserted 这张表真正插进去的行数
         */
        void afterTableCopied(String table, long scanned, long inserted);
    }
}
