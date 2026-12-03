// Run against a local Drive Copilot server serving the production build.
// Install puppeteer-core separately and set DRIVE_PUPPETEER to its module path.
const assert = require('node:assert/strict')
const { mkdir } = require('node:fs/promises')
const { join } = require('node:path')
const puppeteer = require(process.env.DRIVE_PUPPETEER ?? 'puppeteer-core')
const origin = process.env.DRIVE_TEST_ORIGIN ?? 'http://127.0.0.1:8769'
const edge = process.env.DRIVE_BROWSER ?? 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'
const screenshots = process.env.DRIVE_SCREENSHOTS
let currentPage

async function clickText(page, selector, text) {
  const task = await page.waitForFunction((tag, value) => [...document.querySelectorAll(tag)]
    .find(element => element.getClientRects().length && element.textContent.trim() === value), {}, selector, text)
  try { await task.asElement().click() } finally { await task.dispose() }
}

async function screenshot(page, name) {
  if (!screenshots) return
  await mkdir(screenshots, { recursive: true })
  await page.screenshot({ path: join(screenshots, name) })
}

async function select(page, label, value) {
  const field = `select[aria-label="${label}"]`
  await page.waitForSelector(field)
  assert.deepEqual(await page.select(field, value), [value])
}

async function request(page, path, body) {
  return page.evaluate(async (endpoint, payload) => {
    const response = await fetch('/api/' + endpoint, payload === undefined ? undefined : {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(payload),
    })
    if (!response.ok) throw new Error(`${endpoint}: ${response.status} ${await response.text()}`)
    return response.json()
  }, path, body)
}

async function inViewport(page) {
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), true)
}

