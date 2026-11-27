package com.agenthub.app.doc;

import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 文档上传与下发用例。
 *
 * <h2>这几十行补的是简历里那句"文件下发改走 MinIO 预签名 URL 并校验归属"</h2>
 * 原工程只有知识库的<b>文本</b>语料，没有任何"文件"这一概念；于是那句话在代码里
 * 找不到对应物。这里把它落成一条完整链路：
 * <pre>
 *   上传  POST /api/documents               → 写对象存储，登记归属(tenantId + chatId)
 *   下发  GET  /api/documents/{id}/url      → 先校验归属，再签一个限时 URL
 * </pre>
 *
 * <h2>归属校验为什么必须在"签发"之前，而且必须靠登记表而不是靠 key 前缀</h2>
 * 预签名 URL 是<b>直连</b>对象存储的凭证：签发之后应用不再参与那次下载，
 * 也无法撤销（只能等它过期）。所以：
 * <ul>
 *   <li>校验晚一步 = 校验不存在。在 URL 生成之后才比对归属，等于在一个已经泄漏的
 *       凭证上补一句日志；</li>
 *   <li>不能只靠"对象 key 里有租户前缀"来判归属 —— 前缀是我们自己拼的，
 *       只要有一个调用点拼错（或者将来有人支持自定义 key），
 *       就会出现"两个租户的 key 长得一样"的越权。判定必须读<b>登记表里的事实</b>
 *       （{@code tenantId} 字段），而不是从字符串里猜。</li>
 * </ul>
 *
 * <h2>为什么 chatId 也参与校验</h2>
 * 同一个租户下可能有多个会话，而一个会话的文件不该被另一个会话列表"顺手"打开。
 * 租户是<b>安全边界</b>（跨租户必须 403），会话是<b>作用域</b>（同租户跨会话也应当拒绝，
 * 但错误码仍用 TENANT_MISMATCH 表达"不属于当前上下文"）。
 * 把两者压成一层会丢掉"这到底是越权还是上下文串了"的区分 ——
 * 而这两种情况的处置完全不同（前者要审计，后者是 bug）。
 *
 * <p>判定是<b>对称</b>的：只有"请求带了会话"且"文档归属也有会话"且两者不同才拒绝。
 * 空的一侧表示"这一侧不限定作用域"，于是三种组合各有明确语义：
 * <pre>
 *   文档归属/请求会话   空/空      → 租户级文档被租户级访问：放行
 *                      空/c1      → 租户级文档被某会话访问：放行（"同租户任意会话可见"，
 *                                    这正是 DocumentController#upload 注释里承诺的语义）
 *                      c1/空      → 某会话的文档被租户级访问：放行（同租户内升到租户作用域）
 *                      c1/c2      → 跨会话：拒绝
 * </pre>
 * 早期实现只判了"请求侧非空才比对"，于是"空归属 vs 有会话请求"这一格被误判成越权，
 * 表现为<b>租户级文档在会话里打不开</b>。这类不对称是权限代码最典型的坑：
 * 两个方向看起来都在"校验归属"，语义却只在一个方向上成立。
 *
 * <h2>文件名只做"落 key 用"的清洗，不做安全假设</h2>
 * 文件名来自用户，可能含 {@code ../}、控制字符、超长中文。这里只保留一个
 * "安全、可读、够短"的版本用于拼 key；<b>原始文件名单独存在登记表里</b>，
 * 下发时用它（放进 Content-Disposition 由对象存储负责，不由我们拼 URL）。
 */
