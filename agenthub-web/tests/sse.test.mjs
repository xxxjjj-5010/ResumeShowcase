import test from 'node:test'
import assert from 'node:assert/strict'
import { createSseParser, parseSse } from '../src/api/sse.js'

test('基本两帧：round 与 step', () => {
  const frames = parseSse(
    'event:round\ndata:{"round":1}\n\n' +
    'event:step\ndata:{"round":1,"capability":"kb_search"}\n\n',
  )
  assert.equal(frames.length, 2)
  assert.equal(frames[0].event, 'round')
  assert.deepEqual(JSON.parse(frames[0].data), { round: 1 })
  assert.equal(frames[1].event, 'step')
  assert.equal(JSON.parse(frames[1].data).capability, 'kb_search')
})

test('★ 帧被切成两半：必须只靠 push 的顺序还原，不能在半个 JSON 上 parse', () => {
  // 这正是"本地不复现、线上偶发"的那类 bug：TCP 分片位置不确定
  const pieces = ['event:st', 'ep\ndata:{"round":2,"capabi', 'lity":"kb_search"}\n', '\n']
  const frames = []
  const parser = createSseParser({ onEvent: (f) => frames.push(f) })

  // 关键断言：中间任何一次 push 之后都不该产生"半个帧"
  for (const p of pieces) {
    parser.push(p)
    assert.ok(
      frames.every((f) => { try { JSON.parse(f.data); return true } catch { return false } }),
      'push 之后出现了无法 JSON.parse 的帧 —— 说明在半个数据上派发了',
    )
  }
  parser.flush()

  assert.equal(frames.length, 1)
  assert.deepEqual(JSON.parse(frames[0].data), { round: 2, capability: 'kb_search' })
})

test('一个 chunk 里挤了多个帧，全部要派发', () => {
  const frames = parseSse('event:round\ndata:{"round":1}\n\nevent:finish\ndata:{"rounds":1}\n\n')
  assert.deepEqual(frames.map((f) => f.event), ['round', 'finish'])
})

test('心跳注释（`:keepalive`）不是帧，不能被派发成空事件', () => {
  const frames = []
  const comments = []
  const parser = createSseParser({
    onEvent: (f) => frames.push(f),
    onComment: (c) => comments.push(c),
  })
  parser.push(':keepalive\n\n')
  parser.push('event:done\ndata:{"answer":"ok"}\n\n')
  parser.flush()

  assert.deepEqual(frames.map((f) => f.event), ['done'], '注释块被误当成帧派发了')
  assert.deepEqual(comments, ['keepalive'])
})

test('CRLF 行尾同样能解出帧', () => {
  const frames = parseSse('event:round\r\ndata:{"round":1}\r\n\r\n')
  assert.equal(frames.length, 1)
  assert.equal(frames[0].event, 'round')
  assert.equal(frames[0].data, '{"round":1}')
})

test('★ `\\r` 恰好落在 chunk 末尾时，要等下一个 chunk —— 不能把 CRLF 当成两个行尾', () => {
  const frames = []
  const parser = createSseParser({ onEvent: (f) => frames.push(f) })
  parser.push('event:round\r')
  // 此刻不能有任何帧：\r 可能是 \r\n 的前半截
  assert.equal(frames.length, 0)
  parser.push('\ndata:{"round":1}\r\n\r\n')
  parser.flush()

  assert.equal(frames.length, 1, 'CRLF 被拆成两个行尾，多派发了帧')
  assert.equal(frames[0].data, '{"round":1}')
})

test('多行 data 用 \\n 连接（规范行为）', () => {
  const frames = parseSse('data:line1\ndata:line2\n\n')
  assert.equal(frames[0].data, 'line1\nline2')
  assert.equal(frames[0].event, 'message')
})

test('没有 event 字段时缺省为 message', () => {
  const frames = parseSse('data:{"a":1}\n\n')
  assert.equal(frames[0].event, 'message')
})

test('冒号后恰好一个空格被吃掉，第二个空格属于值', () => {
  const frames = parseSse('event: done\ndata:  two-spaces\n\n')
  assert.equal(frames[0].event, 'done')
  assert.equal(frames[0].data, ' two-spaces', '前导空格处理不符合规范')
})

test('data 为空字符串仍是合法帧（不能因为内容空就丢掉）', () => {
  const frames = parseSse('event:ping\ndata:\n\n')
  assert.equal(frames.length, 1)
  assert.equal(frames[0].event, 'ping')
  assert.equal(frames[0].data, '')
})

test('★ 服务端不发最后的空行（直接断连）时，flush 不能吞掉最后一帧', () => {
  const frames = []
  const parser = createSseParser({ onEvent: (f) => frames.push(f) })
  // 注意：结尾没有空行，且 data 行甚至没有换行
  parser.push('event:done\ndata:{"answer":"最终答案"}')
  assert.equal(frames.length, 0, '没有空行分帧前不该派发')
  parser.flush()

  assert.equal(frames.length, 1, 'flush 没把残留行派发出去 —— 界面会一直转圈')
  assert.deepEqual(JSON.parse(frames[0].data), { answer: '最终答案' })
})

test('中文不受影响（字符串层按字符切，不需要考虑字节）', () => {
  const frames = parseSse('event:step\ndata:{"thought":"我应该先查知识库"}\n\n')
  assert.equal(JSON.parse(frames[0].data).thought, '我应该先查知识库')
})

test('未知字段（id/retry）被忽略且不影响帧内容', () => {
  const frames = parseSse('id:42\nretry:3000\nevent:round\ndata:{"round":1}\n\n')
  assert.equal(frames.length, 1)
  assert.equal(frames[0].event, 'round')
})

test('flush 在无残留且无半帧时不产生空事件', () => {
  const frames = []
  const parser = createSseParser({ onEvent: (f) => frames.push(f) })
  parser.push('event:round\ndata:{"round":1}\n\n')
  parser.flush()
  parser.flush() // 幂等
  assert.equal(frames.length, 1)
})

test('createSseParser 缺少 onEvent 时立刻报错（而不是静默丢帧）', () => {
  assert.throws(() => createSseParser({}), TypeError)
})
