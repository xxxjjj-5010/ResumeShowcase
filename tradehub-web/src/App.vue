<script setup>
import { computed } from 'vue'
import { CATEGORIES, applySearch, pickCategory, state, switchTab } from './store.js'
import Catalog from './views/Catalog.vue'
import Orders from './views/Orders.vue'
import Ops from './views/Ops.vue'

// 三个平级面板，用映射表 + 动态组件，不引 vue-router：
// 没有嵌套路由、没有登录态、没有需要分享的深链接，路由只会多一层"URL 与状态谁说了算"。
const VIEWS = { catalog: Catalog, orders: Orders, ops: Ops }

const activeView = computed(() => VIEWS[state.tab] || Catalog)

const pendingCount = computed(() => state.myOrders.length)

function go(tab) {
  switchTab(tab)
}
</script>

<template>
  <div class="app">
    <header class="hdr">
      <div class="hdr-main">
        <button class="logo" @click="go('catalog')">
          <span class="logo-mark">T</span>
          <span class="logo-text">TradeHub<em>优选</em></span>
        </button>

        <form class="search" @submit.prevent="applySearch">
          <input
            v-model="state.draftKeyword"
            class="search-input"
            type="search"
            placeholder="搜索商品或品牌，如 iPhone、小米"
          />
          <button class="search-btn" type="submit">搜索</button>
        </form>

        <nav class="hdr-nav">
          <button class="hn" :class="{ on: state.tab === 'orders' }" @click="go('orders')">
            我的订单
            <span v-if="pendingCount" class="hn-badge">{{ pendingCount }}</span>
          </button>
          <button class="hn" :class="{ on: state.tab === 'ops' }" @click="go('ops')">运营自检</button>
          <span class="who">{{ state.userId }}</span>
        </nav>
      </div>

      <div class="catbar">
        <button
          v-for="c in CATEGORIES"
          :key="c.key"
          class="cat"
          :class="{ on: state.category === c.key }"
          @click="pickCategory(c.key)"
        >
          {{ c.label }}
        </button>
      </div>
    </header>

    <main class="content">
      <component :is="activeView" />
    </main>

    <footer class="foot">
      <span>TradeHub · 分布式电商交易订单中心</span>
    </footer>

    <div class="toasts">
      <div v-for="t in state.toasts" :key="t.id" class="toast" :class="t.kind">{{ t.message }}</div>
    </div>
  </div>
</template>
