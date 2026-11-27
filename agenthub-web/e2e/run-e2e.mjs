/**
 * 真浏览器端到端验证（第二十一轮）。
 *
 * <h2>为什么必须用真浏览器，不能只跑 jsdom</h2>
 * 这一页要验的东西**只有真浏览器能给**：
 * <ol>
 *   <li><b>SSE 流式真的逐条到达并渲染。</b> jsdom 没有实现 `fetch` 的流式响应体
 *       （`response.body` 是 undefined），所以"流式"这件事在 jsdom 里**根本跑不起来** ——
 *       用它测就等于把被测对象换成了另一个实现。</li>
 *   <li><b>构建产物本身可用。</b> 要确认 `vite build` 出来的 dist 真能被加载、
 *       路由真能切、`type="module"` 真能执行 —— 这些是构建配置的正确性，不是源码的正确性。</li>
 *   <li><b>同源形态成立。</b> 前端产物由后端托管（`--spring.web.resources.static-locations` 指到 dist），
 *       于是 `/api/*` 与页面同源 —— 这条"生产形态不需要 CORS"的声称必须被真实验证一次。</li>
 * </ol>
 *
 * <h2>为什么用 playwright-core + 系统 Edge</h2>
 * playwright-core **不下载浏览器**，用 `channel: 'msedge'` 直接驱动本机已装的 Edge。
 * 这省掉 ~130MB 下载，也让"能不能验"不依赖于能否访问浏览器 CDN。
 *
 * <p>用法：先起好后端，再 `node e2e/run-e2e.mjs [baseUrl]`。
 * 退出码 0 = 全过。
 */
