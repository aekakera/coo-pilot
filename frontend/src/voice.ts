export type VoiceInputProvider = 'browser' | 'backend'
export type Transcript = { text: string; endedAt: string }
export type VoiceStatus = 'idle' | 'listening' | 'capturing' | 'transcribing'

interface RecognitionEvent {
  resultIndex: number
  results: ArrayLike<{ isFinal: boolean; 0: { transcript: string } }>
}

interface Recognition {
  lang: string
  continuous: boolean
  interimResults: boolean
  onstart: (() => void) | null
  onspeechstart: (() => void) | null
  onspeechend: (() => void) | null
  onresult: ((event: RecognitionEvent) => void) | null
  onerror: ((event: { error: string }) => void) | null
  onend: (() => void) | null
  start(): void
  abort(): void
}

interface InputOptions {
  provider: VoiceInputProvider
  onTranscript: (transcript: Transcript) => void | Promise<void>
  onStatus?: (status: VoiceStatus) => void
  onError?: (message: string) => void
  onPhraseError?: (message: string) => void
  onSpeechStart?: () => void
  ignoreAudio?: () => boolean
  transcribe?: (wav: Blob, signal: AbortSignal) => Promise<string>
}

interface OutputOptions {
  synthesize?: (text: string, signal: AbortSignal) => Promise<Blob>
}

interface SpeechOptions {
  beforeStart?: () => boolean | Promise<boolean>
  onStart?: (iso: string) => void
  onEnd?: () => void
  onError?: (message: string) => void
}

const RUSSIAN = 'ru-RU'

function browserRecognition() {
  const speechWindow = window as Window & {
    SpeechRecognition?: new () => Recognition
    webkitSpeechRecognition?: new () => Recognition
  }
  return speechWindow.SpeechRecognition ?? speechWindow.webkitSpeechRecognition
}

export function browserRecognitionAvailable(): boolean {
  return Boolean(browserRecognition())
}

export function microphoneAvailable(): boolean {
  return nativeMicrophoneAvailable()
    || (typeof navigator.mediaDevices?.getUserMedia === 'function' && typeof window.AudioContext === 'function')
}

let androidMicrophone: MessagePort | undefined
let microphoneRequest = 0

export function nativeMicrophoneAvailable(): boolean {
  return androidMicrophone !== undefined
}

window.addEventListener('message', event => {
  if (window.top !== window || !window.isSecureContext || androidMicrophone
      || (event.source !== null && event.source !== window)
      || event.data !== 'drive:microphone:v1' || event.ports.length !== 1) return
  androidMicrophone = event.ports[0]
  androidMicrophone.start()
})

function findVoice(): SpeechSynthesisVoice | undefined {
  const voices = window.speechSynthesis?.getVoices().filter(voice => voice.lang.split(/[-_]/)[0].toLowerCase() === 'ru')
  return voices?.find(voice => voice.localService) ?? voices?.[0]
}

export function voiceAvailable(): boolean {
  return Boolean(findVoice())
}

// Aggregate small render quanta into roughly 20 ms frames before crossing threads.
const CAPTURE_PROCESSOR = `
  class DriveCapture extends AudioWorkletProcessor {
    constructor() {
      super();
      this.size = Math.round(sampleRate * 0.02);
      this.frame = new Float32Array(this.size);
      this.offset = 0;
    }
    process(inputs) {
      const channel = inputs[0]?.[0];
      if (!channel) return true;
      for (let index = 0; index < channel.length; index++) {
        this.frame[this.offset++] = channel[index];
        if (this.offset === this.size) {
          this.port.postMessage(this.frame, [this.frame.buffer]);
          this.frame = new Float32Array(this.size);
          this.offset = 0;
        }
      }
      return true;
    }
  }
  registerProcessor('drive-capture', DriveCapture);
`

/** Adaptive speech segmentation with a short preroll and a monotonic sample clock. */
class VoiceActivity {
  private floor = 0.0015
  private prefix: Float32Array[] = []
  private prefixSamples = 0
  private voicedSamples = 0
  private silence = 0
  private speech: Float32Array[] = []
  private speechSamples = 0
  private lastVoicedAt = 0

  constructor(private readonly rate: number, private readonly onBegin: () => void) {}

