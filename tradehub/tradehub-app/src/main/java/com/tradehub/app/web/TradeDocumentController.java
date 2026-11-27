package com.tradehub.app.web;

import com.tradehub.app.document.TradeDocumentService;
import com.tradehub.app.ledger.ReconciliationTask;
import com.tradehub.common.api.R;
import com.tradehub.common.exception.TradeErrorCode;
import com.tradehub.domain.ledger.ReconciliationReport;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 文件类内容的接口：<b>电子发票 / 售后凭证 / 对账文件</b>（#25-8）。
 *
 * <h2>为什么这些接口不自己流式返回文件字节</h2>
 * 它们返回的是<b>一个有时效的链接</b>，而不是内容本身。这不是省事：
 * <ul>
 *   <li>内容不经应用转发 ⇒ 应用不需要处理 Range 请求、断点续传、大文件超时；</li>
 *   <li>链接带到期时刻 ⇒ "发给谁、能看多久"变成一个<b>可配置、可审计</b>的事实；</li>
 *   <li>存储侧的带宽与应用的线程池解耦 ⇒ 一次批量下载不会把下单接口拖慢。</li>
 * </ul>
 *
 * <h2>为什么"开发票"是 POST、"取链接"是 GET</h2>
 * 前者会真的产生一份文档（有副作用），后者不会。把两者合成一个 GET，
 * 就等于让"某个爬虫/预取器访问了一次链接"变成"给用户开了一张发票"。
 *
 * <h2>⚠️ 与 {@code OrderController} 共用 {@code /api/orders} 前缀</h2>
 * 它们按子路径分开（{@code /{orderId}/invoice} vs 裸 {@code /{orderId}}），
 * Spring 的路由不会冲突。之所以不另起一个前缀（如 {@code /api/documents/...}）：
 * "这个订单的发票"在语义上就是订单的子资源，换个前缀会让"订单相关的接口有哪些"
 * 需要跳两个 controller 才看得全。
 */
@RestController
@RequestMapping("/api")
public class TradeDocumentController {

    private final TradeDocumentService documentService;

    /**
     * 对账任务用 {@link ObjectProvider}：它由 {@code tradehub.reconciliation.enabled}
     * 条件装配，关掉时容器里没有这个 Bean。理由与自检端点相同 ——
     * 关掉定时对账是单测里的正常操作，不该让"归档对账文件"这个接口跟着起不来。
     */
    private final ObjectProvider<ReconciliationTask> reconciliationTask;

    public TradeDocumentController(TradeDocumentService documentService,
                                   ObjectProvider<ReconciliationTask> reconciliationTask) {
        this.documentService = documentService;
        this.reconciliationTask = reconciliationTask;
    }

    // ------------------------------------------------------------------
    // 电子发票
    // ------------------------------------------------------------------

    /** 生成（或覆盖）该订单的电子发票，返回下载链接。 */
    @PostMapping("/orders/{orderId}/invoice")
    public R<TradeDocumentService.StoredDocument> issueInvoice(@PathVariable String orderId) {
        return reply(documentService.issueInvoice(orderId));
    }

    /** 只取该订单发票的下载链接（不开发票）。 */
    @GetMapping("/orders/{orderId}/invoice")
    public R<TradeDocumentService.StoredDocument> invoiceUrl(@PathVariable String orderId) {
        return reply(documentService.presignedInvoiceUrl(orderId));
    }

    // ------------------------------------------------------------------
    // 售后凭证
    // ------------------------------------------------------------------

    /**
     * 上传一份售后凭证。
     *
     * <p>内容类型取自 <b>Content-Type 请求头</b>而不是查询参数：请求头是"这份字节是什么"
     * 的权威表述，而查询参数是调用方随手填的 —— 用后者等于把"能不能存"交给发起方自己声明。
     * 这里仍然会再校验一次（白名单在 {@code TradeDocumentService}），
     * 因为"声明了"与"被允许"是两件事。
     *
     * <p>{@code evidenceId} 可选：不传则服务端生成（见
     * {@code TradeDocumentService#nextEvidenceId}）。传它是为了让一次重传能覆盖同一份凭证。
     */
    @PostMapping("/orders/{orderId}/after-sales/evidence")
    public R<TradeDocumentService.StoredDocument> uploadEvidence(
            @PathVariable String orderId,
            @RequestParam(required = false) String evidenceId,
            @RequestHeader(value = "Content-Type", required = false) String contentType,
            @RequestBody(required = false) byte[] content) {
        // 请求头里可能带参数（"image/png; charset=binary"），白名单只认主类型。
        String mediaType = contentType == null ? "" : contentType.split(";")[0].trim().toLowerCase();
        return reply(documentService.uploadAfterSalesEvidence(orderId, evidenceId, content, mediaType));
    }

    /** 取某份售后凭证的下载链接。 */
    @GetMapping("/orders/{orderId}/after-sales/evidence/{evidenceId}")
    public R<TradeDocumentService.StoredDocument> evidenceUrl(@PathVariable String orderId,
                                                              @PathVariable String evidenceId) {
        return reply(documentService.presignedEvidenceUrl(orderId, evidenceId));
    }

    // ------------------------------------------------------------------
    // 对账文件
    // ------------------------------------------------------------------

    /**
     * 把<b>最近一轮</b>对账报告归档成一份文件，返回下载链接。
     *
     * <p>归档"最近一轮"而不是"任意历史轮次"：对账报告只保留最后一份结论
     * （见 {@code ReconciliationTask.lastReport}），历史轮次在对象存储里
     * （每归档一次就多一个键，按日期分层）。要查历史上的某一天，
     * 去桶里按前缀找比在内存里翻更合适。
     */
    @PostMapping("/trade/reconciliation/archive")
    public R<TradeDocumentService.StoredDocument> archiveReconciliation() {
        ReconciliationTask task = reconciliationTask.getIfAvailable();
        if (task == null) {
            return R.fail(TradeErrorCode.RESOURCE_NOT_FOUND,
                    "定时对账已关闭（tradehub.reconciliation.enabled=false），没有可归档的报告");
        }
        ReconciliationReport report = task.lastReport();
        if (report == null) {
            // "还没跑过"与"跑过但没归档"必须分开：前者是等一会儿再来，后者是重试归档。
            return R.fail(TradeErrorCode.DOCUMENT_NOT_FOUND,
                    "对账尚未跑过一轮（见 tradehub.reconciliation.initial-delay-ms），暂无可归档的报告");
        }
        return reply(documentService.archiveReconciliation(report));
    }

    /** 把编排结果翻成统一返回体（与 {@code OrderController} 同一条纪律：业务结论不占用 HTTP 状态码）。 */
    private R<TradeDocumentService.StoredDocument> reply(TradeDocumentService.DocumentResult result) {
        if (result.ok()) {
            return R.ok(result.document());
        }
        return R.fail(result.errorCode(), result.detail());
    }
}
