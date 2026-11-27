package com.tradehub.app.storage.jdbc;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

/**
 * 存储方言（#25-9）：把"这个工程用到的 PostgreSQL 与 MySQL 之间的全部差异"收进一个枚举。
 *
 * <h2>它存在的理由：一次"换库"被写成了事故，而不是一次重构</h2>
 * 在引入本类之前，整个 {@code storage.jdbc} 包里的 SQL 是<b>写死 PG 的</b>，
 * 而且写死得很均匀 —— 五处构造散在六个文件里：
 * <pre>
 *   CREATE SCHEMA IF NOT EXISTS        （建库/建 schema）
 *   timestamptz                        （时间列类型，DDL 里出现 9 次）
 *   ON CONFLICT (列) DO NOTHING        （幂等插入）
 *   ON CONFLICT (列) DO UPDATE SET ... （整快照覆盖写）
 *   CREATE INDEX IF NOT EXISTS         （幂等建索引）
 *   以及 JdbcOrderRepository 里那句  UNIQUE_VIOLATION = "23505"
 * </pre>
 * 前五处"换库就编译不过或建表失败"，是会当场炸的；<b>最后那处最危险</b>——
 * 它是运行期才生效的一个字符串比较，换库之后 {@code 23505} 永远不会等于 MySQL 的
 * {@code 1062}，于是"订单号重复"这条异常<b>不再被翻译</b>，退化成一句
 * "写订单失败 orderId=..." 的 {@code SQLSTATE} 原文。而它恰好也导致回滚，
 * 所以功能看起来还是对的，只有错误码与排障方向歪了。
 *
 * <p>{@code JdbcOrderRepository} 的类注释里当时就写了这句话：
 * <i>"上层若去匹配 SQLState，就把『我用的是 PG』这件事泄漏到了业务代码里 ——
 * 换库那天会静默失效"</i>。本类就是那天交的账：<b>那句注释指出的泄漏口，现在由方言收口</b>。
 *
 * <h2>★ 方言差异表（本工程实际用到的全部差异，逐条给理由）</h2>
 * <table border="1">
 *   <caption>PG 16 ↔ MySQL 8.4</caption>
 *   <tr><th>#</th><th>维度</th><th>PostgreSQL</th><th>MySQL</th><th>为什么不能统一</th></tr>
 *   <tr>
 *     <td>1</td><td>命名空间</td>
 *     <td>{@code CREATE SCHEMA IF NOT EXISTS x}</td>
 *     <td>{@code CREATE DATABASE IF NOT EXISTS x}</td>
 *     <td>MySQL 里 schema ≡ database（它甚至接受 {@code CREATE SCHEMA} 作为同义词），
 *         但 {@code DROP SCHEMA x CASCADE} 这个本项目测试用的写法<b>不存在</b>
 *         （MySQL 没有 CASCADE 关键字，{@code DROP DATABASE} 本身就是级联的），
 *         所以两句话都按各自的写法给出，而不是赌那个同义词。</td>
 *   </tr>
 *   <tr>
 *     <td>2</td><td>时间列类型</td>
 *     <td>{@code timestamptz}</td>
 *     <td>{@code datetime(6)}</td>
 *     <td>MySQL 的 {@code DATETIME} <b>不带时区</b>；带时区的 {@code TIMESTAMP}
 *         上限是 2038 年（本工程有 {@code next_attempt_at} 这类未来时刻，
 *         用它等于给系统埋一个 12 年后的定时炸弹），且会按会话时区做隐式换算 ——
 *         而"隐式换算"正是本类要消灭的东西。取 {@code DATETIME(6)}、<b>约定列里存的是
 *         UTC 裸值</b>，转换只在 {@link #toDbInstant} / {@link #readInstant} 两处发生。</td>
 *   </tr>
 *   <tr>
 *     <td>3</td><td>字符串比较</td>
 *     <td>默认区分大小写</td>
 *     <td>默认<b>不</b>区分（{@code utf8mb4_0900_ai_ci}）</td>
 *     <td>这是本表里唯一一条"不统一就会静默出错"的差异：MySQL 的默认排序规则下
 *         {@code WHERE sku_id = 'sku-iphone-15'} 会命中 {@code SKU-IPHONE-15}，
 *         于是下单接口把"SKU 不存在"变成"命中"，而 PG 侧是 404。
 *         用 {@link #tableSuffix()} 把建表排序规则钉成 {@code utf8mb4_bin}（逐字节比较），
 *         把这条差异<b>消掉</b>而不是容忍它。</td>
 *   </tr>
 *   <tr>
 *     <td>4</td><td>幂等插入</td>
 *     <td>{@code ON CONFLICT DO NOTHING}</td>
 *     <td>{@code INSERT IGNORE}</td>
 *     <td>MySQL <b>没有</b>"忽略冲突"且能如实回答"到底插没插"的等价物：
 *         {@code ON DUPLICATE KEY UPDATE c = c} 在 Connector/J 默认
 *         （{@code useAffectedRows=false}，即设了 {@code CLIENT_FOUND_ROWS}）下
 *         <b>插入与"什么都没改"都返回 1</b>，两者无法分辨 —— 而本工程的
 *         {@code seedIfAbsent} 正是靠这个返回值回答"这次到底有没有播下去"。
 *         代价（{@code INSERT IGNORE} 会把非重复键的错误也降级成 warning）
 *         见 {@link #insertIgnoringAnyConflict}。</td>
 *   </tr>
 *   <tr>
 *     <td>5</td><td>覆盖写</td>
 *     <td>{@code ON CONFLICT (k) DO UPDATE SET a = EXCLUDED.a}</td>
 *     <td>{@code ON DUPLICATE KEY UPDATE a = incoming.a}（行别名）</td>
 *     <td>老写法 {@code VALUES(a)} 自 8.0.20 起已废弃，行别名是它的正式替代。
 *         注意这里<b>不</b>用 {@code REPLACE INTO}：那是"先删后插"，
 *         会把没写在语句里的列重置成默认值，并且触发一次删除 ——
 *         对于一个被 {@code SELECT ... FOR UPDATE} 保护着的库存行，那是灾难。</td>
 *   </tr>
 *   <tr>
 *     <td>6</td><td>幂等建索引</td>
 *     <td>{@code CREATE INDEX IF NOT EXISTS}</td>
 *     <td><b>不支持</b>该子句</td>
 *     <td>MySQL 会以 {@code ER_DUP_KEYNAME (1061)} 失败，而本工程的 DDL 是
 *         "每次启动都跑一遍"的形态，不能容忍。这里选择<b>显式容忍这一个错误码</b>
 *         （{@link #isIndexAlreadyExists}）：比改写成
 *         {@code INSERT ... information_schema} 探测更短，且不引入第二种建索引路径。
 *         容忍范围刻意窄到"只有 1061"，其余错误照旧让启动失败。</td>
 *   </tr>
 *   <tr>
 *     <td>7</td><td>唯一键冲突错误码</td>
 *     <td>{@code SQLState 23505}</td>
 *     <td>错误码 {@code 1062}（SQLState 是宽泛的 {@code 23000}）</td>
 *     <td>见类注释：这就是那个"换库后静默失效"的比较。MySQL 的 SQLState
 *         {@code 23000} 覆盖了整类完整性约束违规（含 NOT NULL、外键），
 *         拿它当"订单号重复"用会把别的错误一起误判，所以这里用方言自己的答案。</td>
 *   </tr>
 *   <tr>
 *     <td>8</td><td>默认隔离级别</td>
 *     <td>{@code READ COMMITTED}</td>
 *     <td>{@code REPEATABLE READ}</td>
 *     <td>不是"性能取舍"，是<b>正确性前提</b>：{@code JdbcLocalMessageStore#enqueue}
 *         的"先按业务键查、没查到再插、插完没插进去再回查"这条链，
 *         在 RR 下第三跳会读到<b>第一跳的那个快照</b>，从而把"并发的同业务键重复"
 *         误判成"消息 ID 冲突"并抛异常。所以 {@link #transactionIsolation()}
 *         把两库都显式设成 RC（PG 本来就是，显式写出来是为了让这条依赖可见）。</td>
 *   </tr>
 *   <tr>
 *     <td>9</td><td>时间戳读写</td>
 *     <td>{@code OffsetDateTime}</td>
 *     <td>{@code LocalDateTime}</td>
 *     <td>与第 2 条配套：读的时候必须用<b>无时区</b>的类型，
 *         否则驱动会按"连接时区"做一次换算，而那次换算会随部署机器的
 *         {@code TZ} 变化 —— 本工程大量逻辑建立在"到了这个时刻才允许重投"上，
 *         差 8 小时的表现是"消息立刻被重投"或"永远不重投"，且两个环境里都自洽。</td>
 *   </tr>
 *   <tr>
 *     <td>10</td><td>跨列 CHECK 的<b>位置</b></td>
 *     <td>列级可以引用别的列</td>
 *     <td><b>列级不行</b>，必须上移成表级（错误码 3813）</td>
 *     <td>这条<b>不在方言里</b>，因为修法是"两边都写表级" —— 表级是 SQL 标准、两库都认。
 *         它出现在这里的理由是：它证明<b>这张表不是"我们已经知道的差异"的清单，
 *         而是"这一轮真库探针抓到的东西"的清单</b>。原写法
 *         {@code reserved integer NOT NULL CHECK (reserved <= total)} 在 PG 上跑了
 *         十几个轮次都没事，因为它不报"方言不支持"，它报
 *         {@code Column check constraint 'sku_stock_chk_2' references other column}
 *         —— 一句听起来像 DDL 写错、而不像"这个库不认这个写法"的话。
 *         详见 {@code TradeSchemaInitializer} 里 {@code sku_stock} 那段注释（缺陷 98）。</td>
 *   </tr>
 *   <tr>
 *     <td>11</td><td>「表不存在」的错误码</td>
 *     <td>SQLState {@code 42P01}</td>
 *     <td>错误码 {@code 1146}（它的 SQLState 是 {@code 42S02}）</td>
 *     <td>两个 SQLState <b>只差一个字符</b>，且同属 42 类（语法错误或访问规则违规），
 *         所以<b>不能</b>拿 SQLState 前缀当跨库判据 —— 那会把"表不存在"与"语句写错了"
 *         混成一类，而这两件事在排障时指向完全相反的方向。见 {@link #isMissingTable}。
 *         <br>⚠️ 这一行是 #25-13 补的：第 11 条差异在 #25-12 就进了代码，
 *         却没进这张表 —— 而本表的抬头写着"全部差异"，那就不能少一行。</td>
 *   </tr>
 *   <tr>
 *     <td>12</td><td>JDBC 元数据的<b>命名空间位置</b></td>
 *     <td>填 {@code schema}（catalog 传 {@code null}）</td>
 *     <td>填 {@code catalog}（schema 传 {@code null}）</td>
 *     <td>在 MySQL 里库 ≡ schema ≡ SQL 里的前缀，在 PG 里库与 schema 是两层
 *         （见第 1 条）。于是同一个 {@code DatabaseMetaData#getTables} 调用，
 *         PG 要把命名空间写在第二个参数、MySQL 要写在第一个。
 *         这条差异<b>不会报错</b>：参数填错时元数据接口只是安静地返回空清单，
 *         而"目标库里一张表都没有"会让整套换库以「校验通过」收场（它什么都没搬）。
 *         见 {@link #jdbcNamespace}。</td>
 *   </tr>
 *   <tr>
 *     <td>13</td><td>字符串列的<b>默认排序规则</b>（它决定 {@code ORDER BY} 看到的先后）</td>
 *     <td>取决于 schema/数据库的 collation（本工程<b>没有</b>钉住它）</td>
 *     <td>被本工程的 DDL 钉在 {@code utf8mb4_bin}（见 {@link #tableSuffix()}）</td>
 *     <td>它<b>不影响写入</b>，所以这条差异在任何一个"值一样吗"的判据上都是隐形的；
 *         它影响的是<b>读出顺序</b>。而 {@code OrderShardMigrator} / {@code SchemaMigrator}
 *         的指纹是顺序敏感的（{@code RowFingerprint}），于是这条差异会变成一条
 *         <b>纯误报</b>：本轮真库上 {@code sku_stock} 的三行主键是
 *         {@code SKU-A} / {@code SKU-B} / {@code sku-a}，两侧排出的先后不同，
 *         "数据完全相同"被报成「源 3 行 / 目标 3 行，差 0 行，指纹 不同」。
 *         <br>⚠️ 这一行是 #25-13 补的，而且它补进来的时候<b>修法已经做完了</b>：
 *         修法不是把两侧排序规则钉成同一个（那还得再吵 MySQL {@code utf8mb4_bin} 的
 *         PAD SPACE 与 PG {@code C} 的 NO PAD），而是让校验判据<b>不依赖库的排序</b>
 *         —— 见 {@code SchemaMigrator#scan}（缺陷 115）。
 *         它留在这张表里的理由与第 10 条相同：<b>这张表是"真库探针抓到的东西"的清单，
 *         不是"我们已经知道的差异"的清单</b>。</td>
 *   </tr>
 * </table>
 *
 * <h2>刻意<b>不</b>引入的东西</h2>
 * <ul>
 *   <li><b>不做 SQL 生成器 / ORM 抽象。</b>本枚举只回答"这六个构造各自长什么样"，
 *       仓储里那二十来条业务语句一律是手写 JDBC —— 它们本来就是标准 SQL，
 *       把它们塞进一层查询构造器只会让"这条语句到底发出去的是什么"变得要翻两层代码。</li>
 *   <li><b>不自动识别方言之外的库。</b>{@link #detect} 只认这两个前缀，其余一律
 *       启动失败并列出认得的。一个"猜不出来就用 PG"的兜底，会把"我要连 H2"
 *       变成一次运行期的语法错误。</li>
 * </ul>
 */
