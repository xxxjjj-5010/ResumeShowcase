package com.tradehub.app.storage.jdbc;

import com.google.common.base.Strings;
import org.apache.shardingsphere.mode.repository.standalone.StandalonePersistRepository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ShardingSphere 的<b>纯内存</b> Standalone 配置仓库（#25-17）—— 用来替掉那个"H2 内存库"。
 *
 * <h2>它解决的是什么</h2>
 * ShardingSphere 5.5.2 在 Standalone 模式下的默认配置仓库是
 * {@code JDBCRepository}：它<b>在进程内起一个 H2 内存数据库</b>当持久化层。
 * 实测日志里长这样（见 {@code order-sharding-report.md} §5.3）：
 * <pre>
 *   HikariPool-1 - Added connection conn0: url=jdbc:h2:mem:config user=SA
 * </pre>
 * 它带来两个后果，两个都不是"功能不能用"，而是"没有人主动要过"：
 * <ol>
 *   <li><b>类路径上多了 H2 驱动</b>（本工程从不使用 H2，它对 MySQL / PG 两条线都是外来物）；</li>
 *   <li><b>进程内多了一个连接池</b>（名字是 ShardingSphere 自己起的 {@code HikariPool-N}）——
 *       排障时看到"多出来的池"会让人怀疑是自己配错了，而它跟本工程的任何配置都无关。</li>
 * </ol>
 *
 * <h2>为什么不是"换个不依赖 H2 的 mode"（那条路在 5.5.2 上不存在）</h2>
 * 这一条是<b>查过才敢写</b>的，不是没找到就先这么说：{@code 5.5.2} 的
 * {@code StandalonePersistRepository} SPI 里，<b>唯一的实现就是那个 JDBC/H2 仓库</b>
 * （它自己的 {@code META-INF/services} 只注册了
 * {@code ...repository.standalone.jdbc.JDBCRepository} 一个类）。
 * 也就是说"选另一种仓库类型"这件事在配置层面无解 —— 要么接受 H2，
 * 要么<b>自己提供一个实现</b>。本类就是后者。
 *
 * <h2>为什么"自己实现"在这里是安全的</h2>
 * 仓库要回答的问题只有一句：<b>"把配置树存哪儿"</b>。本工程的使用形态决定了
 * 答案可以是"就存内存里"：
 * <pre>
 *   · 单进程、单实例 —— 没有别的进程要读这份配置；
 *   · 配置的<b>真值源是代码</b>（{@code ShardingDataSourceConfiguration} 每次启动重新构造规则），
 *     仓库里那份只是 ShardingSphere 自己算出来的运行时快照；
 *   · 因此"进程重启后仓库是空的"完全无所谓 —— 它每次都会重新被填一遍。
 * </pre>
 *
 * <p><b>它不引入"跨重启持久化"这个能力，而这一点是本类的取舍而非缺陷</b>：
 * 若将来要做多实例共享配置（Cluster 模式），正确的做法是换成 ZooKeeper / Etcd 那类
 * 真正的分布式仓库 —— 而不是把 H2 内存库换成 H2 文件库（后者只是把"没人要的依赖"
 * 升级成"没人管的磁盘状态"）。
 *
 * <h2>实现口径</h2>
 * 语义照 ZooKeeper / 路径树那套：键是 {@code /a/b/c} 形状的路径，
 * 子节点查询返回<b>直接子节点名</b>（去重），删除是<b>删整棵子树</b>。
 * 这三条都不是我发明的，是照着 {@code PersistRepository} 的方法名与
 * {@code JDBCRepository} 的实测行为对齐的（后者用 {@code key LIKE '<key>/%' PLUS}
 * 实现同一件事）。
 *
 * <p>⚠️ <b>线程安全</b>必须自己保证：ShardingSphere 在元数据加载阶段会并发访问它，
 * 所以底层用 {@link ConcurrentHashMap}，且"先查子节点再写"这类复合操作不做任何假设
 * （没有跨调用的原子性要求 —— 仓库不提供事务，调用方也不依赖它）。
 */
public class InMemoryStandalonePersistRepository implements StandalonePersistRepository {