  feed(frame: Float32Array, capturedAt: number) {
    let energy = 0
    for (const sample of frame) energy += sample * sample
    const amplitude = Math.sqrt(energy / frame.length)
    const voiced = amplitude > Math.max(0.004, this.floor * 2.8)
    if (!this.speech.length) {
      this.prefix.push(frame)
      this.prefixSamples += frame.length
      while (this.prefixSamples > this.rate * 0.18 && this.prefix.length > 1) {
        this.prefixSamples -= this.prefix.shift()!.length
      }
      this.voicedSamples = voiced ? this.voicedSamples + frame.length : 0
      if (!voiced) this.floor = this.floor * 0.97 + amplitude * 0.03
      if (this.voicedSamples < this.rate * 0.04) return null
      this.speech = this.prefix
      this.speechSamples = this.prefixSamples
      this.prefix = []
      this.prefixSamples = 0
      this.silence = 0
      this.lastVoicedAt = capturedAt
      this.onBegin()
      return null
    }
    this.speech.push(frame)
    this.speechSamples += frame.length
    if (voiced) {
      this.silence = 0
      this.voicedSamples += frame.length
      this.lastVoicedAt = capturedAt
    } else {
      this.silence += frame.length
    }
    if (this.silence < this.rate * 0.32 && this.speechSamples < this.rate * 12) return null

    const phrase = this.voicedSamples >= this.rate * 0.08
      ? { wav: wavFromFrames(this.speech, this.speechSamples, this.rate), endedAt: new Date(this.lastVoicedAt).toISOString() }
      : null
    this.reset()
    return phrase ?? 'noise'
  }

  reset() {
    this.prefix = []
    this.prefixSamples = 0
    this.speech = []
    this.speechSamples = 0
    this.voicedSamples = 0
    this.silence = 0
  }
}

function wavFromFrames(frames: Float32Array[], count: number, sourceRate: number): Blob {
  const targetRate = 16000
  const samples = new Float32Array(count)
  let offset = 0
  let peak = 0
  for (const frame of frames) {
    samples.set(frame, offset)
    for (const sample of frame) peak = Math.max(peak, Math.abs(sample))
    offset += frame.length
  }
  const gain = peak > 0 && peak < 0.3 ? Math.min(4, 0.3 / peak) : 1
  const ratio = sourceRate / targetRate
  const length = Math.floor(count / ratio)
  const bytes = new ArrayBuffer(44 + length * 2)
  const view = new DataView(bytes)
  const ascii = (at: number, value: string) => {
    for (let index = 0; index < value.length; index++) view.setUint8(at + index, value.charCodeAt(index))
  }
  ascii(0, 'RIFF')
  view.setUint32(4, bytes.byteLength - 8, true)
  ascii(8, 'WAVE')
  ascii(12, 'fmt ')
  view.setUint32(16, 16, true)
  view.setUint16(20, 1, true)
  view.setUint16(22, 1, true)
  view.setUint32(24, targetRate, true)
  view.setUint32(28, targetRate * 2, true)
  view.setUint16(32, 2, true)
  view.setUint16(34, 16, true)
  ascii(36, 'data')
  view.setUint32(40, length * 2, true)
  for (let index = 0; index < length; index++) {
    const from = Math.floor(index * ratio)
    const to = Math.max(from + 1, Math.floor((index + 1) * ratio))
    let sum = 0
    for (let sample = from; sample < to; sample++) sum += samples[sample]
    const average = Math.max(-1, Math.min(1, sum / (to - from) * gain))
    view.setInt16(44 + index * 2, average * 32767, true)
  }
  return new Blob([bytes], { type: 'audio/wav' })
}

export class VoiceInput {
  private session: AbortController | null = null
  private recognition: Recognition | null = null
  private context: AudioContext | null = null
  private stream: MediaStream | null = null
  private restartTimer?: number

  constructor(private readonly options: InputOptions) {}

  async start(): Promise<void> {
    if (this.session) return
    const session = new AbortController()
    this.session = session
    try {
      if (this.options.provider === 'browser') this.startBrowser(session.signal)
      else await this.startMicrophone(session.signal)
    } catch (error) {
      if (!session.signal.aborted) this.fail(error instanceof Error ? error.message : 'Не удалось включить микрофон.')
    }
  }

  stop(): void {
    this.session?.abort()
    this.session = null
    window.clearTimeout(this.restartTimer)
    this.recognition?.abort()
    this.recognition = null
    this.stream?.getTracks().forEach(track => track.stop())
    this.stream = null
    void this.context?.close().catch(() => undefined)
    this.context = null
    this.options.onStatus?.('idle')
  }

  private fail(message: string): void {
    this.stop()
    this.options.onError?.(message)
  }