public enum SqlDialect {

    /** PostgreSQL 16（本工程原本唯一的方言）。 */
    POSTGRES {
        @Override
        public String id() {
            return "postgresql";
        }

        @Override
        public String createNamespace(String namespace) {
            return "CREATE SCHEMA IF NOT EXISTS " + namespace;
        }

        @Override
        public String dropNamespace(String namespace) {
            return "DROP SCHEMA IF EXISTS " + namespace + " CASCADE";
        }

        @Override
        public String timestampType() {
            return "timestamptz";
        }

        @Override
        public String tableSuffix() {
            // PG 的排序规则由数据库 creation 时的 locale 决定，建表时不带这份声明。
            return "";
        }

        @Override
        public String insertIgnoringAnyConflict(String table, String columns, String placeholders) {
            // 刻意不带冲突目标（写 DO NOTHING 而不是 ON CONFLICT (x) DO NOTHING）：
            // 本地消息表有<b>两个</b>唯一约束（主键 message_id 与 (topic, biz_key)），
            // 而"重复入队幂等"与"消息 ID 撞车是编程错误"这两件事要靠插入后的回查来分辨
            // （见 JdbcLocalMessageStore#enqueue）。指定目标会让第二种冲突变成一条 SQL 异常，
            // 于是回查那套分辨逻辑永远走不到。
            return "INSERT INTO " + table + " (" + columns + ") VALUES (" + placeholders + ")"
                    + " ON CONFLICT DO NOTHING";
        }

        @Override
        public String insertOverwritingConflict(String table, String columns, String placeholders,
                                                String conflictColumn, List<String> overwritten) {
            StringBuilder sql = new StringBuilder("INSERT INTO ").append(table)
                    .append(" (").append(columns).append(") VALUES (").append(placeholders).append(")")
                    .append(" ON CONFLICT (").append(conflictColumn).append(") DO UPDATE SET ");
            for (int i = 0; i < overwritten.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                String column = overwritten.get(i);
                sql.append(column).append(" = EXCLUDED.").append(column);
            }
            return sql.toString();
        }

        @Override
        public String createIndexAbsent(String schema, String table, String indexName, String indexColumns,
                                        boolean unique) {
            return "CREATE " + (unique ? "UNIQUE " : "") + "INDEX IF NOT EXISTS " + indexName + " ON "
                    + schema + "." + table + " (" + indexColumns + ")";
        }

        @Override
        public boolean isIndexAlreadyExists(SQLException e) {
            // PG 侧永远不会用到：CREATE INDEX IF NOT EXISTS 本身已经是幂等的。
            // 这里如实返回 false，而不是顺手也认一个 42P07 —— 那会让
            // "PG 上竟然出现了重名索引"这个本该炸的现象被静默吞掉。
            return false;
        }

        @Override
        public boolean isUniqueViolation(SQLException e) {
            return "23505".equals(e.getSQLState());
        }

        @Override
        public String transactionIsolation() {
            return "TRANSACTION_READ_COMMITTED";
        }

        @Override
        public Object toDbInstant(Instant instant) {
            return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
        }

        @Override
        public Instant readInstant(ResultSet rs, String column) throws SQLException {
            OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
            return value == null ? null : value.toInstant();
        }

        @Override
        public boolean isMissingTable(SQLException e) {
            // 42P01 = undefined_table。真容器实测（2026-10-08）：
            //   ERROR:  42P01: relation "public.nope" does not exist
            // 刻意<b>不</b>也认 MySQL 的 1146：两侧的错误码不会互相出现，
            // 而"顺手都认上"会让一个"这段代码在问哪个库"的问题在这里失去答案（见抽象方法注释）。
            return "42P01".equals(e.getSQLState());
        }

        @Override
        public void checkShardingSchema(String schema, String catalog) {
            // 空操作，而且**不是**"懒得写"：PG 里 schema 与 database 是两个层级，
            // 仓储写的 `tradehub.sku_stock` 里的 `tradehub` 是 schema 名，
            // 它本来就<b>不应该</b>等于连接的库名（本工程的历史形态正是
            // "库 agenthub + schema tradehub"）。加上"必须相等"的校验会把这个
            // 完全合法的部署形态判成配置错误。
            //
            // 顺带记下这条分支为什么在 PG 上一直没出过事：ShardingSphere 的 PG 方言
            // getDefaultSchema() 非空，SQL 里的前缀因此走 containsSchema 判定，
            // 而 schema 是从连接真正指向的那个库里加载的 —— 对得上。
            // MySQL 那边没有"默认 schema"这个概念，同一个前缀改走 containsDatabase，
            // 于是"库名对不对"变成了必须显式满足的条件（见 MYSQL 侧的实现）。
        }

        @Override
        public JdbcNamespace jdbcNamespace(String namespace) {
            // PG 上库与 schema 是两层，所以命名空间写在 schemaPattern 位置。
            // 真容器实测（2026-10-08）：getTables(null, "tradehub", "%", {"TABLE"})
            // 返回该 schema 下的 11 张表；把它填到 catalog 位置则返回空清单（不报错）。
            return new JdbcNamespace(null, namespace);
        }
    },

