<script setup>
import { computed, onMounted, ref } from 'vue'
import { session, TENANTS } from '../store.js'
import { ApiError } from '../api/http.js'
import {
  uploadDocument,
  presignDownload,
  documentStats,
  formatBytes,
  remaining,
} from '../api/documents.js'

/**
 * 文档上传 / 预签名下载页。
 *
 * <h2>这一页要讲清的一件事</h2>
 * 文件内容<b>不经过应用服务器</b>：应用只签一个限时 URL，浏览器拿着它直连对象存储。
 * 于是"鉴权发生在哪"被改变了 ——
 *
 * <pre>
 *   经应用读取：  每次下载都过鉴权代码  → 令牌失效立刻生效
 *   预签名直连：  鉴权只发生在签发那一刻 → URL 一旦签发，谁拿着都能下，直到过期
 * </pre>
 *
 * 所以归属校验只能在<b>签发之前</b>做，而且必须读登记表里的事实（tenantId），
 * 不能从对象 key 的前缀里猜。页面上那个「用其它租户申请」的按钮就是这条判据的现场演示：
 * 点下去应当得到 A0403，而不是一个能下载的链接。
 *
 * <h2>为什么列表存在 localStorage</h2>
 * 后端的登记表在进程内（换成真存储就是一张表），刷新页面不会丢；
 * 但刷新之后<b>前端不知道该问哪些 docId</b>。把"本浏览器创建过哪些文档"记在本地，
 * 是为了刷新后还能接着演示，而不是把它当成数据源 —— 状态一律以服务端返回为准。
 */

const STORAGE_KEY = 'agenthub.docs.v1'

const rows = ref(loadRows())
const stats = ref(null)
const uploading = ref(false)
const busyId = ref(null)
const error = ref(null)
const notice = ref(null)

/** 每一行最近一次"申请地址"的结果：{ docId -> Download } */
const downloads = ref({})

const fileInput = ref(null)
const chatId = ref('')
const pickedName = ref('')

/** 另一个租户 —— 用来演示跨租户被拒。 */
const otherTenant = computed(() => {
  const other = TENANTS.find((t) => t.id !== session.tenantId)
  return other ? other.id : 'tenant-b'
})

function loadRows() {
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    const parsed = raw ? JSON.parse(raw) : []
    return Array.isArray(parsed) ? parsed : []
  } catch {
    // 存坏了就当空 —— 这一层只是"方便演示"，不该因为它挂掉整页
    return []
  }
}

function saveRows(next) {
  rows.value = next
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify(next))
  } catch {
    /* 隐私模式下 localStorage 可能不可写，忽略 */
  }
}

function onPick(event) {
  const file = event.target.files && event.target.files[0]
  pickedName.value = file ? `${file.name}（${formatBytes(file.size)}）` : ''
}

async function doUpload() {
  const file = fileInput.value && fileInput.value.files ? fileInput.value.files[0] : null
  if (!file) {
    error.value = new ApiError({ code: 'A0001', message: '先选一个文件' })
    return
  }
  uploading.value = true
  error.value = null
  notice.value = null
  try {
    const meta = await uploadDocument({
      tenantId: session.tenantId,
      chatId: chatId.value.trim(),
      file,
    })
    // uploadedBy 是前端自己记的：后端的 DocView 刻意不返回 tenantId
    // （对外的返回体只给 docId，租户是服务端上下文里的东西）。
    // 记它是为了刷新/切换租户之后，列表里仍能看出"这份文件当初是以谁的身份传的"。
    saveRows([{ ...meta, uploadedBy: session.tenantId }, ...rows.value])
    notice.value = `已上传：${meta.filename}（docId ${meta.docId.slice(0, 8)}…）`
    if (fileInput.value) fileInput.value.value = ''
    pickedName.value = ''
    await refreshStats()
  } catch (e) {
    error.value = asApiError(e)
  } finally {
    uploading.value = false
  }
}

/** 用当前租户申请 —— 正常路径。 */
async function askUrl(row) {
  await run(row, session.tenantId)
}

/** 用另一个租户申请 —— 期望被拒。这条不是"异常处理"，是这一页的核心演示。 */
async function askAsOther(row) {
  await run(row, otherTenant.value)
}

