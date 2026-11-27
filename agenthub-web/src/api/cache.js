import { request } from './http.js'

/**
 * 语义缓存 API（`/api/cache`）。
 *
 * <p>`stats` 里 `embeddingModelId` 是**最能解释异常的一个字段**：
 * 它是缓存键命名空间的一部分（见 `EmbeddingModel.modelId()`），
 * 于是"命中率今天突然掉下来"有两种完全不同的原因 —— 流量变了，或者**模型换了**。
 * 只报命中率是分不出这两者的。所以界面必须把 modelId 与阈值一起显示。
 */

export function cacheStats() {
  return request('/api/cache/stats')
}

/** 清空缓存并重置计数（计数重置是为了让一次对照实验能从零开始算命中率）。 */
export function clearCache() {
  return request('/api/cache', { method: 'DELETE' })
}
