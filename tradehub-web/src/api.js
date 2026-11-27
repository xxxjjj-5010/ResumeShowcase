/**
 * 后端调用封装。
 *
 * 只做三件事，每一件都对应一个真实踩过的问题：
 *   1. 统一拆开 R 信封（{code, message, data, traceId, timestamp}）—— 让视图层拿到的
 *      永远是 data，而不是每个组件各写一遍 `body.data`；
 *   2. 把 `code !== 0` 变成异常 —— 这个后端的约定是"HTTP 200 也可能是业务失败"
 *      （见 OrderController 的注释：库存不足是一次成功的请求处理）。不在这里转成异常，
 *      调用方就会把一次失败当成功渲染；
 *   3. 保留 traceId —— 报错时把它显示出来，否则用户只会截图一句"系统繁忙"，
 *      而服务端日志里那条 traceId 才是唯一能定位到这次请求的线索。
 */

const BASE = import.meta.env.VITE_API_BASE ?? ''

export class ApiError extends Error {
  constructor(message, { code = null, traceId = null, status = 0 } = {}) {
    super(message)
    this.name = 'ApiError'
    this.code = code
    this.traceId = traceId
    this.status = status
  }
}

async function request(path, options = {}) {
  let res
  try {
    res = await fetch(BASE + path, {
      ...options,
      headers: { 'Content-Type': 'application/json', ...(options.headers || {}) },
    })
  } catch (e) {
    // 网络层失败（后端没起、代理没配对）：与"业务失败"必须分开，
    // 否则用户会看到一个业务错误码，而真正的问题是连不上。
    throw new ApiError('无法连接到后端，请确认服务已启动（默认 8081 端口）', { status: 0 })
  }

  if (!res.ok) {
    throw new ApiError(`请求失败：HTTP ${res.status}`, { status: res.status })
  }

  let body
  try {
    body = await res.json()
  } catch (e) {
    throw new ApiError('响应不是合法 JSON', { status: res.status })
  }

  if (body.code !== 0) {
    throw new ApiError(body.message || '请求失败', { code: body.code, traceId: body.traceId })
  }
  return body.data
}

export const api = {
  /** 商品目录（分页）。 */
  catalog: (page = 0, size = 20) => request(`/api/catalog?page=${page}&size=${size}`),

  /** 单个商品详情（走多级缓存的那条路径）。 */
  product: (skuId) => request(`/api/products/${encodeURIComponent(skuId)}`),

  /** 下单。返回 PlaceOrderResult：{orderId, accepted, messageId, detail, cause}。 */
  placeOrder: ({ userId, skuId, quantity, amountCents }) =>
    request('/api/orders', {
      method: 'POST',
      body: JSON.stringify({ userId, skuId, quantity, amountCents }),
    }),

  getOrder: (orderId) => request(`/api/orders/${encodeURIComponent(orderId)}`),

  /** 当前允许触发的事件（按钮由服务端给，前端不复制状态机）。 */
  actions: (orderId) => request(`/api/orders/${encodeURIComponent(orderId)}/actions`),

  /**
   * 施加一个事件。
   *
   * 四个端点形状完全一致，所以这里用一个映射表，而不是四个几乎一样的函数 ——
   * 那样每加一个事件就要改两处（后端 + 前端 API 层），而漏改的表现是
   * "按钮点了没反应"（404），排查方向会被引到路由配置上。
   */
  apply: (orderId, event) => {
    const map = {
      PAY_SUCCESS: 'pay',
      USER_CANCEL: 'cancel',
      SHIP: 'ship',
      CONFIRM_RECEIPT: 'confirm',
    }
    const action = map[event]
    if (!action) {
      return Promise.reject(new ApiError(`不支持的事件：${event}`))
    }
    return request(`/api/orders/${encodeURIComponent(orderId)}/${action}`, { method: 'POST' })
  },

  /** 库存闸门（Redis Lua 预扣）与订单生命周期的运行期计数。 */
  gateStats: () => request('/api/stock-gate/stats'),

  /** 装配与中间件自检（配置快照，不含业务计数）。 */
  diagnostics: () => request('/api/trade/diagnostics'),
}

/** 分转元，保留两位。金额在后端一律是"分"，前端只在展示时换算。 */
export function yuan(cents) {
  const n = Number(cents || 0) / 100
  return n.toLocaleString('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
}

/** 状态 -> 中文标签 + 配色类名。与后端 OrderStatus 一一对应。 */
export const STATUS = {
  CREATED: { label: '待支付', cls: 'created' },
  PAID: { label: '已支付', cls: 'paid' },
  SHIPPED: { label: '已发货', cls: 'shipped' },
  COMPLETED: { label: '已完成', cls: 'completed' },
  CANCELLED: { label: '已取消', cls: 'cancelled' },
  REFUNDING: { label: '退款中', cls: 'refunding' },
  REFUNDED: { label: '已退款', cls: 'refunded' },
}

export function statusOf(name) {
  return STATUS[name] || { label: name || '未知', cls: 'cancelled' }
}