import { chromium } from 'playwright-core'
import { mkdirSync, writeFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const BASE = process.argv[2] || process.env.E2E_BASE || 'http://127.0.0.1:8080'
const HERE = dirname(fileURLToPath(import.meta.url))
const ARTIFACTS = resolve(HERE, 'artifacts')
mkdirSync(ARTIFACTS, { recursive: true })

const checks = []
function check(name, ok, detail = '') {
  checks.push({ name, ok: !!ok, detail })
  // detail 一律写成"事实描述"，**不能写成失败理由** ——
  // 否则断言通过时会把"两次答案不同"这种话也打出来（本轮真踩过这个坑，见 §3.24 缺陷 88）。
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`)
  if (!ok) throw new Error(`断言失败：${name}${detail ? ' — ' + detail : ''}`)
}

/** 等某个选择器出现且可见。 */
async function waitVisible(page, selector, timeout = 60_000) {
  await page.waitForSelector(selector, { state: 'visible', timeout })
}

/** 读元素的文本（trim）。元素不存在时抛错（不静默返回空串）。 */
async function textOf(page, selector) {
  const el = await page.$(selector)
  if (!el) throw new Error(`找不到元素：${selector}`)
  return (await el.textContent() || '').trim()
}

const consoleErrors = []
const pageErrors = []
const badResponses = []

const browser = await chromium.launch({ channel: 'msedge', headless: true })
const context = await browser.newContext({ viewport: { width: 1440, height: 960 }, locale: 'zh-CN' })
const page = await context.newPage()
page.on('console', (m) => { if (m.type() === 'error') consoleErrors.push(m.text()) })
page.on('pageerror', (e) => pageErrors.push(String(e && e.message || e)))
page.on('response', (r) => {
  // 只关心静态资源；/api 的业务性 4xx（例如我故意触发的删除拒绝）不算
  if (r.status() >= 400 && !r.url().includes('/api/')) badResponses.push(`${r.status()} ${r.url()}`)
})

const evidence = { base: BASE, startedAt: new Date().toISOString(), steps: [] }

try {
  // ---------- 0. 开场归零：把语义缓存清空 ----------
  // 不归零的话，第二次跑这个脚本时"第一次提问"会**直接命中缓存** ——
  // 于是"渲染出推理步骤"这条断言必红。更坏的情况是它偶尔绿：那说明断言在测别的东西。
  // 所以待测系统里的"状态"必须在开场被显式归零（见报告 §3.24 缺陷 87），
  // 与技能里"冷启动要真的冷"是同一条纪律。
  const cleared = await fetch(`${BASE}/api/cache`, { method: 'DELETE' })
  const clearedBody = await cleared.json().catch(() => null)
  check('开场能清空语义缓存（状态归零，保证可重跑）',
    cleared.ok && clearedBody && clearedBody.code === '0',
    `http=${cleared.status} code=${clearedBody && clearedBody.code}`)

  const zeroStats = await (await fetch(`${BASE}/api/cache/stats`)).json()
  check('归零后计数全为 0',
    zeroStats.data.lookups === 0 && zeroStats.data.hits === 0,
    `lookups=${zeroStats.data.lookups} hits=${zeroStats.data.hits}`)

  // ---------- 1. 页面加载与导航 ----------
  await page.goto(`${BASE}/#/chat`, { waitUntil: 'domcontentloaded' })
  await waitVisible(page, '[data-test="send"]')
  const navCount = await page.$$eval('.nav a', (els) => els.length)
  check('SPA 由后端同源托管并成功挂载（导航 3 项）', navCount === 3, `navCount=${navCount}`)
  const title = await page.title()
  check('页面标题正确', title.includes('AgentHub'), title)

  // ---------- 2. 流式对话：真的逐条渲染 ----------
  const question = '差旅报销制度里，住宿费的报销上限是多少？'
  await page.fill('[data-test="question"]', question)

  // 记录第一个 step 出现的时刻 —— 用来证明"答案出现之前，过程就已经在渲染了"（=真流式）
  const stepAppeared = page.waitForSelector('[data-test="timeline"] [data-kind="step"]', { timeout: 60_000 })
  const t0 = Date.now()
  await page.click('[data-test="send"]')
  await stepAppeared
  const stepLatencyMs = Date.now() - t0

  await waitVisible(page, '[data-test="answer"]')
  const answer = await textOf(page, '[data-test="answer"]')
  const stepCount = await page.$$eval('[data-test="timeline"] [data-kind="step"]', (e) => e.length)
  const roundCount = await page.$$eval('[data-test="timeline"] [data-kind="round"]', (e) => e.length)
  const traceId = await textOf(page, '[data-test="trace-id"]')

  check('第一轮对话拿到非空答案', answer.length > 0, `len=${answer.length}`)
  check('渲染出了推理步骤（step 事件真的到达前端）', stepCount >= 1, `steps=${stepCount} rounds=${roundCount}`)
  check('SSE 是"边推边渲染"（step 在 2s 内先于答案出现）', stepLatencyMs < 2000, `${stepLatencyMs}ms`)
  check('traceId 透传到界面（否则报障无法定位）', /[0-9a-f-]{8,}/i.test(traceId), traceId)
  evidence.steps.push({ phase: 'first-ask', question, answer: answer.slice(0, 200), stepCount, roundCount, traceId, stepLatencyMs })

  await page.screenshot({ path: resolve(ARTIFACTS, '1-chat-streamed.png'), fullPage: true })

  // ---------- 3. 语义缓存命中：同一个问题再问一次 ----------
  // 注意：这里不"新会话"，因为缓存的 scope 是 tenantId@corpusVersion —— 换个 sessionId 仍然命中。
  await page.click('[data-test="send"]')
  await page.waitForFunction(
    () => {
      const el = document.querySelector('[data-test="answer-source"]')
      return el && el.textContent.includes('缓存命中')
    },
    { timeout: 60_000 },
  )
  const sourceTag = await textOf(page, '[data-test="answer-source"]')
  const answer2 = await textOf(page, '[data-test="answer"]')
  check('第二次提问命中语义缓存（cacheHit 徽章）', sourceTag.includes('缓存命中'), sourceTag)
  check('缓存命中的答案与首次一致（这才是"命中"的定义）',
    answer2 === answer,
    `len1=${answer.length} len2=${answer2.length} 一致=${answer2 === answer}`)
  evidence.steps.push({ phase: 'second-ask-cache-hit', sourceTag, sameAnswer: answer2 === answer })
  await page.screenshot({ path: resolve(ARTIFACTS, '2-cache-hit.png'), fullPage: true })

  // ---------- 4. 知识库页 ----------
  await page.goto(`${BASE}/#/corpus`)
  await waitVisible(page, '[data-test="doc-count"]')
  const repoDesc = await textOf(page, '[data-test="repository"]')
  const docCount = Number(await textOf(page, '[data-test="doc-count"]'))
  check('知识库页显示存储后端', repoDesc.length > 0, repoDesc.slice(0, 60))
  check('语料篇数 ≥ 13（种子语料齐）', docCount >= 13, `documents=${docCount}`)
  evidence.steps.push({ phase: 'corpus', docCount, repoDesc: repoDesc.slice(0, 120) })

  // 增删一轮：写一篇 → 篇数 +1 → 删掉 → 回到原值（用真接口，不是只点按钮看提示）
  const before = docCount
  await page.fill('[data-test="doc-id"]', 'A-WEB-E2E-01')
  await page.fill('[data-test="doc-title"]', '前端 E2E 写入的制度')
  await page.fill('[data-test="doc-body"]', '这条语料由端到端测试写入，用于验证"写入后索引立刻重建"。')
  await page.click('[data-test="doc-save"]')
  await waitVisible(page, '[data-test="notice"]')
  await page.waitForFunction(
    (n) => Number(document.querySelector('[data-test="doc-count"]')?.textContent) === n + 1,
    before,
    { timeout: 30_000 },
  )
  const afterAdd = Number(await textOf(page, '[data-test="doc-count"]'))
  check('新增语料后篇数 +1（写入立即生效）', afterAdd === before + 1, `${before} → ${afterAdd}`)

  await page.fill('input[placeholder="输入要删除的 docId"]', 'A-WEB-E2E-01')
  await page.click('[data-test="doc-delete"]')
  await page.waitForFunction(
    (n) => Number(document.querySelector('[data-test="doc-count"]')?.textContent) === n,
    before,
    { timeout: 30_000 },
  )
  check('删除语料后篇数回到原值', Number(await textOf(page, '[data-test="doc-count"]')) === before)
  evidence.steps.push({ phase: 'corpus-write-delete', before, afterAdd })
  await page.screenshot({ path: resolve(ARTIFACTS, '3-corpus.png'), fullPage: true })

  // ---------- 5. 缓存页 ----------
  await page.goto(`${BASE}/#/cache`)
  await waitVisible(page, '[data-test="model-id"]')
  const modelId = await textOf(page, '[data-test="model-id"]')
  const threshold = await textOf(page, '[data-test="threshold"]')
  const lookups = Number(await textOf(page, '[data-test="lookups"]'))
  const hits = Number(await textOf(page, '[data-test="hits"]'))
  const hitRate = await textOf(page, '[data-test="hit-rate"]')
  check('缓存页显示 embeddingModelId（换模型时解释命中率的关键字段）', modelId.length > 0, modelId)
  check('缓存页显示标定阈值', threshold.length > 0, threshold)
  // 开场归零过，所以这两个数是**精确值**而不是下界：
  // 两次提问 = 2 次查找；第二次命中 = 1 次命中。差一就说明记账路径漏了或重复记了。
  check('查找次数恰为 2（两次提问，一次不多一次不少）', lookups === 2, `lookups=${lookups}`)
  check('命中次数恰为 1（只有第二次该命中）', hits === 1, `hits=${hits}`)
  check('命中率 50%（1/2）', Number.parseFloat(hitRate) === 50, `hitRate=${hitRate}`)
  evidence.steps.push({ phase: 'cache', modelId, threshold, lookups, hits, hitRate })
  await page.screenshot({ path: resolve(ARTIFACTS, '4-cache.png'), fullPage: true })

  // ---------- 6. 前端自身的健康：无未捕获异常 ----------
  check('页面无未捕获异常（pageerror）', pageErrors.length === 0, pageErrors.join(' | '))

  // ---------- 7. 构建产物层：样式真的生效了 ----------
  // 这一组断言存在的理由：上面每一条都在读 DOM 文本，而"文本在"和"页面长得对"是两件事。
  // `base: './'` 一旦配错，asset 会 404 —— 页面变成无样式的裸 HTML，
  // 但所有 textContent 断言**依然全绿**。所以必须单独验资源与样式。
  check('所有静态资源均 200（asset 路径没配错）', badResponses.length === 0, badResponses.join(' | ') || 'all 2xx')
  const cssApplied = await page.evaluate(() => {
    const panel = document.querySelector('.panel')
    if (!panel) return null
    const cs = getComputedStyle(panel)
    return { radius: cs.borderTopLeftRadius, bg: cs.backgroundColor, font: getComputedStyle(document.body).fontFamily }
  })
  check('CSS 已生效（.panel 拿到圆角与背景色，不是浏览器默认样式）',
    !!cssApplied && cssApplied.radius !== '0px' && cssApplied.bg !== 'rgba(0, 0, 0, 0)',
    JSON.stringify(cssApplied))
  evidence.steps.push({ phase: 'assets-and-style', badResponses, cssApplied })

  evidence.consoleErrors = consoleErrors
  evidence.pageErrors = pageErrors
  evidence.checks = checks
  evidence.ok = true
} catch (e) {
  evidence.ok = false
  evidence.failure = String(e && e.message || e)
  evidence.consoleErrors = consoleErrors
  evidence.pageErrors = pageErrors
  evidence.checks = checks
  try { await page.screenshot({ path: resolve(ARTIFACTS, 'FAILED.png'), fullPage: true }) } catch { /* ignore */ }
} finally {
  evidence.finishedAt = new Date().toISOString()
  writeFileSync(resolve(ARTIFACTS, 'e2e-report.json'), JSON.stringify(evidence, null, 2), 'utf-8')
  await browser.close()
}

const passed = checks.filter((c) => c.ok).length
console.log(`\n=== ${passed}/${checks.length} 项断言通过 ===`)
if (!evidence.ok) {
  console.log(`最终失败：${evidence.failure}`)
  process.exit(1)
}
console.log('E2E OK')
