/**
 * 截图脚本：用本机 Edge（playwright-core 驱动）真跑一遍两个界面并截图。
 *
 * 为什么不用 `msedge --headless --screenshot`：
 *   那条路只能截"页面刚打开的样子"，点不了按钮。而这两个界面里
 *   "有价值的画面"恰恰在交互之后 —— 下单支付后的订单列表、
 *   越权申请被拒的那条绿色提示、对话页的推理轨迹。所以要一个能点击的浏览器。
 *
 * 前置：
 *   1) 两个服务都在跑：8081（TradeHub）、8080（AgentHub）；
 *   2) 有 playwright-core：本仓库的 agenthub-web 已经装了，所以
 *      `npm --prefix agenthub-web ci` 之后，把 NODE_PATH 指向它即可：
 *
 *        # PowerShell
 *        $env:NODE_PATH = "E:\path\to\repo\agenthub-web\node_modules"
 *        node docs/evidence/shoot-screenshots.cjs
 *
 *   3) 改下面 EDGE 常量（各人安装路径不同），Windows 自带 Edge 一般在
 *      `C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe`。
 *
 * 注意两处踩过的坑（都写在代码注释里）：
 *   - 下单不要用「点购买按钮」的方式连点三次：模态框不会自动关，遮罩会挡住后续点击；
 *   - 启动后端时不要把 stdout 接到会提前关闭的管道（如 | Select-Object -First 5），
 *     那会让 java 写 stdout 时报错并退出，表现为"截图中途服务挂了"。
 */
const fs = require('fs')
const path = require('path')
const { chromium } = require('playwright-core')

const EDGE = 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'
const OUT = 'E:/Projects/ResumeShowcase/docs/screenshots'
const SEED = 'E:/Projects/_tmp/shot'

const log = (...a) => console.log('[shot]', ...a)

async function snap(page, name, height, full) {
  await page.waitForTimeout(400)
  const file = path.join(OUT, name)
  const opts = { path: file }
  if (full) {
    opts.fullPage = true
  } else if (height) {
    // 可选裁切：卡片式页面在 940px 高的视口里会留下大片空白，
    // 裁到内容高度再放进 README，观感差别很大。裁切坐标是 CSS 像素，
    // 与 deviceScaleFactor 无关（Playwright 自己换算）。
    opts.clip = { x: 0, y: 0, width: 1440, height }
  }
  await page.screenshot(opts)
  const kb = Math.round(fs.statSync(file).size / 1024)
  log('saved', name, kb + 'KB' + (full ? ' (full page)' : height ? ' (cropped ' + height + ')' : ''))
}