async function run(row, tenantId) {
  busyId.value = row.docId
  error.value = null
  notice.value = null
  try {
    const dl = await presignDownload({
      tenantId,
      docId: row.docId,
      chatId: row.chatId || '',
    })
    downloads.value = { ...downloads.value, [row.docId]: { ...dl, byTenant: tenantId } }
    if (tenantId !== session.tenantId) {
      // 真出现这种结果，说明归属校验没生效 —— 必须显眼地报出来
      error.value = new ApiError({
        code: 'UNEXPECTED_ALLOWED',
        message: `越权成功了：${tenantId} 不该能签发 ${row.filename} 的地址`,
      })
    }
  } catch (e) {
    const err = asApiError(e)
    if (tenantId !== session.tenantId && err.code === 'A0403') {
      // 预期结果：把"被拒"渲染成成功演示，而不是一条红色故障
      notice.value = `已按预期拒绝：${tenantId} 申请 ${row.filename} → ${err.code} ${err.message}`
    } else {
      error.value = err
    }
  } finally {
    busyId.value = null
    await refreshStats()
  }
}

async function refreshStats() {
  try {
    stats.value = await documentStats({ tenantId: session.tenantId })
  } catch {
    stats.value = null
  }
}

function asApiError(e) {
  return e instanceof ApiError ? e : new ApiError({ code: 'UNEXPECTED', message: String(e) })
}

function forget(docId) {
  saveRows(rows.value.filter((r) => r.docId !== docId))
  const next = { ...downloads.value }
  delete next[docId]
  downloads.value = next
}

onMounted(refreshStats)
</script>

