/**
 * HTTP 基础层：统一把后端 `R<T>` 解包，并把"失败"渲染成**可分流**的异常。
 *
 * <h2>为什么错误码要按前缀分流</h2>
 * 后端 `R.code` 是**字符串**，字母前缀承载责任方（A=调用方 / B=系统 / C=第三方，见
 * `AgentErrorCode`）。这个信息在前端是**有处置动作**的，不是装饰：
 *
 * <ul>
 *   <li>{@code A*}（未登录 / 越权 / 参数非法）→ 提示用户改，重试没有意义；</li>
 *   <li>{@code B*}（系统内部不健康）→ 可以重试，且应该把 traceId 报出来；</li>
 *   <li>{@code C*}（第三方/MCP 不可达）→ 可重试，但要提示"依赖方在抖"，别让用户以为是自己错。</li>
 * </ul>
 *
 * 如果只留一句 message，前端只能把所有失败渲染成同一个弹窗 —— 用户会对着"参数非法"
 * 反复点重试，而对着"第三方抖动"去改输入。所以这里宁可多一个字段。
 */

/** 与后端 `R.SUCCESS_CODE` 对应。 */
export const SUCCESS_CODE = '0'

/** 责任方分类。前端据此决定提示语气与是否给"重试"按钮。 */
export const Fault = {
  CALLER: 'caller',
  SYSTEM: 'system',
  THIRD_PARTY: 'thirdParty',
  UNKNOWN: 'unknown',
}

export function classifyFault(code) {
  if (typeof code !== 'string' || code.length === 0) return Fault.UNKNOWN
  const head = code[0].toUpperCase()
  if (head === 'A') return Fault.CALLER
  if (head === 'B') return Fault.SYSTEM
  if (head === 'C') return Fault.THIRD_PARTY
  return Fault.UNKNOWN
}

export class ApiError extends Error {
  constructor({ code, message, traceId, httpStatus, cause }) {
    super(message || `请求失败（code=${code}）`)
    this.name = 'ApiError'
    this.code = code || 'UNKNOWN'
    this.fault = classifyFault(this.code)
    this.traceId = traceId || null
    this.httpStatus = httpStatus ?? null
    this.cause = cause
  }

  /** 是否值得给用户一个"重试"按钮。调用方责任失败不该有 —— 它只会让人白点。 */
  get retryable() {
    return this.fault !== Fault.CALLER && this.httpStatus !== 400 && this.httpStatus !== 401 && this.httpStatus !== 403
  }

  /** 给界面看的一句话（带责任方口吻）。 */
  get display() {
    if (this.fault === Fault.CALLER) return this.message
    if (this.fault === Fault.SYSTEM) return `服务端异常：${this.message}`
    if (this.fault === Fault.THIRD_PARTY) return `依赖服务不可用：${this.message}`
    return this.message
  }
}

/** 后端根地址。默认空串 = 同源（生产形态）；开发期由 Vite 代理兜住。 */
export const API_BASE = (import.meta.env && import.meta.env.VITE_API_BASE) || ''

/**
 * 发一个请求并把 `R<T>` 解成 `T`。
 *
 * @param {string} path  形如 `/api/cache/stats`
 * @param {object} [opts] { method, body, headers, signal, raw }
 *        `raw: true` 时**不**解包、返回原始 Response（给 SSE 用）
 */
export async function request(path, opts = {}) {
  const { method = 'GET', body, headers = {}, signal, raw = false } = opts
  const init = { method, headers: { Accept: 'application/json', ...headers }, signal }
  if (body !== undefined) {
    init.headers['Content-Type'] = 'application/json;charset=utf-8'
    init.body = typeof body === 'string' ? body : JSON.stringify(body)
  }

  let response
  try {
    response = await fetch(API_BASE + path, init)
  } catch (e) {
    // fetch 只在网络层失败时 reject（DNS / 拒绝连接 / CORS / 被 abort）
    if (e && e.name === 'AbortError') throw e
    throw new ApiError({
      code: 'NETWORK',
      message: `连接不上后端（${path}）。确认服务已启动？`,
      cause: e,
    })
  }

  if (raw) return response

  return unwrap(await readBody(response), response.status)
}

/** 读响应体：优先 JSON，读不动就退回文本，再读不动给空串。 */
export async function readBody(response) {
  const text = await response.text().catch(() => '')
  if (text === '') return null
  try {
    return JSON.parse(text)
  } catch {
    return { __nonJson: text }
  }
}

/**
 * 把 `R<T>`（或非 R 形态）解成 `T` 或抛出 {@link ApiError}。
 *
 * 暴露成单独函数是为了可单测 —— 这一层的分支（成功 / 业务失败 / 非 R 响应）
 * 全部能用一个纯对象驱动，不需要起服务。
 */
export function unwrap(payload, httpStatus = 200) {
  // 情况一：非 JSON（例如 404 的白页、网关错误页）
  if (payload && typeof payload === 'object' && typeof payload.__nonJson === 'string') {
    return Promise.reject(new ApiError({
      code: 'BAD_RESPONSE',
      message: `响应不是 JSON（HTTP ${httpStatus}）：${payload.__nonJson.slice(0, 200)}`,
      httpStatus,
    }))
  }

  // 情况二：不是 R 形态
  if (!payload || typeof payload !== 'object' || !('code' in payload)) {
    if (httpStatus >= 400) {
      return Promise.reject(new ApiError({
        code: 'HTTP_' + httpStatus,
        message: `HTTP ${httpStatus}`,
        httpStatus,
      }))
    }
    return Promise.resolve(payload)
  }

  if (payload.code === SUCCESS_CODE) return Promise.resolve(payload.data)

  return Promise.reject(new ApiError({
    code: payload.code,
    message: payload.message,
    traceId: payload.traceId,
    httpStatus,
  }))
}