    /** MySQL 8.4 LTS。 */
    MYSQL {
        @Override
        public String id() {
            return "mysql";
        }

        @Override
        public String createNamespace(String namespace) {
            // 建库的字符集/排序规则必须在这里定死，否则会继承 server 的默认值 ——
            // 而 server 默认值是 utf8mb4_0900_ai_ci（大小写不敏感），建出来的表
            // 会落到第 3 条那个"把 SKU 不存在变成命中"的坑里。
            return "CREATE DATABASE IF NOT EXISTS " + namespace
                    + " DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin";
        }

        @Override
        public String dropNamespace(String namespace) {
            // 不带 CASCADE：MySQL 没有这个关键字，DROP DATABASE 本身就是级联的。
            return "DROP DATABASE IF EXISTS " + namespace;
        }

        @Override
        public String timestampType() {
            return "datetime(6)";
        }

        @Override
        public String tableSuffix() {
            // utf8mb4_bin = 逐字节比较，与 PG 的默认行为对齐（见类注释第 3 条）。
            // ENGINE=InnoDB 显式写出来：它决定"有没有行锁与事务"，而 MySQL 历史上
            // 默认引擎可配（MyISAM 没有事务），一句依赖 server 默认值的注释不值得赌。
            return " ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin";
        }

        @Override
        public String insertIgnoringAnyConflict(String table, String columns, String placeholders) {
            // ★ 已知代价（2026-09-30 用真库探针量过，不是推测）：
            //   INSERT IGNORE 把<b>所有</b>错误降级成 warning，不只有重复键。
            //   实测（mysql:8.4.11，探针 E:\Projects\_tmp\deploy\mysql-probe）：
            //     · 重复主键      → affected=0（正确，这是我们要的语义）
            //     · CHECK 违规    → affected=0 且 warning 3819 "Check constraint ... is violated"
            //     对照：同一句改成普通 INSERT，CHECK 违规会直接抛错。
            //   也就是说这条语句在 CHECK 违规时"什么都不做"，而调用方看到的是"已存在"。
            //
            //   ★ 代价的边界（同样实测）：被吞掉的后果是**少写一行**，不是**写进一行坏数据**。
            //     探针断言了"INSERT IGNORE 之后库里 total<0 的行数 = 0"。
            //     所以它不会污染账本，只会让一次写入静默没发生。
            //
            //   为什么还是选它：另外两条路更差 ——
            //     ① ON DUPLICATE KEY UPDATE c = c：Connector/J 默认设 CLIENT_FOUND_ROWS，
            //        "插入了"与"什么都没改"**都返回 1**，seedIfAbsent 的返回值直接失去意义；
            //     ② INSERT ... SELECT ... WHERE NOT EXISTS：能如实计数也不吞错误，
            //        但要求把冲突键的值再绑一遍，得给每个调用点加一套"参数位置映射"，
            //        为一条启动期种子语句引入一层新机制。
            //   缓解：能走到这里的只有 4 处，且全部是"值由领域对象/配置提供、不是外部输入"
            //   （种子库存、种子商品、本地事务裁决、本地消息入队）；其中两处
            //   （裁决与入队）在"没插进去"之后还要回查那条记录存不存在，
            //   真正被静默丢弃时会在那一步炸出来。
            return "INSERT IGNORE INTO " + table + " (" + columns + ") VALUES (" + placeholders + ")";
        }

        @Override
        public String insertOverwritingConflict(String table, String columns, String placeholders,
                                                String conflictColumn, List<String> overwritten) {
            // 行别名（8.0.19+）取代了已废弃的 VALUES(列) 写法。
            // 别名刻意不叫 new：MySQL 关键字表里 NEW 是关键字（触发器语境），
            // 用一个不会被误读成"新行"之外含义的词。
            StringBuilder sql = new StringBuilder("INSERT INTO ").append(table)
                    .append(" (").append(columns).append(") VALUES (").append(placeholders).append(")")
                    .append(" AS incoming ON DUPLICATE KEY UPDATE ");
            for (int i = 0; i < overwritten.size(); i++) {
                if (i > 0) {
                    sql.append(", ");
                }
                String column = overwritten.get(i);
                sql.append(column).append(" = incoming.").append(column);
            }
            return sql.toString();
            // conflictColumn 在这里用不到：MySQL 的 ON DUPLICATE KEY 没有"冲突目标"这一项，
            // 它对<b>任意</b>唯一键冲突生效。参数照收是为了让两个实现同形 ——
            // 否则调用点就得按方言传不同个数的实参，而那是把差异漏到仓储里。
        }

        @Override
        public String createIndexAbsent(String schema, String table, String indexName, String indexColumns,
                                        boolean unique) {
            // MySQL 没有 CREATE INDEX IF NOT EXISTS，重复时抛 ER_DUP_KEYNAME(1061)，
            // 由 isIndexAlreadyExists 在初始化器里放行。
            return "CREATE " + (unique ? "UNIQUE " : "") + "INDEX " + indexName + " ON "
                    + schema + "." + table + " (" + indexColumns + ")";
        }

        @Override
        public boolean isIndexAlreadyExists(SQLException e) {
            // 1061 = ER_DUP_KEYNAME（"Duplicate key name"）。SQLState 是宽泛的 42000，
            // 拿它当判据会把任意语法错误一并放过，所以只认错误码。
            return e.getErrorCode() == 1061;
        }

        @Override
        public boolean isUniqueViolation(SQLException e) {
            // 1062 = ER_DUP_ENTRY。刻意不用 SQLState 23000：它覆盖了整类完整性约束违规
            // （NOT NULL、外键、CHECK），拿它当"订单号重复"会把别的错误一起误判成重复下单。
            return e.getErrorCode() == 1062;
        }

        @Override
        public String transactionIsolation() {
            // 与 PG 对齐（见类注释第 8 条）：InnoDB 的默认 RR 会让
            // JdbcLocalMessageStore#enqueue 的"查-插-回查"读到第一跳的旧快照。
            return "TRANSACTION_READ_COMMITTED";
        }

        @Override
        public Object toDbInstant(Instant instant) {
            // DATETIME 列里存的是 UTC 裸值：用无时区类型，杜绝驱动按连接时区做隐式换算。
            return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        }

        @Override
        public Instant readInstant(ResultSet rs, String column) throws SQLException {
            LocalDateTime value = rs.getObject(column, LocalDateTime.class);
            return value == null ? null : value.toInstant(ZoneOffset.UTC);
        }

        @Override
        public boolean isMissingTable(SQLException e) {
            // 1146 = ER_NO_SUCH_TABLE。真容器实测（2026-10-08）：
            //   ERROR 1146 (42S02) at line 1: Table 'tradehub.nope' doesn't exist
            // ★ 它的 SQLState 是 42S02 —— 与 PG 的 42P01 <b>只差一个字符</b>，
            //   这正是"不能拿 SQLState 做跨库判据"的实例：两者同属 42 类（语法/访问规则违规），
            //   而"表不存在"与"语句写错了"在排障上完全是两件事。
            //   所以这里只认方言自己的错误码，与 isUniqueViolation 是同一条纪律。
            return e.getErrorCode() == 1146;
        }

        @Override
        public void checkShardingSchema(String schema, String catalog) {
            if (catalog == null || catalog.isBlank()) {
                return; // 读不到库名（URL 里没写库）时无从校验，交给连接自己去报错。
            }
            if (!schema.equalsIgnoreCase(catalog)) {
                throw new IllegalStateException("tradehub.storage.schema=" + schema
                        + " 与连接串里的库名=" + catalog + " 不一致。MySQL 上这两个必须是同一个东西："
                        + "仓储发出去的语句带 schema 前缀（" + schema + ".sku_stock），而开了分片之后"
                        + "ShardingSphere 会把那个前缀当成**库名**去问 containsDatabase ——"
                        + "不一致时它在启动期就报一条 message 为 null 的 UnknownDatabaseException"
                        + "（本工程 2026-09-30 在容器里真踩到过），那条报错完全指不出是这个原因。"
                        + "把 tradehub.storage.schema 改成 " + catalog + "（或把连接串里的库改成 "
                        + schema + "）。");
            }
        }

        @Override
        public JdbcNamespace jdbcNamespace(String namespace) {
            // MySQL 上库 ≡ schema，所以命名空间写在 catalog 位置（第三个参数 schemaPattern
            // 传 null）。真容器实测（2026-10-08）：getTables("tradehub", null, "%", {"TABLE"})
            // 返回该库下的 10 张表。
            return new JdbcNamespace(namespace, null);
        }
    };