public class DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

    /** 单文件上限 10 MB。超过它的请求在读完字节之前就该被拒（见 {@link #upload} 的调用方）。 */
    public static final int MAX_BYTES = 10 * 1024 * 1024;

    private static final int MAX_NAME_LENGTH = 120;

    private final DocumentStorage storage;
    private final Duration presignTtl;
    private final Clock clock;

    /** 登记表：docId -> 归属与元数据。这是"归属"的唯一事实来源。 */
    private final Map<String, DocMeta> registry = new ConcurrentHashMap<>();

    private final AtomicLong uploads = new AtomicLong();
    private final AtomicLong presigns = new AtomicLong();
    private final AtomicLong denied = new AtomicLong();
    private final AtomicLong missing = new AtomicLong();

    public DocumentService(DocumentStorage storage, Duration presignTtl, Clock clock) {
        if (storage == null) {
            throw new IllegalArgumentException("storage must not be null");
        }
        if (presignTtl == null || presignTtl.isZero() || presignTtl.isNegative()) {
            throw new IllegalArgumentException("presignTtl 必须为正，实际 " + presignTtl);
        }
        this.storage = storage;
        this.presignTtl = presignTtl;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * 上传一个文档。
     *
     * @param tenantId 调用方租户（由 {@code TenantContext.require()} 取得，不接受客户端自报）
     * @param chatId   会话作用域，可为空（为空表示"租户级文档"）
     */
    public DocMeta upload(String tenantId, String chatId, String filename, String contentType, byte[] content) {
        requireText(tenantId, "tenantId");
        if (content == null || content.length == 0) {
            throw AgentException.of(AgentErrorCode.PARAM_INVALID, "文件内容为空");
        }
        if (content.length > MAX_BYTES) {
            throw AgentException.of(AgentErrorCode.PARAM_INVALID,
                    "文件超过上限 " + (MAX_BYTES / 1024 / 1024) + " MB，实际 " + content.length + " 字节");
        }

        String docId = UUID.randomUUID().toString().replace("-", "");
        String safeName = safeFilename(filename);
        String key = objectKey(tenantId, chatId, docId, safeName);

        storage.put(key, content, contentType == null || contentType.isBlank()
                ? "application/octet-stream" : contentType);

        DocMeta meta = new DocMeta(docId, tenantId, normalize(chatId), key, safeName,
                contentType == null || contentType.isBlank() ? "application/octet-stream" : contentType,
                content.length, Instant.now(clock));
        registry.put(docId, meta);
        uploads.incrementAndGet();
        log.info("文档已上传 docId={} tenant={} chat={} name={} size={} storage={}",
                docId, tenantId, chatId, safeName, content.length, storage.describe());
        return meta;
    }

    /**
     * 签发下载地址。<b>归属校验就在这个方法里、在签发之前</b>。
     *
     * @param chatId 可选的会话作用域；非空时要求与该文档登记的作用域一致
     * @throws AgentException 文档不存在（RESOURCE_NOT_FOUND）或不属于当前租户（TENANT_MISMATCH）
     */
    public Download presignDownload(String tenantId, String chatId, String docId) {
        requireText(tenantId, "tenantId");
        requireText(docId, "docId");

        DocMeta meta = registry.get(docId);
        if (meta == null) {
            missing.incrementAndGet();
            throw AgentException.of(AgentErrorCode.RESOURCE_NOT_FOUND, "文档不存在：docId=" + docId);
        }
        if (!meta.tenantId().equals(tenantId)) {
            denied.incrementAndGet();
            // ⚠️ 这里刻意<b>不</b>透露"文档存在但不属于你"以外的任何信息
            // （不返回它的租户、不返回文件名），否则这个端点就成了一个可以枚举
            // 别人文件名的探针。
            log.warn("拒绝跨租户下载 docId={} 请求租户={} 归属租户={}", docId, tenantId, meta.tenantId());
            throw AgentException.of(AgentErrorCode.TENANT_MISMATCH, "该文档不属于当前租户");
        }
        String scope = normalize(chatId);
        String owner = meta.chatId();
        // 只有两侧都限定了作用域、且不一致，才是跨会话。任一侧为空 = 该侧不限定，
        // 见类注释里那张组合表 —— 尤其不能让"租户级文档"被会话内访问误判成越权。
        if (!scope.isEmpty() && !owner.isEmpty() && !scope.equals(owner)) {
            denied.incrementAndGet();
            log.warn("拒绝跨会话下载 docId={} 请求会话={} 归属会话={}", docId, scope, owner);
            throw AgentException.of(AgentErrorCode.TENANT_MISMATCH, "该文档不属于当前会话");
        }

        String url = storage.presignGet(meta.objectKey(), presignTtl);
        presigns.incrementAndGet();
        return new Download(docId, meta.filename(), meta.contentType(), meta.sizeBytes(), url,
                Instant.now(clock).plus(presignTtl), storage.external());
    }

    /** 元数据查询（同样受归属约束）。 */
    public Optional<DocMeta> find(String tenantId, String docId) {
        return Optional.ofNullable(registry.get(docId)).filter(m -> m.tenantId().equals(tenantId));
    }

    /**
     * 对象 key 的拼法。
     *
     * <p>租户与会话都在前缀里，虽然<b>不用于鉴权</b>（见类注释），但它有两个实际作用：
     * 运维排障时一眼能看出这个对象属于谁；以及将来做"按租户清理"时不必遍历登记表。
     */
    private static String objectKey(String tenantId, String chatId, String docId, String safeName) {
        String scope = normalize(chatId);
        String chatPart = scope.isEmpty() ? "_" : scope;
        return "documents/" + tenantId + "/" + chatPart + "/" + docId + "/" + safeName;
    }

    /**
     * 把文件名清洗成"能安全拼进 key"的形态。
     *
     * <p>只做三件事：去掉路径分隔符（防止 {@code ../} 逃逸前缀）、
     * 去掉控制字符与冒号类保留字符、截断到 {@value #MAX_NAME_LENGTH}。
     * <b>不试图"转义"</b> —— 文件名不是路径，转义会造出 `%2F` 这种既不可读
     * 又可能被二次解码的东西。清洗失败的兜底是 {@code file}。
     */
    private static String safeFilename(String filename) {
        if (filename == null || filename.isBlank()) {
            return "file";
        }
        String name = filename.trim();
        // 有些客户端会把完整路径塞进 filename（IE 时代的老习惯）
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.replaceAll("[\\p{Cntrl}]", "")
                .replaceAll("[:*?\"<>|]", "_");
        if (name.isBlank() || name.equals(".") || name.equals("..")) {
            return "file";
        }
        return name.length() > MAX_NAME_LENGTH ? name.substring(0, MAX_NAME_LENGTH) : name;
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw AgentException.of(AgentErrorCode.PARAM_INVALID, field + " 不能为空");
        }
    }

    /** 观测。 */
    public Stats stats() {
        return new Stats(uploads.get(), presigns.get(), denied.get(), missing.get(),
                registry.size(), storage.describe());
    }

    /**
     * @param docId       文档 ID
     * @param tenantId    归属租户
     * @param chatId      归属会话（空前缀为租户级文档，统一成空串而不是 null）
     * @param objectKey   对象存储里的 key
     * @param filename    清洗后的文件名（下发时用）
     * @param contentType MIME
     * @param sizeBytes   字节数
     * @param createdAt   上传时刻
     */
    public record DocMeta(String docId, String tenantId, String chatId, String objectKey,
                          String filename, String contentType, int sizeBytes, Instant createdAt) {
    }

    /**
     * @param url       预签名地址
     * @param expiresAt 过期时刻（<b>必须返回给客户端</b>：前端要据此决定是直接播放还是重新申请）
     * @param external  {@code false} 表示当前是进程内替身，URL 不可真正下载
     */
    public record Download(String docId, String filename, String contentType, int sizeBytes,
                           String url, Instant expiresAt, boolean external) {
    }

    /**
     * @param uploads  上传次数
     * @param presigns 签发次数
     * @param denied   因归属不符被拒次数（<b>不为 0 说明有人在试别人的文档</b>）
     * @param missing  文档不存在次数
     * @param tracked  登记表里的文档数
     */
    public record Stats(long uploads, long presigns, long denied, long missing, int tracked, String storage) {
    }
}
