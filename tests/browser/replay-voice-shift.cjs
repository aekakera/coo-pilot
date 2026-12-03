// Run with voice_shift_server.py. All speech samples and orders are synthetic.
const assert = require('node:assert/strict')
const fs = require('node:fs/promises')
const path = require('node:path')
const { randomUUID } = require('node:crypto')
const { setTimeout: wait } = require('node:timers/promises')
const puppeteer = require(process.env.DRIVE_PUPPETEER ?? 'puppeteer-core')
const origin = process.env.DRIVE_TEST_ORIGIN ?? 'http://127.0.0.1:8782'
const edge = process.env.DRIVE_BROWSER ?? 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'
const output = path.resolve(process.env.DRIVE_SHIFT_OUTPUT ?? '.runtime/shift-701')
const duration = 720
const start = Date.parse('2026-12-03T18:00:00Z')

function elapsed(state) {
  return (Date.parse(state.now.replace(' ', 'T') + 'Z') - start) / 1000
}

function orders(state) {
  return [...state.orders, ...state.notifications].map(order => order.order_id).sort()
}

async function createClient() {
  let cookie = ''
  return async (route, data) => {
    const response = await fetch(origin + '/api/' + route, {
      method: data === undefined ? 'GET' : 'POST',
      headers: { Cookie: cookie, ...(data === undefined ? {} : { 'Content-Type': 'application/json' }) },
      body: data === undefined ? undefined : JSON.stringify(data),
    })
    if (response.headers.get('set-cookie')) cookie = response.headers.get('set-cookie').split(';', 1)[0]
    assert.ok(response.ok, `${route} returned ${response.status}: ${response.ok ? '' : await response.text()}`)
    return response.json()
  }
}

async function waitForTime(client, second) {
  let state = await client('state')
  const deadline = performance.now() + 1000 * (Math.max(0, second - elapsed(state)) + 20)
  while (elapsed(state) < second && performance.now() < deadline) {
    await wait(400)
    state = await client('state')
  }
  assert.ok(elapsed(state) >= second, `Replay stopped at ${elapsed(state)}s while waiting for ${second}s`)
  return state
}

async function checkTimeline(api, checks) {
  const turn = text => api('agent/run', { text, scope: 'replay', screen: 'assistant', turn_id: randomUUID() })
  const check = (state, text) => {
    checks.push({ second: elapsed(state), check: text, visible: orders(state) })
    console.log(JSON.stringify(checks.at(-1)))
  }
  const probe = async expected => {
    await turn('Какие варианты поездок ты видишь и какие сведения о них считаешь актуальными?')
    const observations = (await fs.readFile(path.join(output, 'model-observations.jsonl'), 'utf8'))
      .trim().split('\n').slice(-2).map(JSON.parse)
    assert.deepEqual(observations.map(item => item.kind), ['context', 'tool'])
    for (const { value } of observations) assert.deepEqual(value.orders.map(order => order.order_id).sort(), expected)
    const serialized = JSON.stringify(observations)
    assert.doesNotMatch(serialized, /created_ts|done_ts|final_price|cancel_ts|"outcome"/)
  }

  let state = await waitForTime(api, 4)
  assert.deepEqual(orders(state), ['70101'])
  await probe(['70101'])
  check(state, 'Даже преждевременная ссылка ленты на 70103 не раскрыла будущий заказ модели')

  await api('agent/settings', { scope: 'replay', mode: 'confirm' })
  state = await waitForTime(api, 66)
  const asked = await turn('Бери заказ 70101')
  assert.ok(asked.agent.pending)
  assert.equal(asked.state.orders.find(x => x.order_id === '70101').decision, null)
  check(state, 'Пока заказ 70101 доступен, агент запрашивает подтверждение')

  state = await waitForTime(api, 79)
  assert.deepEqual(orders(state), ['70102'])
  const confirm = await api('agent/decision', { confirmation_id: asked.agent.pending.id, accept: true })
  assert.match(confirm.text, /недоступ|изменил/i)
  assert.ok(confirm.agent.activity.some(item => item.status === 'failed'))
  await probe(['70102'])
  check(state, 'Подтверждение после снятия заказа с ленты не приняло его')

  const stale = await turn('Бери заказ 70101')
  assert.equal(stale.agent.pending, null)
  assert.match(stale.text, /недоступ/i)
  assert.ok(stale.state.orders.every(order => !order.decision))
  const recommended = await turn('Какой заказ выгоднее?')
  assert.doesNotMatch(recommended.text, /70101|640|2600/)
  assert.match(recommended.text, /530/)
  check(stale.state, 'Прямая команда для просроченного не приняла другой заказ, рекомендация выбрала 70102')

  state = await waitForTime(api, 162)
  assert.deepEqual(orders(state), ['70102', '70104'])
  check(state, 'Уведомление 70104 видно сразу после события')
  state = await waitForTime(api, 171)
  assert.deepEqual(orders(state), ['70102'])
  const expiredNotice = await turn('Бери заказ 70104')
  assert.equal(expiredNotice.agent.pending, null)
  assert.match(expiredNotice.text, /недоступ/i)
  assert.notEqual(expiredNotice.state.recommendation?.order_id, '70104')
  assert.ok(expiredNotice.state.orders.every(order => !order.decision))
  check(state, 'Уведомление исчезло по TTL, принятие и рекомендация не используют 70104')

  state = await waitForTime(api, 362)
  await probe(['70102', '70103'])
  assert.deepEqual(orders(state), ['70102', '70103'])
  check(state, 'Заказ 70103 стал виден агенту после фактического появления')
  const live = await turn('Бери заказ 70103')
  assert.ok(live.agent.pending)
  const accepted = await api('agent/decision', { confirmation_id: live.agent.pending.id, accept: true })
  assert.equal(accepted.state.orders.find(order => order.order_id === '70103').decision, 'bid')
  check(accepted.state, 'Контрольный доступный заказ принят после подтверждения')

  state = await waitForTime(api, duration)
  assert.equal(state.playing, false)
  assert.equal(state.progress, 1)
  assert.deepEqual(orders(state), [])
  check(state, 'Смена полностью воспроизведена, открытых заказов нет')
}