    /** 便于日志与断言的短名（{@code postgresql} / {@code mysql}）。 */
    public abstract String id();

    /** 建命名空间的语句。PG 是 schema，MySQL 是 database（两者在 MySQL 里是同一个东西）。 */
    public abstract String createNamespace(String namespace);

    /** 删命名空间（测试用）。PG 需要 {@code CASCADE}，MySQL 本身就是级联的。 */
    public abstract String dropNamespace(String namespace);

    /** 时间列的类型名。 */
    public abstract String timestampType();

    /** 建表语句末尾的方言声明（引擎 / 字符集 / 排序规则）。PG 侧是空串。 */
    public abstract String tableSuffix();

    /**
     * 插入一条记录，<b>任意唯一键冲突都什么都不做</b>。
     *
     * <p>刻意不提供"指定冲突目标"的版本：本工程唯一需要它的是本地消息表，
     * 而那里必须对两个约束一视同仁（原因见 {@code POSTGRES} 常量里的注释）。
     *
     * @param placeholders 与列数相符的 {@code ?, ?, ?} 串
     */
    public abstract String insertIgnoringAnyConflict(String table, String columns, String placeholders);

    /**
     * 整快照覆盖写：冲突时把 {@code overwritten} 里的列改成新值。
     *
     * @param conflictColumn PG 的冲突目标列；MySQL 侧用不到（它对任意唯一键生效）
     * @param overwritten    冲突时需要被覆盖的列（顺序即 SET 子句顺序）
     */
    public abstract String insertOverwritingConflict(String table, String columns, String placeholders,
                                                     String conflictColumn, List<String> overwritten);

