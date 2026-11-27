package com.agenthub.app.eval;

import com.agenthub.app.chat.ChatService;
import com.agenthub.app.tenant.TenantContext;
import com.agenthub.core.react.AgentRequest;
import com.agenthub.core.react.AgentRun;
import com.agenthub.core.react.ProgressListener;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话线程模型门禁：<b>虚拟线程与平台线程两臂，在并发下都必须"零串号"</b>。
 *
 * <h2>它断言什么、不断言什么</h2>
 * 断言：同一批用例并发跑出的答案与串行<b>逐字节一致</b>（没有租户上下文串号、
 * 没有进度通道串扰），并发结束后所有会话线程<b>全部回收</b>（没有泄漏）。
 * <b>不断言每路会话占多少内存</b> —— 内存成本不是这个测试能测准的东西：
 * 同一个 JVM 里逐档加压时，JVM 不会及时把提交内存还给系统，
 * 上一档的残留会抬高本档基准，实测能把每路成本算成负数。
 * 成本口径由 {@link SessionThreadModelProbeTest} 用"一档一进程"的方式单独测，
 * 两者分工明确：这里管正确性，那里管成本。
 *
 * <h2>为什么用"逐字节一致"当判据</h2>
 * 本管线的检索与作答是确定性的（哈希向量 + 规则模型，无随机成分），
 * 所以同一问题同一租户的答案必须完全一样。一旦串号，答案就会不同 ——
 * 而这类缺陷在低并发下几乎不可见。把"一致性"当成断言，等于把它变成 CI 能自动抓的问题。
 */
@DisplayName("会话线程模型门禁（虚拟线程 / 平台线程两臂零串号）")
class SessionThreadModelTest {

    /** 并发阶梯。两臂都逐档走完，任何一档出现串号或线程泄漏即失败。 */
    private static final int[] LADDER = {256, 1024, 4096, 16384};

    private static final long ARRIVE_TIMEOUT_SECONDS = 300L;

    private static final Path REPORT = Path.of("target", "session-thread-model-report.md");

    record Row(String arm, int sessions, boolean reached, int arrivedCount, long phaseOneMillis,
               int livePlatformThreads, int mismatches, int notTerminated) {
    }

    @Test
    @Timeout(value = 12, unit = TimeUnit.MINUTES)
    @DisplayName("两臂在全部档位零串号，且并发结束后线程全部回收")
    void bothArmsAreCrosstalkFree() throws IOException {
        ChatService chat = QaEvalRunner.chatService();
        List<EvalCase> cases = EvalCase.load();

        Map<String, String> baseline = new LinkedHashMap<>();
        for (EvalCase c : cases) {
            baseline.put(c.id(), String.valueOf(QaEvalRunner.runOne(chat, c).answer()));
        }
        for (int i = 0; i < 8; i++) {
            EvalCase c = cases.get(i % cases.size());
            TenantContext.set(c.tenantId());
            try {
                chat.run(new AgentRequest("stm-warmup-" + i, c.tenantId(), "stm-user", c.question()),
                        ProgressListener.NOOP);
            } finally {
                TenantContext.clear();
            }
        }

        List<Row> rows = new ArrayList<>();
        for (String arm : List.of("virtual", "platform")) {
            for (int n : LADDER) {
                Row row = oneRound(chat, cases, baseline, arm, n);
                rows.add(row);
                System.out.printf("  [%s] N=%-6d 就位=%s(%d) 链路耗时=%dms MBean线程=%d 不一致=%d 未回收=%d%n",
                        arm, n, row.reached(), row.arrivedCount(), row.phaseOneMillis(),
                        row.livePlatformThreads(), row.mismatches(), row.notTerminated());
            }
        }

        Files.createDirectories(REPORT.getParent());
        Files.writeString(REPORT, render(rows), StandardCharsets.UTF_8);
        System.out.println("=== 会话线程模型门禁报告: " + REPORT.toAbsolutePath());

        assertThat(rows).as("两臂×全部档位都要有观测行").hasSize(LADDER.length * 2);
        for (Row r : rows) {
            assertThat(r.reached())
                    .as("%s N=%d：并发会话没有全部就位（实际 %d 路），说明这一档承载不了",
                            r.arm(), r.sessions(), r.arrivedCount())
                    .isTrue();
            assertThat(r.mismatches())
                    .as("%s N=%d：出现 %d 处答案与串行不一致 —— 并发下发生了租户串号或进度通道串扰",
                            r.arm(), r.sessions(), r.mismatches())
                    .isZero();
            assertThat(r.notTerminated())
                    .as("%s N=%d：有 %d 个会话线程在闩释放后仍未结束，说明测量造成了线程泄漏",
                            r.arm(), r.sessions(), r.notTerminated())
                    .isZero();
        }
    }

