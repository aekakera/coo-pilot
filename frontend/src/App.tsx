import { lazy, Suspense, useCallback, useEffect, useRef, useState } from 'react'
import type { ChangeEvent, FormEvent } from 'react'
import { flushSync } from 'react-dom'
import { AgentControls, AgentSettings } from './AgentControls'
import { useAgent } from './agent'
import type { AgentResult, AgentScope, AgentScreen } from './agent'
import { api, post } from './api'
import type { AnalyticsReport, ModelConnection, Profile, SceneState, Shift, Speech, State } from './api'
import { DriverApp } from './DriverApp'
import type { DriverEffectHandler } from './DriverApp'
import { appIsInstalled } from './DemoScene'
import { InstallOptions, useAppearance } from './Appearance'
import { LanguageSelect, useLocale, VoicePreferences } from './locale'
import { OfflineDriver } from './OfflineDriver'
import { savedFinances, saveReport, syncExpenses } from './offlineFinance'
import { AnalyticsPanel, ShiftBrief, ZoneCue, reportQuestion } from './Cockpit'
import { DriverMap } from './DriverMap'
import { Icon } from './Icon'
import type { IconName } from './Icon'
import { AISettings, Assistant, DemandBars, DemandTable, Diagnostics, Empty, History, Opportunity, OrderTable, Preferences, Section, Stat, money, time, zoneName } from './Panels'
import { VoiceInput, VoiceOutput, browserRecognitionAvailable, microphoneAvailable } from './voice'
import type { VoiceStatus } from './voice'

const DemoSceneEditor = lazy(() => import('./DemoSceneEditor'))

const pages = [
  { id: 'shift', label: 'Пульт смены', icon: 'wheel' },
  { id: 'simulator', label: 'Симулятор', icon: 'play' },
  { id: 'orders', label: 'Лента заказов', icon: 'list' },
  { id: 'demand', label: 'Аналитика спроса', icon: 'chart' },
  { id: 'assistant', label: 'Помощник', icon: 'mic' },
  { id: 'history', label: 'Аналитика', icon: 'history' },
  { id: 'profile', label: 'Настройки', icon: 'settings' },
  { id: 'ai', label: 'Настройки ИИ', icon: 'bot' },
  { id: 'diagnostics', label: 'Диагностика', icon: 'activity' },
] as const satisfies readonly { id: string; label: string; icon: IconName }[]

type Page = (typeof pages)[number]['id']
type PlaybackAction = 'play' | 'pause' | 'restart' | 'speed'
type SocketState = 'connecting' | 'live' | 'polling'
type CommandResult = {text: string; speech: Speech | null; source: 'rules' | 'gigachat' | 'unavailable' | 'unrecognized'}
type SpeechCaption = { kind: 'recognized' | 'failed' | 'unavailable'; text: string }

const dashboardAgentPages: Partial<Record<AgentScreen, Page>> = {
  shift: 'shift', orders: 'orders', history: 'history', assistant: 'assistant', profile: 'profile',
}
const dashboardAgentScreens: Partial<Record<Page, AgentScreen>> = {
  shift: 'shift', orders: 'orders', history: 'history', assistant: 'assistant', profile: 'profile', ai: 'profile',
}
const messageOf = (error: unknown) => error instanceof Error ? error.message : 'Возникла ошибка. Попробуйте ещё раз.'
const shiftKey = (shift: Shift) => JSON.stringify([shift.dataset, shift.shift_id])
const appPreview = /^\/app\/?$/.test(location.pathname)
const dashboardRequested = new URLSearchParams(location.search).get('view') === 'dashboard'

function useNarrowLayout() {
  const [isNarrow, setIsNarrow] = useState(() => matchMedia('(max-width: 740px)').matches)
  useEffect(() => {
    const query = matchMedia('(max-width: 740px)')
    const update = () => setIsNarrow(query.matches)
    query.addEventListener('change', update)
    return () => query.removeEventListener('change', update)
  }, [])
  return isNarrow
}

function useSession() {
  const [state, setState] = useState<State | null>(null)
  const [socket, setSocket] = useState<SocketState>('connecting')
  const [error, setError] = useState('')
  const [tryNumber, setTryNumber] = useState(0)

  useEffect(() => {
    let active = true
    let connection: WebSocket | undefined
    let retry: number | undefined
    let poll: number | undefined

    async function refresh() {
      try {
        const data = await api<State>('state')
        if (active) { setState(data); setError('') }
        return true
      } catch (problem) {
        if (active) setError(messageOf(problem))
        return false
      }
    }

    async function connect() {
      if (!await refresh() || !active) {
        if (active) retry = window.setTimeout(connect, 2500)
        return
      }
      const wsProtocol = location.protocol === 'https:' ? 'wss:' : 'ws:'
      connection = new WebSocket(`${wsProtocol}//${location.host}/api/ws`)
      connection.onopen = () => { if (active) { window.clearInterval(poll); poll = undefined; setSocket('live') } }
      connection.onmessage = event => {
        if (!active) return
        try { setState(JSON.parse(event.data) as State) } catch { setError('Сервер отправил некорректное обновление.') }
      }
      connection.onerror = () => connection?.close()
      connection.onclose = () => {
        if (!active) return
        setSocket('polling')
        if (poll === undefined) poll = window.setInterval(refresh, 1200)
        retry = window.setTimeout(connect, 3000)
      }
    }

    setSocket('connecting')
    void connect()
    return () => { active = false; window.clearTimeout(retry); window.clearInterval(poll); connection?.close() }
  }, [tryNumber])

  return { state, setState, socket, error, retry: () => setTryNumber(count => count + 1) }
}

