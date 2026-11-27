import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

/**
 * 后端地址：与 tradehub-app/src/main/resources/application.yml 的 server.port 一致。
 * 用环境变量覆盖，便于把前端指到另一台实例（联调/演示时很常用）。
 */
const BACKEND = process.env.TRADEHUB_BACKEND || 'http://127.0.0.1:8081'

/**
 * 为什么必须有代理，而不是在后端加 CORS
 *
 * 生产形态是「前端产物由后端同源托管」：vite build 之后 dist/ 拷进
 * tradehub-app/src/main/resources/static/，浏览器只看到 8081 一个源，同源就没有跨域问题。
 * 既然生产不需要，就不该为了开发方便给后端加一个只服务于 devserver 的跨域白名单 ——
 * 那种配置一旦带上 '*' 被带到线上，等于把"谁能调我的交易接口"从网关手里拿走。
 *
 * 于是开发期用代理绕开跨域：浏览器只看得到 localhost:5173，请求由 Vite 转发，
 * 同源判定发生在 devserver 自己身上。
 */
const proxy = {
  '/api': { target: BACKEND, changeOrigin: true },
  '/actuator': { target: BACKEND, changeOrigin: true },
}

export default defineConfig({
  plugins: [vue()],
  // 相对路径产物：拷进后端 static/ 后，无论挂在 '/' 还是子路径都能用
  base: './',
  server: { port: 5174, proxy },
  preview: { port: 4174, proxy },
  build: {
    outDir: 'dist',
    // 关掉 sourcemap：构建产物里不该有源码，也让"产物里有没有源码"这件事可被检查
    sourcemap: false,
    chunkSizeWarningLimit: 800,
  },
})
