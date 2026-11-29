// analytics/remaining-bugs (2026-11-28) screenshots: an own-courier store's Summary, Money, Products, Stock, Delivery and
// the Orders Cancelled tab, EN / LTR and AR / RTL.
//   node dev/remaining-bugs-shots/shoot.mjs <outDir>   (SHOTS_PORT, default 5295)
import { createServer } from 'vite'
import { chromium } from 'playwright'
import { mkdirSync } from 'node:fs'

const out = process.argv[2] ?? 'remaining-bugs-shots'
const port = Number(process.env.SHOTS_PORT ?? 5295)
mkdirSync(out, { recursive: true })
process.env.VITE_ANALYTICS_ENABLED = 'true'
const server = await createServer({ server: { port, strictPort: true }, logLevel: 'error' })
await server.listen()
const browser = await chromium.launch()
try {
  for (const [name, path, sel] of [['summary', '/analytics/summary', '[data-testid="kpi-revenue"]'],
                                   ['money', '/analytics/money', '[data-testid="connect-bosta"]'],
                                   ['products', '/analytics/products', '[data-testid="sku-table"]'],
                                   ['stock', '/analytics/stock', '[data-testid="kpi-value-cost"]'],
                                   ['delivery', '/analytics/delivery', '[data-testid="kpi-success"]'],
                                   ['orders-cancelled', '/orders?tab=cancelled', '[data-testid="orders-cancelled-in-shopify-BRK-46802-EG"]']]) {
    for (const lang of ['en', 'ar']) {
      const ctx = await browser.newContext({ viewport: { width: 1440, height: 1000 }, deviceScaleFactor: 1 })
      const p = await ctx.newPage()
      const errors = []
      p.on('pageerror', e => errors.push(String(e)))
      await p.goto(`http://localhost:${port}/dev/remaining-bugs-shots/harness.html?lang=${lang}&path=${encodeURIComponent(path)}`)
      await p.waitForSelector(sel, { timeout: 15000 })
      await p.waitForLoadState('networkidle')
      await p.waitForTimeout(500)
      await p.addStyleTag({ content: '.h-screen{height:auto!important} .overflow-hidden{overflow:visible!important} main{overflow:visible!important}' })
      await p.screenshot({ path: `${out}/${name}-${lang}.png`, fullPage: true })
      if (errors.length) console.log(name, lang, 'page errors:', errors)
      await ctx.close()
    }
  }
} finally {
  await browser.close()
  await server.close()
}
