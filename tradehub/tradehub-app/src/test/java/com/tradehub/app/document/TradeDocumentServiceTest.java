package com.tradehub.app.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.tradehub.app.config.ObjectStorageProperties;
import com.tradehub.app.storage.InMemoryOrderRepository;
import com.tradehub.app.storage.object.InMemoryObjectStorage;
import com.tradehub.common.exception.TradeErrorCode;
import com.tradehub.domain.ledger.ReconciliationReport;
import com.tradehub.domain.order.OrderRecord;
import com.tradehub.domain.storage.ObjectKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 文件类内容编排的测试（<b>不需要 MinIO</b>）。
 *
 * <h2>这一层要证什么</h2>
 * 真实现（{@code MinioObjectStorage}）已经由 {@code InMemoryObjectStorageTest} 钉住了
 * "存储语义"，所以这里只证<b>编排规则</b>：
 * <ul>
 *   <li><b>受控下发的闸门</b>：订单不存在时不签发任何链接（否则服务端就成了一个
 *       "你给键、我签名"的开放签名服务）；</li>
 *   <li><b>命令与查询分开</b>：取链接（GET 语义）不会顺手产生一张发票；</li>
 *   <li><b>三类校验</b>：空内容 / 超限 / 类型不允许，各回各的错，不能并成一个；</li>
 *   <li><b>键落对地方</b>：三类内容分别落在三个业务前缀下（排障时靠前缀找东西）。</li>
 * </ul>
 * 用内存替身 + 固定时钟，所以每条断言都是纯逻辑，跑起来是毫秒级。
 */
class TradeDocumentServiceTest {

    private static final Instant NOW = Instant.parse("2026-09-29T07:30:00Z");
    private static final String ORDER_ID = "ORD-1";