  private startBrowser(signal: AbortSignal): void {
    const RecognitionClass = browserRecognition()
    if (!RecognitionClass) throw new Error('В этом браузере нужен серверный движок распознавания.')
    const recognition = new RecognitionClass()
    this.recognition = recognition
    recognition.lang = RUSSIAN
    recognition.continuous = true
    recognition.interimResults = false
    let endedAt = ''
    let playbackSpeech = false
    let pending: { text: string; timer: number } | null = null
    const emit = (at: string) => {
      if (!pending) return
      window.clearTimeout(pending.timer)
      const { text } = pending
      pending = null
      if (!signal.aborted && !this.options.ignoreAudio?.()) void this.options.onTranscript({ text, endedAt: at })
    }
    signal.addEventListener('abort', () => {
      if (pending) window.clearTimeout(pending.timer)
    }, { once: true })
    recognition.onstart = () => {
      if (!signal.aborted) this.options.onStatus?.('listening')
    }
    recognition.onspeechstart = () => {
      if (signal.aborted) return
      playbackSpeech = this.options.ignoreAudio?.() ?? false
      if (playbackSpeech) return
      endedAt = ''
      this.options.onStatus?.('capturing')
      this.options.onSpeechStart?.()
    }
    recognition.onspeechend = () => {
      if (playbackSpeech) return
      endedAt = new Date().toISOString()
      emit(endedAt)
    }
    recognition.onresult = event => {
      if (signal.aborted || playbackSpeech || this.options.ignoreAudio?.()) return
      const parts = []
      for (let index = event.resultIndex; index < event.results.length; index++) {
        const result = event.results[index]
        if (result.isFinal && result[0].transcript.trim()) parts.push(result[0].transcript.trim())
      }
      if (!parts.length) return
      this.options.onStatus?.('listening')
      if (endedAt) {
        void this.options.onTranscript({ text: parts.join(' '), endedAt })
      } else {
        const resultAt = new Date().toISOString()
        const text = pending ? `${pending.text} ${parts.join(' ')}` : parts.join(' ')
        if (pending) window.clearTimeout(pending.timer)
        pending = { text, timer: window.setTimeout(() => emit(resultAt), 150) }
      }
    }
    recognition.onerror = ({ error }) => {
      if (signal.aborted || error === 'aborted') return
      if (error === 'no-speech') {
        this.options.onPhraseError?.('Не удалось услышать голос. Повторите фразу.')
        return
      }
      const messages: Record<string, string> = {
        'not-allowed': 'Браузер не предоставил доступ к микрофону.',
        'service-not-allowed': 'Сервис распознавания недоступен в этом браузере.',
        'audio-capture': 'Браузер не обнаружил микрофон.',
        'language-not-supported': 'Этот язык недоступен в браузерном распознавании.',
        network: 'Сервис распознавания браузера недоступен. Проверьте сеть или включите серверное распознавание.',
      }
      this.fail(messages[error] ?? 'Браузер остановил распознавание.')
    }
    recognition.onend = () => {
      if (signal.aborted) return
      playbackSpeech = false
      this.restartTimer = window.setTimeout(() => {
        if (signal.aborted) return
        try {
          recognition.start()
        } catch {
          this.fail('Не удалось возобновить распознавание.')
        }
      }, 200)
    }
    recognition.start()
  }

