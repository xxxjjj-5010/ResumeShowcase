<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import ProductArt from '../components/ProductArt.vue'
import { api, ApiError, yuan } from '../api.js'
import { clearSearch, rememberOrder, setUser, state, switchTab, toast } from '../store.js'

const PER_PAGE = 12

const all = ref([])
const loading = ref(true)
const loadError = ref('')
const page = ref(1)
const sort = ref('default')

const SORTS = [
  { key: 'default', label: '综合' },
  { key: 'sold', label: '销量' },
  { key: 'priceAsc', label: '价格 ↑' },
  { key: 'priceDesc', label: '价格 ↓' },
]

async function load() {
  loading.value = true
  loadError.value = ''
  try {
    // 一次取回在售商品（接口 size 上限 200），筛选 / 排序 / 翻页都在本地做：
    // 目录是 12~200 条量级的只读快照，一次取回比每翻一页往服务端跑一次更跟手。
    const data = await api.catalog(0, 200)
    all.value = data.items || []
  } catch (e) {
    // 目录为空与"加载失败"必须区分：合成一个空列表会让一次后端故障看起来像"商城没上货"。
    loadError.value = e instanceof ApiError ? e.message : String(e)
    all.value = []
  } finally {
    loading.value = false
  }
}

const filtered = computed(() => {
  let list = all.value
  if (state.category !== 'all') {
    list = list.filter((p) => p.categoryId === state.category)
  }
  const kw = state.keyword.trim().toLowerCase()
  if (kw) {
    // 搜索命中标题、品牌，以及运营维护的别名（"手表""降噪耳机"这类口语词）。
    list = list.filter((p) =>
      `${p.title} ${p.brand} ${(p.keywords || []).join(' ')}`.toLowerCase().includes(kw),
    )
  }
  const copy = [...list]
  if (sort.value === 'sold') copy.sort((a, b) => b.sold30d - a.sold30d)
  else if (sort.value === 'priceAsc') copy.sort((a, b) => a.priceCents - b.priceCents)
  else if (sort.value === 'priceDesc') copy.sort((a, b) => b.priceCents - a.priceCents)
  return copy
})

const pageCount = computed(() => Math.max(1, Math.ceil(filtered.value.length / PER_PAGE)))

const shown = computed(() =>
  filtered.value.slice((page.value - 1) * PER_PAGE, page.value * PER_PAGE),
)

/** 页码按钮：超过 7 页时只显示当前页附近的窗口，避免页码条换行。 */
const pageList = computed(() => {
  const n = pageCount.value
  if (n <= 7) return Array.from({ length: n }, (_, i) => i + 1)
  const start = Math.max(1, Math.min(page.value - 3, n - 6))
  return Array.from({ length: 7 }, (_, i) => start + i)
})

watch([() => state.category, () => state.keyword, sort], () => {
  page.value = 1
})

/** 万位缩写：128400 -> 12.8万。评价数动辄六位，原样写会撑破卡片。 */
function compact(n) {
  const v = Number(n || 0)
  if (v >= 10000) {
    return (v / 10000).toFixed(1).replace(/\.0$/, '') + '万'
  }
  return String(v)
}

/* ---------------- 下单 ---------------- */

const selected = ref(null)
const quantity = ref(1)
const submitting = ref(false)
const placed = ref(null)

const amountCents = computed(() =>
  selected.value ? Number(selected.value.priceCents) * Math.max(1, Number(quantity.value) || 1) : 0,
)

function openBuy(product) {
  selected.value = product
  quantity.value = 1
  placed.value = null
}

function closeBuy() {
  if (submitting.value) return
  selected.value = null
}

function step(delta) {
  const next = Math.max(1, Number(quantity.value) || 1) + delta
  quantity.value = Math.min(999, next)
}

async function submit() {
  if (!selected.value || submitting.value) return
  submitting.value = true
  try {
    setUser(state.userId)
    const qty = Math.max(1, Number(quantity.value) || 1)
    const result = await api.placeOrder({
      userId: state.userId,
      skuId: selected.value.skuId,
      quantity: qty,
      amountCents: amountCents.value,
    })
    rememberOrder({
      orderId: result.orderId,
      skuId: selected.value.skuId,
      title: selected.value.title,
      quantity: qty,
      amountCents: amountCents.value,
      createdAt: new Date().toISOString(),
    })
    placed.value = result
  } catch (e) {
    // 库存不足是这里最常见的失败，后端给的是人类可读原因，直接展示 ——
    // 它比"下单失败"有用得多。
    toast(e instanceof ApiError ? e.message : String(e), 'err', 5000)
  } finally {
    submitting.value = false
  }
}

function goOrders() {
  selected.value = null
  switchTab('orders')
}

onMounted(load)
</script>

