package com.tradehub.app;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * TradeHub 应用入口。
 *
 * <h2>启动前提：没有任何中间件也必须能起来</h2>
 * 这是本工程的硬约束，也是所有装配决策的出发点：
 * <pre>
 *   tradehub.mq.enabled       = false（默认） → 消息走进程内实现，不连 NameServer
 *   tradehub.storage.enabled  = false（默认） → 存储走进程内实现，不连 PostgreSQL
 * </pre>
 * 两个开关都在 {@code application.yml} 里显式列出默认值。
 * 换句话说：{@code java -jar tradehub-app.jar} 在一台<b>什么都没装</b>的机器上
 * 必须能起、能打健康检查，只是"下单后下游收不到消息、重启后数据不持久"——
 * 这两件事会在日志里被明确写出来，而不是静默降级。
 *
 * <p>{@link EnableScheduling} 打开，因为补偿重投与对账都是定时任务。
 * 注意定时任务<b>不</b>依赖中间件在场：本地消息表在进程内实现下同样会被扫描重投，
 * 只是重投的目标变成了进程内消息总线。这样"补偿逻辑本身对不对"可以在离线单测里验完，
 * 而不用每次都起 broker。
 */
@SpringBootApplication
@EnableScheduling
public class TradeHubApplication {

    public static void main(String[] args) {
        SpringApplication.run(TradeHubApplication.class, args);
    }
}