    /**
     * 建索引的语句（幂等与否由方言决定，见 {@link #isIndexAlreadyExists}）。
     *
     * @param unique 是否唯一索引。本工程有一条（本地消息表的 {@code (topic, biz_key)}）——
     *               它是"同一业务键只许有一条消息"的物理保证，不能降级成普通索引。
     */
    public abstract String createIndexAbsent(String schema, String table, String indexName,
                                             String indexColumns, boolean unique);

    /** 这个异常是不是"索引已经存在"。只有 MySQL 会返回 true。 */
    public abstract boolean isIndexAlreadyExists(SQLException e);

    /** 这个异常是不是唯一键冲突（供仓储把 {@code SQLException} 翻译成领域语义）。 */
    public abstract boolean isUniqueViolation(SQLException e);

    /** HikariCP 的事务隔离级别名，见类注释第 8 条。 */
    public abstract String transactionIsolation();

    /** 把领域时刻转成"该方言的驱动认得的、且不会做时区换算的"对象。 */
    public abstract Object toDbInstant(Instant instant);

    /** 反过来读。列可空时返回 {@code null}。 */
    public abstract Instant readInstant(ResultSet rs, String column) throws SQLException;

    /**
     * 这个异常是不是「<b>表不存在</b>」（一次 {@code SELECT} 打在了一张还没有的表上）。
     *
     * <h2>为什么它该由方言回答，而不是一个方法里认两个错误码</h2>
     * 这条判据原本写在 {@code OrderShardMigrator} 里，形态是
     * "是 1146 或 SQLState=42P01 就算缺表" —— 在那个工具只支持<b>两侧同一种方言</b>时，
     * 这个写法永远不会被证伪：一次运行里只可能出现其中一个错误码。
     * 也正因为如此，<b>它从来没有被"两种库各来一次"验证过</b>。
     *
     * <p>跨方言之后，读侧才真的可能分别遇到这两个码（源读 PG 的表、目标读 MySQL 的表），
     * 于是"认两个"从一个无害的冗余变成了一个<b>必须回答的问题</b>：
     * 这段代码此刻在问哪个库？把它交给读侧方言回答，答案就是唯一的。
     *
     * <h2>两个码长得很像，但含义完全不同（都是真容器实测，2026-10-08）</h2>
     * <pre>
     *   PostgreSQL 16 :  ERROR:  42P01: relation "public.nope" does not exist
     *   MySQL 8.4     :  ERROR 1146 (42S02) at line 1: Table 'tradehub.nope' doesn't exist
     * </pre>
     * PG 的 SQLState 是 {@code 42P01}，MySQL 的<b>错误码</b>是 {@code 1146} 而它的
     * SQLState 是 {@code 42S02} —— 两个 SQLState 只差一个字符，且同属 42 类
     * （语法错误或访问规则违规）。拿 SQLState 前缀当判据，会把"表不存在"
     * 与"语句写错了"混成一类，而这两件事在排障时指向完全相反的方向。
     * 所以两侧都只认自己的错误码，与 {@link #isUniqueViolation} 同一条纪律。
     *
     * <p>⚠️ 这也意味着它<b>不能</b>被写成"两个码都认"来"保险"：
     * 那等于把 {@link #id()} 已经回答过的"我在问哪个库"重新变成一个未知数。
     */
    public abstract boolean isMissingTable(SQLException e);