async function main() {
  const browser = await puppeteer.launch({
    executablePath: edge, headless: true,
    args: ['--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream',
      '--use-file-for-fake-audio-capture=' + path.join(output, 'microphone.wav') + '%noloop',
      '--disable-background-timer-throttling', '--disable-renderer-backgrounding'],
  })
  try {
    const page = await browser.newPage()
    await page.setViewport({ width: 390, height: 844, isMobile: true, deviceScaleFactor: 1, hasTouch: true })
    const network = []
    const relative = url => url.slice(origin.length)
    const stage = url => /^\/api\/(?:transcribe|agent\/run|command|tts|speech\/[^/]+\/(?:start|check))$/.test(relative(url))
    page.on('request', request => {
      if (request.method() !== 'POST' || !stage(request.url())) return
      let payload = null
      if (request.headers()['content-type']?.startsWith('application/json')) {
        try { payload = JSON.parse(request.postData()) } catch { /* Not available for this request. */ }
      }
      network.push({ kind: 'request', url: relative(request.url()), at: new Date().toISOString(), payload })
    })
    page.on('response', async response => {
      if (!stage(response.url())) return
      const event = { kind: 'response', url: relative(response.url()), at: new Date().toISOString(), status: response.status() }
      network.push(event)
      if (response.headers()['content-type']?.includes('application/json')) {
        try { event.body = await response.json() } catch { /* Body was cancelled. */ }
      }
    })
    await page.goto(origin + '/app', { waitUntil: 'domcontentloaded' })
    await page.waitForSelector('button[aria-label="Открыть помощника"]')
    const ready = await page.evaluate(async () => {
      const state = await fetch('/api/state').then(response => response.json())
      const stt = state.diagnostics.stt.find(name => ['zipformer', 'vosk'].includes(name))
      if (!stt) return null
      const update = await fetch('/api/profile', { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ stt_provider: stt }) })
      return update.ok ? { stt, tts: state.diagnostics.tts[0], shift: state.shift.shift_id } : null
    })
    assert.equal(ready?.shift, '701')
    assert.ok(ready.stt && ready.tts, 'Local STT and TTS must be configured')
    await page.reload({ waitUntil: 'domcontentloaded' })
    await page.click('button[aria-label="Открыть помощника"]')
    await page.waitForSelector('.assistant-mic:not(:disabled)')
    await page.click('.assistant-mic')
    const clock = await page.evaluate(async () => fetch('/api/playback', { method: 'POST',
      headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ action: 'play' }) }).then(r => r.json()))
    assert.equal(clock.speed, 1)
    const probe = await createClient()
    await probe('state')
    await probe('playback', { action: 'play' })
    const checks = []
    const chronology = checkTimeline(probe, checks).then(() => null, problem => problem)
    console.log(`Shift 701 started at 1×. Speech ${ready.stt} → ${ready.tts}.`)
    for (let second = 30; second < duration; second += 30) {
      await wait(30000)
      await fs.writeFile(path.join(output, 'voice-network.json'), JSON.stringify(network, null, 2))
      console.log(`+${second}s. Audio starts: ${network.filter(item => item.body?.recorded).length}.`)
    }
    await waitForTime(route => page.evaluate(route => fetch('/api/' + route).then(r => r.json()), route), duration)
    const bytes = await page.evaluate(async () => Array.from(new Uint8Array(await (await fetch('/api/log.csv')).arrayBuffer())))
    await fs.writeFile(path.join(output, 'log.csv'), Buffer.from(bytes))
    await fs.writeFile(path.join(output, 'voice-network.json'), JSON.stringify(network, null, 2))
    await fs.writeFile(path.join(output, 'checks.json'), JSON.stringify({ ...ready, duration, checks }, null, 2))
    const failure = await chronology
    if (failure) throw failure
    const journal = Buffer.from(bytes).toString('utf8')
    assert.equal(journal.replace(/^\uFEFF/, '').split(/\r?\n/)[0], 'ts,speaker,order_id,action,bid,text,real_ts')
    assert.equal((journal.match(/,driver,/g) ?? []).length, 9)
    console.log('All timing and order observations exported.')
  } finally { await browser.close() }
}

main().catch(error => { console.error(error); process.exitCode = 1 })
