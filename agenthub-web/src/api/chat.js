import { request, readBody, unwrap, ApiError } from './http.js'
import { createSseParser } from './sse.js'

/**
 * 对话 API。
 *
 * <h2>为什么流式走 fetch 而不是 EventSource</h2>
 * 见 `sse.js` 顶部：正式入口是 POST（问题在请求体里），而 `EventSource` 只能 GET。
 * 后端另外留了一个 GET 版本（`/api/chat/stream?tenantId=&question=`）专门给"一行 URL 验链路"用，
 * 前端在这里不依赖它 —— 依赖它会逼着把问题塞进 URL（长度上限、被日志记录、被 Referer 泄漏）。
 */

/** 事件名常量：与前端渲染分支一一对应，写错名字会静默丢事件。 */
export const ChatEvent = {
  ROUND: 'round',
  STEP: 'step',
  FINISH: 'finish',
  DONE: 'done',
  ERROR: 'error',
}

/**
 * 流式对话。
 *
 * @param {object} p
 * @param {string} p.tenantId
 * @param {string} p.question
 * @param {string} [p.sessionId]
 * @param {string} [p.userId]
 * @param {(evt: {event: string, data: any}) => void} p.onEvent
 * @param {(err: ApiError) => void} [p.onError]
 * @param {AbortSignal} [p.signal]
 * @returns {Promise<{frames: number, done: object|null, error: ApiError|null}>}
 */
export async function streamChat({
  tenantId, question, sessionId, userId, onEvent, onError, signal,
}) {
  const response = await request('/api/chat/stream', {
    method: 'POST',
    body: { tenantId, question, sessionId, userId },
    headers: { Accept: 'text/event-stream' },
    signal,
    raw: true,
  })

  // 非 2xx：这里拿到的其实是 JSON 的 R<T>（例如限流 429、鉴权失败），不是事件流。
  // 必须单独处理 —— 否则会把它当成 SSE 去解帧，得到"一个事件都没有"的假象。
  if (!response.ok) {
    const payload = await readBody(response)
    await unwrap(payload, response.status) // 必定 reject
  }

  if (!response.body) {
    const err = new ApiError({ code: 'NO_STREAM', message: '后端没有返回流式响应体', httpStatus: response.status })
    if (onError) onError(err)
    return { frames: 0, done: null, error: err }
  }

  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8')
  let frameCount = 0
  let donePayload = null
  let streamError = null

  const parser = createSseParser({
    onEvent(frame) {
      frameCount += 1
      // data 是后端序列化好的 JSON（Map/Object）。但**不能假定它一定是 JSON** ——
      // 后端可能推纯文本（历史上 `R<String>` 的 data 就是字符串）。
      // 解析失败时把原文交出去，让渲染层决定怎么显示，而不是在这里吞掉。
      let data = frame.data
      try {
        data = JSON.parse(frame.data)
      } catch {
        /* 保留原文 */
      }

      if (frame.event === ChatEvent.DONE) donePayload = data
      if (frame.event === ChatEvent.ERROR) {
        // error 事件里的 code 是**后端显式给的**（见 ChatStreamController 的说明：
        // 只给 message 的话前端无法区分"跳登录"和"稍后重试"）。
        streamError = new ApiError({
          code: (data && data.code) || 'STREAM_ERROR',
          message: (data && data.message) || '对话失败',
          traceId: data && data.traceId,
        })
      }
      if (onEvent) onEvent({ event: frame.event, data })
    },
  })

  try {
    for (;;) {
      const { value, done } = await reader.read()
      if (done) break
      // stream: true —— 多字节 UTF-8（中文）可能被切在字节中间，必须让解码器自己兜住
      parser.push(decoder.decode(value, { stream: true }))
    }
    parser.push(decoder.decode())
    parser.flush()
  } catch (e) {
    if (e && e.name === 'AbortError') {
      // 用户主动停止：不是错误，但也没有 done
      return { frames: frameCount, done: donePayload, error: null, aborted: true }
    }
    throw e
  } finally {
    reader.releaseLock?.()
  }

  if (streamError && onError) onError(streamError)
  return { frames: frameCount, done: donePayload, error: streamError }
}

/** 非流式对话（`POST /api/chat/ask`）。给"不关心过程"的场景与对照用。 */
export function ask({ tenantId, question, sessionId, userId }) {
  return request('/api/chat/ask', {
    method: 'POST',
    body: { tenantId, question, sessionId, userId },
  })
}
