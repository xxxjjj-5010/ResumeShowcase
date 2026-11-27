<script setup>
import { computed, onMounted, ref } from 'vue'
import { api, ApiError, yuan } from '../api.js'
import { rememberOrder, setUser, state, switchTab, toast } from '../store.js'

const PAGE_SIZE = 12

const page = ref(0)
const items = ref([])
const total = ref(0)
const hasMore = ref(false)
const loading = ref(true)
const loadError = ref('')

/** 下单弹层。选中的商品 + 数量 + 提交中标志。 */
const selected = ref(null)
const quantity = ref(1)
const submitting = ref(false)

const amountCents = computed(() =>
  selected.value ? Number(selected.value.priceCents) * Math.max(1, Number(quantity.value) || 1) : 0,
)

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    const data = await api.catalog(page.value, PAGE_SIZE)
    items.value = data.items || []
    total.value = data.total || 0
    hasMore.value = Boolean(data.hasMore)
  } catch (e) {
    // 目录为空与"加载失败"必须区分：前者提示"还没有商品"，后者要让人去查后端。
    // 合成一个空列表会让一次后端故障看起来像"商城没上货"。
    loadError.value = e instanceof ApiError ? e.message : String(e)
    items.value = []
  } finally {
    loading.value = false
  }
}

function openBuy(product) {
  selected.value = product
  quantity.value = 1
}

function closeBuy() {
  if (submitting.value) return
  selected.value = null
}

async function submit() {
  if (!selected.value || submitting.value) return
  submitting.value = true
  try {
    setUser(state.userId)
    const result = await api.placeOrder({
      userId: state.userId,
      skuId: selected.value.skuId,
      quantity: Math.max(1, Number(quantity.value) || 1),
      amountCents: amountCents.value,
    })
    // 成功：把订单号记进"我的订单"，然后跳过去 —— 用户下一步本来就是去付款。
    rememberOrder({
      orderId: result.orderId,
      skuId: selected.value.skuId,
      title: selected.value.title,
      quantity: Math.max(1, Number(quantity.value) || 1),
      amountCents: amountCents.value,
      createdAt: new Date().toISOString(),
    })
    toast(`下单成功 ${result.orderId}`, 'ok')
    selected.value = null
    switchTab('orders')
  } catch (e) {
    // 库存不足是这里最常见的失败（A 段错误码，改数量就能成功），
    // 所以把后端给的人类可读 detail 直接展示 —— 它比"下单失败"有用得多。
    const msg = e instanceof ApiError ? e.message : String(e)
    toast(msg, 'err', 5000)
  } finally {
    submitting.value = false
  }
}

onMounted(load)
</script>

<template>
  <section>
    <div class="page-head">
      <div>
        <h1 class="page-title">商品目录</h1>
        <p class="page-desc">
          共 <b>{{ total }}</b> 件商品 · 数据来自 <code class="tiny">GET /api/catalog</code>
          （分页读路径，永不缓存）
        </p>
      </div>
      <span class="spacer" />
      <button class="btn btn-ghost btn-sm" :disabled="loading" @click="load">刷新</button>
    </div>

    <div v-if="loadError" class="empty">
      <strong>目录加载失败</strong>
      {{ loadError }}
    </div>

    <template v-else>
      <div v-if="loading" class="grid">
        <div v-for="i in 8" :key="i" class="skeleton" />
      </div>

      <div v-else-if="!items.length" class="empty">
        <strong>还没有商品</strong>
        服务端未预置商品数据（tradehub.product.seed-count = 0）
      </div>

      <div v-else class="grid">
        <article v-for="p in items" :key="p.skuId" class="product">
          <div class="product-top">
            <h3 class="product-title">{{ p.title }}</h3>
            <span class="chip">{{ p.categoryId || '未分类' }}</span>
          </div>
          <p class="product-desc">{{ p.description || '—' }}</p>
          <div class="product-foot">
            <span class="price"><small>¥</small>{{ yuan(p.priceCents) }}</span>
            <button class="btn btn-primary btn-sm" @click="openBuy(p)">购买</button>
          </div>
          <span class="chip" style="align-self: flex-start">{{ p.skuId }}</span>
        </article>
      </div>

      <div v-if="!loading && total > PAGE_SIZE" class="pager">
        <button class="btn btn-sm" :disabled="page === 0" @click="page--, load()">上一页</button>
        <span class="info">{{ page + 1 }} / {{ Math.max(1, Math.ceil(total / PAGE_SIZE)) }}</span>
        <button class="btn btn-sm" :disabled="!hasMore" @click="page++, load()">下一页</button>
      </div>
    </template>

    <!-- 下单弹层 -->
    <div v-if="selected" class="mask" @click.self="closeBuy">
      <div class="modal">
        <h3>{{ selected.title }}</h3>
        <p class="sub">{{ selected.skuId }} · 单价 ¥{{ yuan(selected.priceCents) }}</p>

        <div class="row" style="align-items: flex-end">
          <div class="field" style="flex: 1">
            <label>购买数量</label>
            <input v-model="quantity" class="input" type="number" min="1" max="999" />
          </div>
          <div class="field" style="flex: 1">
            <label>下单用户</label>
            <input
              :value="state.userId"
              class="input"
              placeholder="u-1001"
              @input="setUser($event.target.value)"
            />
          </div>
        </div>

        <div class="mt-16 row" style="justify-content: space-between">
          <span class="muted tiny">应付</span>
          <span class="price"><small>¥</small>{{ yuan(amountCents) }}</span>
        </div>

        <p class="tiny muted mt-16" style="margin-bottom: 0">
          下单会走「Redis Lua 预扣（若启用）→ 数据库行锁 → 事务消息」整条链路；
          库存不足会直接返回原因，改数量即可重试。
        </p>

        <div class="modal-actions">
          <button class="btn" :disabled="submitting" @click="closeBuy">取消</button>
          <button class="btn btn-primary" :disabled="submitting" @click="submit">
            {{ submitting ? '提交中…' : '确认下单' }}
          </button>
        </div>
      </div>
    </div>
  </section>
</template>
