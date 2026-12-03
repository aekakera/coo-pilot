import { useEffect, useRef, useState } from 'react'
import { VoiceInput, VoiceOutput, type VoiceStatus } from './voice'

export type Speech = { id: string; text: string; proactive: boolean }
type VoiceResult = { heard: string; speech: Speech | null; reply?: { text: string; outcome: string } }
export const SEMIFINAL = '/api/semifinal'

export async function fetchLocal<T>(path: string, init?: RequestInit): Promise<T> {
  const response = await fetch(SEMIFINAL + path, { cache: 'no-store', ...init })
  if (!response.ok) {
    if (response.status === 429) throw new Error('Стенд занят. Команда не подтверждена.')
    const body = await response.json().catch(() => null)
    throw new Error(typeof body?.detail === 'string' ? body.detail : 'Не удалось связаться со стендом.')
  }
  return response.json()
}

export const post = (body: object, signal?: AbortSignal): RequestInit => ({
  method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal,
})

async function sound(path: string, signal: AbortSignal) {
  const response = await fetch(SEMIFINAL + path, { cache: 'no-store', signal })
  if (!response.ok) throw new Error('Звук недоступен.')
  return response.blob()
}

type Receipt = { path: string; body: { at: string; lease: string; duration_ms: number;
  ready_ms: number; tts_ms: number; permit_ms: number }; expires: number }
const RECEIPTS = 'drive-semifinal-playback-receipts'

function receipts(): Receipt[] {
  try { return (JSON.parse(sessionStorage.getItem(RECEIPTS) || '[]') as Receipt[]).filter(item => item.expires > Date.now()) }
  catch { return [] }
}

function persist(items: Receipt[]) {
  try { sessionStorage.setItem(RECEIPTS, JSON.stringify(items)) } catch { /* Playback still works without browser storage. */ }
}

