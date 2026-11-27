package com.tradehub.app.storage.jdbc;

import com.tradehub.domain.order.OrderNoGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * 幂等建表（#25-5c）。
 *
 * <h2>为什么 DDL 写在代码里而不是一个 {@code schema.sql} 资源文件</h2>
 * 两条理由，第二条更重要：
 * <ol>
 *   <li>schema 名是配置项（{@code tradehub.storage.schema}），SQL 文本必须跟着它变。
 *       资源文件做不到这件事，除非再叠一层"启动时读文件、替换占位符"的机制 ——
 *       而那层机制必须自己保证替换安全（见下）。</li>
 *   <li><b>建表语句必须与仓储实现住在同一个包里</b>。两者分居两地时，
 *       加一个字段的正常流程是"改仓储、跑测试报错、想起来还有一份 SQL"，
 *       而报错信息是 {@code column "xxx" does not exist} —— 它不会告诉你
 *       "你漏了另一处要改"。放在一起之后，改仓储的人在同一屏里就能看见建表语句。</li>
 * </ol>
 *
 * <h2>全语句都必须幂等，且这件事要被测出来</h2>
 * 这份 DDL 每次启动都会跑一遍（{@code IF NOT EXISTS} 全家桶）。
 * 理由不是"方便"，而是<b>部署形态决定的</b>：这个应用会被重启很多次
 * （探针要重启验证持久化、滚动发布要重起、本地调试一天重启十次），
 * 而"重启即失败"会让人把它改成手工执行一次 —— 之后就再没人知道表结构该是什么样。
 *
 * <p>但"写了 {@code IF NOT EXISTS} 所以幂等"是一句<b>不能只靠肉眼相信</b>的话：
 * 新增一条忘了加保护子句的语句，症状是"第二次启动就崩"，而那是很久之后的事。
 * 所以集成测试里<b>连续跑两次 {@link #initialize()}</b>，第二次必须成功。
 * 这条断言的价值不在于它现在能过，而在于它是唯一能拦住上面那种回归的东西。
 *
 * <h2>为什么 {@code reserved <= total} 这条约束写在表上</h2>
 * 库存的"预扣不能超过总量"在领域层已经有一条（{@link com.tradehub.domain.stock.StockDomainService}），
 * 在表上再来一条不是重复劳动：领域层那条守的是"这次操作合法吗"，
 * 表上这条守的是"库里永远不会出现一个非法快照"。绕过领域层直接改库（对账时很常见）
 * 时，只有后者还在。两条约束的读者不同，所以要都在。
 *
 * <h2>分片模式（#25-7）：订单表为什么可能被建成多张</h2>
 * 打开 {@code tradehub.sharding.enabled} 之后，"订单表"在物理上不再是 {@code trade_order}
 * 一张，而是 {@link OrderNoGenerator.ShardSpec} 规定的那几张
 * （{@code trade_order_<库下标>_<表下标>}）。
 *
 * <p>表名<b>由 {@code ShardSpec#locate} 推导</b>，不在这里另写一遍分片算术 ——
 * 建表用的表名与运行时路由用的表名如果来自两份代码，漂移的后果是
 * "建了 {@code trade_order_1_1}、而路由往 {@code trade_order_1_0} 写"，
 * 症状是写订单报"表不存在"，但建表日志里明明写着建过了。
 *
 * <p>建表走的是<b>真实数据源</b>而不是分片数据源（见 {@code TradeStorageConfiguration}）：
 * {@code CREATE TABLE trade_order_0_0} 这类语句必须直达数据库，
 * 若经过 ShardingSphere，{@code trade_order_0_0} 会命中
 * {@code trade_order_$->{0..1}_$->{0..1}} 这个实际节点模式而被当成"逻辑表的物理表"
 * 处理 —— 建表语句该不该路由、怎么路由，是另一个话题，这里不引入它。
 *
 * <h2>#25-9：这份 DDL 现在是<b>按方言生成</b>的，而不是只服务 PG</h2>
 * 全文里有四处跟着方言变，各自都在 {@link SqlDialect} 的差异表里：
 * <ul>
 *   <li>建命名空间（PG {@code CREATE SCHEMA} / MySQL {@code CREATE DATABASE}）；</li>
 *   <li>时间列类型（{@code timestamptz} / {@code datetime(6)}，一份 DDL 里出现 9 次）；</li>
 *   <li>建表语句的表尾声明（PG 是空串 / MySQL 的 {@code ENGINE} + {@code utf8mb4_bin}）；</li>
 *   <li>建索引的幂等方式（PG 靠 {@code IF NOT EXISTS} / MySQL 靠<b>让 1061 通过</b>）。</li>
 * </ul>
 * 第四处是唯一一处"幂等不是靠语法而是靠放行一个错误码"的地方，所以
 * {@link #initialize()} 的 catch 里那句放行刻意写得比一般情况更长：
 * 它放行的错误码必须由方言给出（{@link SqlDialect#isIndexAlreadyExists}），
 * <b>不是</b>在这里写死 1061 —— 写死会让"这段代码属于哪个库"再次泄漏到通用代码里，
 * 而那正是本轮要拆掉的东西。
 *
 * <p>⚠️ {@link #ddl(String)} 与 {@link #ddl(String, OrderNoGenerator.ShardSpec)}
 * 两个重载<b>不接方言</b>，它们等价于 PostgreSQL —— 保留它们是为了让
 * {@code TradeSchemaInitializerShardTest} 里那几条"分片只影响订单表"的断言
 * 继续对着<b>逐字节相同的 PG 文本</b>比较。那不是历史包袱，那是本轮"PG 路径一行没变"
 * 这条承诺的回归网：一旦谁改动了 PG 侧生成出来的语句，它会红。
 */
public class TradeSchemaInitializer {

    private static final Logger log = LoggerFactory.getLogger(TradeSchemaInitializer.class);

    /**
     * 表名清单，供测试与文档引用（避免"测试里手抄一遍表名"这种会漂移的写法）。
     */
    public static final String TABLE_ORDER = "trade_order";
    public static final String TABLE_STOCK = "sku_stock";
    public static final String TABLE_TX_LOG = "local_tx_log";
    public static final String TABLE_MESSAGE = "local_message";
    public static final String TABLE_COUPON_HOLD = "coupon_hold";

    /**
     * 库存流水（#25-6）。它是 {@code sku_stock.reserved} 这本<b>余额账</b>的流水证明。
     *
     * <p>与其它表不同，它<b>只增不改</b>：没有 {@code UPDATE}、没有 {@code DELETE}。
     * 一本可被修改的流水在对账里等于没有流水 —— 改了流水就能把任何不平的账做平。
     */
    public static final String TABLE_STOCK_JOURNAL = "stock_journal";

    /**
     * 商品详情（读路径）。与上面几张<b>写路径</b>的表分开放，因为它服务于完全不同的一件事：
     * 这张表是"读多写极少"的，所以它是多级缓存唯一合适的落点。
     *
     * <p>⚠️ 除主键外<b>刻意不加任何二级索引</b>。这不是疏漏，而是让"缓存回源一次 = 数据库
     * 多一次索引扫描"这条对应关系成立 —— 读路径按 {@code sku_id} 主键查，一次回源在
     * {@code pg_stat_user_tables} 上就是 {@code idx_scan + 1}，A/B 两臂据此可以直接对比
     * 数据库真实承受的查询数。若加了额外索引，"一次回源"的副作用就不再是单一可加的量。
     */
    public static final String TABLE_PRODUCT = "product_detail";

    /**
     * <b>规则之外</b>的表 —— 也就是分片模式下必须被显式声明为"单表"的那几张（#25-7）。
     *
     * <h2>为什么需要这个清单：分片规则不提到的表，ShardingSphere 根本不给它装载元数据</h2>
     * 这是 2026-09-29 真起进程时用血的代价换来的结论（先被误判成"schema 必须是 public"，
     * 后来用探针逐层证伪，见 {@code ShardingDataSourceConfiguration} 的类注释）。
     * 后果是第一条碰这类表的 DML 以
     * {@code TableNotFoundException: Table or view 'sku_stock' does not exist} 失败，
     * 而建表日志就在上面几行、19 条语句全部成功。
     *
     * <p>修法是把它们交给 ShardingSphere 的"单表"规则。那条规则的数据节点必须写成
     * {@code <数据源名>.<表名>}（本工程即 {@code ds.sku_stock}），裸表名会被拒
     * （{@code InvalidDataNodeFormatException: Invalid format for actual data node 'sku_stock'}）。
     *
     * <h2>为什么清单放在这里而不是 {@code ShardingDataSourceConfiguration} 里</h2>
     * 因为<b>同一个事实的两个面住在同一个文件里</b>：这些表名的建表语句就在下面几十行。
     * 加一张新表的人必然要改 {@code ddl(...)}，而它与这份清单在同一屏 ——
     * 若清单住在别处，"新表在分片模式下静默不可见"就是一次必然发生的回归
     * （症状是那条表上的 DML 报"表不存在"，而表建好了）。
     * 这份清单与建表语句的一致性由集成测试盯着（它会<b>从真库里枚举实际的表</b>再逐张查一遍，
     * 而不是把清单抄第二遍）。
     */
    public static final List<String> NON_SHARDED_TABLES = List.of(
            TABLE_STOCK, TABLE_TX_LOG, TABLE_MESSAGE, TABLE_COUPON_HOLD,
            TABLE_STOCK_JOURNAL, TABLE_PRODUCT);

    /**
     * 订单表的<b>分片键列</b>（#25-7）。
     *
     * <p>看起来是个多余常量，其实是"同一个列名不要在四处各写一遍"：
     * 建表 DDL、分片表达式、仓储的三条 SQL、以及测试里的取证语句都要用它。
     * 这些位置抄错一个字母的后果各不相同（DDL 抄错 = 建表失败很显眼；
     * 分片表达式抄错 = 路由到一个不存在的列，报错也很显眼；
     * 而<b>测试里的取证语句抄错 = 取证到 0 行、看起来像"分片没生效"</b>），
     * 最后那种最贵，所以也一并收进常量。
     */
    public static final String COLUMN_ORDER_ID = "order_id";

    private final DataSource dataSource;
    private final String schema;

    /** 存储方言：决定建库语句、时间列类型、索引幂等策略与表尾声明（见类注释末节）。 */
    private final SqlDialect dialect;

    /**
     * 订单分片规格。{@code null} = 不分片，订单表就是一张 {@code trade_order}
     * （这是默认形态，也是 {@code tradehub.sharding.enabled=false} 时的形态）。
     */
    private final OrderNoGenerator.ShardSpec orderShardSpec;

    /**
     * 真分库形态下"这个数据源负责哪个库下标"（#25-10）。
     *
     * <p>{@code null} = 不分库：这个数据源要装下 {@link #orderShardSpec} 描述的全部物理分表
     * （也就是本工程从 #25-7 到 #25-9 一直是这个形态）。非 {@code null} 时只建该下标的那几张
     * 订单分表 —— 规则之外的表述见 {@link #ddlForShard}。
     */
    private final Integer shardDataSourceIndex;

    /** 不分片的建表器（等价于四参构造传 {@code null} 规格）。 */
    public TradeSchemaInitializer(DataSource dataSource, String schema, SqlDialect dialect) {
        this(dataSource, schema, null, dialect);
    }

    public TradeSchemaInitializer(DataSource dataSource, String schema,
                                  OrderNoGenerator.ShardSpec orderShardSpec, SqlDialect dialect) {
        this(dataSource, schema, orderShardSpec, dialect, null);
    }

    /**
     * 真分库形态的建表器（#25-10）：这个数据源只负责 {@code shardDataSourceIndex} 这一个库下标。
     *
     * @param shardDataSourceIndex 库下标；{@code null} = 一个数据源装下全部分片（历史形态）
     */
    public TradeSchemaInitializer(DataSource dataSource, String schema,
                                  OrderNoGenerator.ShardSpec orderShardSpec, SqlDialect dialect,
                                  Integer shardDataSourceIndex) {
        if (dialect == null) {
            throw new IllegalArgumentException("dialect must not be null"
                    + "：它决定建库语句与时间列类型，缺了它生成出来的 DDL 只能对一种库有效");
        }
        if (shardDataSourceIndex != null && orderShardSpec == null) {
            throw new IllegalArgumentException("给了库下标 " + shardDataSourceIndex
                    + " 却没给分片规格：不分片时全部表都在同一个数据源上，这个参数没有意义");
        }
        this.dataSource = dataSource;
        this.schema = schema;
        this.orderShardSpec = orderShardSpec;
        this.dialect = dialect;
        this.shardDataSourceIndex = shardDataSourceIndex;
    }

    /**
     * 执行全部建表语句。已存在的对象一律跳过。
     *
     * <p>逐条执行、每条一个 {@link Statement}，而不是把整段拼成一个字符串一次执行：
     * 一条失败时能报出<b>是哪一张表</b>。整段执行时 PG 只会说"在第 37 个字符附近有语法错误"，
     * 而维护这张 DDL 的人需要知道的是"哪一句"。
     *
     * <p>每条语句单独 catch 还有第二个用途（#25-9）：MySQL 没有
     * {@code CREATE INDEX IF NOT EXISTS}，重复建索引会以 1061 失败，而这一条
     * <b>必须被放行</b> —— 否则"第二次启动就崩"，而本 DDL 的整个设计前提就是
     * "每次启动都跑一遍"。放行的判据由方言给（见类注释末节），这里不写死错误码。
     */
    public void initialize() {
        String[] ddl = shardDataSourceIndex == null
                ? ddl(schema, orderShardSpec, dialect)
                : ddlForShard(schema, orderShardSpec, dialect, shardDataSourceIndex);
        int tolerated = 0;
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            for (String sql : ddl) {
                try {
                    statement.execute(sql);
                } catch (SQLException e) {
                    if (dialect.isIndexAlreadyExists(e)) {
                        // 只有 MySQL 会走到这里，而且只该是"索引已存在"。
                        tolerated++;
                        log.debug("索引已存在，跳过（{}）：{}", dialect.id(), sql);
                        continue;
                    }
                    // 建表失败必须让启动失败：一个"表没建好但应用起来了"的装配，
                    // 会在第一次下单时以一条谁也看不懂的 SQL 错误暴露出来。
                    // 这里把<b>失败的那一句</b>一起报出来 —— 只说"建表失败"会让人去逐条比对 27 条语句。
                    throw new IllegalStateException(dialect.id() + " 建表失败（schema=" + schema
                            + "）：语句=" + sql + "；原因=" + e.getMessage(), e);
                }
            }
            log.info("{} 建表完成（幂等）：schema={} 共 {} 条语句{}", dialect.id(), schema, ddl.length,
                    describeShape());
            if (tolerated > 0) {
                log.info("其中 {} 条建索引语句因索引已存在被跳过（{} 不支持 CREATE INDEX IF NOT EXISTS）",
                        tolerated, dialect.id());
            }
        } catch (SQLException e) {
            throw new IllegalStateException(dialect.id() + " 建表失败（连接阶段，schema=" + schema
                    + "）：" + e.getMessage(), e);
        }
    }

    /**
     * 描述"这个数据源该有什么形状"，拼进建表日志。
     *
     * <p>日志里必须能一眼区分"分表不分库"与"真分库的其中一个库"——
     * 两者建出来的语句条数不同（27 条 vs 4 条），而条数本身不说明原因。
     * 把形状印出来之后，"第二十八轮起的双数据源形态"在启动日志里是自证的。
     */
    private String describeShape() {
        if (orderShardSpec == null) {
            return "";
        }
        String expansion = "（订单表按 " + orderShardSpec.dataSourceCount() + "×"
                + orderShardSpec.tableCountPerDataSource() + " 规格展开为 "
                + orderShardSpec.shardCount() + " 张物理分表）";
        if (shardDataSourceIndex == null) {
            return expansion;
        }
        return expansion + "，本数据源只负责库下标 " + shardDataSourceIndex
                + "（真分库形态，规则之外的表只在库下标 0 上）";
    }

    /**
     * 生成 DDL 语句（默认方言 = PostgreSQL）。
     *
     * <p>刻意是 {@code static} + 包可见：测试要能拿到<b>同一份</b>语句去做"跑两次都成功"的断言，
     * 而不是在测试里另抄一份 —— 抄来的那份迟早与这份漂移，然后测的就不是真东西了。
     *
     * <p>两个不接方言的重载见类注释末节：它们是"PG 侧生成出来的语句逐字节没变"的回归网。
     */
    static String[] ddl(String schema) {
        return ddl(schema, null, SqlDialect.POSTGRES);
    }

    /**
     * 生成 DDL 语句（分片形态，默认方言 = PostgreSQL）。
     *
     * @param orderShardSpec 订单分片规格；{@code null} = 订单表不拆
     */
    static String[] ddl(String schema, OrderNoGenerator.ShardSpec orderShardSpec) {
        return ddl(schema, orderShardSpec, SqlDialect.POSTGRES);
    }

    /**
     * 生成 DDL 语句（显式方言）。
     *
     * <p>参数顺序把方言放在最后：前三个参数回答"建什么"，它只回答"用哪种库的语法建"。
     * 两者正交，所以方言不该挤在 {@code schema} 后面把语义参数冲散。
     */
    static String[] ddl(String schema, OrderNoGenerator.ShardSpec orderShardSpec, SqlDialect dialect) {
        List<String> statements = new ArrayList<>();
        // schema 本身也要幂等：第一次启动建它，之后每次启动都是空操作。
        // 语句由方言给（PG 是 CREATE SCHEMA / MySQL 是 CREATE DATABASE —— 在 MySQL 里这两者本是同一个东西）。
        statements.add(dialect.createNamespace(schema));
        // 订单表：按分片规格展开。不分片时这一圈只跑一次、表名就是 trade_order，
        // 所以"分片"这件事在这里不产生第二套代码路径。
        statements.addAll(orderTablesDdl(schema, orderShardSpec, dialect, null));
        statements.addAll(nonShardedTablesDdl(schema, dialect));
        return statements.toArray(new String[0]);
    }

    /**
     * 生成"<b>真分库形态下某一个物理库</b>应当有的建表语句"（#25-10）。
     *
     * <h2>它和 {@link #ddl(String, OrderNoGenerator.ShardSpec, SqlDialect)} 的关系</h2>
     * {@code ddl} 描述的是<b>一个库装下全部分片</b>的形态（分表不分库，本工程的历史形态）：
     * 命名空间 + 全部 4 张订单分表 + 全部规则外表。
     * 本方法描述的是<b>分库之后其中一个库</b>的形态：
     * <pre>
     *   ddlForShard(s, spec, d, 0) ∪ ddlForShard(s, spec, d, 1) == ddl(s, spec, d)
     * </pre>
     * —— 这条等式的两个方向都被测出来了（{@code TradeSchemaInitializerShardTest}），
     * 因为"拆库时漏建一张表"的症状是<b>运行期某次写库报「表不存在」</b>，
     * 而那时距离改这段代码已经很远。
     *
     * <h2>规则之外的表只落库下标 0 —— 这不是省的，是必须的</h2>
     * {@code sku_stock} / {@code local_message} 这些表<b>没有被分片规则提到</b>，
     * 所以在 ShardingSphere 眼里它们各是一张"单表"，只能声明在<b>一个</b>数据源上
     * （见 {@code ShardingDataSourceConfiguration#singleTableRule}）。
     * 若这里把它们也建到第二个库上，第二个库里会出现一份<b>永远没人读写的影子表</b> ——
     * 而它比"少建一张表"更危险：对账时若有人从库侧直接点名一个库去查，
     * 会读到那份影子数据，且看不出它是影子。
     *
     * <h2>库下标怎么算</h2>
     * 与 {@link #orderTableNames} 同一圈循环、同一个 {@code ShardSpec#locate} ——
     * 表名与库下标是同一件事的两个字段，必须从同一次 {@@code locate} 取出来，
     * 不能靠解析表名里的数字（那是在文件里再实现一遍分片算术）。
     *
     * @param dataSourceIndex 目标库下标，取值范围 {@code [0, ShardSpec#dataSourceCount())}
     */
    static String[] ddlForShard(String schema, OrderNoGenerator.ShardSpec orderShardSpec,
                                SqlDialect dialect, int dataSourceIndex) {
        if (orderShardSpec == null) {
            throw new IllegalArgumentException("不分片的形态没有「库下标」这个概念："
                    + "此时全部表都落在一个数据源上，请直接用 ddl(schema, null, dialect)");
        }
        if (dataSourceIndex < 0 || dataSourceIndex >= orderShardSpec.dataSourceCount()) {
            throw new IllegalArgumentException("库下标 " + dataSourceIndex + " 越界（规格 "
                    + orderShardSpec.dataSourceCount() + " 库）");
        }
        List<String> statements = new ArrayList<>();
        statements.add(dialect.createNamespace(schema));
        statements.addAll(orderTablesDdl(schema, orderShardSpec, dialect, dataSourceIndex));
        if (dataSourceIndex == 0) {
            // 规则之外的表全部住在主库（见上文）。
            statements.addAll(nonShardedTablesDdl(schema, dialect));
        }
        return statements.toArray(new String[0]);
    }

    /**
     * 订单表的建表语句（每张表两条：建表 + 建 {@code created_at} 索引）。
     *
     * @param dataSourceIndex {@code null} = 全部库下标都要；否则只要该下标的那几张
     */
    private static List<String> orderTablesDdl(String schema, OrderNoGenerator.ShardSpec orderShardSpec,
                                               SqlDialect dialect, Integer dataSourceIndex) {
        List<String> statements = new ArrayList<>();
        if (orderShardSpec == null) {
            if (dataSourceIndex != null) {
                throw new IllegalArgumentException("不分片时不存在库下标的筛选");
            }
            statements.add(orderTableDdl(schema, TABLE_ORDER, dialect));
            statements.add(orderCreatedAtIndex(schema, TABLE_ORDER, dialect));
            return statements;
        }
        for (int gene = 0; gene < orderShardSpec.shardCount(); gene++) {
            OrderNoGenerator.ShardLocation location = orderShardSpec.locate(gene);
            if (dataSourceIndex != null && location.dataSourceIndex() != dataSourceIndex) {
                continue;
            }
            String table = location.tableName(TABLE_ORDER);
            statements.add(orderTableDdl(schema, table, dialect));
            statements.add(orderCreatedAtIndex(schema, table, dialect));
        }
        return statements;
    }

    /**
     * <b>规则之外</b>的那些表的建表语句（#25-7 起它们必须同时出现在
     * {@link #NON_SHARDED_TABLES} 里，否则分片模式下不可见）。
     *
     * <p>抽成独立方法只为一件事：让 {@link #ddl} 与 {@link #ddlForShard} 共用同一份文本，
     * 于是"分库之后主库少建了一张规则外表"不可能发生 —— 它只有一处可写。
     */
    private static List<String> nonShardedTablesDdl(String schema, SqlDialect dialect) {
        String s = schema;
        List<String> statements = new ArrayList<>();
        statements.add(
                // reserved <= total：绕过领域层直接改库时唯一还在的守卫，见类注释。
                //
                // ★ #25-9 真库探针抓到的产品缺陷（缺陷 98）：这条约束**必须写成表级**。
                //   第一版沿用了原来那句"挂在 reserved 列后面"的列级写法：
                //       reserved integer NOT NULL CHECK (reserved >= 0 AND reserved <= total)
                //   PG 接受它（PG 的列级 CHECK 可以引用别的列），MySQL 直接拒：
                //       Column check constraint 'sku_stock_chk_2' references other column.
                //   于是整个建表在第一句就失败 —— 应用根本起不来。
                //
                //   修法不是"给 MySQL 单开一条语句"，而是**把两种库都改成表级**：
                //   表级写法是 SQL 标准、两边都认，于是这段 DDL 又回到了"一份文本两种库"。
                //   `reserved >= 0` 那条单列约束留在列上（两库都允许），
                //   只有跨列的那一条上移 —— **上移的判据是"它引用了别的列"**。
                //
                //   为什么这条坑值得留一整段注释：它不报"方言不支持"，
                //   它报的是"约束引用了别的列"—— 一句听起来像 DDL 写错、
                //   而不像"这个写法在这个库上不存在"的话。
                "CREATE TABLE IF NOT EXISTS " + s + "." + TABLE_STOCK + " ("
                        + " sku_id   varchar(64) PRIMARY KEY,"
                        + " total    integer     NOT NULL CHECK (total >= 0),"
                        + " reserved integer     NOT NULL CHECK (reserved >= 0),"
                        + " CONSTRAINT ck_" + TABLE_STOCK + "_reserved_le_total"
                        + "   CHECK (reserved <= total)"
                        + ")" + dialect.tableSuffix());

        statements.add("CREATE TABLE IF NOT EXISTS " + s + "." + TABLE_TX_LOG + " ("
                + " biz_key     varchar(64) PRIMARY KEY,"
                + " state       varchar(16) NOT NULL,"
                + " cause       varchar(48) NOT NULL,"
                + " reason      text,"
                + " recorded_at " + dialect.timestampType() + " NOT NULL"
                + ")" + dialect.tableSuffix());

        statements.add(
                // ⚠️ 业务唯一键用<b>两列复合</b>，而不是把 topic 与 bizKey 拼成一个字符串。
                // 内存实现里 businessKey() 必须用 \u0000 做分隔符来避免拼接碰撞（见该端口注释），
                // 而这里压根不需要拼接 —— 复合唯一索引天然无碰撞，且能用上索引前缀查询。
                // "内存实现里的小心机在真库上消失"是正常的：端口不变，实现各自用最合适的形态。
                "CREATE TABLE IF NOT EXISTS " + s + "." + TABLE_MESSAGE + " ("
                        + " message_id      varchar(160) PRIMARY KEY,"
                        + " topic           varchar(128) NOT NULL,"
                        + " biz_key         varchar(128) NOT NULL,"
                        + " body            text         NOT NULL,"
                        + " delay_level     integer      NOT NULL,"
                        + " state           varchar(16)  NOT NULL,"
                        + " attempts        integer      NOT NULL,"
                        + " max_attempts    integer      NOT NULL,"
                        + " next_attempt_at " + dialect.timestampType() + "  NOT NULL,"
                        + " last_error      text,"
                        + " created_at      " + dialect.timestampType() + "  NOT NULL,"
                        + " updated_at      " + dialect.timestampType() + "  NOT NULL"
                        + ")" + dialect.tableSuffix());
        statements.add(dialect.createIndexAbsent(s, TABLE_MESSAGE,
                "ux_" + TABLE_MESSAGE + "_topic_bizkey", "topic, biz_key", true));
        // 中继的 selectDue 就是按这三列走：state 过滤 + 到期排序 + messageId 兜底定序。
        // 顺序刻意与 ORDER BY 一致（(state, next_attempt_at, message_id)）——
        // 反过来说：改 selectDue 的排序就必须回来看这一行，而它们住在同一个包里。
        statements.add(dialect.createIndexAbsent(s, TABLE_MESSAGE,
                "ix_" + TABLE_MESSAGE + "_due", "state, next_attempt_at, message_id", false));

        statements.add("CREATE TABLE IF NOT EXISTS " + s + "." + TABLE_COUPON_HOLD + " ("
                + " order_id     varchar(64) PRIMARY KEY,"
                + " amount_cents bigint      NOT NULL CHECK (amount_cents >= 0),"
                + " state        varchar(16) NOT NULL"
                + ")" + dialect.tableSuffix());

        statements.add(
                // 库存流水（#25-6）：只增不改。order_id 不是唯一键（一单有多条：预扣 + 归还），
                // 这与 local_tx_log（一单一裁决）正好相反 —— 是"流水 vs 裁决"两本账粒度不同的直接后果。
                // quantity 恒为正、方向由 kind 表达，所以 CHECK 是 > 0（与 Entry 的构造不变量一致）。
                "CREATE TABLE IF NOT EXISTS " + s + "." + TABLE_STOCK_JOURNAL + " ("
                        + " order_id    varchar(64) NOT NULL,"
                        + " sku_id      varchar(64) NOT NULL,"
                        + " quantity    integer     NOT NULL CHECK (quantity > 0),"
                        + " kind        varchar(16) NOT NULL,"
                        + " recorded_at " + dialect.timestampType() + " NOT NULL"
                        + ")" + dialect.tableSuffix());
        // 逐笔对账按订单查：没有它，对账成本随流水总量线性增长。
        statements.add(dialect.createIndexAbsent(s, TABLE_STOCK_JOURNAL,
                "ix_" + TABLE_STOCK_JOURNAL + "_order", "order_id, recorded_at", false));
        // 余额对账按 SKU 聚合流水净额：这条索引让那句 GROUP BY 走索引扫描。
        statements.add(dialect.createIndexAbsent(s, TABLE_STOCK_JOURNAL,
                "ix_" + TABLE_STOCK_JOURNAL + "_sku", "sku_id", false));

        statements.add(
                // 商品详情：读路径的表。除主键外刻意不加索引 —— 见 TABLE_PRODUCT 的注释
                // （让"每次回源 = 一次 idx_scan"这条对应关系成立，压测才量得准）。
                "CREATE TABLE IF NOT EXISTS " + s + "." + TABLE_PRODUCT + " ("
                        + " sku_id      varchar(64)  PRIMARY KEY,"
                        + " title       varchar(256) NOT NULL,"
                        + " price_cents bigint       NOT NULL CHECK (price_cents >= 0),"
                        + " category_id varchar(64)  NOT NULL,"
                        + " description text         NOT NULL,"
                        + " updated_at  " + dialect.timestampType() + " NOT NULL"
                        + ")" + dialect.tableSuffix());

        // 返回 List 而不是数组：调用方（ddl / ddlForShard）要把它 addAll 进自己的清单，
        // 转成数组再转回来只会多两次拷贝。
        return statements;
    }

    /**
     * 订单表的物理表名清单。
     *
     * <p>表名由 {@link OrderNoGenerator.ShardSpec#locate} 推导（{@code locate(gene).tableName(...)}），
     * 而不是这里再写一遍 {@code floorDiv/gene%} —— 那是分片路由的核心算术，
     * 只能有一处实现。分片表达式（在 {@code ShardingDataSourceConfiguration} 里）
     * 用的是同一个算法，两份表达的一致性由这条共用路径保证。
     *
     * @return 不分片时只有 {@code ["trade_order"]}
     */
    static List<String> orderTableNames(OrderNoGenerator.ShardSpec orderShardSpec) {
        if (orderShardSpec == null) {
            return List.of(TABLE_ORDER);
        }
        List<String> names = new ArrayList<>(orderShardSpec.shardCount());
        for (int gene = 0; gene < orderShardSpec.shardCount(); gene++) {
            names.add(orderShardSpec.locate(gene).tableName(TABLE_ORDER));
        }
        return names;
    }

    private static String orderTableDdl(String schema, String table, SqlDialect dialect) {
        // 列名后面的空格数刻意与原来的手写 DDL 保持一致：这样"不分片"模式下
        // 生成的语句与引入分片之前逐字节相同，"分片只影响订单表"才能被写成等值断言
        // 而不是"包含"断言（包含断言放过空格差异，也就会放过真正的语义漂移）。
        // ⚠️ #25-9 之后 "逐字节相同" 只对 PostgreSQL 成立（见类注释末节）；
        // MySQL 侧的时间列类型与表尾声明本来就不同，那两处差异是方言表里第 2、3 条。
        return "CREATE TABLE IF NOT EXISTS " + schema + "." + table + " ("
                + " " + COLUMN_ORDER_ID + "     varchar(64)  PRIMARY KEY,"
                + " user_id      varchar(64)  NOT NULL,"
                + " sku_id       varchar(64)  NOT NULL,"
                + " quantity     integer      NOT NULL CHECK (quantity > 0),"
                + " amount_cents bigint       NOT NULL CHECK (amount_cents >= 0),"
                + " status       varchar(32)  NOT NULL,"
                + " created_at   " + dialect.timestampType() + "  NOT NULL"
                + ")" + dialect.tableSuffix();
    }

    /**
     * 订单表的 {@code created_at} 索引。
     *
     * <p>索引名<b>带表名</b>（{@code ix_trade_order_1_0_created_at}）：PG 的索引名在
     * schema 内唯一，4 张分表若共用一个 {@code ix_trade_order_created_at}，
     * 结果不是"少建三个索引"，而是<b>第二张表建索引时报重名失败</b> ——
     * 而那条报错在建表日志里长得像环境问题，不像 DDL 写错。
     *
     * <p>这条理由在 MySQL 上<b>并不成立</b>（它的索引名只要在表内唯一），
     * 但名字照旧带上表名：一处命名规则适用于两种库，比"在一种库上省掉三个字符、
     * 在另一种库上换来一次建索引失败"划算。
     */
    private static String orderCreatedAtIndex(String schema, String table, SqlDialect dialect) {
        return dialect.createIndexAbsent(schema, table, "ix_" + table + "_created_at", "created_at", false);
    }
}