    private InMemoryOrderRepository orders;
    private InMemoryObjectStorage storage;
    private TradeDocumentService service;
    private ObjectMapper mapper;

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(NOW, ZoneId.of("Asia/Shanghai"));
        orders = new InMemoryOrderRepository();
        storage = new InMemoryObjectStorage(clock);
        mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        ObjectStorageProperties properties = new ObjectStorageProperties(
                true, "http://127.0.0.1:9000", "access", "secret", "hub-tradehub", Duration.ofMinutes(15));
        service = new TradeDocumentService(orders, storage, mapper, properties, clock);
    }

    private void givenOrder() {
        orders.insert(OrderRecord.created(ORDER_ID, "U0001", "SKU-IPHONE-15", 1, 9900L, NOW));
    }

    @Nested
    @DisplayName("电子发票")
    class Invoice {

        @Test
        @DisplayName("订单不存在时拒绝开票 —— 受控下发的闸门在签发之前")
        void rejectsUnknownOrder() {
            TradeDocumentService.DocumentResult result = service.issueInvoice("ORD-NOPE");

            assertThat(result.ok()).isFalse();
            assertThat(result.errorCode()).isEqualTo(TradeErrorCode.ORDER_NOT_FOUND);
            assertThat(storage.stats().objects()).isZero();
        }

        @Test
        void storesDocumentUnderInvoicePrefix() {
            givenOrder();
            TradeDocumentService.DocumentResult result = service.issueInvoice(ORDER_ID);

            assertThat(result.ok()).isTrue();
            assertThat(result.document().key()).isEqualTo(ObjectKeys.invoice(ORDER_ID));
            assertThat(result.document().url()).isNotBlank();
            assertThat(result.document().expiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));
            assertThat(storage.exists(ObjectKeys.invoice(ORDER_ID))).isTrue();
        }

        @Test
        @DisplayName("发票正文可被解析回 JSON，且含订单关键字段")
        void documentBodyIsReadableJson() throws Exception {
            givenOrder();
            service.issueInvoice(ORDER_ID);

            String json = new String(storage.get(ObjectKeys.invoice(ORDER_ID)).orElseThrow(),
                    StandardCharsets.UTF_8);
            JsonNode node = mapper.readTree(json);
            assertThat(node.get("documentType").asText()).isEqualTo("ELECTRONIC_INVOICE");
            assertThat(node.get("invoiceNo").asText()).isEqualTo("INV-" + ORDER_ID);
            assertThat(node.get("orderId").asText()).isEqualTo(ORDER_ID);
            assertThat(node.get("amountCents").asLong()).isEqualTo(9900L);
            assertThat(node.get("currency").asText()).isEqualTo("CNY");
        }

        @Test
        @DisplayName("同一订单重开票是覆盖，不是堆出第二份对象")
        void reissueOverwrites() {
            givenOrder();
            service.issueInvoice(ORDER_ID);
            service.issueInvoice(ORDER_ID);

            assertThat(storage.stats().objects()).isEqualTo(1);
        }

        @Test
        @DisplayName("取链接（查询）不会顺手开票：还没开过就报「文件不存在」")
        void urlBeforeIssueIsNotFound() {
            givenOrder();
            TradeDocumentService.DocumentResult result = service.presignedInvoiceUrl(ORDER_ID);

            assertThat(result.ok()).isFalse();
            assertThat(result.errorCode()).isEqualTo(TradeErrorCode.DOCUMENT_NOT_FOUND);
            assertThat(storage.stats().objects()).isZero();   // 没有产生任何对象
        }

        @Test
        void urlAfterIssueIsSigned() {
            givenOrder();
            service.issueInvoice(ORDER_ID);
            TradeDocumentService.DocumentResult result = service.presignedInvoiceUrl(ORDER_ID);

            assertThat(result.ok()).isTrue();
            assertThat(result.document().url()).isNotBlank();
        }
    }

    @Nested
    @DisplayName("售后凭证")
    class Evidence {

        @Test
        void storesEvidenceAndGeneratesIdWhenAbsent() {
            givenOrder();
            TradeDocumentService.DocumentResult result = service.uploadAfterSalesEvidence(
                    ORDER_ID, null, bytes("PNGDATA"), "image/png");

            assertThat(result.ok()).isTrue();
            assertThat(result.document().key()).startsWith(ObjectKeys.PREFIX_AFTER_SALES + "/" + ORDER_ID + "/");
            assertThat(storage.stats().objects()).isEqualTo(1);
        }

        @Test
        @DisplayName("调用方给了凭证号就用它（重传覆盖同一份，而不是每次留一份）")
        void honoursProvidedEvidenceId() {
            givenOrder();
            service.uploadAfterSalesEvidence(ORDER_ID, "ev-1", bytes("A"), "image/png");
            service.uploadAfterSalesEvidence(ORDER_ID, "ev-1", bytes("BB"), "image/png");

            assertThat(storage.stats().objects()).isEqualTo(1);
            assertThat(storage.stat(ObjectKeys.afterSalesEvidence(ORDER_ID, "ev-1")).orElseThrow().size())
                    .isEqualTo(2);
        }

        @Test
        @DisplayName("三类校验各回各的错，不并成一个「参数错误」")
        void rejectsBadPayloads() {
            givenOrder();

            assertThat(service.uploadAfterSalesEvidence(ORDER_ID, null, new byte[0], "image/png").detail())
                    .contains("内容为空");
            assertThat(service.uploadAfterSalesEvidence(ORDER_ID, null,
                    new byte[TradeDocumentService.MAX_EVIDENCE_BYTES + 1], "image/png").detail())
                    .contains("超过上限");
            TradeDocumentService.DocumentResult badType = service.uploadAfterSalesEvidence(
                    ORDER_ID, null, bytes("x"), "text/html");
            assertThat(badType.errorCode()).isEqualTo(TradeErrorCode.DOCUMENT_INVALID);
            assertThat(badType.detail()).contains("不允许的内容类型");

            assertThat(storage.stats().objects()).isZero();
        }

        @Test
        @DisplayName("内容类型大小写不敏感（Content-Type 头可能写成 Image/PNG）")
        void contentTypeIsCaseInsensitive() {
            givenOrder();
            assertThat(service.uploadAfterSalesEvidence(ORDER_ID, null, bytes("x"), "Image/PNG").ok())
                    .isTrue();
        }

        @Test
        void urlForMissingEvidenceIsNotFound() {
            givenOrder();
            TradeDocumentService.DocumentResult result = service.presignedEvidenceUrl(ORDER_ID, "ev-nope");

            assertThat(result.ok()).isFalse();
            assertThat(result.errorCode()).isEqualTo(TradeErrorCode.DOCUMENT_NOT_FOUND);
        }
    }

    @Nested
    @DisplayName("对账文件")
    class Reconciliation {

        @Test
        @DisplayName("归档落在 reconciliation/<日期>/ 下，正文是报告本身")
        void archivesReportUnderDatedPrefix() throws Exception {
            ReconciliationReport report = new ReconciliationReport(NOW, 42L, List.of());

            TradeDocumentService.DocumentResult result = service.archiveReconciliation(report);

            assertThat(result.ok()).isTrue();
            // 固定时钟 07:30Z = 15:30 +08:00，所以日期是 20260929。
            assertThat(result.document().key())
                    .startsWith(ObjectKeys.PREFIX_RECONCILIATION + "/20260929/r153000-");

            JsonNode node = mapper.readTree(storage.get(result.document().key()).orElseThrow());
            assertThat(node.get("checkedItems").asLong()).isEqualTo(42L);
        }

        @Test
        @DisplayName("两次归档产生两个键（对账是要留痕的，覆盖等于把历史抹掉）")
        void twoArchivesProduceTwoKeys() {
            ReconciliationReport report = new ReconciliationReport(NOW, 1L, List.of());
            service.archiveReconciliation(report);
            service.archiveReconciliation(report);

            assertThat(storage.stats().objects()).isEqualTo(2);
        }
    }
}