function Brand() {
  return <div className="brand"><span className="brand-mark"><Icon name="brand" size={36}/></span><span>Drive <span className="brand-secondary">Copilot</span></span></div>
}

function ShiftProgress({ state }: { state: State }) {
  const { t } = useLocale()
  const percent = Math.max(0, Math.min(100, (state.progress || 0) * 100))
  return <div className="shift-progress"><div className="progress-line" role="progressbar" aria-label={t("Ход смены")} aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(percent)}><i style={{ width: `${percent}%` }}/></div><div className="range-label numeric"><span>{time(state.shift.shift_start).slice(0, 5)}</span><span>{time(state.shift.shift_end).slice(0, 5)}</span></div></div>
}

function Playback({ state, busy, onChange }: { state: State; busy: boolean; onChange: (action: PlaybackAction, speed?: number) => void }) {
  const { t } = useLocale()
  const finished = state.progress >= 1
  const restart = 'Перезапустить смену'
  return <div className="playback"><button className="button primary" onClick={() => onChange(state.playing ? 'pause' : 'play')} disabled={busy || finished}><Icon name={state.playing ? 'pause' : 'play'} size={19}/>{state.playing ? t("Пауза") : t("Запустить")}</button>
    <button className="icon-button frame" title={restart} aria-label={restart} onClick={() => onChange('restart')} disabled={busy}><Icon name="restart" size={19}/></button>
    <label className="speed"><span className="sr-only">{t("Скорость воспроизведения")}</span><select value={state.speed} onChange={event => onChange('speed', Number(event.target.value))} disabled={busy}>{Array.from(new Set([0.5, 1, 2, 5, 10, 20, state.speed])).sort((a, b) => a - b).map(speed => <option key={speed} value={speed}>{speed}×</option>)}</select></label>
  </div>
}

function ImportButton({ busy, onImport }: { busy: boolean; onImport: (event: ChangeEvent<HTMLInputElement>) => void }) {
  const label = 'Импорт ZIP'
  return <label className={`button secondary file-button ${busy ? 'disabled' : ''}`}><Icon name="upload" size={17}/><span>{label}</span><input type="file" accept=".zip,application/zip" disabled={busy} onChange={onImport} aria-label={label}/></label>
}

function ExportButton() {
  const { t } = useLocale()
  return <a className="button secondary" href="/api/log.csv" download="log.csv"><Icon name="download" size={17}/>{t("Скачать log.csv")}</a>
}

