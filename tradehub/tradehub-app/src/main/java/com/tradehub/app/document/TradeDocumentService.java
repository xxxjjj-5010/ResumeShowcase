package com.tradehub.app.document;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradehub.app.config.ObjectStorageProperties;
import com.tradehub.common.exception.TradeErrorCode;
import com.tradehub.domain.ledger.ReconciliationReport;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.order.OrderRepository;
import com.tradehub.domain.storage.ObjectKeys;
import com.tradehub.domain.storage.ObjectStorage;
import com.tradehub.domain.storage.StoredObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 三类文件类内容的编排：<b>电子发票 / 售后凭证 / 对账文件</b>（#25-8）。
 *
 * <h2>为什么这三件事在同一个类里</h2>
 * 它们的业务含义不同，但对存储的诉求完全一样：<b>把一段字节放进去，拿回一个有期限的链接</b>。
 * 拆成三个类会得到三份一模一样的"校验订单 → 拼键 → put → 签 URL"代码 ——
 * 而真正不同的只有"键怎么拼"（已在 {@link ObjectKeys} 收口）和"内容从哪来"。
 *
 * <h2>受控下发：为什么每个读链接都要先过订单这一关</h2>
 * 预签名 URL 一旦签出就是<b>无状态</b>的：任何拿到它的人都能下载，服务端再也拦不住。
 * 所以"这个人该不该拿"必须在<b>签发之前</b>回答。本工程没有多租户鉴权（那是 AgentHub 的活），
 * 但"订单必须存在"这条闸门仍然要过 —— 它拦的是最朴素的越界：
 * 拿一个不存在的订单号来把桶当对象存储 API 用（"我可以让服务端替我签任意路径"）。
 *
 * <h2>命令与查询分开</h2>
 * <ul>
 *   <li>{@link #issueInvoice} 是<b>命令</b>：它会真的生成并写入一份发票；</li>
 *   <li>{@link #presignedInvoiceUrl} 是<b>查询</b>：只签链接，不生成任何东西。
 *       发票还没开时它返回"文件不存在"，而不是顺手替用户开一张 ——
 *       把一次"取链接"变成一次"产生法律凭证"，是这两种操作最不该混淆的地方。</li>
 * </ul>
 */
public class TradeDocumentService {

    private static final Logger log = LoggerFactory.getLogger(TradeDocumentService.class);

    /**
     * 售后凭证允许的内容类型（白名单）。
     *
     * <p>白名单而不是黑名单：可执行 / 可嵌入脚本的类型枚举不完（html、svg、js…），
     * 而这些内容会被别的用户下载下来打开，一个 {@code text/html} 的"凭证"
     * 就是一个存储型 XSS 的载荷。
     */
    private static final Set<String> ALLOWED_EVIDENCE_TYPES = Set.of(
            "image/png", "image/jpeg", "image/webp", "image/gif", "application/pdf");

    /** 售后凭证的字节上限（5 MiB）。超过它拒绝，而不是截断（截断的图片是一个打不开的图片）。 */
    public static final int MAX_EVIDENCE_BYTES = 5 * 1024 * 1024;

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HHmmss");

    private final OrderRepository orderRepository;
    private final ObjectStorage storage;
    private final ObjectMapper objectMapper;
    private final ObjectStorageProperties properties;
    private final Clock clock;

    /** 同一秒内多次调用时的序号，避免对账归档 / 凭证号互相覆盖。 */
    private final AtomicLong sequence = new AtomicLong();

    public TradeDocumentService(OrderRepository orderRepository,
                               ObjectStorage storage,
                               ObjectMapper objectMapper,
                               ObjectStorageProperties properties,
                               Clock clock) {
        this.orderRepository = orderRepository;
        this.storage = storage;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    // ------------------------------------------------------------------
    // 电子发票
    // ------------------------------------------------------------------

    /**
     * 生成（或覆盖）一张电子发票并存起来，返回下载链接。
     *
     * <p>覆盖语义是刻意的：一个订单一个键，重开一次就是把同一份文档刷新一遍
     * （见 {@link ObjectKeys#invoice}）。所以这个方法天然幂等 ——
     * 同一天对同一个订单调两次，桶里仍然只有一个对象。
     */
    public DocumentResult issueInvoice(String orderId) {
        Optional<OrderRecord> found = orderRepository.find(orderId);
        if (found.isEmpty()) {
            return DocumentResult.fail(TradeErrorCode.ORDER_NOT_FOUND, "orderId=" + orderId);
        }
        OrderRecord order = found.get();
        byte[] json = serialize(invoiceDocument(order));
        String key = ObjectKeys.invoice(order.orderId());
        StoredObject stored = storage.put(key, json, "application/json");
        log.info("电子发票已生成：orderId={} key={} size={}B", orderId, key, stored.size());
        return DocumentResult.ok(toDocument(stored));
    }

    /** 只签发票的下载链接；发票尚未生成时返回"文件不存在"，不顺手补开一张。 */
    public DocumentResult presignedInvoiceUrl(String orderId) {
        DocumentResult gate = requireOrder(orderId);
        if (gate != null) {
            return gate;
        }
        String key = ObjectKeys.invoice(orderId);
        Optional<StoredObject> meta = storage.stat(key);
        if (meta.isEmpty()) {
            return DocumentResult.fail(TradeErrorCode.DOCUMENT_NOT_FOUND,
                    "该订单尚未开票：key=" + key);
        }
        return DocumentResult.ok(toDocument(meta.get()));
    }

    /**
     * 发票的正文。
     *
     * <p>发票号由订单号派生（{@code INV-<订单号>}）而不是另起一套序列：
     * 一个订单对应一张发票，那么"发票号"就该是订单号的函数 ——
     * 独立序列会引入"同一订单开了两次票、拿到两个发票号"这个谁也无法裁决的状态。
     */
    private Map<String, Object> invoiceDocument(OrderRecord order) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("documentType", "ELECTRONIC_INVOICE");
        doc.put("invoiceNo", "INV-" + order.orderId());
        doc.put("orderId", order.orderId());
        doc.put("userId", order.userId());
        doc.put("skuId", order.skuId());
        doc.put("quantity", order.quantity());
        doc.put("amountCents", order.amountCents());
        doc.put("currency", "CNY");
        doc.put("orderStatus", order.status().name());
        doc.put("orderCreatedAt", order.createdAt().toString());
        doc.put("issuedAt", Instant.now(clock).toString());
        return doc;
    }

    // ------------------------------------------------------------------
    // 售后凭证
    // ------------------------------------------------------------------

    /** 生成一个新的凭证号。<b>由服务端生成</b>：让调用方决定文件名等于把键的所有权交出去。 */
    public String nextEvidenceId() {
        var zoned = Instant.now(clock).atZone(clock.getZone());
        return "ev-" + DATE.format(zoned) + "T" + TIME.format(zoned) + "-" + sequence.incrementAndGet();
    }

    /**
     * 上传一份售后凭证。
     *
     * <p>校验顺序刻意是"订单 → 内容 → 类型"：前两条失败时返回的业务码不同，
     * 而"订单不存在"是调用方最可能犯的错，先答它。
     */
    public DocumentResult uploadAfterSalesEvidence(String orderId, String evidenceId,
                                                  byte[] content, String contentType) {
        DocumentResult gate = requireOrder(orderId);
        if (gate != null) {
            return gate;
        }
        if (content == null || content.length == 0) {
            return DocumentResult.fail(TradeErrorCode.DOCUMENT_INVALID, "内容为空");
        }
        if (content.length > MAX_EVIDENCE_BYTES) {
            return DocumentResult.fail(TradeErrorCode.DOCUMENT_INVALID,
                    "超过上限 " + MAX_EVIDENCE_BYTES + "B，实际 " + content.length + "B");
        }
        if (contentType == null || !ALLOWED_EVIDENCE_TYPES.contains(contentType.toLowerCase())) {
            return DocumentResult.fail(TradeErrorCode.DOCUMENT_INVALID,
                    "不允许的内容类型 " + contentType + "（允许：" + ALLOWED_EVIDENCE_TYPES + "）");
        }
        String id = (evidenceId == null || evidenceId.isBlank()) ? nextEvidenceId() : evidenceId;
        String key = ObjectKeys.afterSalesEvidence(orderId, id);
        StoredObject stored = storage.put(key, content, contentType.toLowerCase());
        log.info("售后凭证已上传：orderId={} evidenceId={} key={} size={}B type={}",
                orderId, id, key, stored.size(), contentType);
        return DocumentResult.ok(toDocument(stored));
    }

    /** 只签售后凭证的下载链接（受控下发）。 */
    public DocumentResult presignedEvidenceUrl(String orderId, String evidenceId) {
        DocumentResult gate = requireOrder(orderId);
        if (gate != null) {
            return gate;
        }
        String key = ObjectKeys.afterSalesEvidence(orderId, evidenceId);
        Optional<StoredObject> meta = storage.stat(key);
        if (meta.isEmpty()) {
            return DocumentResult.fail(TradeErrorCode.DOCUMENT_NOT_FOUND, "凭证不存在：key=" + key);
        }
        return DocumentResult.ok(toDocument(meta.get()));
    }

    // ------------------------------------------------------------------
    // 对账文件
    // ------------------------------------------------------------------

    /**
     * 把一份对账报告归档成对象。
     *
     * <p>归档的是<b>报告本身</b>（六本账的比对结论），而不是把六本账倒出来 ——
     * 后者会把对象存储变成一个数据出口，而它要回答的问题只是
     * "这一轮对账看到了什么、当时怎么判的"。
     */
    public DocumentResult archiveReconciliation(ReconciliationReport report) {
        byte[] json = serialize(report);
        var zoned = Instant.now(clock).atZone(clock.getZone());
        String date = DATE.format(zoned);
        String runId = "r" + TIME.format(zoned) + "-" + sequence.incrementAndGet();
        String key = ObjectKeys.reconciliationReport(date, runId);
        StoredObject stored = storage.put(key, json, "application/json");
        log.info("对账文件已归档：key={} size={}B（checkedItems={} 差异={}）",
                key, stored.size(), report.checkedItems(), report.discrepancyCount());
        return DocumentResult.ok(toDocument(stored));
    }

    // ------------------------------------------------------------------

    /** 订单存在性闸门；通过时返回 {@code null}，不通过时返回应当直接回给调用方的结论。 */
    private DocumentResult requireOrder(String orderId) {
        if (orderId == null || orderId.isBlank()) {
            return DocumentResult.fail(TradeErrorCode.PARAM_INVALID, "orderId 不能为空");
        }
        if (orderRepository.find(orderId).isEmpty()) {
            return DocumentResult.fail(TradeErrorCode.ORDER_NOT_FOUND, "orderId=" + orderId);
        }
        return null;
    }

    /** 把存储侧的白描补上"下载链接 + 到期时刻"—— 这是业务层才有的信息（存储层不知道我们要签多久）。 */
    private StoredDocument toDocument(StoredObject stored) {
        var ttl = properties.presignTtlOrDefault();
        String url = storage.presignedGetUrl(stored.key(), ttl);
        return new StoredDocument(stored.key(), url, stored.size(), stored.contentType(),
                Instant.now(clock).plus(ttl));
    }

    private byte[] serialize(Object value) {
        try {
            return objectMapper.writeValueAsBytes(value);
        } catch (JsonProcessingException e) {
            // 序列化自己构造的对象失败 = 代码问题，不是运行时故障。不做兜底（兜底会掩盖它）。
            throw new IllegalStateException("文档序列化失败：" + e.getOriginalMessage(), e);
        }
    }

    /**
     * 一份文件的落点与取用方式。
     *
     * @param key         对象键（含业务前缀，可据此在桶里定位）
     * @param url         预签名下载链接（有时效；替身装配下是 {@code memory://} 占位串）
     * @param size        字节数
     * @param contentType MIME 类型
     * @param expiresAt   该链接的到期时刻（<b>报给用户的必须是这个</b>，而不是"15 分钟"）
     */
    public record StoredDocument(String key, String url, long size, String contentType, Instant expiresAt) {
    }

    /**
     * 编排结果。
     *
     * <p>与 {@code PlaceOrderResult} 同一条纪律：失败带着<b>结构化的</b>原因
     * （错误码 + 细节）返回，而不是抛异常再让人从 message 里解析回来。
     *
     * @param ok       是否成功；{@code false} 时 {@code document} 为空、{@code errorCode} 非空
     * @param document 成功时的文件描述
     * @param errorCode 失败时的业务错误码
     * @param detail   失败时给研发看的细节
     */
    public record DocumentResult(boolean ok, StoredDocument document,
                                 TradeErrorCode errorCode, String detail) {

        public static DocumentResult ok(StoredDocument document) {
            return new DocumentResult(true, document, null, null);
        }

        public static DocumentResult fail(TradeErrorCode errorCode, String detail) {
            return new DocumentResult(false, null, errorCode, detail);
        }
    }
}
