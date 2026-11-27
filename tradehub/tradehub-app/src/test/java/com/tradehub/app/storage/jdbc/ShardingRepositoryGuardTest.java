package com.tradehub.app.storage.jdbc;

import org.apache.shardingsphere.infra.config.mode.ModeConfiguration;
import org.apache.shardingsphere.infra.spi.ShardingSphereServiceLoader;
import org.apache.shardingsphere.infra.spi.type.typed.TypedSPILoader;
import org.apache.shardingsphere.mode.repository.standalone.StandalonePersistRepository;
import org.apache.shardingsphere.mode.repository.standalone.StandalonePersistRepositoryConfiguration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * ShardingSphere 的<b>纯内存</b>配置仓库（#25-17）—— 离线守卫。
 *
 * <h2>它守的是什么</h2>
 * 分片装配依赖一个"Standalone 配置仓库"。ShardingSphere 5.5.2 的默认实现是
 * 基于 <b>H2 内存库</b>的 {@code JDBCRepository}，会给每个进程多带两样没人要过的东西：
 * 类路径上的 H2 驱动、以及一个没人配过的连接池
 * （实测日志见 {@code order-sharding-report.md} §5.3）。
 *
 * <p>本类用<b>不需要数据库、也不需要启动装配</b>的方式，把"我们换掉了它"这件事钉住：
 * <ul>
 *   <li>SPI 文件在（否则 ShardingSphere 装载时会找不到 type，报错方向指向"仓库没配"）；</li>
 *   <li>{@link InMemoryStandalonePersistRepository#TYPE} 与真实实现类的名字对得上
 *       （SPI 文件里写的是<b>字符串</b>，拼错一个字母就是启动期失败）；</li>
 *   <li>它答的 type <b>不是</b> {@code "JDBC"}（否则 ModeConfiguration 里那句 type
 *       会指回那个带 H2 的实现，而我们却以为换掉了）；</li>
 *   <li>它<b>不</b>答"我是默认实现"（默认值在某个没预期的地方生效，是本工程反复防的事故）；</li>
 *   <li><b>H2 不在类路径上</b> —— 这一条是本轮的目标本身。</li>
 * </ul>
 */
@DisplayName("纯内存配置仓库（#25-17）：替掉 H2 的守卫")
class ShardingRepositoryGuardTest {

    /** SPI 注册文件的资源路径（ShardingSphere 按这个文件名装载）。 */
    private static final String SPI_RESOURCE =
            "META-INF/services/org.apache.shardingsphere.mode.repository.standalone.StandalonePersistRepository";

    @Test
    @DisplayName("SPI 注册文件在，且指向的类就是本工程那个纯内存实现")
    void spiRegistrationPointsAtOurImplementation() throws Exception {
        var url = getClass().getClassLoader().getResource(SPI_RESOURCE);
        assertThat(url)
                .as("SPI 注册文件必须被打进 jar/classes。它缺了的话，ShardingSphere 装载"
                        + "type=InMemory 时会找不到实现 —— 而那时的报错只会说"
                        + "「找不到配置仓库」，不会告诉你少了一个资源文件")
                .isNotNull();

        String content;
        try (var stream = url.openStream()) {
            content = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        List<String> declared = content.lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .toList();

        assertThat(declared)
                .as("SPI 文件里写的必须是实现类的**全限定名**（这里只有一行，且不能有拼写差异）")
                .containsExactly(InMemoryStandalonePersistRepository.class.getName());
    }

    @Test
    @DisplayName("★ type 不能是 JDBC（那会指回带 H2 的实现），也不能自称默认实现")
    void typeIsInMemoryAndNotTheDefault() {
        InMemoryStandalonePersistRepository repository = new InMemoryStandalonePersistRepository();

        assertThat(repository.getType())
                .as("★ 如果这里回的是 \"JDBC\"，ModeConfiguration 里那句 type 就会指回"
                        + "那个基于 H2 的实现 —— 而我们会以为已经换掉了。两者必须是不同的值")
                .isEqualTo(InMemoryStandalonePersistRepository.TYPE)
                .isNotEqualTo("JDBC");
        assertThat(repository.isDefault())
                .as("★ 不能自称默认：装配里那句 type 是**显式**写的，"
                        + "答 true 只会多出一条「默认值在某个我没预期的地方生效」的歧义路径 ——"
                        + "而那正是本工程反复防的一类事故")
                .isFalse();
    }

    @Test
    @DisplayName("★ H2 不在类路径上 —— 本轮的目标本身")
    void h2IsNotOnTheClasspath() {
        assertThat(isClassPresent("org.h2.Driver"))
                .as("★ H2 驱动必须已经从类路径上消失。它此前是"
                        + "`shardingsphere-jdbc → shardingsphere-standalone-mode-repository-jdbc`"
                        + "带进来的（见 order-sharding-report.md §5.3），"
                        + "而本工程对 MySQL / PG 两条线都不使用 H2 —— "
                        + "它存在只意味着「有个没人主动要过的依赖」。"
                        + "若这条变红，先看 shardingsphere-jdbc 的 <exclusion> 是否还在")
                .isFalse();
    }

    @Test
    @DisplayName("★ mode 指向纯内存仓库，且 SPI 装载器真能解析出它（不依赖数据库）")
    void modeResolvesToOurInMemoryRepositoryThroughTheSpiLoader() {
        ModeConfiguration mode = ShardingDataSourceConfiguration.modeWithInMemoryRepository();
        assertThat(mode.getType()).as("Standalone（Cluster 那条路要另配真仓库）").isEqualTo("Standalone");
        assertThat(mode.isCluster()).isFalse();
        assertThat(mode.getRepository()).isInstanceOf(StandalonePersistRepositoryConfiguration.class);
        assertThat(((StandalonePersistRepositoryConfiguration) mode.getRepository()).getType())
                .as("仓库类型必须是本工程那个纯内存实现").isEqualTo(InMemoryStandalonePersistRepository.TYPE);

        // ★ 关键：让 ShardingSphere **自己的 SPI 装载器**按 type 找并构造出来。
        //   这一步覆盖了"SPI 文件名称对不对 / 类的全限定名对不对 / 有没有无参构造器"三件事，
        //   而且**不需要数据库** —— 装配过程中真正会走的正是这条装载路径。
        //   （刻意不用 checkService：它的签名是 (Class, Object, Properties)，
        //    校验的是"一个已有实例是不是服务"，与"能不能按 type 装载"是两件事。）
        assertThatCode(() -> TypedSPILoader.getService(
                StandalonePersistRepository.class, InMemoryStandalonePersistRepository.TYPE))
                .as("★ SPI 装载器必须能按 type=%s 装载并构造出实现。它装载不了的症状是装配期"
                        + "「找不到配置仓库」——而那不会告诉你少了一个资源文件或拼错了一个类名",
                        InMemoryStandalonePersistRepository.TYPE)
                .doesNotThrowAnyException();
        StandalonePersistRepository loaded = TypedSPILoader.getService(
                StandalonePersistRepository.class, InMemoryStandalonePersistRepository.TYPE);
        assertThat(loaded)
                .as("装载出来的必须是本工程那个实现（不是被我们替掉的那个 JDBC/H2 仓库）")
                .isInstanceOf(InMemoryStandalonePersistRepository.class);
        loaded.close();
    }

    @Test
    @DisplayName("★ 被替掉的那个 H2 仓库实现也已不在类路径上")
    void theReplacedJdbcRepositoryIsGone() {
        assertThat(isClassPresent("org.apache.shardingsphere.mode.repository.standalone.jdbc.JDBCRepository"))
                .as("★ `shardingsphere-standalone-mode-repository-jdbc` 必须已被排除 ——"
                        + "它的构造会起一个 H2 内存库。⚠️ 它「不在」与「SPI 还能解析出我们的实现」"
                        + "两件事合起来才说明替掉成功了")
                .isFalse();
    }

    /**
     * ★★ 本轮最强的一条：<b>类路径上这个 SPI 只剩我们一个实现</b>。
     *
     * <h2>为什么它比"H2 不在类路径"更强</h2>
     * "H2 不在类路径"只说明<b>被排除的那个实现不可用</b>，它<b>没有</b>回答
     * "ShardingSphere 到底会不会去用它、用不到时怎么退化"。而把两条合起来：
     * <pre>
     *   ① 这个 SPI 在类路径上只有我们一个实现（本用例）
     *   ② H2 驱动也不在类路径上      （h2IsNotOnTheClasspath）
     *   ⇒ 装配时**无论** ShardingSphere 走哪条路，能拿到的实现**只可能**是我们的
     *     —— 这才是"替掉成功"的闭环，而不是"我把那个 jar 排掉了"。
     * </pre>
     *
     * <h2>为什么用 SPI 装载器而不是反射掏内部</h2>
     * {@code ShardingSphereServiceLoader.getServiceInstances(Class)} 是**公开 API**，
     * 而"从 {@code ShardingSphereDataSource} 里反射掏 {@code ContextManager} →
     * 再看它拿了哪个 PersistRepository"是一条**依赖内部结构**的路 ——
     * 那种探针只要上游调整一次字段名就会静默失效（本工程在 §5.1 附近付过这类代价）。
     *
     * <h2>运行时证据另有一条（不在本用例里）</h2>
     * 本用例是<b>离线</b>可证的；"装配时真的没起 H2 池"这条**运行时**证据在
     * {@code _tmp/_s36-shard.txt} 里：真库测试全程日志中**没有任何**
     * {@code url=jdbc:h2:mem:config} 行，且连接池名全是本工程自己的
     * （{@code shardit-3306-…} / {@code xait-3306-…}）—— 不再有 ShardingSphere
     * 自己起的 {@code HikariPool-N}。详见 §1.34。
     */
    @Test
    @DisplayName("★ 类路径上这个 SPI 只剩我们一个实现 —— 与「H2 不在」合起来才是闭环")
    void onlyOurRepositoryImplementationRemainsOnTheClasspath() {
        Collection<StandalonePersistRepository> all =
                ShardingSphereServiceLoader.getServiceInstances(StandalonePersistRepository.class);

        assertThat(all)
                .as("★ 类路径上声明的 StandalonePersistRepository 实现必须**有且只有**我们的那个。"
                        + "多一个就说明某个被排除的 artifact 又从别处回来了 —— 而那正是"
                        + "「只排除摘不到根」的原形（H2 当初就有两条独立来路）")
                .hasSize(1);
        assertThat(all.iterator().next())
                .isInstanceOf(InMemoryStandalonePersistRepository.class);
    }

    @Test
    @DisplayName("纯内存仓库的语义：路径树的三条关键行为（存在性 / 子节点 / 递归删除）")
    void behavesLikeAPathTree() {
        InMemoryStandalonePersistRepository repository = new InMemoryStandalonePersistRepository();
        repository.persist("/a", "va");
        repository.persist("/a/b", "vb");
        repository.persist("/a/b/c", "vc");
        repository.persist("/a/b/d", "vd");
        repository.persist("/x", "vx");

        assertThat(repository.query("/a/b/c")).as("按路径取值").isEqualTo("vc");
        assertThat(repository.query("/nope")).as("不存在的键必须回 null，而不是抛异常或回空串").isNull();

        assertThat(repository.getChildrenKeys("/a"))
                .as("子节点查询要回**直接**子节点的名字（不是完整路径）、且不含孙子")
                .containsExactlyInAnyOrder("b");
        assertThat(repository.getChildrenKeys("/a/b"))
                .as("两个直接子节点都要在，且顺序稳定")
                .containsExactly("c", "d");

        assertThat(repository.isExisted("/a"))
                .as("★ 中间节点「存在」—— 它自己没有值也可以存在，只要有子节点。"
                        + "只按「有没有值」回答，会让 ShardingSphere 认为父节点不存在、"
                        + "然后去「创建」一个已经存在的父节点")
                .isTrue();
        assertThat(repository.isExisted("/a/b/c")).isTrue();
        assertThat(repository.isExisted("/a/b/nope")).isFalse();

        repository.update("/a/b/c", "vc2");
        assertThat(repository.query("/a/b/c")).as("update 是覆盖").isEqualTo("vc2");

        repository.delete("/a/b");
        assertThat(repository.query("/a/b")).as("被删的节点自己的值也没了").isNull();
        assertThat(repository.getChildrenKeys("/a"))
                .as("★ delete 要删**整棵子树**：/a/b/c 与 /a/b/d 都不该留下孤儿键。"
                        + "只删一层不会报错，只会让下一次「统计子节点数」偏大 —— 又一条静默的错")
                .isEmpty();
        assertThat(repository.isExisted("/a/b/c")).isFalse();
        assertThat(repository.query("/x")).as("不相关的兄弟节点不该被误删").isEqualTo("vx");
    }

    /** 只探类是否存在，不初始化它 —— 用 {@code Class.forName} 会触发静态初始化。 */
    private static boolean isClassPresent(String className) {
        try {
            return Class.forName(className, false, ShardingRepositoryGuardTest.class.getClassLoader()) != null;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}