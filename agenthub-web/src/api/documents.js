import { API_BASE, unwrap, readBody } from './http.js'

/**
 * 文档 API（`/api/documents`）。
 *
 * <h2>为什么这一组接口不走 `request()`，而是自己拼 fetch</h2>
 * 上传是 `multipart/form-data`，而 `request()` 一律会设 `Content-Type: application/json`。
 * 那条头一旦设上，浏览器就不再自动生成带 boundary 的 multipart 头，
 * 服务端会以"当前请求不是 multipart"拒掉 —— 报错跟文件本身毫无关系，很容易查错方向。
 * 所以上传必须让浏览器自己决定 Content-Type（**不要传** content-type）。
 *
 * <h2>为什么每个请求都要带 `X-Tenant-Id`</h2>
 * 文档端点把租户放在请求头里（其余端点放在请求体里）。这是新增端点的接入方式，
 * 后端 `TenantHeaderFilter` 只对 `/api/documents/**` 生效。
 * ⚠️ 后端对这个头**不做校验**：任何人带 `X-Tenant-Id: tenant-b` 都能冒充。
 * 它在这里的作用是"能当场演示跨租户被拒"，生产必须由网关鉴权后注入。
 */

const SCOPE = '/api/documents'

function jsonHeaders(tenantId, extra = {}) {
  return { Accept: 'application/json', 'X-Tenant-Id': tenantId, ...extra }
}

/** 上传一个文件。`chatId` 为空表示"租户级文档"（同租户任意会话可见）。 */
export async function uploadDocument({ tenantId, chatId, file }) {
  const form = new FormData()
  form.append('file', file)
  if (chatId) form.append('chatId', chatId)

  // 刻意不设 Content-Type：见文件头注释
  const res = await fetch(API_BASE + SCOPE, {
    method: 'POST',
    headers: jsonHeaders(tenantId),
    body: form,
  })
  return unwrap(await readBody(res), res.status)
}

/**
 * 申请下载地址。
 *
 * <p>这个调用是**唯一**能拿到内容入口的地方，也是归属校验发生的地方：
 * 后端在签发之前比对 `tenantId`（以及可选的 `chatId`），不符就抛 A0403。
 */
export async function presignDownload({ tenantId, docId, chatId }) {
  const query = chatId ? `?chatId=${encodeURIComponent(chatId)}` : ''
  const res = await fetch(`${API_BASE}${SCOPE}/${encodeURIComponent(docId)}/url${query}`, {
    headers: jsonHeaders(tenantId),
  })
  return unwrap(await readBody(res), res.status)
}

/** 元数据（受同样的归属约束：查不到与不属于你，对外都是"没有"）。 */
export async function documentMeta({ tenantId, docId }) {
  const res = await fetch(`${API_BASE}${SCOPE}/${encodeURIComponent(docId)}`, {
    headers: jsonHeaders(tenantId),
  })
  return unwrap(await readBody(res), res.status)
}

/** 自检计数：`denied > 0` 说明有人在试别人的文档。 */
export async function documentStats({ tenantId }) {
  const res = await fetch(`${API_BASE}${SCOPE}/stats`, { headers: jsonHeaders(tenantId) })
  return unwrap(await readBody(res), res.status)
}

/**
 * 把字节数变成人能读的大小。
 *
 * <p>不引第三方库：一个只有 6 行的函数换成 3 KB 的依赖，
 * 唯一收益是"边界情况更全"——而这里的边界（B / KB / MB）就是全部可能。
 */
export function formatBytes(bytes) {
  const n = Number(bytes)
  if (!Number.isFinite(n) || n < 0) return '—'
  if (n < 1024) return `${n} B`
  if (n < 1024 * 1024) return `${(n / 1024).toFixed(1)} KB`
  return `${(n / 1024 / 1024).toFixed(2)} MB`
}

/**
 * 把过期时刻变成"还剩多久"。
 *
 * <p>为什么要算相对时间：`expiresAt` 是服务端算的绝对时刻，而用户关心的是
 * "我现在点还来得及吗"。只显示绝对时刻会让每个人自己心算时区。
 */
export function remaining(expiresAt, now = Date.now()) {
  const t = Date.parse(expiresAt)
  if (!Number.isFinite(t)) return '—'
  const sec = Math.round((t - now) / 1000)
  if (sec <= 0) return '已过期'
  if (sec < 60) return `${sec} 秒后过期`
  return `${Math.round(sec / 60)} 分钟后过期`
}