    /**
     * 校验"SQL 里的表名前缀（{@code schema}）"与"数据源的库名（catalog）"的关系。
     *
     * <h2>为什么这条判据存在（2026-09-30 容器里真踩到）</h2>
     * 仓储发出去的语句一律带前缀（{@code tradehub.sku_stock}），而开了分片之后
     * ShardingSphere 会先把 SQL 里的前缀解析成"库名"，再拿它去问
     * {@code ShardingSphereMetaData#containsDatabase}。差一步就是一条
     * <b>message 为 null</b> 的 {@code UnknownDatabaseException}：
     *
     * <pre>
     *   Caused by: UnknownDatabaseException: null
     *     at SimpleTableSegmentBinder.getDatabaseName(SimpleTableSegmentBinder.java:110)
     * </pre>
     *
     * 反编译那个方法之后才看清两条分支（{@code DialectDatabaseMetaData#getDefaultSchema()}）：
     * <ul>
     *   <li><b>PG</b>：该方法是 {@code Optional.of("public")}（非空）→ 前缀被当成 <b>schema</b>，
     *       走 {@code containsSchema}。PG 里库 ≠ schema，于是"前缀是 schema"这件事
     *       本来就是对的，这个坑一直没暴露。</li>
     *   <li><b>MySQL</b>：走的是接口默认实现 {@code Optional.empty()} → 前缀被当成 <b>库名</b>，
     *       走 {@code containsDatabase}。MySQL 里库 == schema == SQL 里的前缀，
     *       所以这里<b>必须</b>相等，否则必然报上面那条空消息异常。</li>
     * </ul>
     *
     * <p>于是这条判据在 MySQL 上是"提前用一句人话把配置错误说出来"，
     * 在 PG 上是空操作（前缀是 schema，本来就不必等于库名）。
     * 它<b>不是</b>"两种库行为不一致"的证据，恰恰相反 —— 它把差异写在一个地方。
     *
     * @param schema  SQL 里写在表名前面的那个限定名（本工程由 {@code tradehub.storage.schema} 给）
     * @param catalog 数据源自己认的库名（{@code Connection#getCatalog()}）
     * @throws IllegalStateException 该方言下两者必须相等而不相等
     */
    public abstract void checkShardingSchema(String schema, String catalog);

