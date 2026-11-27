package com.tradehub.app.storage.jdbc;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.tradehub.domain.tx.UnitOfWork;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * 「回滚失败」那条告警的**措辞与计数**（#25-18）—— 全离线，不碰数据库。
 *
 * <h2>它接的是哪句话</h2>
 * {@code JdbcUnitOfWork#rollbackQuietly} 原本打的是
 * <pre>
 *   ERROR 回滚失败，数据库状态不确定，需要人工核对：java.sql.SQLException:
 * </pre>
 * 这句话有两个毛病，都是 #25-10 / #25-16 实测时看出来的：
 * <ol>
 *   <li><b>结论下过头了</b>：ShardingSphere 的 rollback 是"对每条物理连接都试一遍、
 *       把失败的聚合起来再抛"，所以它只等于「<b>至少有一条</b>没滚成功」——
 *       而原文的"数据库状态不确定"会被读成"全都乱了"。</li>
 *   <li><b>什么都没说</b>：那个聚合异常的 message 是**空字符串**，
 *       于是日志以 `SQLException: ` 结尾、后面空着。实测基线（`_s36-shard.txt`）：
 *       5 条这种告警里 **4 条是空消息（80%）**。</li>
 * </ol>
 *
 * <h2>本类为什么值得存在（而不是只改那几行日志）</h2>
 * 修法要拆 {@link SQLException#getNextException()} 链，而这里有一个**极易搞错**、
 * 且**只有真跑才会暴露**的细节：ShardingSphere 是"**新建一个空消息异常当容器**，
 * 再对每条失败的连接 {@code setNextException}"。所以
 * <b>链的第 0 个是容器、不是一条失败</b> —— 把它算进去就会**多报一条**。
 * 本方法的第一个版本正是这么错的：真库日志写"回滚在 **2** 条物理连接上失败"，
 * 而那个场景下只可能有 **1** 条失败（见 §1.35）。
 *
 * <p>⇒ 所以这一段用**桩连接**把三种形状都钉死：单条直失败、容器+多条、容器+一条（回归）。
 * 前一条真库能覆盖，后两条真库的注入装置**造不出来**（它只会让一条连接掉线），
 * 而"容器是否被多算一条"恰恰是错过的那个地方。
 */
@DisplayName("回滚失败告警：措辞与计数（#25-18）")
class JdbcUnitOfWorkRollbackReportTest {

    private Logger unitOfWorkLogger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void attachAppender() {
        unitOfWorkLogger = (Logger) LoggerFactory.getLogger(JdbcUnitOfWork.class);
        appender = new ListAppender<>();
        appender.start();
        unitOfWorkLogger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        unitOfWorkLogger.detachAppender(appender);
    }

    @Test
    @DisplayName("★ 聚合容器**不算**一条失败：容器 + 1 条 nextException 必须报「1 条」")
    void containerIsNotCountedAsAFailure() {
        SQLException container = new SQLException("");                 // 空消息 = ShardingSphere 的容器
        container.setNextException(new SQLException("Connection is closed"));

        RuntimeException thrown = runTransactionFailingOnRollback(container);

        assertThat(errorLines())
                .as("★ 必须报 1 条。报 2 条就是把容器也算成了一条失败 —— "
                        + "而那个数字是运维拿去决定「要核几个库」的，"
                        + "多一个会让人去找一个并不存在的受影响方（真库上正是这么错过的）")
                .hasSize(1)
                .allSatisfy(line -> assertThat(line)
                        .contains("这条连接的状态不确定")
                        .contains("Connection is closed")
                        .doesNotContain("无法回滚"));
        assertThat(suppressedMessage(thrown)).contains("1 条物理连接");
    }

    @Test
    @DisplayName("★ 容器 + 多条 nextException：报出条数，且原话里不再出现「数据库状态不确定」")
    void multipleFailuresAreCountedAndWordingIsCorrected() {
        SQLException container = new SQLException("");
        container.setNextException(new SQLException("Connection is closed"));
        container.setNextException(new SQLException("Communications link failure"));

        RuntimeException thrown = runTransactionFailingOnRollback(container);

        assertThat(errorLines())
                .as("两条失败走的是另一条分支：它必须报出条数，并且**不能说**「状态不确定」"
                        + "—— 那个结论是错的（只等于「至少有一条没滚成功」）")
                .hasSize(1)
                .allSatisfy(line -> assertThat(line)
                        .contains("回滚在 2 条物理连接上失败")
                        .contains("至少有一条没滚成功")
                        .contains("Connection is closed")
                        .contains("Communications link failure")
                        .doesNotContain("数据库状态不确定"));
        assertThat(suppressedMessage(thrown)).contains("2 条物理连接");
    }

    @Test
    @DisplayName("单条普通异常（无 nextException）：也必须有原因，不再出现「SQLException: 」后面空着")
    void singlePlainFailureStillCarriesAReason() {
        // 这一种真库上实测拿到过（`java.sql.SQLException: Connection is closed`）——
        // 它不是聚合容器、没有后继，本身就该算作那一条失败。
        RuntimeException thrown = runTransactionFailingOnRollback(new SQLException("Connection is closed"));

        assertThat(errorLines())
                .as("★ 这条断言直接对着 80% 的实测基线：以前这里打的是 `java.sql.SQLException: ` 加一个空尾巴")
                .hasSize(1)
                .allSatisfy(line -> assertThat(line)
                        .contains("Connection is closed")
                        .doesNotEndWith("SQLException: "));
        assertThat(suppressedMessage(thrown)).contains("1 条物理连接");
    }

    // ------------------------------------------------------------------
    // 装置
    // ------------------------------------------------------------------

    /**
     * 跑一次"事务体抛业务异常 → 回滚也失败"的事务，返回被抛出的那个异常。
     *
     * <p>桩连接只回答 {@code inTransaction} / {@code release} 真正会问到的那几个方法：
     * {@code setAutoCommit(false)} 成功、{@code rollback()} 按参数失败、
     * {@code getAutoCommit()} 回 {@code false}（于是 {@code release} 会去复位它）、
     * {@code close()} 静默成功。其余一律 <b>故意</b>抛异常 ——
     * 一旦被测代码多问了一个方法，这里会**当场指出**，而不是静默给个 null 让后面莫名其妙地 NPE。
     */
    private RuntimeException runTransactionFailingOnRollback(SQLException rollbackFailure) {
        Connection connection = stubConnection(rollbackFailure);
        DataSource dataSource = stubDataSource(connection);
        JdbcUnitOfWork unitOfWork = new JdbcUnitOfWork(dataSource, SqlDialect.MYSQL);

        RuntimeException thrown = catchThrowableOfType(
                () -> unitOfWork.inTransaction(() -> {
                    throw new IllegalStateException("业务失败（本用例只关心回滚时那条告警）");
                }),
                RuntimeException.class);
        assertThat(thrown).as("事务体抛的异常必须原样继续传播").isNotNull();
        return thrown;
    }

    private static Connection stubConnection(SQLException rollbackFailure) {
        return (Connection) Proxy.newProxyInstance(
                JdbcUnitOfWorkRollbackReportTest.class.getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "setAutoCommit" -> null;
                    case "getAutoCommit" -> false;
                    case "rollback" -> {
                        throw rollbackFailure;
                    }
                    case "close" -> null;
                    default -> throw new UnsupportedOperationException(
                            "桩连接不该被问到 " + method.getName() + "（本用例只覆盖回滚失败那条路径）");
                });
    }

    private static DataSource stubDataSource(Connection connection) {
        return (DataSource) Proxy.newProxyInstance(
                JdbcUnitOfWorkRollbackReportTest.class.getClassLoader(),
                new Class<?>[]{DataSource.class},
                (proxy, method, args) -> {
                    if ("getConnection".equals(method.getName())) {
                        return connection;
                    }
                    throw new UnsupportedOperationException(
                            "桩数据源不该被问到 " + method.getName());
                });
    }

    /** 本次用例里 {@code JdbcUnitOfWork} 打出的 ERROR 行（应当只有一条）。 */
    private List<String> errorLines() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    /** 往上传播的那个异常里挂的 suppressed 消息 —— 它是调用方能直接看到的那行字。 */
    private static String suppressedMessage(Throwable thrown) {
        assertThat(thrown.getSuppressed())
                .as("回滚失败必须留一条 suppressed 记录：调用方拿到的异常本身就是给人看的入口，"
                        + "而原来它只是一句没有信息的 `java.sql.SQLException: `")
                .hasSize(1);
        return thrown.getSuppressed()[0].getMessage();
    }
}