import { createApp } from 'vue'
import { createRouter, createWebHashHistory } from 'vue-router'
import App from './App.vue'
import ChatView from './views/ChatView.vue'
import CorpusView from './views/CorpusView.vue'
import CacheView from './views/CacheView.vue'
import DocumentsView from './views/DocumentsView.vue'
import './styles.css'

/**
 * 用 hash 路由（`createWebHashHistory`）而不是 history 路由，是一个**部署形态**决定：
 * 生产形态是"`dist/` 拷进后端 `static/`、由 Spring Boot 同源托管"。
 * history 路由要求服务端对任意深层路径都回落到 `index.html`
 * （需要给 Spring 加一个转发所有非 /api 路径的控制器）—— 为了一个前端路由去改后端路由表，
 * 收益远小于代价。hash 路由不需要服务端配合，拷到任何静态目录都能用。
 */
const router = createRouter({
  history: createWebHashHistory(),
  routes: [
    { path: '/', redirect: '/chat' },
    { path: '/chat', name: 'chat', component: ChatView, meta: { title: '对话' } },
    { path: '/corpus', name: 'corpus', component: CorpusView, meta: { title: '知识库' } },
    { path: '/cache', name: 'cache', component: CacheView, meta: { title: '语义缓存' } },
    { path: '/documents', name: 'documents', component: DocumentsView, meta: { title: '文档' } },
  ],
})

createApp(App).use(router).mount('#app')
