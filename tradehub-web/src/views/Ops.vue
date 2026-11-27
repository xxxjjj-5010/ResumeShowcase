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

/**
 * 把扁平快照按第一个点号分组。
 * 配置项天然是 a.b.c 的形状，四十行平铺没人看得下去；按前缀分组之后，
 * "交易执行器 / 消费者 / 超时关单 / 本地消息表"各自成块，一眼能定位到出问题的子系统。
 */
const diagGroups = computed(() => {
  if (!diag.value) return []

  /** 数组/对象只给规模，不铺内容 —— 铺开会变成一屏 "[object Object]"，要看细节走原始 JSON。 */
  const brief = (v) => {
    if (Array.isArray(v)) return v.length ? `${v.length} 项` : '空'
    if (v && typeof v === 'object') return `${Object.keys(v).length} 字段`
    return String(v)
  }

  const flat = []
  const walk = (obj, prefix = '') => {
    for (const [k, v] of Object.entries(obj || {})) {
      const key = prefix ? `${prefix}.${k}` : k
      if (v && typeof v === 'object' && !Array.isArray(v)) {
        walk(v, key)
      } else {
        flat.push([key, brief(v)])
      }
    }
  }
  walk(diag.value)

  const map = new Map()
  for (const [key, value] of flat) {
    const dot = key.indexOf('.')
    const group = dot > 0 ? key.slice(0, dot) : '运行期'
    const name = dot > 0 ? key.slice(dot + 1) : key
    if (!map.has(group)) map.set(group, [])
    map.get(group).push({ name, value })
  }
  return [...map.entries()].map(([group, rows]) => ({ group, rows }))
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
          {{ gate ? (gate.active ? '库存闸门已启用' : '库存闸门未启用') : '正在读取' }}
          · 订单生命周期计数 · 装配形态快照
        </p>
      </div>
      <span class="spacer" />
      <button class="btn btn-sm" :class="{ 'btn-primary': auto }" @click="toggleAuto">
        {{ auto ? '停止自动刷新' : '自动刷新' }}
      </button>
      <button class="btn btn-sm" :disabled="loading" @click="load">刷新</button>
    </div>

    <div v-if="error" class="blank mb-12">
      <strong>读取失败</strong>
      <p>{{ error }}</p>
      <button class="btn" @click="load">重试</button>
    </div>

    <h2 class="sec-title">库存准入闸门（Redis Lua 预扣）</h2>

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

    <h2 class="sec-title">订单生命周期</h2>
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

    <h2 class="sec-title">装配形态</h2>

    <div class="row" style="justify-content: space-between; margin-bottom: 10px">
      <span class="muted tiny">
        {{ diagGroups.length }} 组 · <code>GET /api/trade/diagnostics</code>
      </span>
      <button class="btn btn-sm" @click="showRaw = !showRaw">
        {{ showRaw ? '看分组' : '看原始 JSON' }}
      </button>
    </div>

    <pre v-if="showRaw" class="code">{{ JSON.stringify(diag, null, 2) }}</pre>

    <div v-else class="diag">
      <section v-for="g in diagGroups" :key="g.group" class="diag-card">
        <h3>{{ g.group }}</h3>
        <dl>
          <template v-for="r in g.rows" :key="r.name">
            <dt>{{ r.name }}</dt>
            <dd>{{ r.value }}</dd>
          </template>
        </dl>
      </section>
    </div>
  </section>
</template>