export function useSemifinalVoice(runId: string | undefined, provider: string, deviceId: string, outputId: string) {
  const [status, setStatus] = useState<VoiceStatus>('idle')
  const [playing, setPlaying] = useState(false)
  const [heard, setHeard] = useState('')
  const [said, setSaid] = useState('')
  const [problem, setProblem] = useState('')
  const [micReady, setMicReady] = useState(false)
  const [soundReady, setSoundReady] = useState(false)
  const path = useRef<string | undefined>(undefined)
  const input = useRef<VoiceInput | null>(null)
  const engaged = useRef(false)
  const working = useRef(false)
  const statusRef = useRef<VoiceStatus>('idle')
  const current = useRef<{ runId?: string; provider: string; deviceId: string; outputId: string }>({ provider, deviceId, outputId })
  const output = useRef<VoiceOutput | null>(null)
  const handled = useRef(new Set<string>())
  const generation = useRef(0)
  const receiptBusy = useRef(false)
  const ttsMs = useRef(0)
  current.current = { runId, provider, deviceId, outputId }
  output.current ??= new VoiceOutput({
    synthesize: (_, signal) => sound(path.current!, signal),
    nativeFallback: false,
    deviceId: () => current.current.outputId,
    echoTailMs: 260,
    onLoad: ms => { ttsMs.current = ms },
  })

  const flush = async (item?: Receipt) => {
    if (item) persist([...receipts(), item])
    if (receiptBusy.current) return
    receiptBusy.current = true
    try {
      for (const receipt of receipts()) {
        await fetchLocal(receipt.path, post(receipt.body, AbortSignal.timeout(850)))
        persist(receipts().filter(saved => saved.body.lease !== receipt.body.lease))
      }
    } catch { /* Only retry the playback receipt, never the driver's command. */ }
    finally { receiptBusy.current = false }
  }

  useEffect(() => {
    const timer = window.setInterval(() => { void flush() }, 500)
    return () => {
      window.clearInterval(timer)
      input.current?.stop()
      input.current = null
      output.current?.stop()
    }
  }, [])

  function offer(speech: Speech, replyToDriver = false) {
    const id = current.current.runId
    if (!id || !engaged.current || statusRef.current === 'idle' || statusRef.current === 'capturing'
        || (!replyToDriver && (working.current || statusRef.current === 'transcribing'))
        || handled.current.has(speech.id)) return
    handled.current.add(speech.id)
    const ticket = ++generation.current
    const started = performance.now()
    let lease = ''
    let readyMs = 0
    let permitMs = 0
    working.current = true
    const route = '/run/' + id
    path.current = route + '/audio/' + speech.id
    const player = output.current!
    void player.speak(speech.text, {
      beforeStart: async signal => {
        readyMs = Math.round(performance.now() - started)
        if (current.current.runId !== id || statusRef.current === 'capturing' || signal.aborted) return false
        const permission = await fetchLocal<{ valid: boolean; lease?: string }>(
          route + '/permit/' + speech.id, post({}, AbortSignal.any([signal, AbortSignal.timeout(850)])),
        )
        permitMs = Math.round(performance.now() - started) - readyMs
        lease = permission.lease ?? ''
        return permission.valid && Boolean(lease) && !signal.aborted && statusRef.current !== ('capturing' as VoiceStatus)
      },
      onStart: (at, duration) => {
        setPlaying(true)
        setSaid(speech.text)
        void flush({ path: route + '/played/' + speech.id, expires: Date.now() + 5800,
          body: { at, duration_ms: duration ?? 2500, lease, tts_ms: ttsMs.current, ready_ms: readyMs, permit_ms: permitMs } })
      },
      onEnd: () => setPlaying(false),
      onError: message => { if (!speech.proactive) setProblem(message) },
    }).finally(() => { if (generation.current === ticket) working.current = false })
  }

  function enableMic() {
    const voice = current.current
    if (!voice.provider) return
    input.current?.stop()
    setMicReady(false)
    setHeard('')
    setProblem('')
    engaged.current = true
    input.current = new VoiceInput({
      provider: 'backend', deviceId: voice.deviceId || undefined, audioProcessing: false,
      ignoreAudio: () => output.current!.microphoneBlocked,
      onStatus: next => { statusRef.current = next; setStatus(next) },
      onError: setProblem,
      onPhraseError: setProblem,
      onSpeechStart: () => {
        setProblem('')
        output.current!.stop()
        const id = current.current.runId
        if (id) void fetchLocal('/run/' + id + '/hearing', post({}, AbortSignal.timeout(700))).catch(() => undefined)
      },
      async transcribe(wav, signal, endedAt) {
        const use = current.current
        const request = AbortSignal.any([signal, AbortSignal.timeout(2700)])
        const query = new URLSearchParams({ provider: use.provider })
        let endpoint = '/mic-check'
        if (use.runId) {
          endpoint = '/run/' + use.runId + '/voice'
          query.set('turn', crypto.randomUUID().replaceAll('-', ''))
          query.set('ended', endedAt)
        }
        try {
          const result = await fetchLocal<VoiceResult>(endpoint + '?' + query, {
            method: 'POST', body: wav, signal: request,
          })
          if (current.current.runId !== use.runId || signal.aborted) return ''
          if (result.speech) offer(result.speech, true)
          return result.heard
        } catch (error) {
          if (signal.aborted) return ''
          if (request.aborted || error instanceof TypeError) {
            throw new Error(use.runId ? 'Связь прервалась. Команда не подтверждена.' : 'Стенд недоступен.')
          }
          throw error
        }
      },
      onTranscript: value => {
        setHeard(value.text)
        if (!current.current.runId) {
          if ((value.text.match(/[а-яё]/gi)?.length ?? 0) >= 5) setMicReady(true)
          else setProblem('Распознана часть фразы. Проверьте выбранный микрофон и повторите.')
        }
      },
    })
    output.current!.warm()
    void input.current.start()
  }

  function checkSound() {
    setSoundReady(false)
    setProblem('')
    path.current = '/sound-check'
    const player = output.current!
    player.warm()
    void player.speak('Звук работает.', {
      onStart: () => setPlaying(true),
      onEnd: () => setPlaying(false),
      onError: setProblem,
    }).then(setSoundReady)
  }

  function finish() {
    engaged.current = false
    input.current?.stop()
    output.current?.stop()
    working.current = false
    handled.current.clear()
  }

  function resetSound() {
    output.current?.stop()
    setSoundReady(false)
  }

  return { status, playing, heard, said, problem, micReady, soundReady, enableMic, checkSound, offer, finish, resetSound }
}
