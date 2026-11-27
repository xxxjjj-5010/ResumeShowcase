<script setup>
import { session, TENANTS } from './store.js'
</script>

<template>
  <div class="layout">
    <header class="topbar">
      <div class="brand">AgentHub<small>企业知识库 · ReAct 智能体控制台</small></div>
      <nav class="nav">
        <RouterLink to="/chat">对话</RouterLink>
        <RouterLink to="/corpus">知识库</RouterLink>
        <RouterLink to="/documents">文档</RouterLink>
        <RouterLink to="/cache">语义缓存</RouterLink>
      </nav>
      <div class="identity">
        <label for="tenant">租户</label>
        <select id="tenant" v-model="session.tenantId" data-test="tenant-select">
          <option v-for="t in TENANTS" :key="t.id" :value="t.id">{{ t.label }}</option>
        </select>
        <span class="tag neutral" :title="session.sessionId">会话 {{ session.sessionId.slice(-6) }}</span>
      </div>
    </header>
    <main class="main">
      <RouterView />
    </main>
  </div>
</template>
