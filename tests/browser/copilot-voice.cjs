// Use a synthetic Russian WAV with a trailing pause. Requires local STT and TTS on the server.
const assert = require('node:assert/strict')
const { resolve } = require('node:path')
const puppeteer = require(process.env.DRIVE_PUPPETEER ?? 'puppeteer-core')
const origin = process.env.DRIVE_TEST_ORIGIN ?? 'http://127.0.0.1:8772'
const edge = process.env.DRIVE_BROWSER ?? 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'
const wave = resolve(process.env.DRIVE_WAV_FILE ?? '.runtime/mic-test.wav')

async function main() {
  const browser = await puppeteer.launch({
    executablePath: edge, headless: true,
    args: ['--use-fake-ui-for-media-stream', '--use-fake-device-for-media-stream',
      '--use-file-for-fake-audio-capture=' + wave],
  })
  try {
    const page = await browser.newPage()
    await page.setViewport({ width: 390, height: 844, isMobile: true, deviceScaleFactor: 1, hasTouch: true })
    await page.goto(origin + '/app', { waitUntil: 'domcontentloaded' })
    await page.waitForSelector('button[aria-label="Открыть помощника"]')
    const local = await page.evaluate(async () => {
      const current = await fetch('/api/state').then(response => response.json())
      const provider = current.diagnostics.stt.find(name => ['zipformer', 'vosk'].includes(name))
      if (!provider) return false
      return (await fetch('/api/profile', { method: 'POST', headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ stt_provider: provider }) })).ok
    })
    assert.equal(local, true, 'A local speech recognizer is required for this test.')
    await page.reload({ waitUntil: 'domcontentloaded' })
    await page.waitForSelector('button[aria-label="Открыть помощника"]')
    await page.click('button[aria-label="Открыть помощника"]')
    await page.waitForFunction(() => {
      const microphone = document.querySelector('.assistant-mic')
      return microphone && !microphone.disabled
    })
    const transcript = page.waitForResponse(response => response.url().endsWith('/api/transcribe') && response.ok())
    const started = page.waitForResponse(response => /\/api\/speech\/[^/]+\/start$/.test(response.url()) && response.ok())
    await page.click('.assistant-mic')
    const recognition = await (await transcript).json()
    assert.match(recognition.text.toLowerCase(), /заказ/)
    assert.equal((await (await started).json()).recorded, true)
    const journal = await page.evaluate(() => fetch('/api/log.csv').then(response => response.text()))
    assert.equal(journal.replace(/^\uFEFF/, '').split(/\r?\n/)[0], 'ts,speaker,order_id,action,bid,text,real_ts')
    assert.match(journal, /,driver,/)
    assert.match(journal, /,assistant,/)
    if (await page.$eval('.assistant-mic', button => button.getAttribute('aria-pressed')) === 'true') await page.click('.assistant-mic')
    process.stdout.write('PASS Russian audio input, actual playback start and unchanged log.csv fields.\n')
  } finally { await browser.close() }
}

main().catch(error => { console.error(error); process.exitCode = 1 })
