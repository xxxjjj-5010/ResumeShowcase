<script setup>
import { onMounted, reactive, ref } from 'vue'
import { corpusStatus, upsertDoc, deleteDoc, reloadCorpus } from '../api/corpus.js'
import { ApiError } from '../api/http.js'
import { session } from '../store.js'

/**
 * 知识库页。
 *
 * <p>这个页面存在的理由，写在后端 `KnowledgeCorpusController` 的类注释里：
 * 语料落库如果只支持"启动时读一遍"，数据库就只是**换了个地方存常量**。
 * 落库真正的价值是"知识库可以被维护"—— 所以"能增、能删、能改完立刻生效"这三件事
 * 必须在界面上有入口，否则这个功能等于没有兑现。
 *
 * <p>页面顶部**强制显示 `repository`**：它是"语料到底在内存还是在库里"的唯一直接证据。
 * 少了它，"以为落了库、其实在内存里"这种失效从 UI 上完全看不出区别。
 */

const status = ref(null)
const loading = ref(false)
const error = ref(null)
const notice = ref(null)
const form = reactive({ id: '', title: '', body: '' })

async function refresh() {
  loading.value = true
  error.value = null
  try {
    status.value = await corpusStatus()
  } catch (e) {
    error.value = e instanceof ApiError ? e : new ApiError({ code: 'UNEXPECTED', message: String(e) })
  } finally {
    loading.value = false
  }
}

async function submit() {
  notice.value = null
  error.value = null
  try {
    const res = await upsertDoc({
      id: form.id,
      tenantId: session.tenantId,
      title: form.title,
      body: form.body,
    })
    notice.value = `已写入 ${res.saved}（租户 ${res.tenantId}），索引现为 ${res.indexedDocuments} 篇，indexVersion=${res.indexVersion}`
    form.id = ''
    form.title = ''
    form.body = ''
    await refresh()
  } catch (e) {
    error.value = e instanceof ApiError ? e : new ApiError({ code: 'UNEXPECTED', message: String(e) })
  }
}

async function remove(docId) {
  notice.value = null
  error.value = null
  try {
    notice.value = await deleteDoc(docId, session.tenantId)
    await refresh()
  } catch (e) {
    error.value = e instanceof ApiError ? e : new ApiError({ code: 'UNEXPECTED', message: String(e) })
  }
}

async function reload() {
  notice.value = null
  error.value = null
  try {
    const res = await reloadCorpus()
    notice.value = `索引已重建：${res.indexedDocuments} 篇，indexVersion=${res.indexVersion}，仓储=${res.repository}`
    await refresh()
  } catch (e) {
    error.value = e instanceof ApiError ? e : new ApiError({ code: 'UNEXPECTED', message: String(e) })
  }
}

/** 是否配置了外部真库（用于给"内存替身"打一个醒目的警示色）。 */
function isInMemory(desc) {
  return typeof desc === 'string' && /memory|内存/i.test(desc)
}

onMounted(refresh)
</script>

<template>
  <section class="panel">
    <h2>语料状态</h2>
    <p class="hint">数据来自 <code>GET /api/kb/corpus/status</code>。</p>

    <div v-if="error" class="banner danger" data-test="error" style="margin-bottom:10px">
      {{ error.display || error.message }}
      <span class="hint" style="margin:0">（code <code data-test="error-code">{{ error.code }}</code>）</span>
    </div>
    <div v-if="notice" class="banner ok" data-test="notice" style="margin-bottom:10px">{{ notice }}</div>

    <template v-if="status">
      <div class="banner" :class="isInMemory(status.repository) ? 'warn' : 'info'" data-test="repository" style="margin-bottom:12px">
        <strong>存储后端：</strong><code>{{ status.repository }}</code>
        <div class="hint" style="margin:4px 0 0">
          <template v-if="isInMemory(status.repository)">
            ⚠️ 当前是**进程内替身** —— 重启后新增的语料会丢失。切到真库请看
            <code>agenthub.corpus.mybatis.enabled</code>。
          </template>
          <template v-else>语料在库里：重启仍在，可用 SQL 直接维护。</template>
        </div>
      </div>

      <div class="metrics">
        <div class="metric">
          <div class="k">语料总篇数</div>
          <div class="v" data-test="doc-count">{{ status.documents }}</div>
        </div>
        <div class="metric">
          <div class="k">已索引</div>
          <div class="v">{{ status.indexedDocuments }}</div>
        </div>
        <div class="metric">
          <div class="k">索引版本</div>
          <div class="v">{{ status.indexVersion }}</div>
        </div>
        <div class="metric">
          <div class="k">租户分布</div>
          <div class="v small">{{ JSON.stringify(status.documentsByTenant) }}</div>
        </div>
      </div>

      <div class="row" style="margin-top:12px">
        <button data-test="reload" :disabled="loading" @click="reload">重建索引（reload）</button>
        <button :disabled="loading" @click="refresh">刷新</button>
        <span v-if="loading" class="hint" style="margin:0"><span class="spinner"></span> 读取中</span>
      </div>
    </template>

    <div v-else-if="loading" class="empty"><span class="spinner"></span> 读取中…</div>
  </section>

  <div class="grid-2">
    <section class="panel">
      <h2>新增 / 覆盖语料</h2>
      <p class="hint">
        按 <code>id</code> 幂等；写入租户固定为顶部选中的 <code>{{ session.tenantId }}</code>。
        写入后**立刻重建索引**，可以马上在对话页问到。
      </p>
      <label class="field" style="margin-bottom:8px">
        文档 ID
        <input type="text" v-model="form.id" data-test="doc-id" placeholder="A-TEST-01" />
      </label>
      <label class="field" style="margin-bottom:8px">
        标题
        <input type="text" v-model="form.title" data-test="doc-title" placeholder="测试制度" />
      </label>
      <label class="field" style="margin-bottom:10px">
        正文
        <textarea v-model="form.body" data-test="doc-body" rows="5"
                  placeholder="测试制度的正文内容…"></textarea>
      </label>
      <button class="primary" data-test="doc-save"
              :disabled="!form.id.trim() || !form.title.trim()" @click="submit">保存并重建索引</button>
    </section>

    <section class="panel">
      <h2>删除语料</h2>
      <p class="hint">
        删除会校验归属（不属于当前租户的文档一律拒绝，返回 <code>A0403</code>），
        且拒绝删除最后一篇（空语料会让索引构建失败）。
      </p>
      <div class="row">
        <input type="text" v-model="form.id" placeholder="输入要删除的 docId" style="flex:1;min-width:180px" />
        <button class="danger" data-test="doc-delete" :disabled="!form.id.trim()" @click="remove(form.id.trim())">
          删除
        </button>
      </div>
      <p class="hint" style="margin-top:8px">
        提示：<code>tenant-a</code> 下有 11 篇、<code>tenant-b</code> 下 2 篇；两边各有一篇
        <code>差旅报销制度</code>（标题相同、内容不同），专门用来验证串号。
      </p>
    </section>
  </div>
</template>