function App() {
  const { language, t, voice, voiceSpeed, wakeRequired, voiceName, driving } = useLocale()
  const appearance = useAppearance()
  const { state, setState, socket, error: sessionError, retry } = useSession()
  const isNarrow = useNarrowLayout()
  const mobileLayout = isNarrow || appPreview || !dashboardRequested
  const toolsWindow = new URLSearchParams(location.search).get('editor') === '1' && !appIsInstalled()
  const [scene, setScene] = useState<SceneState | null>(null)
  const [sceneVoice, setSceneVoice] = useState(false)
  const [agentScope, setAgentScope] = useState<AgentScope>('replay')
  const useSceneCommand = useRef(false)
  const driverScreen = useRef<AgentScreen>('shift')
  const driverEffect = useRef<DriverEffectHandler>(null)
  const [page, setPage] = useState<Page>('shift')
  const [shifts, setShifts] = useState<Shift[]>([])
  const [selectedId, setSelectedId] = useState<string>()
  const [drawer, setDrawer] = useState(false)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const [command, setCommand] = useState('')
  const [lastResponse, setLastResponse] = useState('')
  const [dismissedNotices, setDismissedNotices] = useState(() => new Set<string>())
  const [model, setModel] = useState<ModelConnection | null>(null)
  const [voiceState, setVoiceState] = useState<VoiceStatus>('idle')
  const [speechCaption, setSpeechCaption] = useState<SpeechCaption | null>(null)
  const [micActive, setMicActive] = useState(false)
  const [sound, setSound] = useState(() => localStorage.getItem('drivee-sound') !== 'off')
  const soundRef = useRef(sound)
  const [thinking, setThinking] = useState(false)
  const [speechPhase, setSpeechPhase] = useState<'idle' | 'preparing' | 'speaking'>('idle')
  const voiceInput = useRef<VoiceInput | null>(null)
  const voiceOutput = useRef<VoiceOutput | null>(null)
  const speechIds = useRef(new Set<string>())
  const busyRef = useRef(false)
  const micRef = useRef(false)
  const answeringRef = useRef(false)
  const playbackId = useRef(0)
  const preferences = state?.profile
  const backendTts = !!state?.diagnostics.tts?.length
  const financeDataset = state?.shift.dataset
  const financeShift = state?.shift.shift_id
  const financeDay = state?.now.slice(0, 10)
  const financeCompleted = state?.stats.completed
  const financeCostPerKm = state?.profile.cost_per_km
  const financeRun = state?.run_id

  useEffect(() => {
    if (!financeDataset) return
    const request = new AbortController()
    void api<AnalyticsReport>('analytics?period=day', { signal: request.signal })
      .then(async report => {
        if (request.signal.aborted) return
        saveReport(report)
        await syncExpenses(report)
      }).catch(() => undefined)
    const timer = window.setInterval(() => { void syncExpenses().catch(() => undefined) }, 10000)
    return () => { request.abort(); window.clearInterval(timer) }
  }, [financeDataset, financeShift, financeDay, financeCompleted, financeCostPerKm, financeRun])

  const loadShifts = useCallback(async () => {
    const data = await api<{shifts: Shift[]}>('shifts')
    setShifts(data.shifts)
  }, [])
  const sessionReady = !!state
  const agentScopeAvailable = !!state?.shift.demo || mobileLayout && agentScope === 'scene'
  const agent = useAgent(sessionReady && !toolsWindow && agentScopeAvailable, agentScope)
  const { acknowledge, decide: decideAgent, run: runAgent } = agent
  const conversationBlocked = agentScopeAvailable && agent.blocked
  const conversationBusy = busy || agentScopeAvailable && (!agent.checked || agent.operation !== null)
  useEffect(() => { if (sessionReady) void loadShifts().catch(problem => setError(messageOf(problem))) }, [sessionReady, loadShifts])

  const setSceneScope = useCallback((active: boolean, screen: AgentScreen, scope: AgentScope) => {
    useSceneCommand.current = active
    driverScreen.current = screen
    setSceneVoice(active)
    setAgentScope(scope)
  }, [])
  const sceneRunning = !!(scene?.running || scene?.trip)
  const pendingVoiceConfirmation = useRef(false)
  const wakeUntil = useRef(0)
  useEffect(() => { pendingVoiceConfirmation.current = !!agent.status?.pending }, [agent.status?.pending])
  useEffect(() => {
    if (!sessionReady || !mobileLayout || busy) return
    const abort = new AbortController()
    let timer = 0
    const poll = async () => {
      try {
        if (!document.hidden) {
          const current = await api<SceneState>('scene', { signal: abort.signal })
          if (!abort.signal.aborted) setScene(current)
        }
      } catch { /* The next visible poll retries. */ }
      if (!abort.signal.aborted) timer = window.setTimeout(poll, sceneRunning ? 850 : 1800)
    }
    void poll()
    return () => { abort.abort(); window.clearTimeout(timer) }
  }, [sessionReady, mobileLayout, busy, sceneRunning])

  const checkModel = useCallback(async (signal?: AbortSignal) => {
    setModel(null)
    try {
      const result = await api<ModelConnection>('agent/status', { signal })
      if (!signal?.aborted) setModel(result)
    } catch {
      if (!signal?.aborted) setModel({ status: 'offline', provider: 'GigaChat', model: null, local: false, code: 'unavailable' })
    }
  }, [])
  useEffect(() => {
    if (!sessionReady) return
    const request = new AbortController()
    void checkModel(request.signal)
    return () => request.abort()
  }, [sessionReady, checkModel])

  useEffect(() => {
    voiceOutput.current = new VoiceOutput({ speed: voiceSpeed, synthesize: backendTts && voice === 'auto' ? async (text, signal) => {
      const result = await fetch('/api/tts', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ text }), signal })
      if (!result.ok) throw new Error('Серверное озвучивание недоступно')
      return result.blob()
    } : undefined })
    return () => { voiceOutput.current?.stop(); voiceOutput.current = null }
  }, [backendTts, voice, voiceSpeed])

  const stopMic = useCallback(() => {
    micRef.current = false
    wakeUntil.current = 0
    voiceInput.current?.stop()
    voiceInput.current = null
    setMicActive(false)
    setVoiceState('idle')
  }, [])

  useEffect(() => () => { voiceInput.current?.stop() }, [])
  useEffect(() => { stopMic() }, [preferences?.stt_provider, stopMic, language, wakeRequired, voiceName])

  const interruptReply = useCallback(() => {
    playbackId.current++
    voiceOutput.current?.stop()
    setSpeechPhase('idle')
  }, [])
  useEffect(() => {
    if (conversationBlocked || language === 'sah') { stopMic(); interruptReply() }
  }, [conversationBlocked, interruptReply, stopMic, language])

  const outputSpeech = useCallback((speech: Speech) => {
    if (speechIds.current.has(speech.id)) return
    speechIds.current.add(speech.id)
    if (speechIds.current.size > 3000) speechIds.current.delete(speechIds.current.values().next().value!)
    if (!soundRef.current || !voiceOutput.current || language === 'sah') return
    const id = ++playbackId.current
    setSpeechPhase('preparing')
    void voiceOutput.current.speak(speech.text, {
      beforeStart: async (signal) => {
        const request = AbortSignal.any([signal, AbortSignal.timeout(1800)])
        try { return (await post<{ valid: boolean }>(`speech/${encodeURIComponent(speech.id)}/check`, {}, request)).valid }
        catch { throw new Error('Не удалось проверить ответ перед озвучиванием. Повторите вопрос.') }
      },
      onStart: real_ts => {
        if (playbackId.current === id) setSpeechPhase('speaking')
        void post(`speech/${encodeURIComponent(speech.id)}/start`, { real_ts }).catch(problem => setError(messageOf(problem)))
      },
      onError: message => { if (playbackId.current === id) setError(message) },
    }).finally(() => { if (playbackId.current === id) setSpeechPhase('idle') })
  }, [language])

  useEffect(() => {
    if (!state?.speech.length || sceneVoice || toolsWindow || conversationBlocked) return
    const unplayed = state.speech.filter(speech => !speechIds.current.has(speech.id))
    // При ускоренном воспроизведении оставляем только последнюю актуальную реплику.
    for (const speech of unplayed.slice(0, -1)) speechIds.current.add(speech.id)
    const latest = unplayed.at(-1)
    if (latest) outputSpeech(latest)
  }, [state?.speech, outputSpeech, sceneVoice, toolsWindow, conversationBlocked])

  useEffect(() => {
    if (!sceneVoice || toolsWindow || conversationBlocked || thinking || speechPhase !== 'idle' || !scene?.speech.length) return
    const latest = scene.speech.filter(speech => !speechIds.current.has(speech.id)).at(-1)
    if (latest) outputSpeech(latest)
  }, [sceneVoice, toolsWindow, conversationBlocked, thinking, speechPhase, scene?.speech, outputSpeech])

  const run = useCallback(async (operation: () => Promise<void>) => {
    if (busyRef.current) return
    busyRef.current = true
    setBusy(true)
    setError('')
    setNotice('')
    try { await operation() }
    catch (problem) { setError(messageOf(problem)) }
    finally { busyRef.current = false; setBusy(false) }
  }, [])
  const go = useCallback((target: Page) => { setPage(target); setDrawer(false); window.scrollTo({ top: 0 }) }, [])
  const answer = useCallback((operation: () => Promise<void>) => run(async () => {
    answeringRef.current = true
    setThinking(true)
    try { await operation() }
    finally {
      answeringRef.current = false
      setThinking(false)
    }
  }), [run])

  const sendCommand = useCallback((text: string, order_id?: string, real_ts?: string) => {
    const trimmed = text.trim().slice(0, 240)
    if (!trimmed || busyRef.current) return
    voiceOutput.current?.warm()
    if (real_ts) setSpeechCaption({ kind: 'recognized', text: trimmed })
    interruptReply()
    const demo = useSceneCommand.current
    return answer(async () => {
      const signal = AbortSignal.timeout(15000)
      const result = await post<CommandResult & { scene?: SceneState }>(demo ? 'scene/command' : 'command', { text: trimmed, order_id, real_ts }, signal)
      if (result.scene) setScene(result.scene)
      else setLastResponse(result.text)
      if (result.speech) outputSpeech(result.speech)
      if (socket !== 'live') setState(await api<State>('state', { signal: AbortSignal.timeout(4000) }))
    })
  }, [answer, interruptReply, outputSpeech, setState, socket])

  const showAgentResult = useCallback(async (result: AgentResult, requestedScope: AgentScope, signal: AbortSignal) => {
    if (signal.aborted) return
    if (result.state) setState(result.state)
    if (result.scene) setScene(result.scene)
    else setLastResponse(result.text)
    if (result.language !== 'sah' && result.speech) outputSpeech(result.speech)
    const scope = result.scene ? 'scene' : result.state ? 'replay' : requestedScope
    for (const effect of result.effects ?? []) {
      if (signal.aborted) return
      let applied = false
      if (driving && effect.name !== 'show_route') {
        setError('Остановитесь для работы с этим экраном.')
      } else if (effect.name === 'copy_prompt') {
        try {
          await navigator.clipboard.writeText(effect.text)
          setNotice('Промпт скопирован')
          applied = true
        } catch { setError('Не удалось скопировать. Проверьте доступ к буферу обмена.') }
      } else if (effect.name === 'navigate' && effect.screen === 'editor') {
        if (!appIsInstalled() && window.top === window.self) {
          const tab = window.open('/app?editor=1', '_blank')
          if (tab) { tab.opener = null; applied = true }
        }
        if (!applied) setError('Откройте редактор через меню симуляции.')
      } else {
        const currentState = result.state ?? state
        flushSync(() => {
          if (mobileLayout) {
            applied = driverEffect.current?.(effect, scope, currentState, result.scene ?? scene) ?? false
            return
          }
          if (effect.name === 'navigate') {
            const target = dashboardAgentPages[effect.screen]
            if (target) { go(target); applied = true }
            return
          }
          if ([...(currentState?.orders ?? []), ...(currentState?.notifications ?? [])].some(order => order.order_id === effect.order_id)) {
            setSelectedId(effect.order_id)
            go('shift')
            applied = true
          }
        })
        if (!applied) setError(effect.name === 'navigate' ? 'Не удалось открыть выбранный экран.' : 'Заказ уже недоступен.')
      }
      if (!signal.aborted) await acknowledge(scope, effect.id, applied, signal)
    }
  }, [acknowledge, driving, go, mobileLayout, outputSpeech, scene, setState, state])

  const sendConversation = useCallback((text: string, order_id?: string, real_ts?: string) => {
    if (conversationBusy || conversationBlocked || busyRef.current) return
    if (!agentScopeAvailable || !agent.status) return sendCommand(text, order_id, real_ts)
    const trimmed = text.trim().slice(0, 240)
    if (!trimmed) return
    if (real_ts) setSpeechCaption({ kind: 'recognized', text: trimmed })
    voiceOutput.current?.warm()
    interruptReply()
    const scope = useSceneCommand.current ? 'scene' : 'replay'
    const screen = mobileLayout ? driverScreen.current : dashboardAgentScreens[page] ?? 'shift'
    return answer(async () => {
      await runAgent({ turn_id: crypto.randomUUID(), text: trimmed, order_id, real_ts, scope, screen,
        language: real_ts ? 'ru' : language },
        (result, signal) => showAgentResult(result, scope, signal))
    })
  }, [agent.status, agentScopeAvailable, answer, conversationBlocked, conversationBusy, interruptReply, language, mobileLayout, page, runAgent, sendCommand, showAgentResult])

  function decide(confirmationId: string, accept: boolean) {
    voiceOutput.current?.warm()
    interruptReply()
    const scope = useSceneCommand.current ? 'scene' : 'replay'
    void answer(async () => { await decideAgent(confirmationId, accept, (result, signal) => showAgentResult(result, scope, signal)) })
  }

  function cancelAgent(stop: boolean) {
    interruptReply()
    if (stop) stopMic()
    void agent.cancel(stop)
  }

  const sceneAction = (action: 'start' | 'accept' | 'voice', body: object = {}) => {
    voiceOutput.current?.warm()
    return run(async () => { setScene(await post<SceneState>('scene/' + action, body)) })
  }

  const commandHandler = useRef(sendConversation)
  useEffect(() => { commandHandler.current = sendConversation }, [sendConversation])

  async function toggleMic() {
    if (speechPhase !== 'idle') { interruptReply(); return }
    if (micRef.current) { stopMic(); return }
    if (language === 'sah') {
      setSpeechCaption({ kind: 'unavailable', text: 'Голос на саха тыла недоступен. Используйте чат.' })
      return
    }
    if (!state || conversationBusy || conversationBlocked) return
    setError('')
    setSpeechCaption(null)
    voiceOutput.current?.warm()
    const { stt_provider } = state.profile
    const browserAvailable = browserRecognitionAvailable()
    const backends = state.diagnostics.stt
    const useBackend = backends.length > 0 && microphoneAvailable() && (stt_provider !== 'browser' || !browserAvailable)
    const backendProvider = backends.includes(stt_provider) ? stt_provider : 'auto'
    if (!useBackend && !browserAvailable) {
      setSpeechCaption({ kind: 'unavailable', text: backends.length
        ? 'Откройте приложение в Chrome, Edge или Safari и разрешите микрофон.'
        : 'Распознавание недоступно. Введите команду с клавиатуры.' })
      return
    }
    const microphoneError = (text: string) => {
      setSpeechCaption({ kind: 'unavailable', text })
      stopMic()
    }
    const input = new VoiceInput({ provider: useBackend ? 'backend' : 'browser',
      onTranscript: ({ text, endedAt }) => {
        const addressed = new RegExp(`^${voiceName}(?:[\\s,.:!]+|$)`, 'iu')
        const heard = addressed.test(text)
        const urgent = /^(?:стоп|отключи агента|выключи автоматизацию)[.!?\s]*$/iu.test(text)
        if (wakeRequired && !heard && !urgent && !pendingVoiceConfirmation.current && performance.now() > wakeUntil.current) return
        const request = heard ? text.replace(addressed, '').trim() : text
        if (!request) {
          wakeUntil.current = performance.now() + 8000
          setSpeechCaption({ kind: 'recognized', text: 'Слушаю. Скажите команду.' })
          return
        }
        wakeUntil.current = 0
        return commandHandler.current(request, undefined, endedAt)
      },
      onStatus: status => {
        setVoiceState(status)
        if (status === 'idle') {
          micRef.current = false
          setMicActive(false)
        }
      },
      onError: microphoneError,
      onPhraseError: text => setSpeechCaption({ kind: 'failed', text }),
      ignoreAudio: () => answeringRef.current || (voiceOutput.current?.microphoneBlocked ?? false),
      onSpeechStart: () => { setSpeechCaption(null); interruptReply() },
      transcribe: async (wav, signal) => {
        const form = new FormData()
        form.set('file', wav, 'voice.wav')
        form.set('provider', backendProvider)
        const result = await api<{text: string}>('transcribe', { method: 'POST', body: form, signal })
        return result.text
      },
    })
    voiceInput.current = input
    micRef.current = true
    setMicActive(true)
    try { await input.start() } catch (problem) { microphoneError(messageOf(problem)) }
  }

  useEffect(() => {
    if (!speechCaption) return
    const timeout = window.setTimeout(() => setSpeechCaption(null), 9000)
    return () => window.clearTimeout(timeout)
  }, [speechCaption])

  function changePlayback(action: PlaybackAction, speed?: number) {
    voiceOutput.current?.warm()
    void run(async () => {
      if (action === 'restart' || action === 'pause') interruptReply()
      if (action === 'restart') { setSelectedId(undefined); setSpeechCaption(null); setLastResponse('') }
      setState(await post<State>('playback', { action, speed }))
    })
  }

  function changeShift(event: ChangeEvent<HTMLSelectElement>) {
    const [dataset, shift_id] = JSON.parse(event.currentTarget.value) as [string, string]
    void run(async () => {
      interruptReply()
      setState(await post<State>('shift', { dataset, shift_id }))
      setSelectedId(undefined)
      setSpeechCaption(null)
      setLastResponse('')
    })
  }

  function importFile(event: ChangeEvent<HTMLInputElement>) {
    const file = event.currentTarget.files?.[0]
    event.currentTarget.value = ''
    if (!file) return
    const form = new FormData()
    form.set('file', file)
    void run(async () => {
      const result = await api<{dataset: string; shifts: Shift[]}>('import', { method: 'POST', body: form })
      await loadShifts()
      const first = result.shifts[0]
      if (first) {
        interruptReply()
        setState(await post<State>('shift', { shift_id: first.shift_id, dataset: first.dataset ?? result.dataset }))
        setSelectedId(undefined)
        setSpeechCaption(null)
        setLastResponse('')
      }
      setNotice(`Импортировано смен: ${result.shifts.length}`)
    })
  }

  const saveProfile = (profile: Partial<Profile>) => void run(async () => {
    setState(await post<State>('profile', profile))
    setNotice('Настройки сохранены')
  })

  function submitCommand(event: FormEvent) {
    event.preventDefault()
    if (!command.trim() || conversationBusy || conversationBlocked) return
    voiceOutput.current?.warm()
    const selected = state && [...state.orders, ...state.notifications].find(order => order.order_id === selectedId)
    void sendConversation(command, selected?.order_id)
    setCommand('')
  }

  function selectOrder(id: string) { setSelectedId(id); go('shift') }

  function toggleSound() {
    if (sound) interruptReply()
    else voiceOutput.current?.warm()
    localStorage.setItem('drivee-sound', sound ? 'off' : 'on')
    soundRef.current = !sound
    setSound(!sound)
  }

  const activePage = page
  const activeSection = pages.find(item => item.id === activePage)!
  const activeTitle = activeSection.label
  const order = state ? [...state.orders, ...state.notifications].find(item => item.order_id === selectedId) ?? state.recommendation : null
  const connectionText = socket === 'live' ? 'Связь активна' : state && !sessionError ? 'Связь по HTTP' : sessionError ? 'Сервер недоступен' : 'Подключение'
  const canInterrupt = speechPhase !== 'idle'
  const voicePrompt = speechPhase === 'speaking' ? 'Отвечаю…' : speechPhase === 'preparing' ? 'Готовлю озвучку…' :
    thinking ? 'Думаю…' : voiceState === 'capturing' ? 'Слышу вас' : voiceState === 'transcribing' ? 'Распознаю речь…' :
    voiceState === 'listening' ? 'Слушаю…' : micActive ? 'Подключаю микрофон…' :
    conversationBlocked ? 'Помощник выключен' : 'Задайте вопрос'
  const micLabel = canInterrupt ? 'Прервать ответ' : micActive ? 'Выключить микрофон' : 'Включить микрофон'
  const captionLabel = speechCaption?.kind === 'recognized' ? 'Распознано' : speechCaption?.kind === 'failed'
    ? 'Речь не распознана' : speechCaption?.kind === 'unavailable' ? 'Микрофон недоступен' : 'Субтитры'
  const captionText = speechCaption?.text ?? (voiceState === 'capturing' ? 'Слышу вас…' : voiceState === 'transcribing'
    ? 'Распознаю речь…' : voiceState === 'listening' ? 'Слушаю…' : 'Подключаю микрофон…')
  const captions = (micActive || speechCaption) && <div className={`voice-captions${mobileLayout ? ' voice-captions-mobile' : ''}`} role="status" aria-live="polite" aria-atomic="true">
    <span>{t(captionLabel)}</span><strong>{t(captionText)}</strong>
  </div>

  const agentNotice = agentScopeAvailable && !conversationBlocked && agent.status?.notice
  const feedback = <>
    {(error || sessionError || notice) && <div role={error || sessionError ? 'alert' : 'status'} className={`feedback ${error || sessionError ? 'error' : ''}`}><Icon name={error || sessionError ? 'alert' : 'check'} size={18}/><span>{error || sessionError || notice}</span>{sessionError && <button className="text-button" onClick={retry}>{t("Переподключить")}</button>}{!sessionError && <button className="icon-button" aria-label={t("Закрыть сообщение")} onClick={() => { setError(''); setNotice('') }}><Icon name="close" size={16}/></button>}</div>}
    {agentNotice && !dismissedNotices.has(agentNotice.id) && <div className="feedback" role="status">
      <Icon name="bell" size={18}/><span>{agentNotice.text}</span>
      <button className="icon-button" aria-label={t("Закрыть подсказку Копилота")}
        onClick={() => setDismissedNotices(previous => new Set(previous).add(agentNotice.id))}><Icon name="close" size={16}/></button>
    </div>}
  </>
  const profilePanel = state && <Preferences key={JSON.stringify(state.profile)} profile={state.profile} onSave={saveProfile} busy={busy}/>
  const agentControls = agentScopeAvailable && agent.status && <AgentControls status={agent.status} phase={agent.phase}
    busy={agent.operation !== null} canCancel={agent.operation === 'turn' || agent.operation === 'decision'}
    stopUnconfirmed={agent.stopUnconfirmed} error={agent.error} onDecide={decide} onCancel={cancelAgent}/>
  const autonomousStop = (agent.phase === 'autonomous' && !conversationBlocked || agent.stopUnconfirmed) && agentControls
  const voicePanel = state && <div className="flow">
    <VoicePreferences/>
    {agentScopeAvailable && agent.status && <AgentSettings key={JSON.stringify([agent.status.mode, agent.status.enabled, agent.status.remember, agent.status.rules])}
      status={agent.status} busy={agent.operation !== null} stopUnconfirmed={agent.stopUnconfirmed} error={agent.error}
      onSave={patch => void agent.save(patch).then(saved => {
        if (saved) setNotice(patch.clear_memory ? 'Память Копилота сброшена' : 'Настройки Копилота сохранены')
      })}/>}
    <AISettings key={state.profile.stt_provider} state={state} onSave={saveProfile} busy={busy} connection={model} onCheck={() => void checkModel()}/>
  </div>
  if (state && toolsWindow) return <Suspense fallback={<div className="studio-loading" role="status">{t('Открываем редактор сценария…')}</div>}>
    <DemoSceneEditor scene={scene} updateScene={setScene}/>
  </Suspense>
  if (state && mobileLayout) {
    return <><DriverApp state={state} busy={busy} sound={sound} toggleSound={toggleSound}
      togglePlayback={() => changePlayback(state.playing ? 'pause' : state.progress >= 1 ? 'restart' : 'play')} command={sendCommand}
      ask={sendConversation} conversationBusy={conversationBusy} conversationBlocked={conversationBlocked}
      agentControls={agentControls} autonomousStop={autonomousStop} driverEffect={driverEffect}
      mic={micActive} toggleMic={() => void toggleMic()} stopMic={stopMic} micLabel={micLabel} canInterrupt={canInterrupt}
      voiceLabel={language === 'sah' ? t('Сообщение') : t(voicePrompt)} reply={lastResponse} scene={scene} sceneAction={sceneAction} setSceneScope={setSceneScope} editorAvailable={!appIsInstalled()}
      feedback={feedback} filters={profilePanel} voice={voicePanel} appearance={appearance} showDashboard={!isNarrow} captions={captions}
      simulation={<div className="mobile-sim"><p>{state.shift.dataset_name} · {time(state.now)}</p><label>{t("Смена")}<select value={shiftKey(state.shift)} onChange={changeShift} disabled={busy}>{shifts.map(s => <option key={shiftKey(s)} value={shiftKey(s)}>{s.dataset_name || s.dataset} · {s.shift_id}</option>)}</select></label><Playback state={state} busy={busy} onChange={changePlayback}/><ShiftProgress state={state}/></div>}/></>
  }
  if (sessionError && savedFinances().length) return <OfflineDriver retry={retry}/>
  if (mobileLayout) return <div className="driver-app">
    <header className="driver-header"><Brand/></header>
    <main className="driver-body">{feedback}<Empty icon="wheel" title={t(sessionError ? 'Нет связи с сервером' : 'Открываем смену…')}/><LanguageSelect/></main>
  </div>
  return <div className="app-shell">
    <aside className={`sidebar ${drawer ? 'open' : ''}`}>
      <Brand />
      <nav aria-label={t("Разделы приложения")}>{pages.map(item => <button type="button" key={item.id} className={page === item.id ? 'nav-button current' : 'nav-button'} aria-current={page === item.id ? 'page' : undefined} onClick={() => go(item.id)}><Icon name={item.icon} size={19}/><span>{item.label}</span></button>)}</nav>
      <div className="sidebar-foot"><span className={`status-dot ${socket === 'live' ? 'green' : ''}`}/><span>{connectionText}</span></div>
    </aside>
    {drawer && <button className="drawer-overlay" aria-label={t("Закрыть меню")} onClick={() => setDrawer(false)}/>}
    <div className="workspace">
      <header className="topbar">
        <div className="topbar-start"><button className="icon-button menu-button" onClick={() => setDrawer(!drawer)} aria-label={t("Открыть меню")} aria-expanded={drawer}><Icon name="menu"/></button><span className="breadcrumb"><Icon name="wheel" size={17}/><span>{t("Рабочее место")}</span><i/> <strong>{activeTitle}</strong></span></div>
        <div className="topbar-end"><details className="install-menu"><summary className="button secondary"><Icon name="phone" size={16}/>{t("На телефон")}</summary><InstallOptions showWebLink/></details>{appearance}<button className={`icon-button frame sound-button ${sound ? '' : 'off'}`} onClick={toggleSound} aria-label={sound ? t("Выключить звук") : t("Включить звук")} title={sound ? t("Выключить звук") : t("Включить звук")}><Icon name={sound ? 'speaker' : 'mute'} size={19}/></button></div>
      </header>

      <main className="workspace-content" key={activePage}>
        <div className="page-heading"><div>{activePage === 'shift' && state && <div className="shift-state"><span className={`status-dot ${state.playing ? 'green' : ''}`}/>{state.playing ? t("Смена идёт") : state.progress >= 1 ? t("Смена завершена") : t("Смена на паузе")}{state.shift.demo && <span className="demo-chip">{t("Учебная смена")}</span>}</div>}<h1>{activeTitle}</h1></div>{state && !state.diagnostics.demo_only && (activePage === 'shift' || activePage === 'simulator') && <ImportButton busy={busy} onImport={importFile}/>}</div>
        {feedback}
        {activePage !== 'assistant' && autonomousStop}
        {!state ? <div className="panel"><Empty icon="wheel" title={sessionError ? t("Нет связи с сервером") : t("Открываем смену…")} /></div> : <>
          <div className="shift-overview">
          {activePage === 'simulator' && <section className="shift-card" aria-label={t("Управление сменой")}>
            <div className="shift-card-inner"><div className="clock-block"><span>{t("Время смены")}</span><strong className="numeric">{time(state.now)}</strong></div>
              <div className="shift-identity"><label htmlFor="shift-select">{t("Смена")}</label><select id="shift-select" value={shiftKey(state.shift)} disabled={busy} onChange={changeShift}>{!shifts.some(shift => shiftKey(shift) === shiftKey(state.shift)) && <option value={shiftKey(state.shift)}>{state.shift.shift_id}</option>}{shifts.map(shift => <option key={shiftKey(shift)} value={shiftKey(shift)}>{shift.demo ? t("Учебная смена") + ' · ' : shift.dataset_name ? `${shift.dataset_name} · ` : ''}{shift.shift_id}</option>)}</select></div>
              <Playback state={state} busy={busy} onChange={changePlayback}/>
            </div><ShiftProgress state={state}/>
          </section>}

          {activePage === 'shift' && <div className="cockpit-summary">
            <ShiftBrief state={state} busy={busy} onToggle={() => changePlayback(state.playing ? 'pause' : 'play')} onGoal={() => go('profile')}/>
            <div className="cockpit-data">
              <div className="stats-strip" aria-label={t("Показатели смены")}><Stat label={t("Поездки")} value={state.stats.completed}/><Stat label={t("В ленте")} value={state.orders.length}/><Stat label={t("Текущая зона")} value={zoneName(state.zone)}/></div>
              <ZoneCue state={state} onOpen={() => go('demand')}/>
            </div>
          </div>}
          </div>
          {activePage === 'shift' && <>
            <div className="overview-grid">
              <DriverMap state={state} order={order} compact/>
              <Opportunity key={order?.order_id ?? 'empty'} order={order} isRecommended={!!order && order.order_id === state.recommendation?.order_id} playing={state.playing} progress={state.progress} busy={busy} onCommand={sendCommand}/>
              <Section title={t("Лента заказов")} action={<button className="text-button" onClick={() => go('orders')}>{t("Вся лента")} <Icon name="arrow" size={15}/></button>}><OrderTable orders={state.orders.slice(0, 5)} current={order?.order_id} onSelect={selectOrder}/></Section>
              <Section title={t("Спрос по зонам")} action={<button className="text-button" onClick={() => go('demand')}>{t("Все зоны")} <Icon name="arrow" size={15}/></button>}><DemandBars demand={state.demand} zone={state.zone}/></Section>
            </div>
          </>}

          {activePage === 'simulator' && <div className="flow"><Section title={t("Параметры смены")}><dl className="diagnostics-list"><div><dt>{t("Набор данных")}</dt><dd>{state.shift.dataset_name || state.shift.dataset}</dd></div><div><dt>{t("Идентификатор")}</dt><dd>{state.shift.shift_id}</dd></div><div><dt>{t("Водитель")}</dt><dd>{state.shift.driver_id}</dd></div><div><dt>{t("Начало")}</dt><dd>{state.shift.shift_start}</dd></div><div><dt>{t("Конец")}</dt><dd>{state.shift.shift_end}</dd></div></dl></Section></div>}
          {activePage === 'orders' && <div className="flow"><Section title={t("Доступные заказы")} action={<span className="tag">{state.orders.length}</span>}><OrderTable orders={state.orders} current={order?.order_id} onSelect={selectOrder}/></Section><Section title={t("Смарт-уведомления")} action={<span className="tag">{state.notifications.length}</span>}>{state.notifications.length ? <OrderTable orders={state.notifications} onSelect={selectOrder}/> : <Empty icon="bolt" title={t("Нет активных уведомлений")}/>}</Section></div>}
          {activePage === 'demand' && <div className="flow"><DriverMap state={state} order={order}/><Section title={t("Зоны с наибольшим спросом")}><DemandBars demand={state.demand} zone={state.zone}/></Section><Section title={t("Данные по зонам")}><DemandTable demand={state.demand}/></Section></div>}
          {activePage === 'history' && <div className="report-page"><AnalyticsPanel state={state} ask={period => { go('assistant'); void sendConversation(reportQuestion(period)) }}/></div>}
          {activePage === 'profile' && <div className="flow">{profilePanel}
            <details className="report-details"><summary>{t("История и журнал")}</summary><AnalyticsPanel state={state}/>
              <Section title={t("Журнал команд")} action={<ExportButton/>}><History history={state.history}/></Section></details></div>}
          {activePage === 'assistant' && <Assistant history={state.history} connection={model} onSettings={() => go('ai')} controls={agentControls}/>}
          {activePage === 'ai' && voicePanel}
          {activePage === 'diagnostics' && <Diagnostics state={state} socket={socket}/>}
        </>}
      </main>

      <footer className="command-dock"><div className="command-dock-inner"><button className={`mic-button ${micActive ? 'active' : ''}`}
        disabled={!state || (conversationBusy || conversationBlocked) && !micActive && !canInterrupt} onClick={() => void toggleMic()}
        aria-label={micLabel} title={micLabel} aria-pressed={micActive}><Icon name={canInterrupt ? 'pause' : 'mic'} size={23}/></button>
        <div className="command-status" aria-live="polite"><strong>{voicePrompt}</strong><span>{lastResponse || (micActive ? 'Скажите «Прими заказ» или «Где больше заказов?»' : 'Включите микрофон или введите команду')}</span></div>
        <form onSubmit={submitCommand} className="command-form"><label className="sr-only" htmlFor="command">{t("Команда")}</label><input id="command" value={command} onChange={event => setCommand(event.target.value)} placeholder={t("Например: только от 300 рублей")} autoComplete="off" maxLength={240} disabled={!state || conversationBlocked}/><button className="icon-button" aria-label={t("Отправить команду")} title={t("Отправить команду")} disabled={!state || !command.trim() || conversationBusy || conversationBlocked}><Icon name="send" size={18}/></button></form>
      </div></footer>
    </div>
    {captions}
  </div>
}

export default App
