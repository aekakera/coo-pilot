// Verify the production mobile UI and capture real screens for the project brandbook.
const assert = require('node:assert/strict')
const { mkdir } = require('node:fs/promises')
const { join } = require('node:path')
const puppeteer = require(process.env.DRIVE_PUPPETEER ?? 'puppeteer-core')
const origin = process.env.DRIVE_TEST_ORIGIN ?? 'http://127.0.0.1:8783'
const edge = process.env.DRIVE_BROWSER ?? 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'
const output = process.env.DRIVE_SCREENSHOTS ?? '.runtime/drive-pitch-dec03/build/final-screens'

async function click(page, selector, text) {
  const element = await page.waitForFunction((selector, text) => [...document.querySelectorAll(selector)].find(
    node => node.getClientRects().length && node.textContent.trim() === text), {}, selector, text)
  try { await element.asElement().click() } finally { await element.dispose() }
}

const api = (page, route, payload) => page.evaluate(async (route, payload) => {
  const response = await fetch('/api/' + route, payload === null ? undefined : {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload),
  })
  if (!response.ok) throw new Error(route + ': ' + response.status + ' ' + await response.text())
  return response.json()
}, route, payload ?? null)

async function main() {
  await mkdir(output, { recursive: true })
  const browser = await puppeteer.launch({ executablePath: edge, headless: true })
  try {
    const page = await browser.newPage()
    const errors = []
    page.on('pageerror', failure => errors.push(failure.message))
    const size = (width, height) => page.setViewport({ width, height, isMobile: true, deviceScaleFactor: 1.5, hasTouch: true })
    const verify = async name => {
      await page.evaluate(() => document.fonts.ready)
      const { visibleText, width, viewport } = await page.evaluate(() => ({
        visibleText: document.querySelector('.driver-app').innerText,
        width: document.documentElement.scrollWidth,
        viewport: window.innerWidth,
      }))
      assert.doesNotMatch(visibleText, /\bDEMO\b|(?:^|\s)демо/i)
      assert.ok(width <= viewport, `${name}: document ${width}px, viewport ${viewport}px`)
      await page.screenshot({ path: join(output, name + '.png') })
    }

    await size(390, 844)
    await page.goto(origin + '/app', { waitUntil: 'domcontentloaded' })
    await page.waitForSelector('.view-live .driver-tabbar')
    assert.equal((await page.$$('.driver-tabbar button')).length, 4)
    const health = await api(page, 'health')
    await verify('shift')

    await click(page, '.driver-tabbar button', 'Заказы')
    await page.waitForSelector('[aria-label="Детали заказа 1265"]')
    await page.click('[aria-label="Детали заказа 1265"]')
    await page.waitForSelector('.view-offer .offer-choice')
    const offer = await page.$eval('.view-offer .driver-ticket', panel => panel.innerText)
    assert.match(offer, /540 ₽/)
    assert.match(offer, /450 м/)
    if (health.providers.map_provider === '2gis') {
      await page.waitForFunction(() => {
        const tiles = [...document.querySelectorAll('.view-offer .leaflet-tile')]
        return tiles.length > 0 && tiles.every(tile => tile.classList.contains('leaflet-tile-loaded')
          && Number(getComputedStyle(tile).opacity) >= 0.99)
      })
    }
    assert.equal(await page.$('.view-offer .driver-tabbar'), null)
    assert.equal(await page.$$eval('.offer-choice button', actions => actions
      .filter(button => button.getBoundingClientRect().bottom <= window.innerHeight).length), 3)
    await verify('offer')
    await page.click('.view-offer .driver-header button[aria-label="Назад"]')
    await page.waitForSelector('.view-orders')

    await page.click('[aria-label="Открыть помощника"]')
    await page.waitForSelector('.view-assistant .assistant-compose')
    assert.equal((await page.$$('.view-assistant .assistant-mic')).length, 1)
    assert.equal(await page.$('.view-assistant .agent-stop'), null)
    assert.doesNotMatch(await page.$eval('.view-assistant', element => element.innerText), /Оценить заказ/i)
    await verify('assistant')

    await page.type('.assistant-compose input', 'Какой заказ выгоднее?')
    await page.click('.assistant-send:not(:disabled)')
    await page.waitForFunction(() => /выгоднее|Лучший вариант|подходящих заказов/i.test(document.querySelector('.driver-assistant').innerText)
      && !!document.querySelector('.driver-assistant :is(.assistant-message,.driver-answer)'))
    await verify('chat')

    await click(page, '.driver-tabbar button', 'Эфир')
    await click(page, '.copilot-shift > button', 'Начать симуляцию')
    await page.waitForSelector('.view-demo')
    const result = await api(page, 'scene/editor/trigger', { event_id: 1 })
    assert.ok(result.scene.offers.length)
    await page.waitForSelector('.demo-offers .driver-ticket')
    await verify('feed')

    const road = health.providers.route_provider === '2gis'
      ? page.waitForResponse(response => response.url().endsWith('/api/map/route') && response.ok()) : null
    await page.click('.demo-offers .driver-ticket .driver-cta')
    await page.waitForSelector('.view-ride .demo-ride-map')
    if (road) assert.equal((await (await road).json()).provider, '2gis')
    await verify('ride')

    await click(page, '.demo-ride-actions button', 'Чат')
    await page.waitForSelector('.view-assistant[data-demo-chat=true]')
    await page.click('.view-assistant .driver-header button[aria-label="Назад"]')
    await page.waitForSelector('.view-ride')
    await page.click('.view-ride .driver-header button[aria-label="Назад"]')
    await page.waitForSelector('.view-demo')
    await page.click('.view-demo .driver-header button[aria-label="Назад"]')
    await page.waitForSelector('.view-live .driver-tabbar')
    await click(page, '.driver-tabbar button', 'Профиль')
    await click(page, '.profile-shortcuts button', 'Аналитика')
    await page.waitForSelector('.report')
    await click(page, '.report-period button', '7 дней')
    await page.waitForSelector('.earnings-chart[data-week=true]')
    await verify('finance')

    await size(320, 720)
    await click(page, '.driver-tabbar button', 'Профиль')
    await click(page, '.driver-setting', 'Настройки')
    await page.select('select[aria-label="Оформление"]', 'light')
    await page.select('select[aria-label="Язык"]', 'sah')
    await page.waitForFunction(() => document.documentElement.lang === 'sah' && document.documentElement.dataset.theme === 'light')
    await verify('settings-sah-320')
    await page.click('[aria-label="Көмөлөһөөччүн ас"]')
    await page.waitForSelector('.view-assistant .assistant-compose[data-text-only=true]')
    await click(page, '.sah-compose-options button', 'Саха буукубалара')
    await click(page, '.sah-keyboard button', 'Ҕ')
    assert.equal(await page.$eval('.assistant-compose input', input => input.value), 'Ҕ')
    assert.equal(await page.$('.assistant-mic'), null)
    await verify('assistant-sah-320')
    assert.deepEqual(errors, [])
    console.log(`Passed mobile screens 320/390 px, Russian and Sakha, two themes, map route ${health.providers.route_provider}.`)
  } finally { await browser.close() }
}

main().catch(error => { console.error(error); process.exitCode = 1 })
