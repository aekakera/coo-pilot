// Real-device rehearsal with a native Windows audio source across the acoustic path.
const fs = require('node:fs/promises')
const path = require('node:path')
const assert = require('node:assert/strict')
const { execFile } = require('node:child_process')
const { promisify } = require('node:util')
const { setTimeout: sleep } = require('node:timers/promises')
const puppeteer = require(process.env.DRIVE_PUPPETEER || 'puppeteer-core')

const origin = process.env.DRIVE_STAND || 'http://127.0.0.1:8796'
const audioDir = process.env.DRIVE_REHEARSAL_AUDIO
const evidence = process.env.DRIVE_REHEARSAL_OUTPUT
const devicePattern = process.env.DRIVE_AUDIO_DEVICE || 'Realtek'
const cold = process.argv.includes('--cold')
const probe = process.argv.includes('--probe')
const virtual = process.argv.includes('--virtual')
const realBrowserSpeaker = process.argv.includes('--browser-speaker')
const noisy = process.argv.includes('--noise')
const record = process.argv.includes('--record')
const execute = promisify(execFile)
const segments = cold ? [[14, 1], [49, 2], [81, 2]]
  : [[14, 1], [48, 2], [82, 2], [119, 4], [164, 5], [233, 6], [266, 7],
    [344, 2], [437, 8], [477, 9], [535, 10]]
const steps = []
const state = { started: 0, id: null, blocked: 0 }

async function click(page, name) {
  await page.waitForFunction(label => [...document.querySelectorAll('button')].some(button =>
    button.textContent.trim() === label && !button.disabled), { timeout: 9000, polling: 120 }, name)
  await page.evaluate(label => [...document.querySelectorAll('button')].find(button => button.textContent.trim() === label).click(), name)
}

async function call(page, endpoint) {
  return page.evaluate(async url => {
    const response = await fetch(url, { cache: 'no-store' })
    if (!response.ok) throw new Error(String(response.status))
    return response.headers.get('content-type').includes('json') ? response.json() : response.text()
  }, '/api/semifinal' + endpoint)
}

async function warmAudio(page) {
  return page.evaluate(async pattern => {
    const match = new RegExp(pattern, 'i')
    const permission = await navigator.mediaDevices.getUserMedia({ audio: true })
    const devices = await navigator.mediaDevices.enumerateDevices()
    permission.getTracks().forEach(track => track.stop())
    const input = devices.find(item => item.kind === 'audioinput' && !['default', 'communications'].includes(item.deviceId) && match.test(item.label))
    const output = devices.find(item => item.kind === 'audiooutput' && !['default', 'communications'].includes(item.deviceId) && match.test(item.label))
    if (!input || !output) throw new Error('Configured physical microphone or speakers not found')
    return { input: { id: input.deviceId, label: input.label }, output: { id: output.deviceId, label: output.label } }
  }, devicePattern)
}

async function playDriver(clip) {
  const { stdout } = await execute(process.env.DRIVE_PYTHON || 'python',
    [path.join(__dirname, 'play-windows-wav.py'), clip, devicePattern], { windowsHide: true, timeout: 8500 })
  return JSON.parse(stdout)
}

async function playFromBrowser(page, id, clip) {
  const sample = await fs.readFile(clip, 'base64')
  const result = await page.evaluate(async (data, sink) => {
    let context = window.acousticDriver
    if (!context) {
      context = new AudioContext()
      window.acousticDriver = context
      await context.setSinkId(sink)
      await context.resume()
    }
    const source = context.createBufferSource()
    source.buffer = await context.decodeAudioData(Uint8Array.from(atob(data), item => item.charCodeAt(0)).buffer)
    const gain = context.createGain()
    gain.gain.value = 1.65
    source.connect(gain).connect(context.destination)
    const start = Date.now()
    source.start()
    return new Promise((resolve, reject) => {
      const deadline = setTimeout(() => reject(new Error('Realtek browser playback stalled')), 6500)
      source.onended = () => {
        clearTimeout(deadline)
        resolve({ start, end: Date.now(), output: 'Realtek, Web Audio' })
      }
    })
  }, sample, id)
  return result
}

