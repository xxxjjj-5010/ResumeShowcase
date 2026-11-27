import { reactive } from 'vue'

/**
 * 全局状态。
 *
 * ## 为什么"我的订单"存在浏览器里，而不是从后端查
 *
 * 因为这个后端的订单端口**刻意没有**"按用户列出订单"这个方法
 * （见 `OrderRepository` 的类注释：端口是业务契约，分页查询不属于它；
 * 订单表按 userId 分片，列表查询会跨分片）。
 * 为前端页面在端口上加一个跨分片查询，是让一次展示需求去反向定义领域契约 ——
 * 而那份契约的代价（跨分片合并、分页语义、缓存失效）会长期留在后端。
 *
 * 所以这里存的是"**本浏览器创建过的订单号**"，而每条订单的**当前状态仍然实时从后端读**
 * （`GET /api/orders/{orderId}`）。也就是说：状态永远是真的，只有"列出哪些订单"是本地记忆。
 * 刷新不丢、换浏览器会丢 —— 这与"游客购物车"是同一种语义，对演示而言足够，
 * 也不会让前端在数据库里留下任何不该有的查询路径。
 */

const ORDERS_KEY = 'tradehub.orders.v1'
const USER_KEY = 'tradehub.user.v1'

function loadOrders() {
  try {
    const raw = localStorage.getItem(ORDERS_KEY)
    if (!raw) return []
    const parsed = JSON.parse(raw)
    // 防御性校验：localStorage 里的东西可能被手改过、也可能是上一个版本的结构。
    // 一个坏条目不该让整个页面白屏，所以逐条过滤而不是整体信任。
    return Array.isArray(parsed)
      ? parsed.filter((o) => o && typeof o.orderId === 'string' && typeof o.skuId === 'string')
      : []
  } catch {
    return []
  }
}

function loadUser() {
  try {
    return localStorage.getItem(USER_KEY) || 'u-1001'
  } catch {
    return 'u-1001'
  }
}

/** 类目导航。key 与后端的 categoryId 一致；改这里不用改别处。 */
export const CATEGORIES = [
  { key: 'all', label: '全部商品' },
  { key: 'phone', label: '手机通讯' },
  { key: 'laptop', label: '电脑办公' },
  { key: 'tablet', label: '平板影音' },
  { key: 'audio', label: '耳机音箱' },
  { key: 'wearable', label: '智能穿戴' },
]

export const state = reactive({
  tab: 'catalog',
  userId: loadUser(),
  /** 本浏览器创建过的订单（最新在前）。只有 orderId 等快照，状态实时拉取。 */
  myOrders: loadOrders(),
  toasts: [],
  /** 顶栏筛选条件。放在这里是因为筛选栏在顶栏、结果在商品页，两者不是父子组件。 */
  category: 'all',
  keyword: '',
  /** 未提交的搜索词（输入框双向绑定，回车/点搜索才写进 state.keyword）。 */
  draftKeyword: '',
})

let toastSeq = 0

export function setUser(userId) {
  const id = (userId || '').trim()
  if (!id) return
  state.userId = id
  try {
    localStorage.setItem(USER_KEY, id)
  } catch {
    /* 隐私模式下写不进去，不影响本次会话 */
  }
}

export function rememberOrder(order) {
  if (!order || !order.orderId) return
  state.myOrders = [order, ...state.myOrders.filter((o) => o.orderId !== order.orderId)].slice(0, 50)
  persist()
}

export function forgetOrder(orderId) {
  state.myOrders = state.myOrders.filter((o) => o.orderId !== orderId)
  persist()
}

function persist() {
  try {
    localStorage.setItem(ORDERS_KEY, JSON.stringify(state.myOrders))
  } catch {
    /* 同上 */
  }
}

export function toast(message, kind = 'info', ttl = 3600) {
  const id = ++toastSeq
  state.toasts.push({ id, message, kind })
  setTimeout(() => {
    state.toasts = state.toasts.filter((t) => t.id !== id)
  }, ttl)
}

export function switchTab(tab) {
  state.tab = tab
}

/** 点类目：切到商品页并只留这个类目。 */
export function pickCategory(key) {
  state.category = key
  state.tab = 'catalog'
}

/** 提交搜索：输入框内容才生效（边打字边过滤会让翻页页码乱跳）。搜索是全站范围，不吃当前类目。 */
export function applySearch() {
  state.keyword = state.draftKeyword.trim()
  state.category = 'all'
  state.tab = 'catalog'
}

export function clearSearch() {
  state.draftKeyword = ''
  state.keyword = ''
}
