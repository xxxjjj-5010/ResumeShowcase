<script setup>
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { api, ApiError } from '../api.js'
import { toast } from '../store.js'

/**
 * 运营自检：把"这套系统现在是什么形态、跑了多少"变成可读的数字。
 *
 * 两个数据源刻意分开（理由见 StockGateController 的类注释）：
 *   /api/stock-gate/stats   运行期计数（会随业务量变化）
 *   /api/trade/diagnostics  装配形态（配置快照，可在任意时刻 diff）
 */
const gate = ref(null)
const diag = ref(null)
const error = ref('')
const loading = ref(false)
const auto = ref(false)
const showRaw = ref(false)

let timer = null

async function load() {
  loading.value = true
  error.value = ''
  try {
    const [g, d] = await Promise.all([api.gateStats(), api.diagnostics()])
    gate.value = g
    diag.value = d
  } catch (e) {
    error.value = e instanceof ApiError ? e.message : String(e)
  } finally {
    loading.value = false
  }
}

function toggleAuto() {
  auto.value = !auto.value
  if (auto.value) {
    timer = setInterval(load, 3000)
    toast('已开启自动刷新（3 秒）', 'ok')
  } else {
    clearInterval(timer)
    timer = null
  }
}

const rejectPct = computed(() =>
  gate.value ? (Number(gate.value.rejectRatio || 0) * 100).toFixed(1) : '0.0',
)

/** diagnostics 里最值得一眼看到的几项（其余放原始 JSON）。 */
const diagHighlights = computed(() => {
  if (!diag.value) return []
  const flat = []
  const walk = (obj, prefix = '') => {
    for (const [k, v] of Object.entries(obj || {})) {
      const key = prefix ? `${prefix}.${k}` : k
      if (v && typeof v === 'object' && !Array.isArray(v)) {
        walk(v, key)
      } else if (v === null || typeof v !== 'object') {
        flat.push({ key, value: String(v) })
      }
    }
  }
  walk(diag.value)
  return flat.slice(0, 40)
})

onMounted(load)
onUnmounted(() => {
  if (timer) clearInterval(timer)
})
</script>