  private async startMicrophone(signal: AbortSignal): Promise<void> {
    const transcribe = this.options.transcribe
    if (!transcribe || !microphoneAvailable()) throw new Error('Микрофон доступен по HTTPS или на localhost при настроенном распознавании.')
    if (androidMicrophone) {
      this.startAndroidMicrophone(androidMicrophone, signal, this.receiveAudio(16000, signal, transcribe))
      return
    }
    // Create and resume during the driver gesture so browsers can unlock audio.
    const context = new AudioContext()
    this.context = context
    void context.resume().catch(() => undefined)
    let stream: MediaStream
    try {
      stream = await navigator.mediaDevices.getUserMedia({ audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true, autoGainControl: true } })
    } catch (error) {
      if (error instanceof DOMException && error.name === 'NotAllowedError') throw new Error('Разрешите доступ к микрофону в браузере.')
      throw new Error('Не удалось открыть микрофон. Проверьте устройство и разрешения.')
    }
    if (signal.aborted) {
      stream.getTracks().forEach(track => track.stop())
      return
    }
    this.stream = stream
    if (context.state === 'suspended') void context.resume().catch(() => undefined)
    stream.getAudioTracks().forEach(track => track.addEventListener('ended', () => {
      if (!signal.aborted) this.fail('Микрофон отключён.')
    }, { once: true }))
    const source = context.createMediaStreamSource(stream)
    const silent = context.createGain()
    silent.gain.value = 0
    silent.connect(context.destination)
    const receive = this.receiveAudio(context.sampleRate, signal, transcribe)
    let capture: AudioWorkletNode | undefined
    if (context.audioWorklet) {
      const moduleUrl = URL.createObjectURL(new Blob([CAPTURE_PROCESSOR], { type: 'text/javascript' }))
      try {
        await context.audioWorklet.addModule(moduleUrl)
        if (signal.aborted) return
        capture = new AudioWorkletNode(context, 'drive-capture')
      } catch {
        // Use the main-thread audio callback if worklet modules are unavailable.
      } finally {
        URL.revokeObjectURL(moduleUrl)
      }
    }
    if (signal.aborted) return
    if (capture) {
      capture.port.onmessage = event => receive(event.data)
      source.connect(capture).connect(silent)
    } else {
      const processor = context.createScriptProcessor(1024, 1, 1)
      processor.onaudioprocess = event => receive(new Float32Array(event.inputBuffer.getChannelData(0)))
      source.connect(processor).connect(silent)
    }
    this.options.onStatus?.('listening')
  }

  private startAndroidMicrophone(port: MessagePort, signal: AbortSignal, receive: (frame: Float32Array) => void) {
    const id = String(++microphoneRequest)
    const prefix = id + ':'
    const timeout = window.setTimeout(() => this.fail('Микрофон Android не запустился. Нажмите ещё раз.'), 45000)
    const handleMessage = ({ data }: MessageEvent) => {
      if (typeof data !== 'string' || !data.startsWith(prefix)) return
      const message = data.slice(prefix.length)
      if (message === 'started') {
        window.clearTimeout(timeout)
        this.options.onStatus?.('listening')
      } else if (message === 'paused') {
        this.stop()
      } else if (message.startsWith('error:')) {
        this.fail(message.slice(6))
      } else if (message.startsWith('pcm:')) {
        const bytes = atob(message.slice(4))
        const frame = new Float32Array(bytes.length / 2)
        for (let index = 0; index < frame.length; index++) {
          const sample = bytes.charCodeAt(index * 2) | (bytes.charCodeAt(index * 2 + 1) << 8)
          frame[index] = (sample << 16 >> 16) / 32768
        }
        if (frame.length) receive(frame)
      }
    }
    port.addEventListener('message', handleMessage)
    signal.addEventListener('abort', () => {
      window.clearTimeout(timeout)
      port.removeEventListener('message', handleMessage)
      port.postMessage('stop:' + id)
    }, { once: true })
    port.postMessage('start:' + id)
  }

  private receiveAudio(rate: number, signal: AbortSignal, transcribe: NonNullable<InputOptions['transcribe']>) {
    const detector = new VoiceActivity(rate, () => {
      this.options.onStatus?.('capturing')
      this.options.onSpeechStart?.()
    })
    let pending = 0
    let requests = Promise.resolve()
    let ignoring = false
    return (frame: Float32Array) => {
      if (signal.aborted) return
      if (this.options.ignoreAudio?.()) {
        if (!ignoring) {
          detector.reset()
          this.options.onStatus?.(pending ? 'transcribing' : 'listening')
        }
        ignoring = true
        return
      }
      ignoring = false
      const phrase = detector.feed(frame, Date.now())
      if (!phrase) return
      if (phrase === 'noise' || pending >= 3) {
        if (phrase === 'noise' && !pending) this.options.onPhraseError?.('Фраза слишком короткая. Повторите её.')
        this.options.onStatus?.(pending ? 'transcribing' : 'listening')
        return
      }
      pending++
      this.options.onStatus?.('transcribing')
      requests = requests.then(async () => {
        if (signal.aborted) return
        const text = (await transcribe(phrase.wav, signal)).trim()
        if (signal.aborted) return
        if (text) await this.options.onTranscript({ text, endedAt: phrase.endedAt })
        else this.options.onPhraseError?.('Фразу не удалось разобрать. Попробуйте ещё раз.')
      }).catch(error => {
        if (!signal.aborted) this.options.onPhraseError?.(error instanceof Error ? error.message : 'Речь не распознана.')
      }).finally(() => {
        pending--
        if (!signal.aborted && pending === 0) this.options.onStatus?.('listening')
      })
    }
  }
}

export class VoiceOutput {
  private active: AbortController | null = null
  private readonly cache = new Map<string, Blob>()
  private echoUntil = 0

  constructor(private readonly options: OutputOptions = {}) {}

  get microphoneBlocked(): boolean {
    return performance.now() < this.echoUntil
  }

  warm(): void {
    window.speechSynthesis?.getVoices()
  }

  stop(): void {
    this.active?.abort()
    this.active = null
  }