    private static Row oneRound(ChatService chat, List<EvalCase> cases,
                                Map<String, String> baseline, String arm, int n) {
        boolean virtual = "virtual".equals(arm);
        CountDownLatch arrived = new CountDownLatch(n);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger mismatches = new AtomicInteger();
        List<String> problems = Collections.synchronizedList(new ArrayList<>());
        Thread[] sessions = new Thread[n];

        long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            final EvalCase c = cases.get(i % cases.size());
            Runnable body = () -> {
                try {
                    AgentRequest req = new AgentRequest(
                            "stm-" + n + "-" + c.id() + "-" + System.nanoTime(),
                            c.tenantId(), "stm-user", c.question());
                    TenantContext.set(c.tenantId());
                    try {
                        AgentRun run = chat.run(req, ProgressListener.NOOP);
                        String answer = run.answer() == null ? "" : run.answer();
                        if (!answer.equals(baseline.getOrDefault(c.id(), ""))) {
                            mismatches.incrementAndGet();
                            problems.add(c.id() + " 的答案与串行结果不一致");
                        }
                    } finally {
                        TenantContext.clear();
                    }
                } catch (Throwable e) {
                    mismatches.incrementAndGet();
                    problems.add("会话执行异常: " + e);
                } finally {
                    arrived.countDown();
                }
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            try {
                Thread t = virtual
                        ? Thread.ofVirtual().unstarted(body)
                        : Thread.ofPlatform().unstarted(body);
                t.start();
                sessions[i] = t;
            } catch (Throwable e) {
                release.countDown();
                for (int k = 0; k < i; k++) {
                    try {
                        sessions[k].join(5000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                }
                return new Row(arm, n, false, i, (System.nanoTime() - t0) / 1_000_000L, 0,
                        mismatches.get() + 1, 0);
            }
        }

        boolean reached;
        try {
            reached = arrived.await(ARRIVE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reached = false;
        }
        long phaseOne = (System.nanoTime() - t0) / 1_000_000L;
        int arrivedCount = n - (int) arrived.getCount();
        int livePlatform = java.lang.management.ManagementFactory.getThreadMXBean().getThreadCount();

        release.countDown();
        int notTerminated = 0;
        for (Thread t : sessions) {
            if (t == null) {
                continue;
            }
            try {
                t.join(15_000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (t.isAlive()) {
                notTerminated++;
            }
        }
        int mismatchTotal = mismatches.get();
        if (!problems.isEmpty() && mismatchTotal == 0) {
            mismatchTotal = problems.size();
        }
        return new Row(arm, n, reached, arrivedCount, phaseOne, livePlatform, mismatchTotal, notTerminated);
    }

    private static String render(List<Row> rows) {
        String now = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        StringBuilder md = new StringBuilder();
        md.append("# AgentHub 会话线程模型门禁报告（正确性）\n\n");
        md.append("- 生成时间：").append(now).append('\n');
        md.append("- 判据：并发答案与串行**逐字节一致**（无租户串号 / 无进度通道串扰），且并发结束后线程全部回收\n");
        md.append("- 两臂差异仅一处：会话线程来自 `Thread.ofVirtual()` 还是 `Thread.ofPlatform()`；"
                + "同一份字节码、同一个 `ChatService` Bean、同一批用例\n");
        md.append("- **本报告不含每路内存成本**。同一 JVM 逐档加压时，JVM 不把提交内存及时还给系统，"
                + "上一档残留会污染本档基准（实测能把每路成本算成负数），故此口径改由"
                + "「一档一进程」的 `SessionThreadModelProbeTest` 单独测\n\n");
        md.append("| 臂 | 并发会话 | 全部就位 | 实际就位 | 链路耗时(ms) | MBean线程数 | 答案不一致 | 未回收 |\n");
        md.append("| --- | --- | --- | --- | --- | --- | --- | --- |\n");
        for (Row r : rows) {
            md.append("| ").append("virtual".equals(r.arm()) ? "虚拟线程" : "平台线程")
                    .append(" | ").append(r.sessions())
                    .append(" | ").append(r.reached() ? "是" : "**否**")
                    .append(" | ").append(r.arrivedCount())
                    .append(" | ").append(r.phaseOneMillis())
                    .append(" | ").append(r.livePlatformThreads())
                    .append(" | ").append(r.mismatches())
                    .append(" | ").append(r.notTerminated())
                    .append(" |\n");
        }
        md.append("\n> `MBean线程数` 取自 `ThreadMXBean`，**它不统计虚拟线程**："
                + "虚拟线程臂跑到 16384 路时这一列仍然只有几十，这不是漏测，是虚拟线程的定义。\n");
        return md.toString();
    }

    private SessionThreadModelTest() {
    }
}
