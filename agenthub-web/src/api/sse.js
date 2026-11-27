/**
 * SSE（Server-Sent Events）帧解析器。
 *
 * <h2>为什么手写而不引 eventsource / @microsoft/fetch-event-source</h2>
 * 浏览器的 `EventSource` **只能发 GET**，而本工程推荐的正式入口是
 * `POST /api/chat/stream`（问题要放请求体，不该塞进 URL）—— 所以只能用 `fetch` 读流再自己解帧。
 * 而"自己解帧"这件事的难点**不在 happy path**，在下面这四种真实发生的情况：
 *
 * <ol>
 *   <li><b>帧被网络切成两半。</b> `data: {"round":1}` 可能先到 `data: {"ro`，
 *       下一个 chunk 才补齐。任何"收到 chunk 就 JSON.parse"的写法都会间歇性失败 ——
 *       而且因为 TCP 分片取决于包大小和时机，它**在本地几乎不复现**。</li>
 *   <li><b>一个 chunk 里有多个帧。</b> 服务端连着推了 `round` 和 `step`，可能一起到达。</li>
 *   <li><b>心跳注释。</b> 空闲期服务端会写 `:keepalive`，它**不是帧**，不能当成空事件派发。</li>
 *   <li><b>行尾</b>可能是 `\n`、`\r\n` 或（少见）`\r`。</li>
 * </ol>
 *
 * 所以这里实现的是"**字节流进、帧出**"的增量状态机：`push(chunk)` 只负责把完整的行喂给
 * 逐行状态机，**最后一段不完整的行永远留在内部缓冲里等下一次 push**。
 * 纯函数、零依赖、可在 node 里直接单测（见 `tests/sse.test.mjs`）。
 */

/** 行分隔符探测：返回 {index, length}，找不到返回 -1。 */
function findLineBreak(s) {
  for (let i = 0; i < s.length; i++) {
    const c = s[i];
    if (c === '\n') return { index: i, length: 1 };
    if (c === '\r') {
      // 行尾可能是 \r\n。若 \r 正好在缓冲末尾，**必须等下一个 chunk** ——
      // 否则会把 \r\n 当成两个行尾，多派发一个空帧出来。
      if (i === s.length - 1) return null;
      return { index: i, length: s[i + 1] === '\n' ? 2 : 1 };
    }
  }
  return -1
}

/**
 * 建一个解析器。
 *
 * @param {(frame: {event: string, data: string}) => void} onEvent  收到一个完整帧时回调
 * @param {(comment: string) => void} [onComment]                   收到注释行（心跳）时回调
 */
export function createSseParser({ onEvent, onComment } = {}) {
  if (typeof onEvent !== 'function') {
    throw new TypeError('createSseParser 需要 onEvent 回调')
  }

  let buffer = ''
  let eventName = ''
  let dataLines = []

  function reset() {
    eventName = ''
    dataLines = []
  }

  function dispatch() {
    // 纯注释块（例如心跳后跟一个空行）不产生任何帧
    if (eventName === '' && dataLines.length === 0) {
      reset()
      return
    }
    onEvent({
      // 没有 event: 字段时按 SSE 规范缺省为 message
      event: eventName === '' ? 'message' : eventName,
      data: dataLines.join('\n'),
    })
    reset()
  }

  function handleLine(line) {
    if (line === '') {
      dispatch()
      return
    }
    if (line.startsWith(':')) {
      if (onComment) onComment(line.slice(1).trim())
      return
    }
    const colon = line.indexOf(':')
    const field = colon === -1 ? line : line.slice(0, colon)
    let value = colon === -1 ? '' : line.slice(colon + 1)
    // 规范：冒号后**恰好一个**前导空格要被吃掉，多的属于值的一部分
    if (value.startsWith(' ')) value = value.slice(1)

    if (field === 'event') {
      eventName = value
    } else if (field === 'data') {
      dataLines.push(value)
    }
    // id / retry / 未知字段：按规范忽略（本工程不用断点续传）
  }

  return {
    /** 喂一段字节流（已解码成字符串）。 */
    push(chunk) {
      if (chunk) buffer += chunk
      for (;;) {
        const brk = findLineBreak(buffer)
        if (brk === null || brk === -1) return
        const line = buffer.slice(0, brk.index)
        buffer = buffer.slice(brk.index + brk.length)
        handleLine(line)
      }
    },

    /**
     * 流结束时调用：把残留缓冲当作最后一行处理，并派发可能存在的半帧。
     *
     * <p>有些服务端不发最后的空行（直接断连），这时如果没有 flush，
     * 最后一个 `done` 帧会被静静吞掉 —— 症状是"界面一直转圈、但服务端日志显示已完成"。
     */
    flush() {
      if (buffer !== '') {
        const rest = buffer
        buffer = ''
        handleLine(rest)
      }
      dispatch()
    },

    /** 仅供测试：确认没有残留 */
    get pending() {
      return buffer
    },
  }
}

/**
 * 把一整个字符串一次性解析成帧数组（同步、便于测试与"回放已捕获的流"）。
 */
export function parseSse(text) {
  const frames = []
  const parser = createSseParser({ onEvent: (f) => frames.push(f) })
  parser.push(text)
  parser.flush()
  return frames
}
