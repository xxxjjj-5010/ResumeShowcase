package com.agenthub.app.eval;

import com.agenthub.app.chat.ChatService;
import com.agenthub.app.tenant.TenantContext;
import com.agenthub.core.react.AgentRequest;
import com.agenthub.core.react.AgentRun;
import com.agenthub.core.react.ProgressListener;
import com.sun.management.OperatingSystemMXBean;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 会话线程模型「一档一进程」探针。
 *
 * <h2>为什么必须一档一个 JVM（这一条是踩出来的）</h2>
 * 第一版把整条并发阶梯放在<b>同一个 JVM</b> 里逐档加压，结果每路成本测出
 * {@code 169.86 → 97.11 → 54.32 KB} 一路"下降"，虚拟线程臂甚至在 N=256 那档
 * 给出 <b>−275 KB/路</b> 这种不可能的负数。原因不是线程便宜，
 * 而是 <b>JVM 不会把提交内存及时还给操作系统</b>：上一档的残留抬高了本档的基准，
 * 差值就变成了"上一档的尾巴被算进本档的分母"。
 * 这与"PG 统计滞后导致基线臂少算 0.81%"是同一类事故 ——
 * 基准不稳，差值就没有意义。
 * 所以本探针<b>一次进程只测一档</b>，基准永远是干净进程的启动后状态。
 *
 * <h2>读数为什么要"稳定化"</h2>
 * 线程创建后提交内存还会继续长（栈页惰性提交），立刻读会读到过程中的瞬时值。
 * 所以读数前先 {@code System.gc()} 并轮询，直到<b>连续两次读数完全相同</b>才取数。
 * 基准与测量两侧用<b>同一套协议</b>，GC 的影响因此相消。
 * 若轮询上限内仍未稳定，如实记下 {@code baseStable=false} / {@code afterStable=false},
 * 让人一眼看出这一行不可信，而不是让它混进结论。
 *
 * <h2>怎么跑</h2>
 * 需要 {@code -Dstm.arm=virtual|platform -Dstm.n=<路数>}；未给属性时本测试自动跳过，
 * 不会污染常规 CI。驱动器见 {@code E:\Projects\_tmp\bench\run-stm-ladder.ps1}。
 */
@DisplayName("会话线程模型：单档测量探针（一档一进程）")
class SessionThreadModelProbeTest {

    private static final long ARRIVE_TIMEOUT_SECONDS = 300L;
    private static final long STABLE_POLL_MILLIS = 500L;
    private static final int STABLE_MAX_POLLS = 24;

    @Test
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    @DisplayName("按系统属性测一档并写出 JSON")
    void measureOneRung() throws IOException {
        // 系统属性优先，环境变量兜底：Surefire fork 出的 JVM 一定继承父进程环境变量，
        // 但不保证继承 Maven 命令行上的 -D（取决于版本与配置）。两条路都留，驱动器就不用猜。
        String arm = firstNonBlank(System.getProperty("stm.arm"), System.getenv("STM_ARM"));
        String nProp = firstNonBlank(System.getProperty("stm.n"), System.getenv("STM_N"));
        Assumptions.assumeTrue(arm != null && nProp != null,
                "未指定 stm.arm / stm.n（系统属性或 STM_ARM / STM_N 环境变量），跳过单档探针（常规 CI 不跑）");
        int n = Integer.parseInt(nProp);
        String out = firstNonBlank(System.getProperty("stm.out"), System.getenv("STM_OUT"),
                "E:/Projects/_tmp/bench/out/vt/stm-" + arm + "-" + n + ".json");

        ChatService chat = QaEvalRunner.chatService();
        List<EvalCase> cases = EvalCase.load();

        // 串行基线：并发答案必须与串行逐字节一致，否则说明上下文/进度通道被共享了。
        Map<String, String> baseline = new LinkedHashMap<>();
        for (EvalCase c : cases) {
            baseline.put(c.id(), String.valueOf(QaEvalRunner.runOne(chat, c).answer()));
        }
        // 预热：JIT 与类加载先发生，别把一次性开销摊进"每路成本"。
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

        ArmRow row = measure(chat, cases, baseline, arm, n);
        String json = row.toJson();
        System.out.println("STM-PROBE " + json);
        Path p = Path.of(out);
        Files.createDirectories(p.getParent());
        Files.writeString(p, json, StandardCharsets.UTF_8);
    }

    // ------------------------------------------------------------------