<template>
  <section class="panel">
    <h2>文档上传与预签名下发</h2>
    <p class="hint">
      文件内容<strong>不经过应用服务器</strong>：应用只签一个限时 URL（
      <code>GET /api/documents/{docId}/url</code>），浏览器拿着它直连对象存储。
      因此归属校验只能发生在<strong>签发之前</strong> —— 签发之后应用就失去了对那次访问的控制权。
    </p>

    <div v-if="stats" class="banner" :class="stats.storage.includes('替身') ? 'warn' : 'info'" style="margin-bottom:12px">
      当前存储：<strong>{{ stats.storage }}</strong>
      <div class="hint" style="margin:4px 0 0">
        替身模式下 <code>presignGet</code> 返回 <code>memory://</code>（<b>不可下载</b>）——
        这是刻意的：伪造一个能下载的地址，本地就会出现一条生产上不存在的下发路径。
        要真下载，启动时加 <code>--agenthub.document.storage-enabled=true</code> 并接上 MinIO。
      </div>
    </div>

    <div v-if="error" class="banner danger" data-test="error" style="margin-bottom:10px">
      {{ error.display || error.message }}
      <span class="hint" style="margin:0">（code <code>{{ error.code }}</code>）</span>
    </div>
    <div v-if="notice" class="banner ok" data-test="notice" style="margin-bottom:10px">{{ notice }}</div>

    <!-- ── 上传 ─────────────────────────────────────────────────────── -->
    <div class="row" style="align-items:flex-end;margin-bottom:6px">
      <label class="field" style="min-width:260px">
        选择文件（≤ 10 MB）
        <input ref="fileInput" type="file" data-test="file" @change="onPick" />
      </label>
      <label class="field" style="min-width:180px">
        会话作用域 chatId（可空）
        <input
          v-model="chatId"
          type="text"
          data-test="chat-id"
          placeholder="留空 = 租户级文档"
        />
      </label>
      <button class="primary" data-test="upload" :disabled="uploading" @click="doUpload">
        {{ uploading ? '上传中…' : '上传' }}
      </button>
      <span v-if="pickedName" class="hint" style="margin:0">{{ pickedName }}</span>
    </div>
    <p class="hint">
      当前身份：租户 <code>{{ session.tenantId }}</code>（顶部可切换）。
      留空 chatId 上传的是<b>租户级文档</b> —— 同租户任意会话都能申请到地址；
      带 chatId 上传的，换一个会话申请会被拒（但同租户的租户级访问放行）。
    </p>

    <!-- ── 列表 ─────────────────────────────────────────────────────── -->
    <table v-if="rows.length" style="margin-top:8px">
      <thead>
        <tr>
          <th style="width:30%">文件</th>
          <th style="width:12%">大小</th>
          <th style="width:16%">会话</th>
          <th style="width:12%">租户</th>
          <th>操作</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="row in rows" :key="row.docId" :data-test="'doc-' + row.docId">
          <td>
            <div>{{ row.filename }}</div>
            <div class="hint" style="margin:2px 0 0">
              <code>{{ row.docId.slice(0, 10) }}…</code>
            </div>
          </td>
          <td>{{ formatBytes(row.sizeBytes) }}</td>
          <td>
            <span v-if="row.chatId" class="tag neutral">{{ row.chatId }}</span>
            <span v-else class="tag primary">租户级</span>
          </td>
          <td><code>{{ row.uploadedBy || '—' }}</code></td>
          <td>
            <div class="row" style="gap:6px">
              <button data-test="ask" :disabled="busyId === row.docId" @click="askUrl(row)">
                申请地址
              </button>
              <button
                data-test="ask-other"
                :disabled="busyId === row.docId"
                :title="'用 ' + otherTenant + ' 申请，应当被拒（A0403）'"
                @click="askAsOther(row)"
              >
                用 {{ otherTenant }} 申请
              </button>
              <button class="danger" @click="forget(row.docId)">移除</button>
            </div>

            <!-- 签发结果 -->
            <div
              v-if="downloads[row.docId]"
              class="banner"
              :class="downloads[row.docId].external ? 'info' : 'warn'"
              style="margin-top:8px"
              :data-test="'dl-' + row.docId"
            >
              <div>
                <span class="tag" :class="downloads[row.docId].external ? 'ok' : 'warn'">
                  {{ downloads[row.docId].external ? '可直连下载' : '替身地址（不可下载）' }}
                </span>
                <span class="hint" style="margin:0 0 0 6px">
                  {{ downloads[row.docId].byTenant }} ·
                  {{ remaining(downloads[row.docId].expiresAt) }}（{{ downloads[row.docId].expiresAt }}）
                </span>
              </div>
              <div style="margin-top:6px;word-break:break-all">
                <a
                  v-if="downloads[row.docId].external"
                  :href="downloads[row.docId].url"
                  target="_blank"
                  rel="noopener"
                >{{ downloads[row.docId].url }}</a>
                <code v-else>{{ downloads[row.docId].url }}</code>
              </div>
            </div>
          </td>
        </tr>
      </tbody>
    </table>
    <div v-else class="empty">还没有上传过文件。选一个文件点「上传」试试。</div>

    <!-- ── 计数 ─────────────────────────────────────────────────────── -->
    <template v-if="stats">
      <h2 style="margin-top:20px">自检计数</h2>
      <p class="hint">数据来自 <code>GET /api/documents/stats</code>。</p>
      <div class="metrics">
        <div class="metric"><div class="k">上传</div><div class="v">{{ stats.uploads }}</div></div>
        <div class="metric"><div class="k">签发</div><div class="v">{{ stats.presigns }}</div></div>
        <div class="metric">
          <div class="k">被拒（归属不符）</div>
          <div class="v" :style="stats.denied > 0 ? 'color:var(--warn)' : ''" data-test="denied">
            {{ stats.denied }}
          </div>
        </div>
        <div class="metric"><div class="k">不存在</div><div class="v">{{ stats.missing }}</div></div>
        <div class="metric"><div class="k">在册文档</div><div class="v">{{ stats.tracked }}</div></div>
      </div>
      <p class="hint" style="margin-top:8px">
        <code>denied</code> 不为 0 是"有人在试别人的文档"的唯一信号 ——
        它不该被当成普通的 4xx 静默掉，应当进告警。
      </p>
    </template>

    <p class="hint" style="margin-top:12px">
      列表存在浏览器本地，只用于刷新后继续演示；文档的真实归属以服务端登记表为准。
      后端重启（进程内替身）后旧 docId 会失效，此时申请地址会得到 <code>A0003</code>。
    </p>
  </section>
</template>
