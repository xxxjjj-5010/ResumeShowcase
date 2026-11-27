<script setup>
import { computed, onMounted, ref } from 'vue'
import { cacheStats, clearCache } from '../api/cache.js'
import { ApiError } from '../api/http.js'

/**
 * 语义缓存页。
 *
 * <h2>为什么要把 embeddingModelId 摆在最显眼处</h2>
 * 缓存键的命名空间里含 `EmbeddingModel.modelId()`（见后端 `EmbeddingModel` 的说明）：
 * 换了向量模型 = 换了命名空间 = 旧条目**天然读不到**。
 * 于是"命中率今天突然掉下来"有两种完全不同的原因 —— 流量变了，或者模型换了。
 * 只报命中率是分不出这两者的，所以 modelId 与阈值必须和命中率并排显示。
 *
 * <p>另外两条容易误读的计数也在页面上标了说明：<code>guardRejections</code>
 * （问题指纹在数字/英文标识符上不一致 → 直接否决，防"50万 vs 500万"误命中）
 * 与 <code>similarityRejections</code>（指纹过了但余弦不够）。
 * 两者都**不是**错误，是"守住了"。
 */

const stats = ref(null)
const loading = ref(false)
const error = ref(null)
const notice = ref(null)

const hitRatePct = computed(() => {
  if (!stats.value) return 0
  const v = Number(stats.value.hitRate)
  return Number.isFinite(v) ? Math.round(v * 1000) / 10 : 0
})

async function refresh() {
  loading.value = true
  error.value = null
  try {
    stats.value = await cacheStats()
  } catch (e) {
    error.value = e instanceof ApiError ? e : new ApiError({ code: 'UNEXPECTED', message: String(e) })
  } finally {
    loading.value = false
  }
}

async function clear() {
  notice.value = null
  error.value = null
  try {
    notice.value = await clearCache()
    await refresh()
  } catch (e) {
    error.value = e instanceof ApiError ? e : new ApiError({ code: 'UNEXPECTED', message: String(e) })
  }
}

onMounted(refresh)
</script>

<template>
  <section class="panel">
    <h2>语义缓存状态</h2>
    <p class="hint">数据来自 <code>GET /api/cache/stats</code>。</p>

    <div v-if="error" class="banner danger" data-test="error" style="margin-bottom:10px">
      {{ error.display || error.message }}
      <span class="hint" style="margin:0">（code <code>{{ error.code }}</code>）</span>
    </div>
    <div v-if="notice" class="banner ok" data-test="notice" style="margin-bottom:10px">{{ notice }}</div>

    <template v-if="stats">
      <div class="banner" :class="stats.enabled ? 'info' : 'warn'" style="margin-bottom:12px">
        缓存开关：<strong>{{ stats.enabled ? '已启用' : '已关闭' }}</strong>
        <div class="hint" style="margin:4px 0 0">
          向量模型 <code data-test="model-id">{{ stats.embeddingModelId }}</code>
          · 维度 {{ stats.embeddingDimension }}
          · 阈值 <code data-test="threshold">{{ stats.similarityThreshold }}</code>
          · 语料版本 <code>{{ stats.corpusVersion }}</code>
          <br />
          ⚠️ 换向量模型后旧条目读不到（命名空间变了），**且阈值必须重跑标定** ——
          实测换到另一向量空间后推荐阈值从 0.81 抬到 0.87。
        </div>
      </div>

      <div style="margin-bottom:12px">
        <div class="row" style="justify-content:space-between;margin-bottom:4px">
          <span class="hint" style="margin:0">命中率</span>
          <strong data-test="hit-rate">{{ hitRatePct }}%</strong>
        </div>
        <div class="bar"><i :style="{ width: Math.min(hitRatePct, 100) + '%' }"></i></div>
      </div>

      <div class="metrics">
        <div class="metric"><div class="k">查找</div><div class="v" data-test="lookups">{{ stats.lookups }}</div></div>
        <div class="metric"><div class="k">命中</div><div class="v" data-test="hits">{{ stats.hits }}</div></div>
        <div class="metric"><div class="k">未命中</div><div class="v">{{ stats.misses }}</div></div>
        <div class="metric"><div class="k">写入</div><div class="v">{{ stats.stores }}</div></div>
        <div class="metric"><div class="k">指纹否决</div><div class="v" title="数字/英文标识符不一致 → 直接否决">{{ stats.guardRejections }}</div></div>
        <div class="metric"><div class="k">相似度否决</div><div class="v" title="指纹过了但余弦不够">{{ stats.similarityRejections }}</div></div>
        <div class="metric"><div class="k">过期</div><div class="v">{{ stats.expired }}</div></div>
        <div class="metric"><div class="k">淘汰</div><div class="v">{{ stats.evicted }}</div></div>
      </div>

      <div class="row" style="margin-top:12px">
        <button data-test="refresh" :disabled="loading" @click="refresh">刷新</button>
        <button class="danger" data-test="clear" :disabled="loading" @click="clear">清空缓存并重置计数</button>
        <span v-if="loading" class="hint" style="margin:0"><span class="spinner"></span> 读取中</span>
      </div>

      <p class="hint" style="margin-top:10px">
        ⚠️ 该 <code>DELETE</code> 在生产环境**必须挂管理员权限** —— 否则任何人都能让全站缓存失效，
        把所有流量一次性打到模型上。
      </p>
    </template>

    <div v-else-if="loading" class="empty"><span class="spinner"></span> 读取中…</div>
  </section>
</template>
