<script setup>
import { computed } from 'vue'
import { state, switchTab } from './store.js'
import Catalog from './views/Catalog.vue'
import Orders from './views/Orders.vue'
import Ops from './views/Ops.vue'

const TABS = [
  { key: 'catalog', label: '商品目录' },
  { key: 'orders', label: '我的订单' },
  { key: 'ops', label: '运营自检' },
]

// 用"映射表 + 动态组件"而不是 vue-router：
// 这个控制台只有三个平级的只读/操作面板，没有嵌套路由、没有登录态、没有需要分享的深链接。
// 引入 router 会多出一层"URL 与状态谁说了算"的复杂度，而收益只有刷新后停在原页面 ——
// 那件事用一行 sessionStorage 就能补上（见 mount 时的 tab 恢复）。
const VIEWS = { catalog: Catalog, orders: Orders, ops: Ops }

const activeView = computed(() => VIEWS[state.tab] || Catalog)

const pendingCount = computed(() => state.myOrders.length)
</script>

<template>
  <div class="layout">
    <header class="topbar">
      <div class="brand">
        <span class="brand-mark">T</span>
        <span>
          TradeHub
          <span class="brand-sub">分布式电商交易订单中心</span>
        </span>
      </div>

      <nav class="tabs">
        <button
          v-for="t in TABS"
          :key="t.key"
          class="tab"
          :class="{ active: state.tab === t.key }"
          @click="switchTab(t.key)"
        >
          {{ t.label }}
          <span v-if="t.key === 'orders' && pendingCount" class="chip" style="margin-left: 6px">
            {{ pendingCount }}
          </span>
        </button>
      </nav>

      <span class="spacer" />
      <span class="env">{{ state.userId }}</span>
    </header>

    <main class="content">
      <component :is="activeView" />
    </main>

    <div class="toasts">
      <div v-for="t in state.toasts" :key="t.id" class="toast" :class="t.kind">{{ t.message }}</div>
    </div>
  </div>
</template>
