import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

/**
 * 后端地址：与 `agenthub-app/src/main/resources/application.yml` 的 `server.port` 保持一致。
 * 用环境变量覆盖，方便对照实验时把前端指到另一个实例。
 */
const BACKEND = process.env.AGENTHUB_BACKEND || 'http://127.0.0.1:8080'

/**
 * 代理配置。
 *
 * <h2>为什么必须有它</h2>
 * 后端**没有配置 CORS**（而且这是一个刻意的取舍，见报告 §1.20.1，不是疏漏）：
 * 生产形态是"前端产物由后端同源托管"（`dist/` 拷进 `static/`），同源就根本不需要 CORS。
 * 既然生产不需要，就不该为了开发方便给后端加一个只服务于 devserver 的跨域白名单 ——
 * 那种配置一旦带上 `*` 被带上线，会把"谁能调我的接口"这件事从网关手里拿走。
 *
 * <p>于是开发期用代理绕开跨域：浏览器只看得到 `localhost:5173`，请求由 Vite 转发给后端，
 * 同源判定发生在 devserver 自己身上。
 *
 * <p>`preview` 也要同一份代理：E2E 与"看构建产物"用的是 preview，不是 devserver。
 */
const proxy = {
  '/api': { target: BACKEND, changeOrigin: true },
  '/actuator': { target: BACKEND, changeOrigin: true },
}

export default defineConfig({
  plugins: [vue()],
  // 相对路径产物：拷进后端 static/ 后无论挂在 '/' 还是子路径都能用
  base: './',
  server: { port: 5173, proxy },
  preview: { port: 4173, proxy },
  build: {
    outDir: 'dist',
    // 关掉 sourcemap 不是省事，是要让"构建产物里有没有源码"这件事可被断言
    sourcemap: false,
    chunkSizeWarningLimit: 800,
  },
})