;(async () => {
  fs.mkdirSync(OUT, { recursive: true })
  const browser = await chromium.launch({ executablePath: EDGE, headless: true })
  const ctx = await browser.newContext({
    viewport: { width: 1440, height: 940 },
    // 1.5 而不是 2：2 会得到 2880px 宽的图，README 上显示不出来那么细，
    // 但体积翻倍；1.5 在高分屏上已经不发虚。
    deviceScaleFactor: 1.5,
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
  })
  const page = await ctx.newPage()

  // ───────────────────────── TradeHub ─────────────────────────
  log('tradehub: open')
  await page.goto('http://localhost:8081/', { waitUntil: 'networkidle', timeout: 30000 })
  await page.waitForTimeout(1200)
  // 整页而不是裁切：12 件商品排成 3 行，固定高度要么截掉第三行、要么带一条页脚，
  // 整页截图让"看得到全部商品"这件事不依赖视口高度。
  await snap(page, 'tradehub-catalog.png', 0, true)

  // 三张订单：直接打后端（同源 fetch），再把订单号写进前端的 localStorage。
  //
  // 为什么不点三次「购买」：购买走模态框，第一单成功后模态框不会自动关闭，
  // 遮罩会把后面所有点击挡住（上一版连等 30 秒、超时两次）。
  // 而「我的订单」本来就是这个语义 —— 本地只记"创建过哪些订单号"，
  // 每条的当前状态仍然实时从 GET /api/orders/{id} 拉。
  // 用 API 建单 + 注入订单号，与手点三次得到的是同一份数据。
  const created = await page.evaluate(async () => {
    const cat = await (await fetch('/api/catalog?page=0&size=50')).json()
    const items = (cat.data && cat.data.items) || []
    const titleOf = (sku) => (items.find((p) => p.skuId === sku) || {}).title || ''
    const picks = [
      { skuId: 'SKU-P0001', quantity: 1, amountCents: 19900 },
      { skuId: 'SKU-P0002', quantity: 2, amountCents: 39800 },
      { skuId: 'SKU-P0003', quantity: 1, amountCents: 9900 },
    ]
    const out = []
    for (const p of picks) {
      const r = await fetch('/api/orders', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ userId: 'u-1001', ...p }),
      })
      const j = await r.json()
      if (j && j.code === 0 && j.data && j.data.orderId) {
        out.push({
          orderId: j.data.orderId,
          skuId: p.skuId,
          title: titleOf(p.skuId),
          quantity: p.quantity,
          amountCents: p.amountCents,
          createdAt: new Date().toISOString(),
        })
      }
    }
    // reverse：store.js 约定"最新在前"
    localStorage.setItem('tradehub.orders.v1', JSON.stringify(out.reverse()))
    return out.length
  })
  log('tradehub: orders created via api = ' + created)

  await page.reload({ waitUntil: 'networkidle' })
  await page.waitForTimeout(900)
  await page.click('.hn:has-text("我的订单")')
  await page.waitForTimeout(1800)

  // 第一单支付、第二单取消 → 三种状态同屏，比"全是待支付"更能说明状态机在工作
  try {
    const rows = page.locator('.order')
    log('tradehub: orders in list = ' + (await rows.count()))
    const pay = rows.nth(0).locator('button:has-text("支付成功")')
    if (await pay.count()) {
      await pay.first().click()
      await page.waitForTimeout(1600)
      log('tradehub: row0 paid')
    }
    const cancel = rows.nth(1).locator('button:has-text("用户取消")')
    if (await cancel.count()) {
      await cancel.first().click()
      await page.waitForTimeout(1600)
      log('tradehub: row1 cancelled')
    }
  } catch (e) {
    log('tradehub: state ops failed —', e.message)
  }
  await snap(page, 'tradehub-orders.png', 620)

  try {
    await page.click('.hn:has-text("运营自检")')
    await page.waitForTimeout(2000)
    await snap(page, 'tradehub-ops.png', 900)
  } catch (e) {
    log('tradehub: ops failed —', e.message)
  }

  // ───────────────────────── AgentHub ─────────────────────────
  log('agenthub: documents')
  await page.goto('http://localhost:8080/#/documents', { waitUntil: 'networkidle', timeout: 30000 })
  await page.waitForTimeout(1000)

  async function upload(file, chatId) {
    await page.setInputFiles('input[type=file][data-test=file]', file)
    await page.waitForTimeout(300)
    await page.fill('[data-test=chat-id]', chatId)
    await page.click('[data-test=upload]')
    await page.waitForTimeout(1400)
  }

  try {
    await upload(path.join(SEED, '产品需求说明.md'), '')
    await upload(path.join(SEED, '2026Q3-经营数据.csv'), 'chat-20261127')
    log('agenthub: 2 docs uploaded')
  } catch (e) {
    log('agenthub: upload failed —', e.message)
  }

  // 正常申请一个地址（出现可下载/替身提示），再用另一个租户申请一次（应被拒）
  try {
    await page.locator('[data-test=ask]').first().click()
    await page.waitForTimeout(1000)
    await page.locator('[data-test=ask-other]').first().click()
    await page.waitForTimeout(1000)
    log('agenthub: presign ok + cross-tenant denied shown')
  } catch (e) {
    log('agenthub: presign demo failed —', e.message)
  }
  await snap(page, 'agenthub-documents.png')

  // 对话页：点一个预设问题 → 发送 → 等答案渲染
  //
  // ⚠️ 先清空语义缓存。第二次跑这个脚本时，同一句提问会命中上一次的缓存（0 轮 0 步），
  //    截图里就只剩一句答案、看不到推理轨迹 —— 而轨迹恰恰是这一页要展示的东西。
  try {
    await page.evaluate(() => fetch('/api/cache', { method: 'DELETE' }))
    await page.waitForTimeout(300)
  } catch (e) {
    log('agenthub: cache clear failed —', e.message)
  }

  try {
    await page.goto('http://localhost:8080/#/chat', { waitUntil: 'networkidle' })
    await page.waitForTimeout(700)
    await page.locator('[data-test=preset]').first().click()
    await page.waitForTimeout(400)
    if (await page.locator('[data-test=send]').isEnabled()) {
      await page.click('[data-test=send]')
    }
    await page.waitForSelector('[data-test=answer]', { timeout: 45000 })
    await page.waitForTimeout(1500)
    await snap(page, 'agenthub-chat.png')
    log('agenthub: chat answered')
  } catch (e) {
    log('agenthub: chat failed —', e.message)
  }

  await browser.close()
  log('done')
})().catch((e) => {
  console.error('[shot] fatal', e)
  process.exit(1)
})