    /**
     * JDBC 元数据里的「命名空间该填在哪个位置」（#25-13，方言差异表第 12 条）。
     *
     * <h2>为什么这条差异必须由方言回答，而不是调用方各写一个分支</h2>
     * 整套换库（{@link SchemaMigrator}）要做的第一件事是"问库自己有哪些表"，
     * 而 {@code DatabaseMetaData#getTables(catalog, schemaPattern, tableNamePattern, types)}
     * 的前两个参数在不同厂商的驱动上含义相反：
     * <ul>
     *   <li><b>PG</b>：库与 schema 是两层，schema 走第二个参数 →
     *       {@code getTables(null, "tradehub", "%", ...)}；</li>
     *   <li><b>MySQL</b>：库 ≡ schema，库名走第一个参数 →
     *       {@code getTables("tradehub", null, "%", ...)}。</li>
     * </ul>
     *
     * <h2>★ 填错的表现：不报错，只是"一张表都没有"</h2>
     * 元数据接口对"找不到匹配"的答案是一条 SQL 异常，而是一条<b>空清单</b>。
     * 于是参数填错的症状是"目标库上一张表都没有" —— 而换库工具的语义正是
     * "目标库定义这次要搬哪些表"（见 {@link SchemaMigrator}），
     * 空清单会让它<b>什么都不搬，然后报「校验通过」</b>。
     * 这是本工程反复出现的那一类失败：不报错、只给一个看起来成功的结论。
     * 所以 {@code SchemaMigrator} 对"目标一张表都没有"是当场抛，而这里只负责把
     * "该填哪个参数"这件事收进方言 —— 与 {@link #isMissingTable} 是同一条纪律。
     */
    public abstract JdbcNamespace jdbcNamespace(String namespace);

