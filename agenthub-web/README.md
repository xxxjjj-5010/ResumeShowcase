# AgentHub 控制台（`agenthub-web`）

AgentHub 的 Vue 3 前端。三个页面：**对话**（SSE 流式 ReAct 轨迹）、**知识库**（语料增删/重建索引）、**语义缓存**（计数与标定参数）。

## 怎么跑

```powershell
# 1) 装依赖（首次）
npm install --registry=https://registry.npmmirror.com

# 2) 开发：devserver + 代理到后端 :8080
npm run dev            # http://localhost:5173

# 3) 生产：构建 → 由后端同源托管
npm run build          # 产出 dist/
java -jar ../../agenthub/agenthub-app/target/agenthub-app-1.0.0-SNAPSHOT.jar
# 然后直接访问 http://127.0.0.1:8080/
```

> **★ 2026-10-10 起，第 3 步不再需要 `--spring.web.resources.static-locations=` 了。**
> `agenthub-app/pom.xml` 现在会在 `process-resources` 阶段把本目录的 `dist/` 并进
> `classes/static/`，**`mvn package` 产出的 jar 自带界面**，`GET /` 直接就是控制台。
> 顺序因此是固定的：**先 `npm run build`，再 `mvn package`** ——
> 反过来的话打出来的 jar 里没有界面（Maven 只会打一句 `skip non existing resourceDirectory`
> 然后静默跳过，不会失败）。
>
> `agenthub/run-app.ps1` 会在启动前检查 `dist` 是否存在并明确提示，所以这条顺序即使忘了也不会静默。

## 验证

```powershell
npm test               # 纯函数单测（SSE 帧解析 / R<T> 解包），Node 自带 runner，零测试框架依赖
npm run e2e            # 真浏览器端到端（Edge via playwright-core），需后端已在 8080 运行
```

`npm run e2e` 会：开场清空语义缓存（**状态归零，保证可重跑**）→ 提问并断言推理轨迹真的逐条渲染 →
再问同一句断言命中缓存 → 知识库页写入/删除一篇并断言篇数变化 → 缓存页断言**精确**的 2 次查找 / 1 次命中 →
断言静态资源全 200 且 CSS 真的生效。截图与结果写到 `e2e/artifacts/`。

## 三个刻意的取舍

1. **没有 CORS 配置，也不加。** 生产形态是"dist 由后端同源托管"，同源就不需要 CORS。
   开发期用 Vite 代理绕开跨域。理由见 `vite.config.js` 注释 —— 为一个只服务 devserver 的
   跨域白名单去改后端，一旦 `*` 被带上线，等于把"谁能调我的接口"从网关手里拿走。
2. **hash 路由（`createWebHashHistory`）。** history 路由要求服务端对任意深层路径回落到 `index.html`，
   那要给后端加一条转发规则。为一个前端路由去改后端路由表，收益小于代价。
3. **`playwright-core` + 系统 Edge，不用 `playwright`。** 后者会下载约 130MB 浏览器，
   而本机已有 Edge。这让"能不能验"不依赖能否访问浏览器 CDN。

## 依赖

运行时只两个：`vue`、`vue-router`。构建 `vite` + `@vitejs/plugin-vue`，测试 Node 自带 runner，
端到端 `playwright-core`（不下载浏览器）。**没有状态管理库、没有 UI 组件库、没有 CSS 框架。**
