package com.agenthub.app.doc;

import com.agenthub.app.tenant.TenantContext;
import com.agenthub.common.api.R;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;

/**
 * 文件上传与下发接口。
 *
 * <h2>两个端点，安全模型完全不同</h2>
 * <pre>
 *   POST /api/documents            上传：走应用服务器，身份来自请求上下文
 *   GET  /api/documents/{id}/url   下发：只签发地址，<b>内容不走应用服务器</b>
 * </pre>
 * 后者是"预签名"的全部要点，也是本模块唯一需要小心的地方：
 * 签发之后应用不再参与，因此<b>归属判定必须在签发之前完成</b>
 * （见 {@link DocumentService#presignDownload}）。
 *
 * <h2>租户一律取自 {@link TenantContext}，不接受客户端在参数里自报</h2>
 * 这是本工程从第一天起就定下的规则（见 {@code TenantContext} 的类注释：
 * "把租户隔离交给模型/客户端，一条提示注入就能让它去查别人的知识库"）。
 * 所以这个控制器<b>没有</b> {@code tenantId} 参数 —— 有它，就一定会有人传错或用它越权。
 */
@RestController
@RequestMapping("/api/documents")
public class DocumentController {

    private final DocumentService documents;

    public DocumentController(DocumentService documents) {
        this.documents = documents;
    }

    /**
     * 上传。
     *
     * <p>{@code chatId} 是可选的作用域：带上它，这份文件就只在这个会话里可被签发；
     * 不带，它就是"租户级文档"（同租户任意会话可见）。
     */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public R<DocView> upload(@RequestParam("file") MultipartFile file,
                             @RequestParam(value = "chatId", required = false) String chatId)
            throws IOException {
        DocumentService.DocMeta meta = documents.upload(
                TenantContext.require(),
                chatId,
                file.getOriginalFilename(),
                file.getContentType(),
                file.getBytes());
        return R.ok(DocView.of(meta));
    }

    /**
     * 申请下载地址。
     *
     * <p>返回体里刻意包含 {@code expiresAt}：前端要据此决定"是直接放还是重新申请"，
     * 而"猜一个 15 分钟"是最常见的做法 —— 一旦服务端改了 ttl，前端的判断就静默错了。
     */
    @GetMapping("/{docId}/url")
    public R<DocumentService.Download> downloadUrl(@PathVariable String docId,
                                                   @RequestParam(value = "chatId", required = false) String chatId) {
        return R.ok(documents.presignDownload(TenantContext.require(), chatId, docId));
    }

    /** 元数据（受同样的归属约束：查不到与不属于你，对外都是"没有"）。 */
    @GetMapping("/{docId}")
    public R<DocView> meta(@PathVariable String docId) {
        return documents.find(TenantContext.require(), docId)
                .map(DocView::of)
                .map(R::ok)
                .orElseGet(() -> R.fail(com.agenthub.common.exception.AgentErrorCode.RESOURCE_NOT_FOUND,
                        "文档不存在：docId=" + docId));
    }

    /** 自检：上传/签发/被拒计数。{@code denied > 0} 意味着有人在试别人的文档。 */
    @GetMapping("/stats")
    public R<DocumentService.Stats> stats() {
        return R.ok(documents.stats());
    }

    /**
     * 上传/查询的返回体。
     *
     * <p><b>不含 {@code objectKey}</b>：对象 key 是存储层的内部坐标，
     * 泄漏它等于告诉调用方"去这个桶里翻"，而桶的权限策略通常是"内部可读"。
     * 对外只给 {@code docId}，换地址要走 {@code /url} 这个带校验的端点。
     */
    public record DocView(String docId, String filename, String contentType, int sizeBytes,
                          String chatId, String createdAt) {

        static DocView of(DocumentService.DocMeta meta) {
            return new DocView(meta.docId(), meta.filename(), meta.contentType(), meta.sizeBytes(),
                    meta.chatId(), meta.createdAt().toString());
        }
    }
}