<template>
  <section>
    <div class="page-head">
      <div>
        <h1 class="page-title">运营自检</h1>
        <p class="page-desc">
          库存闸门与订单生命周期的实时计数 · 装配形态快照
        </p>
      </div>
      <span class="spacer" />
      <button class="btn btn-sm" :class="{ 'btn-primary': auto }" @click="toggleAuto">
        {{ auto ? '停止自动刷新' : '自动刷新' }}
      </button>
      <button class="btn btn-ghost btn-sm" :disabled="loading" @click="load">刷新</button>
    </div>

    <div v-if="error" class="empty mb-12">
      <strong>读取失败</strong>
      {{ error }}
    </div>

    <!-- 闸门 -->
    <h2 class="page-title" style="font-size: 15px; margin: 4px 0 10px">库存准入闸门（Redis Lua 预扣）</h2>

    <div v-if="gate" class="stats">
      <div class="stat">
        <div class="stat-label">闸门状态</div>
        <div class="stat-value" :class="gate.active ? 'ok' : 'warn'">
          {{ gate.active ? '已启用' : '未启用' }}
        </div>
        <div class="stat-hint">
          {{ gate.active ? 'Lua 预扣 + 行锁兜底' : '仅数据库行锁（默认形态）' }}
        </div>
      </div>
      <div class="stat">
        <div class="stat-label">闸门放行</div>
        <div class="stat-value">{{ gate.admitted }}</div>
        <div class="stat-hint">进入数据库的请求</div>
      </div>
      <div class="stat">
        <div class="stat-label">挡在数据库之前</div>
        <div class="stat-value warn">{{ gate.rejected }}</div>
        <div class="stat-hint">未占用任何数据库连接</div>
      </div>
      <div class="stat">
        <div class="stat-label">拒绝占比</div>
        <div class="stat-value">{{ rejectPct }}%</div>
        <div class="stat-hint">rejected / 全部请求</div>
      </div>
      <div class="stat">
        <div class="stat-label">旁路</div>
        <div class="stat-value">{{ gate.bypassed }}</div>
        <div class="stat-hint">Redis 不可用 / 未预热</div>
      </div>
      <div class="stat">
        <div class="stat-label">闸门故障</div>
        <div class="stat-value" :class="gate.errors > 0 ? 'danger' : 'ok'">{{ gate.errors }}</div>
        <div class="stat-hint">不为 0 说明 Redis 侧有问题</div>
      </div>
      <div class="stat">
        <div class="stat-label">归还 / 转实扣</div>
        <div class="stat-value">{{ gate.released }} / {{ gate.committed }}</div>
        <div class="stat-hint">取消关单 / 支付成功</div>
      </div>
      <div class="stat">
        <div class="stat-label">执行器侧拒绝</div>
        <div class="stat-value" :class="gate.executorRejected !== gate.rejected ? 'warn' : ''">
          {{ gate.executorRejected }}
        </div>
        <div class="stat-hint">
          {{ gate.executorRejected === gate.rejected ? '与闸门一致' : '与闸门不一致，影子可能偏乐观' }}
        </div>
      </div>
    </div>

    <!-- 生命周期 -->
    <h2 class="page-title" style="font-size: 15px; margin: 22px 0 10px">订单生命周期</h2>
    <div v-if="gate?.lifecycle" class="stats">
      <div class="stat">
        <div class="stat-label">事件生效</div>
        <div class="stat-value ok">{{ gate.lifecycle.applied }}</div>
        <div class="stat-hint">支付 / 取消 / 发货 / 收货</div>
      </div>
      <div class="stat">
        <div class="stat-label">状态不允许</div>
        <div class="stat-value">{{ gate.lifecycle.statusIllegal }}</div>
        <div class="stat-hint">被状态机拒绝（业务结论）</div>
      </div>
      <div class="stat">
        <div class="stat-label">CAS 失手</div>
        <div class="stat-value">{{ gate.lifecycle.casLost }}</div>
        <div class="stat-hint">并发下输掉裁决</div>
      </div>
      <div class="stat">
        <div class="stat-label">库存副作用失败</div>
        <div class="stat-value" :class="gate.lifecycle.stockFailures > 0 ? 'danger' : 'ok'">
          {{ gate.lifecycle.stockFailures }}
        </div>
        <div class="stat-hint">不为 0 就需要对账</div>
      </div>
      <div class="stat">
        <div class="stat-label">分布式锁</div>
        <div class="stat-value" :class="gate.lifecycle.lockAvailable ? 'ok' : ''">
          {{ gate.lifecycle.lockAvailable ? 'Redisson' : '未装配' }}
        </div>
        <div class="stat-hint">
          {{ gate.lifecycle.lockAvailable ? '看门狗续期' : '仅 CAS 裁决（仍然正确）' }}
        </div>
      </div>
    </div>

    <!-- 装配快照 -->
    <h2 class="page-title" style="font-size: 15px; margin: 22px 0 10px">装配形态</h2>
    <div class="card card-pad">
      <div class="row" style="justify-content: space-between">
        <span class="muted tiny">
          <code>GET /api/trade/diagnostics</code> · {{ diagHighlights.length }} 项（截取前 40）
        </span>
        <button class="btn btn-sm btn-ghost" @click="showRaw = !showRaw">
          {{ showRaw ? '看摘要' : '看原始 JSON' }}
        </button>
      </div>

      <pre v-if="showRaw" class="code mt-16">{{ JSON.stringify(diag, null, 2) }}</pre>
      <div v-else class="order-detail mt-16" style="border-top: 0; padding-top: 0">
        <div v-for="h in diagHighlights" :key="h.key" class="kv">
          <dt>{{ h.key }}</dt>
          <dd>{{ h.value }}</dd>
        </div>
      </div>
    </div>
  </section>
</template>
