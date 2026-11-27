<script setup>
import { onMounted, ref } from 'vue'
import { api, ApiError, statusOf, yuan } from '../api.js'
import { forgetOrder, state, switchTab, toast } from '../store.js'

/**
 * 本地记忆的订单 -> 实时状态。
 *
 * 每一行都在后端重新读一次（GET /api/orders/{id}），所以状态、库存变化都是真的；
 * 本地只记得"这个浏览器创建过哪些订单号"（理由见 store.js 的注释）。
 */
const rows = ref([])
const loading = ref(true)
const busy = ref('')

async function refresh() {
  loading.value = true
  const list = [...state.myOrders]
  const next = []
  for (const o of list) {
    const row = { ...o, status: null, actions: [], missing: false, detail: '', expanded: false }
    try {
      const order = await api.getOrder(o.orderId)
      row.status = order.status
      row.server = order
      try {
        row.actions = await api.actions(o.orderId)
      } catch {
        row.actions = []
      }
    } catch (e) {
      // 订单在后端不存在（进程重启 + 内存装配，或换了库）：这不是故障，
      // 而是"本地记着一个后端已经没有的订单号"。如实标注，并允许用户从列表里清掉。
      row.missing = true
      row.detail = e instanceof ApiError ? e.message : String(e)
    }
    next.push(row)
  }
  rows.value = next
  loading.value = false
}

async function apply(row, event) {
  busy.value = row.orderId + event
  try {
    const report = await api.apply(row.orderId, event)
    row.status = report.statusAfter
    row.detail = report.detail
    toast(`${report.statusBefore} → ${report.statusAfter}：${report.detail}`, 'ok', 4200)
    // 事件会改变"允许哪些事件"，所以重新拉一次，而不是本地猜状态机
    // （猜的话就出现了两份状态机副本 —— 那正是 /actions 端点要避免的事）。
    try {
      row.actions = await api.actions(row.orderId)
    } catch {
      row.actions = []
    }
  } catch (e) {
    toast(e instanceof ApiError ? e.message : String(e), 'err', 5000)
  } finally {
    busy.value = ''
  }
}

function remove(row) {
  forgetOrder(row.orderId)
  rows.value = rows.value.filter((r) => r.orderId !== row.orderId)
}

function when(iso) {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  return d.toLocaleString('zh-CN', { hour12: false })
}

onMounted(refresh)
</script>

<template>
  <section>
    <div class="page-head">
      <div>
        <h1 class="page-title">我的订单</h1>
        <p class="page-desc">
          {{ rows.length }} 笔 · 状态实时读取 <code class="tiny">GET /api/orders/{orderId}</code>，
          按钮由 <code class="tiny">/actions</code> 给出（前端不复制状态机）
        </p>
      </div>
      <span class="spacer" />
      <button class="btn btn-ghost btn-sm" :disabled="loading" @click="refresh">刷新</button>
    </div>

    <div v-if="loading" class="order-list">
      <div v-for="i in 3" :key="i" class="skeleton" style="height: 88px" />
    </div>

    <div v-else-if="!rows.length" class="empty">
      <strong>还没有下过单</strong>
      去「商品目录」挑一件，下单后会自动出现在这里
      <div class="mt-16">
        <button class="btn btn-primary btn-sm" @click="switchTab('catalog')">去逛逛</button>
      </div>
    </div>

    <div v-else class="order-list">
      <article v-for="row in rows" :key="row.orderId" class="order">
        <div>
          <div class="order-head">
            <span class="order-id">{{ row.orderId }}</span>
            <span v-if="row.missing" class="pill cancelled">
              <span class="pill-dot" />本地记录已失效
            </span>
            <span v-else class="pill" :class="statusOf(row.status).cls">
              <span class="pill-dot" />{{ statusOf(row.status).label }}
            </span>
            <span class="chip">{{ row.skuId }}</span>
          </div>
          <div class="order-meta">
            <span>{{ row.title || '—' }} × {{ row.quantity }}</span>
            <span>¥{{ yuan(row.amountCents) }}</span>
            <span>{{ when(row.createdAt) }}</span>
          </div>
        </div>

        <div class="order-actions">
          <button class="btn btn-sm btn-ghost" @click="row.expanded = !row.expanded">
            {{ row.expanded ? '收起' : '详情' }}
          </button>
          <button
            v-for="a in row.actions"
            :key="a.event"
            class="btn btn-sm"
            :class="a.event === 'USER_CANCEL' ? 'btn-danger' : 'btn-primary'"
            :disabled="busy === row.orderId + a.event"
            @click="apply(row, a.event)"
          >
            {{ busy === row.orderId + a.event ? '处理中…' : a.label }}
          </button>
          <button v-if="row.missing" class="btn btn-sm" @click="remove(row)">移除记录</button>
        </div>

        <div v-if="row.expanded" class="order-detail">
          <div class="kv"><dt>订单号</dt><dd>{{ row.orderId }}</dd></div>
          <div class="kv"><dt>SKU</dt><dd>{{ row.skuId }}</dd></div>
          <div class="kv"><dt>数量</dt><dd>{{ row.quantity }}</dd></div>
          <div class="kv"><dt>金额（分）</dt><dd>{{ row.amountCents }}</dd></div>
          <div class="kv"><dt>后端状态</dt><dd>{{ row.server?.status || '—' }}</dd></div>
          <div class="kv"><dt>后端用户</dt><dd>{{ row.server?.userId || '—' }}</dd></div>
          <div class="kv" style="grid-column: 1 / -1">
            <dt>最近一次裁决</dt>
            <dd style="font-family: inherit">{{ row.detail || '—' }}</dd>
          </div>
        </div>
      </article>
    </div>
  </section>
</template>