    /**
     * 测一档。调用方必须保证本进程<b>只测这一档</b>（一档一进程的纪律在类注释里）。
     */
    static ArmRow measure(ChatService chat, List<EvalCase> cases,
                          Map<String, String> baseline, String arm, int n) {
        boolean virtual = "virtual".equals(arm);
        ThreadMXBean tmx = ManagementFactory.getThreadMXBean();
        Runtime rt = Runtime.getRuntime();
        OperatingSystemMXBean osm = (OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

        Reading base = stableReading(rt, osm, tmx);
        int basePeakPlatform = tmx.getPeakThreadCount();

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
                return ArmRow.failed(arm, n, i, base, e);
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

        Reading after = stableReading(rt, osm, tmx);
        int peakDelta = Math.max(0, tmx.getPeakThreadCount() - basePeakPlatform);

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

        String failure = reached ? "" : "等待 " + ARRIVE_TIMEOUT_SECONDS + "s 后只有 "
                + arrivedCount + "/" + n + " 路会话就位，" + n + " 路未同时存在";
        if (!problems.isEmpty()) {
            failure = (failure.isEmpty() ? "" : failure + "；")
                    + String.join("; ", problems.subList(0, Math.min(3, problems.size())));
        }
        return new ArmRow(arm, n, reached, arrivedCount, phaseOne, after.livePlatformThreads, peakDelta,
                base.commitMb(), after.commitMb(), base.heapMb(), after.heapMb(),
                round2((after.commitBytes() - base.commitBytes()) / 1024.0 / n),
                round2((after.heapBytes() - base.heapBytes()) / 1024.0 / n),
                base.stable, after.stable, mismatches.get(), notTerminated, failure);
    }

    private record Reading(long commitBytes, long heapBytes, int livePlatformThreads, boolean stable) {
        double commitMb() {
            return round2(commitBytes / 1048576.0);
        }

        double heapMb() {
            return round2(heapBytes / 1048576.0);
        }
    }

    /**
     * 稳定化读数：GC 后轮询，直到连续两次读数完全相同。
     *
     * <p>GC 是必须的 —— 否则堆侧读到的是"还没回收"的瞬时量，虚拟线程臂会被高估；
     * 两侧用同一协议，GC 的代价在差值里相消。
     */
    private static Reading stableReading(Runtime rt, OperatingSystemMXBean osm, ThreadMXBean tmx) {
        long prevCommit = Long.MIN_VALUE;
        long prevHeap = Long.MIN_VALUE;
        Reading last = null;
        for (int i = 0; i < STABLE_MAX_POLLS; i++) {
            System.gc();
            try {
                Thread.sleep(STABLE_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            long commit = osm.getCommittedVirtualMemorySize();
            long heap = rt.totalMemory() - rt.freeMemory();
            last = new Reading(commit, heap, tmx.getThreadCount(), false);
            if (commit == prevCommit && heap == prevHeap) {
                return new Reading(commit, heap, tmx.getThreadCount(), true);
            }
            prevCommit = commit;
            prevHeap = heap;
        }
        return last == null ? new Reading(0L, 0L, tmx.getThreadCount(), false) : last;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static String firstNonBlank(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return null;
    }

    // ------------------------------------------------------------------

    record ArmRow(String arm, int sessions, boolean reached, int arrivedCount, long phaseOneMillis,
                  int livePlatformThreads, int peakPlatformThreadsDelta,
                  double baseCommitMb, double afterCommitMb, double baseHeapMb, double afterHeapMb,
                  double commitPerSessionKb, double heapPerSessionKb,
                  boolean baseStable, boolean afterStable,
                  int mismatches, int notTerminated, String failure) {

        static ArmRow failed(String arm, int n, int createdBefore, Reading base, Throwable e) {
            return new ArmRow(arm, n, false, createdBefore, 0L, 0, 0,
                    base.commitMb(), 0d, base.heapMb(), 0d, 0d, 0d,
                    base.stable(), true, 0, 0,
                    "创建第 " + createdBefore + " 路会话线程失败: "
                            + e.getClass().getName() + ": " + e.getMessage());
        }

        String toJson() {
            StringBuilder sb = new StringBuilder("{\n");
            kv(sb, "arm", arm);
            kv(sb, "sessions", sessions);
            kv(sb, "reached", reached);
            kv(sb, "arrivedCount", arrivedCount);
            kv(sb, "phaseOneMillis", phaseOneMillis);
            kv(sb, "livePlatformThreads", livePlatformThreads);
            kv(sb, "peakPlatformThreadsDelta", peakPlatformThreadsDelta);
            kv(sb, "baseCommitMb", baseCommitMb);
            kv(sb, "afterCommitMb", afterCommitMb);
            kv(sb, "baseHeapMb", baseHeapMb);
            kv(sb, "afterHeapMb", afterHeapMb);
            kv(sb, "commitPerSessionKb", commitPerSessionKb);
            kv(sb, "heapPerSessionKb", heapPerSessionKb);
            kv(sb, "baseStable", baseStable);
            kv(sb, "afterStable", afterStable);
            kv(sb, "mismatches", mismatches);
            kv(sb, "notTerminated", notTerminated);
            kv(sb, "maxHeapMb", round2(Runtime.getRuntime().maxMemory() / 1048576.0));
            kv(sb, "availableProcessors", Runtime.getRuntime().availableProcessors());
            kv(sb, "os", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
            kv(sb, "failure", failure == null ? "" : failure.replace('\n', ' ').replace('"', '\''));
            return sb.append("}\n").toString();
        }

        private static void kv(StringBuilder sb, String k, Object v) {
            sb.append("  \"").append(k).append("\": ");
            if (v instanceof Number || v instanceof Boolean) {
                sb.append(v);
            } else {
                sb.append('"').append(String.valueOf(v).replace("\\", "\\\\")).append('"');
            }
            sb.append(",\n");
        }
    }
}
