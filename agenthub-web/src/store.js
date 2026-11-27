import { reactive } from 'vue'

/**
 * 共享身份状态。
 *
 * <h2>为什么不用 Pinia</h2>
 * 这个应用真正需要跨页面共享的东西只有"当前是谁在问"（租户 / 用户 / 会话）——
 * 三个字段。为一个 reactive 对象引一个状态管理库，是拿依赖换"看起来更规范"。
 * Vue 3 的 `reactive` 本身就是响应式的，放在模块顶层就是一个天然的全局单例。
 *
 * <h2>租户为什么能选</h2>
 * ⚠️ 生产环境**不该由前端传 tenantId**（后端注释里写明了：应从 JWT 解析后落到
 * `TenantContext`；留成入参是为了本地不用签发 Token 就能验证）。
 * 这里做成可切换，是为了能**当场演示"同一句话在不同租户下答案不同"** ——
 * 跨租户隔离是本工程一条重要的验收项，界面上能直接看见才算方便核对。
 * 照搬上生产时，这个下拉必须删掉、改为从登录态取。
 */
export const session = reactive({
  tenantId: 'tenant-a',
  userId: 'web-demo',
  sessionId: makeSessionId(),
})

/** 可选租户：与后端 `SeedKnowledge` 的种子数据一致（tenant-a 11 篇 / tenant-b 2 篇）。 */
export const TENANTS = [
  { id: 'tenant-a', label: 'tenant-a（甲公司）' },
  { id: 'tenant-b', label: 'tenant-b（乙公司）' },
]

export function makeSessionId() {
  const rand = Math.random().toString(36).slice(2, 10)
  return `web-${Date.now().toString(36)}-${rand}`
}
