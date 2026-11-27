import { request } from './http.js'

/**
 * 知识库语料 API（`/api/kb/corpus`）。
 *
 * <p>这四个端点里 `status` 的 `repository` 字段是前端**唯一**能显示
 * "语料到底在内存还是在库里"的证据（后端刻意把它放进响应里，见 `KnowledgeCorpusController`）。
 * 界面必须把它显示出来 —— 否则"以为落了库、其实在内存里"这种失效，
 * 从 UI 上看不出任何区别。
 */

export function corpusStatus() {
  return request('/api/kb/corpus/status')
}

export function upsertDoc({ id, tenantId, title, body }) {
  return request('/api/kb/corpus/docs', {
    method: 'POST',
    body: { id, tenantId, title, body },
  })
}

/**
 * 删除一篇。
 *
 * <p>`tenantId` 是**必填查询参数**而不是可选项 —— 后端用它做归属校验（A0403）。
 * 前端把当前选中的租户带上去，就等于让"我删的是自己家的文档"这件事由服务端裁决。
 */
export function deleteDoc(docId, tenantId) {
  return request(`/api/kb/corpus/docs/${encodeURIComponent(docId)}?tenantId=${encodeURIComponent(tenantId)}`, {
    method: 'DELETE',
  })
}

/** 从仓储整体重读重建索引（改库之后不用重启应用）。 */
export function reloadCorpus() {
  return request('/api/kb/corpus/reload', { method: 'POST' })
}