    /**
     * JDBC 元数据里的命名空间位置：一个是库、一个是 schema，另一个恒为 {@code null}。
     *
     * <p>用一个记录而不是两个方法（{@code catalogOf} / {@code schemaOf}），
     * 是因为这两个值<b>只有成对使用才有意义</b>：任何一次元数据调用都要两个都给，
     * 而"只给了一个、另一个忘了给"正是上面注释里那条静默失败。
     */
    public record JdbcNamespace(String catalog, String schema) {
    }

    /**
     * 从 JDBC URL 认方言。
     *
     * <p>用前缀匹配而不是"试着连一下看 ProductName"：本方法的调用点在
     * {@code JdbcUnitOfWork} 的构造期，那时还没有连接；而且"认不出来"应当在
     * <b>解析配置的那一刻</b>就失败（一次部署失败），而不是等到连接建立之后
     * （一次运行期语法错误）。
     *
     * @throws IllegalStateException URL 的方言不认识。消息里列出认得的两个 ——
     *                               "不认识"与"写错了"要能分辨
     */
    public static SqlDialect detect(String jdbcUrl) {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalStateException("JDBC URL 为空，无法判定存储方言");
        }
        String url = jdbcUrl.trim();
        for (SqlDialect dialect : values()) {
            if (url.startsWith(dialect.jdbcPrefix())) {
                return dialect;
            }
        }
        StringBuilder known = new StringBuilder();
        for (SqlDialect dialect : values()) {
            if (known.length() > 0) {
                known.append("、");
            }
            known.append(dialect.jdbcPrefix());
        }
        throw new IllegalStateException("无法从 JDBC URL 判定存储方言：" + url
                + " —— 本工程只支持 " + known + " 两种前缀。"
                + "刻意不做「猜不出来就按 PostgreSQL 处理」的兜底：那会把一次配置错误"
                + "变成一条运行期的语法错误，且报错信息里不会有「你连错库了」这个提示");
    }

    /** 该方言的 JDBC URL 前缀。 */
    public String jdbcPrefix() {
        return "jdbc:" + id() + ":";
    }
}
