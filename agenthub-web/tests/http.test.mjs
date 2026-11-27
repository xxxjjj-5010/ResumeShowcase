import test from 'node:test'
import assert from 'node:assert/strict'
import { unwrap, classifyFault, ApiError, Fault, SUCCESS_CODE } from '../src/api/http.js'

test('成功：把 R<T> 解成 T（code "0"）', async () => {
  const data = await unwrap({ code: SUCCESS_CODE, message: 'success', data: { hits: 3 } })
  assert.deepEqual(data, { hits: 3 })
})

test('成功但 data 为 null（例如 R.ok()）不该抛', async () => {
  assert.equal(await unwrap({ code: '0', message: 'success', data: null }), null)
})

test('★ 业务失败：错误码前缀决定责任方，进而决定是否给"重试"', async () => {
  const cases = [
    ['A0403', Fault.CALLER, false],
    ['A0401', Fault.CALLER, false],
    ['B0101', Fault.SYSTEM, true],
    ['C0101', Fault.THIRD_PARTY, true],
    ['XYZ', Fault.UNKNOWN, true],
  ]
  for (const [code, fault, retryable] of cases) {
    await assert.rejects(
      () => unwrap({ code, message: 'boom', traceId: 'trace-1', data: null }),
      (err) => {
        assert.ok(err instanceof ApiError)
        assert.equal(err.code, code)
        assert.equal(err.fault, fault, `${code} 的责任方判定错`)
        assert.equal(err.retryable, retryable, `${code} 的重试可用性判定错`)
        assert.equal(err.traceId, 'trace-1', 'traceId 必须透传给用户（否则报障无法定位）')
        return true
      },
    )
  }
})

test('分类函数对小写与前缀缺失都稳（不抛）', () => {
  assert.equal(classifyFault('a0403'), Fault.CALLER)
  assert.equal(classifyFault(''), Fault.UNKNOWN)
  assert.equal(classifyFault(null), Fault.UNKNOWN)
  assert.equal(classifyFault(undefined), Fault.UNKNOWN)
})

test('★ 非 JSON 响应（例如 404 白页）要报成"响应不是 JSON"，而不是静默成功', async () => {
  await assert.rejects(
    () => unwrap({ __nonJson: '<!DOCTYPE html><html>404</html>' }, 404),
    (err) => {
      assert.equal(err.code, 'BAD_RESPONSE')
      assert.equal(err.httpStatus, 404)
      assert.match(err.message, /不是 JSON/)
      return true
    },
  )
})

test('不是 R 形态：HTTP 200 直接返回原文，HTTP 4xx/5xx 报错', async () => {
  assert.deepEqual(await unwrap({ anything: 1 }, 200), { anything: 1 })
  await assert.rejects(() => unwrap({ anything: 1 }, 500), (e) => e.code === 'HTTP_500')
})

test('display 文案带责任方口吻（用户不会对着"参数非法"去点重试）', () => {
  const caller = new ApiError({ code: 'A0403', message: '越权' })
  const system = new ApiError({ code: 'B0101', message: '工具全不可用' })
  const third = new ApiError({ code: 'C0101', message: 'MCP 不可达' })
  assert.equal(caller.display, '越权')
  assert.match(system.display, /^服务端异常：/)
  assert.match(third.display, /^依赖服务不可用：/)
})

test('ApiError 默认 name 是 ApiError，便于上层按名字分流', () => {
  assert.equal(new ApiError({ code: 'B0101', message: 'x' }).name, 'ApiError')
})