  async speak(text: string, options: SpeechOptions = {}): Promise<boolean> {
    this.stop()
    const phrase = text.trim()
    if (!phrase) return false
    const active = new AbortController()
    this.active = active
    const { signal } = active
    const playback: SpeechOptions = {
      ...options,
      onStart: startedAt => {
        this.echoUntil = Infinity
        options.onStart?.(startedAt)
      },
      onEnd: () => {
        this.echoUntil = performance.now() + 200
        options.onEnd?.()
      },
    }
    try {
      const blob = await this.audio(phrase, signal)
      if (signal.aborted) return false
      if (blob) return await this.play(blob, signal, playback)
      if ((options.beforeStart && !await options.beforeStart()) || signal.aborted) return false
      return await this.speakNative(phrase, signal, playback)
    } catch (error) {
      if (!signal.aborted) options.onError?.(error instanceof Error ? error.message : 'Озвучивание недоступно.')
      return false
    } finally {
      if (this.active === active) this.active = null
    }
  }

  private async audio(text: string, signal: AbortSignal): Promise<Blob | undefined> {
    if (!this.options.synthesize) return undefined
    if (this.cache.has(text)) return this.cache.get(text)
    try {
      const blob = await this.options.synthesize(text, signal)
      if (signal.aborted || !blob.size) return undefined
      if (this.cache.size >= 48) this.cache.delete(this.cache.keys().next().value!)
      this.cache.set(text, blob)
      return blob
    } catch {
      return undefined
    }
  }

  private play(blob: Blob, signal: AbortSignal, options: SpeechOptions): Promise<boolean> {
    return new Promise((resolve, reject) => {
      const url = URL.createObjectURL(blob)
      const audio = new Audio(url)
      audio.preload = 'auto'
      let started = false
      let finished = false
      const timeout = window.setTimeout(() => finish(new Error('Озвучивание не запустилось. Проверьте настройки звука.')), 5000)
      const finish = (error?: Error) => {
        if (finished) return
        finished = true
        window.clearTimeout(timeout)
        signal.removeEventListener('abort', abort)
        audio.pause()
        audio.removeAttribute('src')
        URL.revokeObjectURL(url)
        if (started) options.onEnd?.()
        if (error && !signal.aborted) reject(error)
        else resolve(started)
      }
      const abort = () => finish()
      signal.addEventListener('abort', abort, { once: true })
      audio.addEventListener('playing', () => {
        if (finished) return
        window.clearTimeout(timeout)
        started = true
        options.onStart?.(new Date().toISOString())
      }, { once: true })
      audio.addEventListener('ended', () => finish(), { once: true })
      audio.addEventListener('error', () => finish(new Error('Не удалось воспроизвести ответ.')), { once: true })
      const start = async () => {
        try {
          const available = options.beforeStart ? await options.beforeStart() : true
          if (!available || signal.aborted || finished) return finish()
          await audio.play()
        } catch (error) {
          finish(error instanceof Error ? error : new Error('Не удалось начать воспроизведение ответа.'))
        }
      }
      if (audio.readyState >= 3) void start()
      else audio.addEventListener('canplay', () => void start(), { once: true })
    })
  }

  private speakNative(text: string, signal: AbortSignal, options: SpeechOptions): Promise<boolean> {
    return new Promise((resolve, reject) => {
      const synth = window.speechSynthesis
      if (!synth || typeof SpeechSynthesisUtterance === 'undefined') {
        reject(new Error('Браузерное озвучивание недоступно.'))
        return
      }
      const voice = findVoice()
      if (!voice && synth.getVoices().length) {
        reject(new Error('Установите русский голос в системе или настройте Piper.'))
        return
      }
      const utterance = new SpeechSynthesisUtterance(text)
      utterance.lang = RUSSIAN
      utterance.rate = 1.12
      if (voice) utterance.voice = voice
      let started = false
      const timeout = window.setTimeout(() => {
        finish(new Error('Озвучивание не запустилось. Проверьте настройки звука.'))
        synth.cancel()
      }, 4000)
      const finish = (error?: Error) => {
        window.clearTimeout(timeout)
        signal.removeEventListener('abort', abort)
        utterance.onstart = null
        utterance.onend = null
        utterance.onerror = null
        if (started) options.onEnd?.()
        if (error && !signal.aborted) reject(error)
        else resolve(started)
      }
      const abort = () => {
        finish()
        synth.cancel()
      }
      signal.addEventListener('abort', abort, { once: true })
      utterance.onstart = () => {
        window.clearTimeout(timeout)
        started = true
        options.onStart?.(new Date().toISOString())
      }
      utterance.onend = () => finish()
      utterance.onerror = () => finish(new Error('Браузер не смог озвучить ответ.'))
      synth.speak(utterance)
    })
  }
}