<template>
  <section>
    <!-- 排序 / 结果条 -->
    <div class="toolbar">
      <div class="sorts">
        <button
          v-for="s in SORTS"
          :key="s.key"
          class="sort"
          :class="{ on: sort === s.key }"
          @click="sort = s.key"
        >
          {{ s.label }}
        </button>
      </div>

      <button v-if="state.keyword" class="kw-chip" @click="clearSearch">
        “{{ state.keyword }}” <span class="kw-x">✕</span>
      </button>

      <span class="spacer" />
      <span class="result-note">共 <b>{{ filtered.length }}</b> 件商品</span>
    </div>

    <div v-if="loadError" class="blank">
      <strong>商品加载失败</strong>
      <p>{{ loadError }}</p>
      <button class="btn" @click="load">重试</button>
    </div>

    <template v-else>
      <div v-if="loading" class="grid">
        <div v-for="i in 8" :key="i" class="sk" />
      </div>

      <div v-else-if="!shown.length" class="blank">
        <strong>没有找到符合条件的商品</strong>
        <p>换个关键词，或者看看全部商品</p>
        <button class="btn" @click="clearSearch(); state.category = 'all'">查看全部</button>
      </div>

      <div v-else class="grid">
        <article
          v-for="p in shown"
          :key="p.skuId"
          class="pv"
          tabindex="0"
          @click="openBuy(p)"
          @keyup.enter="openBuy(p)"
        >
          <div
            class="pv-thumb"
            :class="{ 'has-photo': p.image }"
            :style="p.image ? null : { background: p.accent }"
          >
            <span class="pv-flag">自营</span>
            <img
              v-if="p.image"
              class="pv-img"
              :src="p.image"
              :alt="p.title"
              loading="lazy"
              @error="p.image = ''"
            />
            <ProductArt v-else :category="p.categoryId" />
          </div>

          <div class="pv-body">
            <div class="pv-price"><small>¥</small>{{ yuan(p.priceCents) }}</div>
            <h3 class="pv-title">{{ p.title }}</h3>

            <p v-if="p.rating" class="pv-meta">
              <b>{{ p.rating }}</b> 分
              <span class="sep">·</span>{{ compact(p.reviews) }}人评价
              <span class="sep">·</span>月销 {{ compact(p.sold30d) }}
            </p>
            <p v-else class="pv-meta">{{ p.categoryId }}</p>

            <div class="pv-tags">
              <span v-for="t in p.tags" :key="t" class="pv-tagline">{{ t }}</span>
            </div>
          </div>
        </article>
      </div>

      <div v-if="!loading && pageCount > 1" class="pager">
        <button class="pg" :disabled="page === 1" @click="page--">上一页</button>
        <button
          v-for="n in pageList"
          :key="n"
          class="pg"
          :class="{ on: n === page }"
          @click="page = n"
        >
          {{ n }}
        </button>
        <button class="pg" :disabled="page === pageCount" @click="page++">下一页</button>
      </div>
    </template>

    <!-- 下单 -->
    <div v-if="selected" class="mask" @click.self="closeBuy">
      <div class="dlg">
        <button class="dlg-x" aria-label="关闭" @click="closeBuy">✕</button>

        <div v-if="placed" class="ok">
          <div class="ok-mark">✓</div>
          <h3>订单已创建</h3>
          <p class="ok-id">{{ placed.orderId }}</p>
          <p class="ok-detail"><span class="pill created"><span class="pill-dot" />待支付</span></p>
          <div class="ok-sum">
            <span>应付金额</span>
            <b>¥{{ yuan(amountCents) }}</b>
          </div>
          <div class="dlg-actions">
            <button class="btn" @click="closeBuy">继续购物</button>
            <button class="btn btn-buy" @click="goOrders">去支付</button>
          </div>
        </div>

        <div v-else class="dlg-grid">
          <div
            class="dlg-thumb"
            :class="{ 'has-photo': selected.image }"
            :style="selected.image ? null : { background: selected.accent }"
          >
            <img
              v-if="selected.image"
              class="dlg-img"
              :src="selected.image"
              :alt="selected.title"
              @error="selected.image = ''"
            />
            <ProductArt v-else :category="selected.categoryId" />
          </div>

          <div class="dlg-info">
            <h2>{{ selected.title }}</h2>
            <p class="dlg-sell">{{ selected.description }}</p>

            <div class="dlg-tags">
              <span v-for="t in selected.tags" :key="t" class="pv-tagline">{{ t }}</span>
            </div>

            <div class="dlg-price">
              <small>¥</small>{{ yuan(selected.priceCents) }}
              <span class="dlg-price-note">/ 件</span>
            </div>

            <dl class="dlg-kv">
              <dt>品牌</dt><dd>{{ selected.brand || '—' }}</dd>
              <dt>编号</dt><dd class="mono">{{ selected.skuId }}</dd>
            </dl>

            <div class="dlg-row">
              <span class="dlg-label">数量</span>
              <div class="stepper">
                <button :disabled="quantity <= 1" @click="step(-1)">−</button>
                <input v-model.number="quantity" type="number" min="1" max="999" />
                <button @click="step(1)">＋</button>
              </div>
            </div>

            <div class="dlg-row">
              <span class="dlg-label">账号</span>
              <input
                :value="state.userId"
                class="input input-sm"
                placeholder="u-1001"
                @input="setUser($event.target.value)"
              />
            </div>

            <div class="dlg-total">
              <span>应付</span>
              <b class="dlg-total-num">¥{{ yuan(amountCents) }}</b>
            </div>

            <div class="dlg-actions">
              <button class="btn" :disabled="submitting" @click="closeBuy">取消</button>
              <button class="btn btn-buy" :disabled="submitting" @click="submit">
                {{ submitting ? '提交中…' : '提交订单' }}
              </button>
            </div>
          </div>
        </div>
      </div>
    </div>
  </section>
</template>