async function main() {
  const browser = await puppeteer.launch({ executablePath: edge, headless: true })
  try {
    const page = await browser.newPage()
    currentPage = page
    const problems = []
    page.on('pageerror', error => problems.push(error.message))
    await page.setViewport({ width: 390, height: 844, isMobile: true, deviceScaleFactor: 1, hasTouch: true })
    await page.goto(origin + '/app', { waitUntil: 'domcontentloaded' })
    await page.waitForSelector('.driver-tabbar')
    await page.waitForFunction(() => !!navigator.serviceWorker.controller)

    await clickText(page, '.driver-tabbar button', 'Профиль')
    await clickText(page, 'button.driver-setting', 'Настройки')
    await select(page, 'Оформление', 'night')
    await select(page, 'Язык', 'sah')
    assert.equal(await page.$eval('html', html => html.lang), 'sah')
    assert.equal(await page.$eval('html', html => html.dataset.night), 'true')
    await page.reload({ waitUntil: 'domcontentloaded' })
    await page.waitForFunction(() => document.documentElement.lang === 'sah'
      && document.documentElement.dataset.night === 'true' && !!document.querySelector('.driver-tabbar'))
    await screenshot(page, 'settings-sakha.png')
    await clickText(page, '.driver-tabbar button', 'Линия')
    await page.click('[aria-label="Көмөлөһөөччүн ас"]')
    await clickText(page, '.sah-compose-options button', 'Саха буукубалара')
    for (const letter of 'ҔҤӨҺҮҕҥөһү') await clickText(page, '.sah-keyboard button', letter)
    assert.equal(await page.$eval('.assistant-compose input', input => input.value), 'ҔҤӨҺҮҕҥөһү')
    assert.equal(await page.$('.assistant-mic'), null)
    assert.equal(await page.$eval('.assistant-orb', orb => orb.getAttribute('aria-hidden')), 'true')
    await inViewport(page)
    await screenshot(page, 'copilot-sakha.png')
    await page.evaluate(() => {
      const input = document.querySelector('.assistant-compose input')
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(input, '')
      input.dispatchEvent(new Event('input', { bubbles: true }))
    })
    await page.type('.assistant-compose input', 'Заказы көрдөр')
    await page.click('.assistant-send')
    await page.waitForSelector('.view-orders')

    await clickText(page, '.driver-tabbar button', 'Профиль')
    await clickText(page, 'button.driver-setting', 'Туруоруулар')
    await select(page, 'Тыл', 'ru')
    await select(page, 'Оформление', 'dark')
    await clickText(page, 'button[role=switch]', 'Режим вождения')
    await page.waitForSelector('.view-driving')
    assert.equal(await page.$('.driver-tabbar'), null)
    assert.equal(await page.$eval('.driving-route', node => node.inert), true)
    assert.equal(await page.$('dialog[open]'), null)
    await clickText(page, '.driving-actions button', 'Завершить режим вождения')
    await page.waitForSelector('.view-settings')
    await clickText(page, '.driver-tabbar button', 'Эфир')

    const initialReport = await request(page, 'analytics')
    assert.equal(initialReport.period, 'day')
    // Sample a bounded report repeatedly without relying on a network provider.
    const reportTimes = []
    for (let count = 0; count < 10; count++) {
      const begin = performance.now()
      assert.equal((await request(page, 'analytics?period=month')).series.length, 30)
      reportTimes.push(performance.now() - begin)
    }

    await page.setOfflineMode(true)
    await page.waitForSelector('.offline-driver .report')
    await page.reload({ waitUntil: 'domcontentloaded' })
    await page.waitForSelector('.offline-driver .report')
    await clickText(page, 'button', 'Внести расходы')
    await page.type('input[name="fuel"]', '30.45')
    await page.type('input[name="repair"]', '9.55')
    await clickText(page, 'button', 'Сохранить на устройстве')
    assert.match(await page.$eval('.report-status', status => status.textContent), /Расходы сохранены на устройстве/)
    await screenshot(page, 'offline-expenses.png')
    await page.setOfflineMode(false)
    await page.waitForSelector('.driver-tabbar')
    await page.waitForFunction(async () => {
      const result = await fetch('/api/analytics').then(response => response.json())
      return result.today_expense?.fuel === 30.45 && result.today_expense?.repair === 9.55
    })
    const synced = await request(page, 'analytics')
    assert.equal(synced.cost, 40)
    assert.equal(synced.expense_revision, initialReport.expense_revision + 1)

    await clickText(page, 'button', 'Архивные заказы')
    await clickText(page, '.driver-tabbar button', 'Эфир')
    // The day ledger and its edited figures can be reopened after a full restart of the page.
    await page.reload({ waitUntil: 'domcontentloaded' })
    await page.waitForSelector('.driver-tabbar')
    assert.equal((await request(page, 'analytics')).cost, 40)
    await page.setViewport({ width: 320, height: 640, isMobile: true, deviceScaleFactor: 1, hasTouch: true })
    await clickText(page, '.driver-tabbar button', 'Профиль')
    await clickText(page, 'button.driver-setting', 'Настройки')
    await select(page, 'Оформление', 'light')
    await clickText(page, 'button.driver-setting', 'Аналитика')
    await page.waitForSelector('.report-overview')
    await clickText(page, '.report-period button', '7 дней')
    await page.waitForSelector('.earnings-chart[data-week=true]')
    assert.equal(await page.$$eval('.earnings-bars [role=img]', rows => rows.length), 7)
    await screenshot(page, 'finance-320.png')
    await clickText(page, '.report-details summary', 'Обслуживание автомобиля')
    await clickText(page, '.maintenance-form button', 'Добавить напоминание')
    await page.waitForFunction(() => document.querySelector('.finance-due')?.textContent.includes('1'))
    await clickText(page, '.report-details button', 'Отметить выполненным')
    await page.waitForFunction(() => [...document.querySelectorAll('.report-details li')]
      .some(item => item.textContent.includes('Выполнено')))
    await inViewport(page)
    assert.deepEqual(problems, [])
    const sorted = reportTimes.sort((a, b) => a - b)
    process.stdout.write(`PASS mobile 390/320, Sakha editor, light/dark/night, driving, weekly chart, maintenance and PWA offline/reconnect. 30-day report median ${Math.round(sorted[5])} ms.\n`)
  } catch (error) {
    if (currentPage) {
      await screenshot(currentPage, 'failed.png').catch(() => undefined)
      const state = await currentPage.evaluate(() => ({
        screen: document.querySelector('.driver-app')?.className,
        mode: localStorage.getItem('drive-driving'),
        focus: document.activeElement?.textContent?.trim().slice(0, 40),
        title: document.querySelector('h1')?.textContent,
      })).catch(() => undefined)
      console.error(state)
    }
    throw error
  } finally { await browser.close() }
}

main().catch(error => { console.error(error); process.exitCode = 1 })