async function installVirtualMicrophone(page) {
  await page.evaluateOnNewDocument(withNoise => {
    let context
    let destination
    navigator.mediaDevices.getUserMedia = async () => {
      if (!context) {
        context = new AudioContext()
        destination = context.createMediaStreamDestination()
        if (withNoise) {
          const sample = context.createBuffer(1, context.sampleRate * 2, context.sampleRate)
          const values = sample.getChannelData(0)
          let seed = 41
          for (let index = 0; index < values.length; index++) {
            seed = (Math.imul(seed, 1664525) + 1013904223) >>> 0
            values[index] = (seed / 4294967296 - .5) * .012 + .004 * Math.sin(index * 2 * Math.PI * 72 / context.sampleRate)
          }
          const noise = context.createBufferSource()
          noise.buffer = sample
          noise.loop = true
          noise.connect(destination)
          noise.start()
        }
      }
      await context.resume()
      return destination.stream.clone()
    }
    window.playTestClip = async base64 => {
      const input = Uint8Array.from(atob(base64), character => character.charCodeAt(0))
      const source = context.createBufferSource()
      source.buffer = await context.decodeAudioData(input.buffer)
      source.connect(destination)
      const start = Date.now()
      source.start()
      return new Promise(resolve => {
        source.onended = () => resolve({ start, end: Date.now(), output: 'virtual microphone' })
      })
    }
  }, noisy)
}

async function startAcousticTrace(page, id) {
  await page.evaluate(async input => {
    const microphone = await navigator.mediaDevices.getUserMedia({
      audio: { deviceId: { exact: input }, echoCancellation: false, noiseSuppression: false, autoGainControl: false },
    })
    const context = new AudioContext()
    await context.resume()
    const analyser = context.createAnalyser()
    analyser.fftSize = 512
    context.createMediaStreamSource(microphone).connect(analyser)
    const buffer = new Float32Array(analyser.fftSize)
    window.acousticFrames = []
    setInterval(() => {
      analyser.getFloatTimeDomainData(buffer)
      let sum = 0
      for (const sample of buffer) sum += sample * sample
      window.acousticFrames.push([Date.now(), Math.round(Math.sqrt(sum / buffer.length) * 100000) / 100000])
    }, 10)
  }, id)
}

async function capture(page, name) {
  await page.screenshot({ path: path.join(evidence, name + '.png') })
}

async function recordSection(page) {
  const cdp = await page.createCDPSession()
  const directory = path.join(evidence, 'frames')
  await fs.mkdir(directory, { recursive: true })
  const frames = []
  cdp.on('Page.screencastFrame', frame => {
    void cdp.send('Page.screencastFrameAck', { sessionId: frame.sessionId }).catch(() => undefined)
    if (!frame.metadata.timestamp) return
    const name = 'frame-' + String(frames.length).padStart(4, '0') + '.jpg'
    frames.push({ name, at: frame.metadata.timestamp, saved: fs.writeFile(path.join(directory, name), Buffer.from(frame.data, 'base64')) })
  })
  await cdp.send('Page.startScreencast', { format: 'jpeg', quality: 85, maxWidth: 1280, everyNthFrame: 2 })
  await sleep(12_000)
  await cdp.send('Page.stopScreencast')
  await cdp.detach()
  await Promise.all(frames.map(frame => frame.saved))
  const index = frames.map(({ name, at }, index) => {
    const seconds = index+1 < frames.length ? Math.max(.033, frames[index+1].at-at) : 1
    return 'file ' + name + '\nduration ' + seconds
  })
  if (frames.length) index.push('file ' + frames.at(-1).name)
  await fs.writeFile(path.join(directory, 'frames.txt'), index.join('\n') + '\n')
}

