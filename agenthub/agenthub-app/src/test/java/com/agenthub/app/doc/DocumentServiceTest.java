package com.agenthub.app.doc;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 文档上传/下发用例。全部跑在 {@link InMemoryDocumentStorage} 上，<b>不需要任何中间件</b>。
 *
 * <h2>这批用例集中钉的是"归属"这一件事</h2>
 * 预签名 URL 一旦签发，应用就失去了对那次访问的控制权（见 {@link DocumentStorage} 类注释），
 * 所以越权在这里不会被任何运行时机制兜住 —— 它只会安静地成功。既然如此，
 * 唯一能拦住它的就是"签发之前的那几行 if"，而这几行必须被用例固定住，
 * 否则一次"顺手重构"就能把它删掉而所有其他测试仍然全绿。
 *
 * <h2>为什么用 {@link Clock} 而不是 {@code Thread.sleep}</h2>
 * 有效期是纯算术（{@code now + ttl}）。用真实时间验证就得等，而等 15 分钟的测试
 * 在 CI 里一定会被删掉或改成 {@code @Disabled} —— 于是它等于不存在。
 * 固定时钟让"签发时刻 + TTL = 过期时刻"这件事变成一条确定的等式。
 */
class DocumentServiceTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    private static final byte[] CONTENT = "季度经营分析.pdf 的假内容".getBytes(StandardCharsets.UTF_8);

    /** 固定时钟：2026-01-01T00:00:00Z。所有时间断言都以它为基准，可手算。 */
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Duration TTL = Duration.ofMinutes(15);

    private final InMemoryDocumentStorage storage = new InMemoryDocumentStorage();
    private final DocumentService service = new DocumentService(storage, TTL, Clock.fixed(NOW, ZoneOffset.UTC));

    // ── 上传 ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("上传：内容真的写进存储，key 里带租户与 docId，登记表记住归属")
    void uploadWritesObjectAndRegistersOwnership() {
        DocumentService.DocMeta meta = service.upload(TENANT_A, "chat-1", "季度分析.pdf", "application/pdf", CONTENT);

        assertEquals(32, meta.docId().length(), "docId 是去掉连字符的 UUID，32 位");
        assertEquals(TENANT_A, meta.tenantId());
        assertEquals("chat-1", meta.chatId());
        assertEquals("季度分析.pdf", meta.filename());
        assertEquals(CONTENT.length, meta.sizeBytes());
        assertEquals(NOW, meta.createdAt(), "创建时刻取自注入的时钟，而不是 Instant.now()");

        // key 是人能看懂的坐标：documents/<租户>/<会话>/<docId>/<文件名>
        assertTrue(meta.objectKey().startsWith("documents/" + TENANT_A + "/chat-1/" + meta.docId() + "/"),
                "实际 key=" + meta.objectKey());
        // 端口上没有 get()，所以断言"写进去了"只能靠替身的 peek —— 这正是替身存在的理由之一
        assertTrue(Arrays.equals(CONTENT, storage.peek(meta.objectKey())), "存储里的字节必须与上传的一致");
        assertEquals(1, storage.size());
    }

    @Test
    @DisplayName("上传：chatId 缺失时归一成空串而不是 null，且 key 用 _ 占位")
    void uploadWithoutChatIdNormalizesToEmptyString() {
        DocumentService.DocMeta meta = service.upload(TENANT_A, null, "a.txt", "text/plain", CONTENT);

        assertEquals("", meta.chatId(), "归一成空串，避免下游到处判 null");
        assertTrue(meta.objectKey().contains("/_/"), "租户级文档在 key 里用 _ 占位，实际=" + meta.objectKey());
    }

    @Test
    @DisplayName("上传：contentType 缺失时兜底成 application/octet-stream")
    void uploadFallsBackToOctetStream() {
        assertEquals("application/octet-stream",
                service.upload(TENANT_A, null, "a.bin", null, CONTENT).contentType());
        assertEquals("application/octet-stream",
                service.upload(TENANT_A, null, "a.bin", "  ", CONTENT).contentType());
    }

    @Test
    @DisplayName("上传：空内容与超过 10MB 都被拒，且不会往存储里写任何东西")
    void uploadRejectsEmptyAndOversized() {
        AgentException empty = assertThrows(AgentException.class,
                () -> service.upload(TENANT_A, null, "a.txt", "text/plain", new byte[0]));
        assertEquals(AgentErrorCode.PARAM_INVALID.getCode(), empty.getCode());

        byte[] tooBig = new byte[DocumentService.MAX_BYTES + 1];
        AgentException big = assertThrows(AgentException.class,
                () -> service.upload(TENANT_A, null, "a.txt", "text/plain", tooBig));
        assertEquals(AgentErrorCode.PARAM_INVALID.getCode(), big.getCode());
        assertTrue(big.getMessage().contains("10 MB"), "提示要写清上限，实际=" + big.getMessage());

        assertEquals(0, storage.size(), "校验失败必须先于写存储，否则会留下没人认领的孤儿对象");
        assertEquals(0, service.stats().uploads(), "失败的上传不计入 uploads");
    }

    @Test
    @DisplayName("上传：tenantId 为空直接拒（它只能来自服务端上下文）")
    void uploadRequiresTenant() {
        assertEquals(AgentErrorCode.PARAM_INVALID.getCode(),
                assertThrows(AgentException.class,
                        () -> service.upload("  ", null, "a.txt", "text/plain", CONTENT)).getCode());
    }

    // ── 归属：租户边界 ──────────────────────────────────────────────────────

    @Test
    @DisplayName("跨租户申请下载地址：拒绝，且异常里不含归属租户与文件名")
    void crossTenantPresignIsDeniedAndLeaksNothing() {
        String docId = service.upload(TENANT_A, "chat-1", "机密-薪酬表.xlsx",
                "application/vnd.ms-excel", CONTENT).docId();

        AgentException denied = assertThrows(AgentException.class,
                () -> service.presignDownload(TENANT_B, "chat-1", docId));

        assertEquals(AgentErrorCode.TENANT_MISMATCH.getCode(), denied.getCode());
        // 不泄漏 = 只回答"不属于你"，不回答"它是谁的、叫什么"。
        // 一旦消息里带上归属租户或文件名，这个端点就成了一个可以枚举别人文件的探针。
        assertFalse(denied.getMessage().contains(TENANT_A), "消息不得暴露归属租户：" + denied.getMessage());
        assertFalse(denied.getMessage().contains("薪酬"), "消息不得暴露文件名：" + denied.getMessage());

        assertEquals(1, service.stats().denied(), "被拒要有计数，它是「有人在试别人文档」的唯一信号");
        assertEquals(0, service.stats().presigns(), "被拒时绝不能走到签发那一步");
    }

    /**
     * 404 与 403 的取舍：这里选择"文档不存在 → 404、存在但属于别人 → 403"，
     * 因而<b>确实</b>泄漏了"这个 docId 存在"这一位信息。
     *
     * <p>为什么接受这个泄漏：docId 是 128 位随机串，枚举它在算力上不可行；
     * 而把两者都压成 404 的代价是前端无法区分"文件被删了"与"你走错空间了"，
     * 后者是真正需要提示用户去重新选择空间的情况。真要隐藏存在性，
     * 正确做法是换成<b>不可预测且带租户绑定的引用</b>（如签名后的短 token），
     * 而不是在错误码上做手脚 —— 那种"看起来不泄漏"的改法在时序与响应体上仍然会漏。
     */
    @Test
    @DisplayName("不存在的 docId：404 而不是 403，且不计入 denied")
    void missingDocumentIsNotFoundNotForbidden() {
        AgentException missing = assertThrows(AgentException.class,
                () -> service.presignDownload(TENANT_A, null, "deadbeefdeadbeefdeadbeefdeadbeef"));

        assertEquals(AgentErrorCode.RESOURCE_NOT_FOUND.getCode(), missing.getCode());
        assertEquals(0, service.stats().denied(), "猜错 docId 不算越权尝试");
        assertEquals(1, service.stats().missing());
    }

    // ── 归属：会话作用域（四种组合，见 DocumentService 类注释里的表）──────────

    @Test
    @DisplayName("跨会话：同租户、chat-1 的文档被 chat-2 申请 → 拒绝")
    void crossChatPresignIsDenied() {
        String docId = service.upload(TENANT_A, "chat-1", "a.txt", "text/plain", CONTENT).docId();

        AgentException denied = assertThrows(AgentException.class,
                () -> service.presignDownload(TENANT_A, "chat-2", docId));

        assertEquals(AgentErrorCode.TENANT_MISMATCH.getCode(), denied.getCode());
        assertTrue(denied.getMessage().contains("会话"), "同租户跨会话要能看出是作用域问题：" + denied.getMessage());
        assertEquals(1, service.stats().denied());
    }

    @Test
    @DisplayName("跨会话：带空白的 chatId 视同没带，不能靠 '  ' 绕过")
    void blankChatIdIsTreatedAsAbsent() {
        String docId = service.upload(TENANT_A, "chat-1", "a.txt", "text/plain", CONTENT).docId();

        // 空白串归一成空串 = "这一侧不限定作用域"，于是放行 —— 这是刻意的，
        // 与"用空白串绕过会话隔离"不同：绕过的前提是它能冒充 chat-2，而它冒充不了任何东西。
        assertNotNull(service.presignDownload(TENANT_A, "   ", docId).url());
    }

    @Test
    @DisplayName("租户级文档在任何会话里都能签发（控制器注释承诺的语义）")
    void tenantLevelDocumentIsReadableFromAnyChat() {
        String docId = service.upload(TENANT_A, null, "公共制度.pdf", "application/pdf", CONTENT).docId();

        // ⚠️ 这一格曾经是错的：早期实现只在"请求带了 chatId"时才比对，
        // 于是 归属=空 且 请求=chat-1 被判成越权，表现为"租户级文档在会话里打不开"。
        // 权限判定必须两个方向都成立，不能只在"请求侧非空"时校验。
        assertNotNull(service.presignDownload(TENANT_A, "chat-1", docId).url());
        assertNotNull(service.presignDownload(TENANT_A, "chat-2", docId).url());
        assertNotNull(service.presignDownload(TENANT_A, null, docId).url());
        assertEquals(0, service.stats().denied());
    }

    @Test
    @DisplayName("会话内文档允许被租户级访问（同租户内升到租户作用域）")
    void chatScopedDocumentIsReadableAtTenantLevel() {
        String docId = service.upload(TENANT_A, "chat-1", "a.txt", "text/plain", CONTENT).docId();

        assertNotNull(service.presignDownload(TENANT_A, null, docId).url(),
                "同租户的租户级访问是更宽的作用域，不是越权");
        assertEquals(0, service.stats().denied());
    }

    // ── 签发结果 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("签发结果：过期时刻 = 注入时钟 + TTL，且明确告知这是不可下载的替身")
    void downloadCarriesExpiryAndHonestExternalFlag() {
        String docId = service.upload(TENANT_A, "chat-1", "a.txt", "text/plain", CONTENT).docId();

        DocumentService.Download dl = service.presignDownload(TENANT_A, "chat-1", docId);

        assertEquals(NOW.plus(TTL), dl.expiresAt(), "过期时刻必须是服务端算出来的，不能让前端猜");
        assertFalse(dl.external(), "进程内替身必须自报 false");
        assertTrue(dl.url().startsWith("memory://"),
                "替身返回一眼可辨且不可下载的地址，而不是伪造一个能下载的 URL：" + dl.url());
        assertTrue(dl.url().contains("ttl=" + TTL.toSeconds()), "TTL 要出现在地址里，便于联调时核对");
        assertEquals("a.txt", dl.filename());
        assertEquals(CONTENT.length, dl.sizeBytes());
    }

    @Test
    @DisplayName("TTL 必须在构造期就为正，零/负/null 一律拒绝")
    void ttlMustBePositiveAtConstruction() {
        assertThrows(IllegalArgumentException.class,
                () -> new DocumentService(storage, Duration.ZERO, Clock.systemUTC()));
        assertThrows(IllegalArgumentException.class,
                () -> new DocumentService(storage, Duration.ofSeconds(-1), Clock.systemUTC()));
        assertThrows(IllegalArgumentException.class,
                () -> new DocumentService(storage, null, Clock.systemUTC()));
        assertThrows(IllegalArgumentException.class,
                () -> new DocumentService(null, TTL, Clock.systemUTC()));
    }

    // ── 文件名清洗 ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("文件名清洗：去掉路径逃逸、控制字符、Windows 保留字符，并截断到 120")
    void filenameIsSanitizedForObjectKey() {
        // ../ 逃逸：客户端把整条路径塞进 filename 是老习惯，不清洗会让 key 跑到别的前缀下
        assertEquals("passwd", name("../../etc/passwd"));
        assertEquals("passwd", name("C:\\Windows\\system32\\passwd"));
        assertEquals("ab.txt", name("a\u0000b.txt"), "控制字符直接删掉");
        assertEquals("报告_2026.pdf", name("报告:2026.pdf"), "保留字符换成下划线");
        assertEquals("file", name(".."), "清洗后为空/纯点必须兜底");
        assertEquals("file", name("   "));
        assertEquals("file", name(null));

        String longName = "很长的名字".repeat(40) + ".pdf";   // 240 字符
        assertEquals(120, name(longName).length(), "截断到 120，避免 key 超长被存储拒绝");
    }

    /** 走一次真实上传，取回被清洗后的文件名 —— 不去反射私有方法，测的是公开行为。 */
    private String name(String filename) {
        return service.upload(TENANT_A, null, filename, "text/plain", CONTENT).filename();
    }

    // ── 查询与观测 ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("元数据查询同样受租户约束：别人的 docId 查出来是 empty 而不是异常")
    void findIsTenantScoped() {
        String docId = service.upload(TENANT_A, null, "a.txt", "text/plain", CONTENT).docId();

        assertTrue(service.find(TENANT_A, docId).isPresent());
        assertTrue(service.find(TENANT_B, docId).isEmpty(), "查不到与不属于你，对外都是「没有」");
    }

    @Test
    @DisplayName("stats 四项分别计数：上传 / 签发 / 被拒 / 不存在")
    void statsCountEachOutcomeSeparately() {
        String ok = service.upload(TENANT_A, null, "a.txt", "text/plain", CONTENT).docId();
        service.upload(TENANT_A, null, "b.txt", "text/plain", CONTENT);
        service.presignDownload(TENANT_A, null, ok);
        assertThrows(AgentException.class, () -> service.presignDownload(TENANT_B, null, ok));
        assertThrows(AgentException.class, () -> service.presignDownload(TENANT_A, null, "nope"));

        DocumentService.Stats stats = service.stats();
        assertEquals(2, stats.uploads());
        assertEquals(1, stats.presigns());
        assertEquals(1, stats.denied(), "denied>0 是「有人在试别人文档」的唯一信号，必须能被监控看到");
        assertEquals(1, stats.missing());
        assertEquals(2, stats.tracked());
        assertTrue(stats.storage().contains("替身"), "自检要能看出当前挂的是真 MinIO 还是替身：" + stats.storage());
    }
}
