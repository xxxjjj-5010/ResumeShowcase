package com.agenthub.app.kb;

import com.agenthub.app.kb.repo.KnowledgeCorpusRepository;
import com.agenthub.common.api.R;
import com.agenthub.common.exception.AgentErrorCode;
import com.agenthub.common.exception.AgentException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * 知识库语料的可观测 / 可维护入口。
 *
 * <h2>为什么"能改语料"这件事必须有接口</h2>
 * 语料落库如果只支持"启动时读一遍"，那么数据库对这个系统而言就只是
 * <b>换了个地方存常量</b> —— 语料仍然是代码的一部分（改语料 = 改种子类 = 重新打包），
 * 只是多了一次 IO。落库真正的价值是"知识库可以被人和流程维护"：
 * 新制度上线时录入一篇、作废的制度删掉、改库之后检索立刻生效。
 * 所以这个端点不是附属品，它是"语料落库"这个功能成立的一部分。
 *
 * <h2>写入的原子性边界（已知边界，写在这里以免被误解成 bug）</h2>
 * 一次写入是"先落库、再重建索引"两步。如果落库成功而重建失败
 * （比如建索引时数据库抖动），数据库里已经有新语料、而检索看到的还是旧的 ——
 * 此时调一次 {@code POST /api/kb/corpus/reload} 即可恢复一致。
 * 不做成"写失败就回滚"是因为回滚掉的应该是数据、而数据本身是成功的；
 * 把重建做成幂等可重试的动作，比让写入承担索引构建的风险更稳。
 *
 * <p>删除是个例外，它<b>必须</b>前置检查：删掉最后一篇会让索引构建失败
 * （空语料不接受），那就会留下"库空了、索引还是旧的"这种更糟的状态。
 * 所以删之前先拦住，见 {@link #delete(String, String)}。
 *
 * <p>⚠️ 本工程当前没有接入认证（租户身份由请求体传入），
 * 因此这些写接口实际上任何人都能调。照搬上生产前必须挂管理员权限 ——
 * 与 {@code SemanticCacheController} 的 {@code DELETE} 是同一个待办。
 */
@RestController
@RequestMapping("/api/kb/corpus")
public class KnowledgeCorpusController {

    private final KnowledgeCorpusRepository repository;
    private final KnowledgeCorpusIndex index;

    public KnowledgeCorpusController(KnowledgeCorpusRepository repository, KnowledgeCorpusIndex index) {
        this.repository = repository;
        this.index = index;
    }

    /**
     * 当前语料状态：存在哪、多少篇、索引第几版、各租户各多少篇。
     *
     * <p>{@code repository} 这一项是这个端点最重要的输出：它是"语料到底在内存里
     * 还是在库里"的<b>唯一直接证据</b>。少了它，两种模式的所有其它数字都完全一样，
     * 而"以为落了库、其实在内存里"正是这个功能最可能的失效方式。
     */
    @GetMapping("/status")
    public R<Map<String, Object>> status() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("repository", repository.describe());
        payload.put("documents", repository.count());
        payload.put("indexedDocuments", index.size());
        payload.put("indexVersion", index.version());
        Map<String, Integer> byTenant = new TreeMap<>();
        for (KnowledgeDoc doc : repository.loadAll()) {
            byTenant.merge(doc.tenantId(), 1, Integer::sum);
        }
        payload.put("documentsByTenant", byTenant);
        return R.ok(payload);
    }

    /** 新增或覆盖一篇语料（按 ID 幂等），写完立刻重建索引。 */
    @PostMapping("/docs")
    public R<Map<String, Object>> upsert(@Valid @RequestBody CorpusDocRequest request) {
        KnowledgeDoc doc = new KnowledgeDoc(
                request.id().trim(), request.tenantId().trim(), request.title(), request.body());
        repository.save(doc);
        int indexed = index.reload();
        return R.ok(Map.of(
                "saved", doc.id(),
                "tenantId", doc.tenantId(),
                "indexedDocuments", indexed,
                "indexVersion", index.version()));
    }

    /**
     * 删除一篇语料，写完立刻重建索引。
     *
     * <p>{@code tenantId} 是必填校验项而不是可选项：删文档是"谁能看什么"的写操作，
     * 不属于该租户的文档一律拒绝（{@code A0403}）。少了这一步，
     * 任何知道 docId 的调用方都能删掉别家公司的制度文档。
     */
    @DeleteMapping("/docs/{docId}")
    public R<String> delete(@PathVariable String docId, @RequestParam String tenantId) {
        KnowledgeDoc existing = repository.findById(docId)
                .orElseThrow(() -> AgentException.of(AgentErrorCode.RESOURCE_NOT_FOUND, "文档不存在: " + docId));
        if (!existing.tenantId().equals(tenantId)) {
            throw AgentException.of(AgentErrorCode.TENANT_MISMATCH,
                    "文档 " + docId + " 属于租户 " + existing.tenantId() + "，当前租户 " + tenantId);
        }
        // 前置拦住"删空语料"：见类注释里"删除是个例外"
        if (repository.count() <= 1) {
            throw AgentException.of(AgentErrorCode.PARAM_INVALID,
                    "至少保留一篇语料，拒绝删除最后一篇（空语料会让检索索引构建失败）");
        }
        repository.deleteById(docId);
        int indexed = index.reload();
        return R.ok("已删除 " + docId + "（剩余索引 " + indexed + " 篇，indexVersion=" + index.version() + "）");
    }

    /**
     * 从仓储整体重读并重建检索索引。
     *
     * <p>用途有两个：一是化解上面说的"落库成功但索引重建失败"的中间态；
     * 二是<b>直接改库之后让改动生效</b> —— 运维用 SQL 批量导入语料是很正常的做法，
     * 不该要求他们重启应用。
     */
    @PostMapping("/reload")
    public R<Map<String, Object>> reload() {
        int indexed = index.reload();
        return R.ok(Map.of(
                "repository", repository.describe(),
                "indexedDocuments", indexed,
                "indexVersion", index.version()));
    }

    /**
     * 写入请求。
     *
     * <p>{@code title}/{@code body} 只保证非 {@code null}（由 {@link KnowledgeDoc} 归一化），
     * 列宽上限由仓储层统一校验 —— 那里是"所有写入路径"（启动引导、这个接口、
     * 将来的批量导入）的必经之处，只在一处校验才不会漏。
     */
    public record CorpusDocRequest(
            @NotBlank(message = "文档 id 不能为空") String id,
            @NotBlank(message = "tenantId 不能为空") String tenantId,
            String title,
            String body) {
    }
}