async function main() {
  assert(audioDir && evidence, 'Set audio and evidence directories')
  await fs.mkdir(evidence, { recursive: true })
  const clips = Array.from({ length: 12 }, (_, index) =>
    path.join(audioDir, 'driver-' + String(index).padStart(2, '0') + '.wav'))
  await Promise.all(clips.map(clip => fs.access(clip)))
  const options = {
    executablePath: process.env.DRIVE_EDGE, headless: true, ignoreDefaultArgs: virtual ? [] : ['--mute-audio'],
    args: ['--use-fake-ui-for-media-stream', '--autoplay-policy=no-user-gesture-required',
      '--disable-background-timer-throttling', '--disable-renderer-backgrounding'],
  }
  console.log('Opening Edge')
  const stand = await puppeteer.launch(options)
  const drivePlayer = realBrowserSpeaker ? await puppeteer.launch(options) : null
  try {
    console.log('Opening the stand and audio pages')
    const [page, audio] = await Promise.all([stand.newPage(), stand.newPage()])
    await page.setViewport({ width: 1440, height: 900 })
    if (virtual) await installVirtualMicrophone(page)
    let speak = index => playDriver(clips[index])
    if (virtual) speak = async index => page.evaluate(data => window.playTestClip(data), await fs.readFile(clips[index], 'base64'))
    if (drivePlayer) {
      const tabs = await drivePlayer.pages()
      const driverWindow = tabs[0] ?? await drivePlayer.newPage()
      await driverWindow.goto(origin + '/semifinal')
      const output = (await warmAudio(driverWindow)).output
      speak = index => playFromBrowser(driverWindow, output.id, clips[index])
    }
    if (probe) await page.evaluateOnNewDocument(() => {
      const request = window.fetch
      window.capturedWavs = []
      window.fetch = function (...args) {
        const [url, init] = args
        if (typeof url === 'string' && init?.body instanceof Blob && /mic-check|voice\?/.test(url)) {
          const item = { at: Date.now(), size: init.body.size }
          init.body.arrayBuffer().then(buffer => { item.bytes = Array.from(new Uint8Array(buffer)) })
          window.capturedWavs.push(item)
        }
        return request.apply(this, args)
      }
    })
    const errors = []
    page.on('pageerror', error => errors.push(error.message))
    page.on('response', async response => {
      if (response.url().includes('/mic-check')) {
        const answer = await response.text().catch(() => '')
        console.log(JSON.stringify({ kind: 'preflight', status: response.status(), answer }))
      }
    })
    page.on('request', request => {
      const fault = request.url().includes('/voice?') && !cold && state.started && Date.now() - state.started > 265_000
          && Date.now() - state.started < 272_000 && state.blocked === 0
      if (fault) {
        state.blocked++
        return request.abort('internetdisconnected')
      }
      return request.continue()
    })
    await page.setRequestInterception(true)
    await Promise.all([page.goto(origin + '/semifinal'), audio.goto(origin + '/semifinal')])
    await page.bringToFront()
    if (process.env.DRIVE_REHEARSAL_IMPORT) {
      await page.waitForFunction(() => !document.querySelector('.semi-setup select')?.disabled &&
        document.querySelector('.semi-setup select')?.options.length > 0, { timeout: 10000, polling: 120 })
      const input = await page.$('input[aria-label="Импорт ZIP или CSV"]')
      const imported = page.waitForResponse(response => response.url().endsWith('/api/semifinal/import'))
      await input.uploadFile(process.env.DRIVE_REHEARSAL_IMPORT)
      const response = await imported
      assert(response.ok(), `Import failed: HTTP ${response.status()}`)
      const { sources } = await response.json()
      assert(sources.length && !sources[0].training, 'Expected one or more imported shifts')
      await page.waitForFunction(() => document.querySelector('.semi-setup select')?.selectedOptions[0]
        ?.textContent.includes('Импортированная'), { timeout: 10000, polling: 120 })
      console.log(JSON.stringify({ kind: 'import', shifts: sources.map(source => source.shift) }))
    }
    console.log('Opening physical audio devices')
    const hardware = virtual ? { input: { label: 'virtual' }, output: { label: 'muted Edge' } } : await warmAudio(page)
    if (!cold) await page.waitForFunction(async () => (await (await fetch('/api/semifinal')).json()).ready, { timeout: 20000, polling: 300 })
    if (!virtual) await startAcousticTrace(audio, (await warmAudio(audio)).input.id)
    console.log('Checking microphone and speakers on the stand')
    await click(page, 'Микрофон')
    if (!virtual) {
      console.log('The browser microphone was requested')
      await page.waitForFunction(id => [...document.querySelectorAll('option')].some(option => option.value === id),
        { timeout: 5000, polling: 100 }, hardware.input.id)
      await page.evaluate(({ input, output }) => {
        for (const select of document.querySelectorAll('select')) {
          const options = [...select.options]
          const value = [input.id, output.id].find(id => options.some(option => option.value === id))
          if (value) { select.value = value; select.dispatchEvent(new Event('change', { bubbles: true })) }
        }
      }, hardware)
      await click(page, 'Микрофон')
    }
    await sleep(900)
    console.log('Playing the microphone-check phrase')
    const beforeMic = Date.now()
    const mic = await speak(0)
    if (probe) {
      const ranges = [mic]
      for (const index of [1, 2, 4]) {
        await sleep(2300)
        ranges.push(await speak(index))
      }
      await sleep(2200)
      const acoustic = virtual ? [] : await audio.evaluate(() => window.acousticFrames)
      const captured = await page.evaluate(() => window.capturedWavs)
      for (const [index, item] of captured.entries()) {
        await fs.writeFile(path.join(evidence, 'capture-' + index + '.wav'), Buffer.from(item.bytes ?? []))
        delete item.bytes
      }
      const result = { hardware, ranges, captured }
      await fs.writeFile(path.join(evidence, 'probe.json'), JSON.stringify(result, null, 2))
      await fs.writeFile(path.join(evidence, 'acoustic.json'), JSON.stringify(acoustic))
      console.log(JSON.stringify(result))
      return
    }
    try {
      await page.waitForFunction(() => document.querySelector('.semi-check')?.textContent.includes('Микрофон распознал'), { timeout: 8000, polling: 100 })
    } catch (error) {
      console.error(await page.$eval('.semi-setup', element => element.innerText))
      throw error
    }
    const micReady = Date.now()
    const preflightHeard = await page.$eval('.semi-check', element => element.textContent)
    console.log(preflightHeard)
    await click(page, 'Звук')
    const beforeSound = Date.now()
    await page.waitForFunction(() => ![...document.querySelectorAll('button')].find(button => button.textContent.trim() === 'Начать смену')?.disabled, { timeout: 10000, polling: 100 })
    const soundReady = Date.now()
    await capture(page, 'setup')
    const startResponse = page.waitForResponse(response => response.url().endsWith('/api/semifinal/start') && response.ok())
    await click(page, 'Начать смену')
    const meta = await (await startResponse).json()
    state.started = Date.now()
    state.id = meta.id
    console.log(JSON.stringify({ kind: 'start', cold, hardware, id: meta.id, preflightHeard }))
    const recording = record ? sleep(44_000).then(() => recordSection(page)).catch(error => {
      errors.push('Screen recording: '+error.message)
    }) : Promise.resolve()

    for (const [second, index] of segments) {
      await sleep(Math.max(0, state.started + second * 1000 - Date.now()))
      const spoken = await speak(index)
      await sleep(3100)
      const current = await call(page, '/run/' + state.id)
      const observation = {
        second, clip: index, spoken, phase: current.phase, decisions: current.decisions, reply: current.reply,
        conditions: current.conditions, feed: current.feed.map(order => order.id),
        notice: current.notifications.map(order => order.id),
        voiceProblem: await page.$eval('.semi-phrases', element => element.innerText),
      }
      steps.push(observation)
      console.log(JSON.stringify({ kind: 'observation', ...observation }))
      if (second === 48 || second === 49) await capture(page, 'accepted')
    }

    if (!cold) {
      await page.waitForSelector('main[data-stage="finished"]', { timeout: 70000 })
      await capture(page, 'finished')
    }
    const log = await call(page, '/run/' + state.id + '/log.csv')
    const diagnostics = await call(page, '/run/' + state.id + '/diagnostics')
    const acoustic = virtual ? [] : await audio.evaluate(() => window.acousticFrames)
    await recording
    const result = { cold, virtual, noisy, close: Date.now(), start: state.started, id: state.id, cut: state.blocked, errors, hardware,
      preflight: { mic, beforeMic, micReady, beforeSound, soundReady, heard: preflightHeard }, steps }
    await Promise.all([
      fs.writeFile(path.join(evidence, 'log.csv'), log),
      fs.writeFile(path.join(evidence, 'stages.json'), JSON.stringify(diagnostics, null, 2)),
      fs.writeFile(path.join(evidence, 'acoustic.json'), JSON.stringify(acoustic)),
      fs.writeFile(path.join(evidence, 'rehearsal.json'), JSON.stringify(result, null, 2)),
    ])
    console.log(JSON.stringify({ kind: 'complete', ...result, steps: steps.length, phrases: diagnostics.turns.length }))
  } finally {
    await stand.close()
    await drivePlayer?.close()
  }
}

main().catch(error => { console.error(error); process.exitCode = 1 })