    /**
     * 本实现自己的类型名。
     *
     * <p>与 {@code JDBCRepository#getType()} 返回的 {@code "JDBC"} <b>必须不同</b> ——
     * 否则 {@code ModeConfiguration} 里那句 type 就指不出"我要用哪一个"。
     */
    public static final String TYPE = "InMemory";

    /**
     * 路径分隔符 —— 与 {@code PersistRepository.PATH_SEPARATOR} 同一件事。
     *
     * <p>刻意用<b>字面量</b>而不是引用那个常量：它是接口上的 {@code static final}，
     * 引用它就要在编译期把 ShardingSphere 的接口钉进来（本类已经继承了它，无所谓），
     * 但对一处"纯粹的分隔符"来说，写出来比绕一层更能读懂。
     */
    private static final String SEPARATOR = "/";

    private final Map<String, String> data = new ConcurrentHashMap<>();

    @Override
    public String query(String key) {
        return data.get(key);
    }

    /**
     * 直接子节点的<b>名字</b>清单（不是完整路径）。
     *
     * <p>用 {@link LinkedHashSet} 去重并保持稳定的遍历顺序：
     * {@code ConcurrentHashMap} 的 key 集合是乱序的，而"子节点顺序随机变化"会让
     * ShardingSphere 那边"每次启动算出的运行时快照不一致"—— 那是一种极难复现的扰动。
     */
    @Override
    public List<String> getChildrenKeys(String key) {
        String prefix = key.endsWith(SEPARATOR) ? key : key + SEPARATOR;
        Collection<String> children = new LinkedHashSet<>();
        for (String stored : data.keySet()) {
            if (!stored.startsWith(prefix)) {
                continue;
            }
            String rest = stored.substring(prefix.length());
            int slash = rest.indexOf(SEPARATOR);
            String child = slash < 0 ? rest : rest.substring(0, slash);
            if (!child.isEmpty()) {
                children.add(child);
            }
        }
        return new ArrayList<>(children);
    }

    /**
     * 这个键"存不存在"。
     *
     * <p>⚠️ <b>不能只问 {@code data.containsKey(key)}</b>：路径树里一个**中间节点**
     * 可以自己没有值、只有子节点（{@code /a/b/c} 存了值时 {@code /a} 与 {@code /a/b}
     * 在"树"里是存在的）。只按"有没有值"回答，会让 ShardingSphere 认为父节点不存在，
     * 而它随后就会去"创建"一个已经存在的父节点 —— 那种失败只在有多层键时才出现。
     */
    @Override
    public boolean isExisted(String key) {
        if (Strings.isNullOrEmpty(key)) {
            return false;
        }
        if (data.containsKey(key)) {
            return true;
        }
        String prefix = key.endsWith(SEPARATOR) ? key : key + SEPARATOR;
        return data.keySet().stream().anyMatch(stored -> stored.startsWith(prefix));
    }

    @Override
    public void persist(String key, String value) {
        data.put(key, value);
    }

    @Override
    public void update(String key, String value) {
        data.put(key, value);
    }

    /**
     * 删除<b>整棵子树</b>（不只是这个键自己的值）。
     *
     * <p>与 ZooKeeper 的递归删除同语义，也是本工程实际需要的形态：ShardingSphere
     * 在"清掉某个库的全部节点"时是拿一个父路径来调它的。只删一层会留下孤儿键，
     * 而孤儿键不会报错、只会让下一次"统计子节点数"的数字偏大 —— 又是一条静默的错。
     */
    @Override
    public void delete(String key) {
        data.remove(key);
        String prefix = key.endsWith(SEPARATOR) ? key : key + SEPARATOR;
        data.keySet().removeIf(stored -> stored.startsWith(prefix));
    }

    /** 内存里没有需要释放的资源 —— 但仍然显式实现，让"它是有意无操作"这件事可见。 */
    @Override
    public void close() {
        data.clear();
    }

    @Override
    public String getType() {
        return TYPE;
    }

    /**
     * {@code false}：本实现<b>不</b>冒充默认仓库。
     *
     * <p>数据源装配里那句 type 是显式写的（见 {@code ShardingDataSourceConfiguration}），
     * 所以这里答"是默认"只会多一条歧义路径 —— 而"默认值在某个我没预期的地方生效"
     * 正是本工程反复防的那类事故。
     */
    @Override
    public boolean isDefault() {
        return false;
    }
}