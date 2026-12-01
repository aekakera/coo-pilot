import { useCallback, useEffect, useRef, useState } from 'react'
import type { ChangeEvent, FormEvent } from 'react'
import { api, post } from './api'
import type { ModelConnection, Profile, SceneState, Shift, Speech, State } from './api'
import { DriverApp } from './DriverApp'
import { appIsInstalled, DemoSceneEditor } from './DemoScene'
import { InstallOptions, useAppearance } from './Appearance'
import { AnalyticsPanel, ShiftBrief, ZoneCue } from './Cockpit'
import { DriverMap } from './DriverMap'
import { Icon } from './Icon'
import type { IconName } from './Icon'
import { AISettings, Assistant, DemandBars, DemandTable, Diagnostics, Empty, History, Opportunity, OrderTable, Preferences, Section, Stat, money, time, zoneName } from './Panels'
import { VoiceInput, VoiceOutput, browserRecognitionAvailable, microphoneAvailable } from './voice'
import type { VoiceStatus } from './voice'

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
  const percent = Math.max(0, Math.min(100, (state.progress || 0) * 100))
  return <div className="shift-progress"><div className="progress-line" role="progressbar" aria-label={'Ход смены'} aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(percent)}><i style={{ width: `${percent}%` }}/></div><div className="range-label numeric"><span>{time(state.shift.shift_start).slice(0, 5)}</span><span>{time(state.shift.shift_end).slice(0, 5)}</span></div></div>
}

function Playback({ state, busy, onChange }: { state: State; busy: boolean; onChange: (action: PlaybackAction, speed?: number) => void }) {
  const finished = state.progress >= 1
  const restart = 'Перезапустить смену'
  return <div className="playback"><button className="button primary" onClick={() => onChange(state.playing ? 'pause' : 'play')} disabled={busy || finished}><Icon name={state.playing ? 'pause' : 'play'} size={19}/>{state.playing ? 'Пауза' : 'Запустить'}</button>
    <button className="icon-button frame" title={restart} aria-label={restart} onClick={() => onChange('restart')} disabled={busy}><Icon name="restart" size={19}/></button>
    <label className="speed"><span className="sr-only">Скорость воспроизведения</span><select value={state.speed} onChange={event => onChange('speed', Number(event.target.value))} disabled={busy}>{Array.from(new Set([0.5, 1, 2, 5, 10, 20, state.speed])).sort((a, b) => a - b).map(speed => <option key={speed} value={speed}>{speed}×</option>)}</select></label>
  </div>
}

function ImportButton({ busy, onImport }: { busy: boolean; onImport: (event: ChangeEvent<HTMLInputElement>) => void }) {
  const label = 'Импорт ZIP'
  return <label className={`button secondary file-button ${busy ? 'disabled' : ''}`}><Icon name="upload" size={17}/><span>{label}</span><input type="file" accept=".zip,application/zip" disabled={busy} onChange={onImport} aria-label={label}/></label>
}

function ExportButton() {
  return <a className="button secondary" href="/api/log.csv" download="log.csv"><Icon name="download" size={17}/>{'Скачать log.csv'}</a>
}

function App() {
  const appearance = useAppearance()
  const { state, setState, socket, error: sessionError, retry } = useSession()
  const isNarrow = useNarrowLayout()
  const mobileLayout = isNarrow || appPreview || !dashboardRequested
  const toolsWindow = new URLSearchParams(location.search).get('editor') === '1' && !appIsInstalled()
  const [scene, setScene] = useState<SceneState | null>(null)
  const [sceneVoice, setSceneVoice] = useState(false)
  const useSceneCommand = useRef(false)
  const [page, setPage] = useState<Page>('shift')
  const [shifts, setShifts] = useState<Shift[]>([])
  const [selectedId, setSelectedId] = useState<string>()
  const [drawer, setDrawer] = useState(false)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const [command, setCommand] = useState('')
  const [lastResponse, setLastResponse] = useState('')
  const [model, setModel] = useState<ModelConnection | null>(null)
  const [voiceState, setVoiceState] = useState<VoiceStatus>('idle')
  const [speechCaption, setSpeechCaption] = useState<SpeechCaption | null>(null)
  const [micActive, setMicActive] = useState(false)
  const [sound, setSound] = useState(() => localStorage.getItem('drivee-sound') !== 'off')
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

  const loadShifts = useCallback(async () => {
    const data = await api<{shifts: Shift[]}>('shifts')
    setShifts(data.shifts)
  }, [])
  const sessionReady = !!state
  useEffect(() => { if (sessionReady) void loadShifts().catch(problem => setError(messageOf(problem))) }, [sessionReady, loadShifts])

  const setSceneScope = useCallback((active: boolean) => {
    useSceneCommand.current = active
    setSceneVoice(active)
  }, [])
  const sceneRunning = !!(scene?.running || scene?.trip)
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
      const result = await api<ModelConnection>('model', { signal })
      if (!signal?.aborted) setModel(result)
    } catch {
      if (!signal?.aborted) setModel({ status: 'offline', provider: null, model: null, local: false })
    }
  }, [])
  useEffect(() => {
    if (!sessionReady) return
    const request = new AbortController()
    void checkModel(request.signal)
    return () => request.abort()
  }, [sessionReady, checkModel])

  useEffect(() => {
    voiceOutput.current = new VoiceOutput({ synthesize: backendTts ? async (text, signal) => {
      const result = await fetch('/api/tts', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ text }), signal })
      if (!result.ok) throw new Error('Серверное озвучивание недоступно')
      return result.blob()
    } : undefined })
    return () => { voiceOutput.current?.stop(); voiceOutput.current = null }
  }, [backendTts])

  const stopMic = useCallback(() => {
    micRef.current = false
    voiceInput.current?.stop()
    voiceInput.current = null
    setMicActive(false)
    setVoiceState('idle')
  }, [])

  useEffect(() => () => { voiceInput.current?.stop() }, [])
  useEffect(() => { stopMic() }, [preferences?.stt_provider, stopMic])

  const interruptReply = useCallback(() => {
    playbackId.current++
    voiceOutput.current?.stop()
    setSpeechPhase('idle')
  }, [])

  const outputSpeech = useCallback((speech: Speech) => {
    if (speechIds.current.has(speech.id)) return
    speechIds.current.add(speech.id)
    if (speechIds.current.size > 3000) speechIds.current.delete(speechIds.current.values().next().value!)
    if (!sound || !voiceOutput.current) return
    const id = ++playbackId.current
    setSpeechPhase('preparing')
    void voiceOutput.current.speak(speech.text, {
      beforeStart: async () => {
        try { return (await post<{ valid: boolean }>(`speech/${encodeURIComponent(speech.id)}/check`, {})).valid }
        catch { return false }
      },
      onStart: real_ts => {
        if (playbackId.current === id) setSpeechPhase('speaking')
        void post(`speech/${encodeURIComponent(speech.id)}/start`, { real_ts }).catch(problem => setError(messageOf(problem)))
      },
      onError: message => { if (playbackId.current === id) setError(message) },
    }).finally(() => { if (playbackId.current === id) setSpeechPhase('idle') })
  }, [sound])

  useEffect(() => {
    if (!state?.speech.length || sceneVoice || toolsWindow) return
    const unplayed = state.speech.filter(speech => !speechIds.current.has(speech.id))
    // При ускоренном воспроизведении оставляем только последнюю актуальную реплику.
    for (const speech of unplayed.slice(0, -1)) speechIds.current.add(speech.id)
    const latest = unplayed.at(-1)
    if (latest) outputSpeech(latest)
  }, [state?.speech, outputSpeech, sceneVoice, toolsWindow])

  useEffect(() => {
    if (!sceneVoice || toolsWindow || thinking || speechPhase !== 'idle' || !scene?.speech.length) return
    const latest = scene.speech.filter(speech => !speechIds.current.has(speech.id)).at(-1)
    if (latest) outputSpeech(latest)
  }, [sceneVoice, toolsWindow, thinking, speechPhase, scene?.speech, outputSpeech])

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

  const sendCommand = useCallback((text: string, order_id?: string, real_ts?: string) => {
    const trimmed = text.trim().slice(0, 240)
    if (!trimmed || busyRef.current) return
    if (real_ts) setSpeechCaption({ kind: 'recognized', text: trimmed })
    interruptReply()
    const demo = useSceneCommand.current
    return run(async () => {
      answeringRef.current = true
      setThinking(true)
      try {
        const result = await post<CommandResult & { scene?: SceneState }>(demo ? 'scene/command' : 'command', { text: trimmed, order_id, real_ts })
        if (result.scene) setScene(result.scene)
        else setLastResponse(result.text)
        if (result.speech) outputSpeech(result.speech)
        if (socket !== 'live') setState(await api<State>('state'))
      } finally {
        answeringRef.current = false
        setThinking(false)
      }
    })
  }, [interruptReply, outputSpeech, run, setState, socket])

  const sceneAction = (action: 'start' | 'accept' | 'voice', body: object = {}) => {
    voiceOutput.current?.warm()
    return run(async () => { setScene(await post<SceneState>('scene/' + action, body)) })
  }

  const commandHandler = useRef(sendCommand)
  useEffect(() => { commandHandler.current = sendCommand }, [sendCommand])

  async function toggleMic() {
    if (speechPhase !== 'idle') { interruptReply(); return }
    if (micRef.current) { stopMic(); return }
    if (!state || busy) return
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
        ? 'Откройте демо в Chrome, Edge или Safari и разрешите микрофон.'
        : 'Распознавание недоступно. Введите команду с клавиатуры.' })
      return
    }
    const microphoneError = (text: string) => {
      setSpeechCaption({ kind: 'unavailable', text })
      stopMic()
    }
    const input = new VoiceInput({ provider: useBackend ? 'backend' : 'browser',
      onTranscript: ({ text, endedAt }) => commandHandler.current(text, undefined, endedAt),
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
    if (!command.trim() || busy) return
    voiceOutput.current?.warm()
    const selected = state && [...state.orders, ...state.notifications].find(order => order.order_id === selectedId)
    void sendCommand(command, selected?.order_id)
    setCommand('')
  }

  function go(target: Page) { setPage(target); setDrawer(false); window.scrollTo({ top: 0 }) }
  function selectOrder(id: string) { setSelectedId(id); go('shift') }

  function toggleSound() {
    if (sound) interruptReply()
    else voiceOutput.current?.warm()
    localStorage.setItem('drivee-sound', sound ? 'off' : 'on')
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
    voiceState === 'listening' ? 'Слушаю…' : micActive ? 'Подключаю микрофон…' : 'Задайте вопрос'
  const micLabel = canInterrupt ? 'Прервать ответ' : micActive ? 'Выключить микрофон' : 'Включить микрофон'
  const captionLabel = speechCaption?.kind === 'recognized' ? 'Распознано' : speechCaption?.kind === 'failed'
    ? 'Речь не распознана' : speechCaption?.kind === 'unavailable' ? 'Микрофон недоступен' : 'Субтитры'
  const captionText = speechCaption?.text ?? (voiceState === 'capturing' ? 'Слышу вас…' : voiceState === 'transcribing'
    ? 'Распознаю речь…' : voiceState === 'listening' ? 'Слушаю…' : 'Подключаю микрофон…')
  const captions = (micActive || speechCaption) && <div className={`voice-captions${mobileLayout ? ' voice-captions-mobile' : ''}`} role="status" aria-live="polite" aria-atomic="true">
    <span>{captionLabel}</span><strong>{captionText}</strong>
  </div>

  const feedback = (error || sessionError || notice) && <div role={error || sessionError ? 'alert' : 'status'} className={`feedback ${error || sessionError ? 'error' : ''}`}><Icon name={error || sessionError ? 'alert' : 'check'} size={18}/><span>{error || sessionError || notice}</span>{sessionError && <button className="text-button" onClick={retry}>Переподключить</button>}{!sessionError && <button className="icon-button" aria-label="Закрыть сообщение" onClick={() => { setError(''); setNotice('') }}><Icon name="close" size={16}/></button>}</div>
  const profilePanel = state && <Preferences key={JSON.stringify(state.profile)} profile={state.profile} onSave={saveProfile} busy={busy}/>
  const voicePanel = state && <AISettings key={state.profile.stt_provider} state={state} onSave={saveProfile} busy={busy} connection={model} onCheck={() => void checkModel()}/>
  if (state && toolsWindow) return <DemoSceneEditor scene={scene} updateScene={setScene}/>
  if (state && mobileLayout) {
    return <><DriverApp state={state} busy={busy} sound={sound} toggleSound={toggleSound}
      togglePlayback={() => changePlayback(state.playing ? 'pause' : state.progress >= 1 ? 'restart' : 'play')} command={sendCommand}
      mic={micActive} toggleMic={() => void toggleMic()} stopMic={stopMic} micLabel={micLabel} canInterrupt={canInterrupt}
      voiceLabel={voicePrompt} reply={lastResponse} scene={scene} sceneAction={sceneAction} setSceneScope={setSceneScope} editorAvailable={!appIsInstalled()}
      feedback={feedback} filters={profilePanel} voice={voicePanel} appearance={appearance} showDashboard={!isNarrow} captions={captions}
      simulation={<div className="mobile-sim"><p>{state.shift.dataset_name} · {time(state.now)}</p><label>Смена<select value={shiftKey(state.shift)} onChange={changeShift} disabled={busy}>{shifts.map(s => <option key={shiftKey(s)} value={shiftKey(s)}>{s.dataset_name || s.dataset} · {s.shift_id}</option>)}</select></label><Playback state={state} busy={busy} onChange={changePlayback}/><ShiftProgress state={state}/></div>}/></>
  }
  if (mobileLayout) return <div className="driver-app">
    <header className="driver-header"><Brand/></header>
    <main className="driver-body">{feedback}<Empty icon="wheel" title={sessionError ? 'Нет связи с сервером' : 'Открываем смену…'}/></main>
  </div>
  return <div className="app-shell">
    <aside className={`sidebar ${drawer ? 'open' : ''}`}>
      <Brand />
      <nav aria-label="Разделы приложения">{pages.map(item => <button type="button" key={item.id} className={page === item.id ? 'nav-button current' : 'nav-button'} aria-current={page === item.id ? 'page' : undefined} onClick={() => go(item.id)}><Icon name={item.icon} size={19}/><span>{item.label}</span></button>)}</nav>
      <div className="sidebar-foot"><span className={`status-dot ${socket === 'live' ? 'green' : ''}`}/><span>{connectionText}</span></div>
    </aside>
    {drawer && <button className="drawer-overlay" aria-label="Закрыть меню" onClick={() => setDrawer(false)}/>}
    <div className="workspace">
      <header className="topbar">
        <div className="topbar-start"><button className="icon-button menu-button" onClick={() => setDrawer(!drawer)} aria-label="Открыть меню" aria-expanded={drawer}><Icon name="menu"/></button><span className="breadcrumb"><Icon name="wheel" size={17}/><span>Рабочее место</span><i/> <strong>{activeTitle}</strong></span></div>
        <div className="topbar-end"><details className="install-menu"><summary className="button secondary"><Icon name="phone" size={16}/>На телефон</summary><InstallOptions showWebLink/></details>{appearance}<button className={`icon-button frame sound-button ${sound ? '' : 'off'}`} onClick={toggleSound} aria-label={sound ? 'Выключить звук' : 'Включить звук'} title={sound ? 'Выключить звук' : 'Включить звук'}><Icon name={sound ? 'speaker' : 'mute'} size={19}/></button></div>
      </header>

      <main className="workspace-content" key={activePage}>
        <div className="page-heading"><div>{activePage === 'shift' && state && <div className="shift-state"><span className={`status-dot ${state.playing ? 'green' : ''}`}/>{state.playing ? 'Смена идёт' : state.progress >= 1 ? 'Смена завершена' : 'Смена на паузе'}{state.shift.demo && <span className="demo-chip">Демо-данные</span>}</div>}<h1>{activeTitle}</h1></div>{state && !state.diagnostics.demo_only && (activePage === 'shift' || activePage === 'simulator') && <ImportButton busy={busy} onImport={importFile}/>}</div>
        {feedback}
        {!state ? <div className="panel"><Empty icon="wheel" title={sessionError ? 'Нет связи с сервером' : 'Открываем смену…'} /></div> : <>
          <div className="shift-overview">
          {activePage === 'simulator' && <section className="shift-card" aria-label="Управление сменой">
            <div className="shift-card-inner"><div className="clock-block"><span>{'Время смены'}</span><strong className="numeric">{time(state.now)}</strong></div>
              <div className="shift-identity"><label htmlFor="shift-select">Смена</label><select id="shift-select" value={shiftKey(state.shift)} disabled={busy} onChange={changeShift}>{!shifts.some(shift => shiftKey(shift) === shiftKey(state.shift)) && <option value={shiftKey(state.shift)}>{state.shift.shift_id}</option>}{shifts.map(shift => <option key={shiftKey(shift)} value={shiftKey(shift)}>{shift.demo || shift.dataset === 'demo' ? 'Демо · ' : shift.dataset_name ? `${shift.dataset_name} · ` : ''}{shift.shift_id}</option>)}</select></div>
              <Playback state={state} busy={busy} onChange={changePlayback}/>
            </div><ShiftProgress state={state}/>
          </section>}

          {activePage === 'shift' && <div className="cockpit-summary">
            <ShiftBrief state={state} busy={busy} onToggle={() => changePlayback(state.playing ? 'pause' : 'play')} onGoal={() => go('profile')}/>
            <div className="cockpit-data">
              <div className="stats-strip" aria-label="Показатели смены"><Stat label="Поездки" value={state.stats.completed}/><Stat label="В ленте" value={state.orders.length}/><Stat label="Текущая зона" value={zoneName(state.zone)}/></div>
              <ZoneCue state={state} onOpen={() => go('demand')}/>
            </div>
          </div>}
          </div>
          {activePage === 'shift' && <>
            <div className="overview-grid">
              <DriverMap state={state} order={order} compact/>
              <Opportunity key={order?.order_id ?? 'empty'} order={order} isRecommended={!!order && order.order_id === state.recommendation?.order_id} playing={state.playing} progress={state.progress} busy={busy} onCommand={sendCommand}/>
              <Section title="Лента заказов" action={<button className="text-button" onClick={() => go('orders')}>Вся лента <Icon name="arrow" size={15}/></button>}><OrderTable orders={state.orders.slice(0, 5)} current={order?.order_id} onSelect={selectOrder}/></Section>
              <Section title="Спрос по зонам" action={<button className="text-button" onClick={() => go('demand')}>Все зоны <Icon name="arrow" size={15}/></button>}><DemandBars demand={state.demand} zone={state.zone}/></Section>
            </div>
          </>}

          {activePage === 'simulator' && <div className="flow"><Section title="Параметры смены"><dl className="diagnostics-list"><div><dt>Набор данных</dt><dd>{state.shift.dataset_name || state.shift.dataset}</dd></div><div><dt>Идентификатор</dt><dd>{state.shift.shift_id}</dd></div><div><dt>Водитель</dt><dd>{state.shift.driver_id}</dd></div><div><dt>Начало</dt><dd>{state.shift.shift_start}</dd></div><div><dt>Конец</dt><dd>{state.shift.shift_end}</dd></div></dl></Section></div>}
          {activePage === 'orders' && <div className="flow"><Section title="Доступные заказы" action={<span className="tag">{state.orders.length}</span>}><OrderTable orders={state.orders} current={order?.order_id} onSelect={selectOrder}/></Section><Section title="Смарт-уведомления" action={<span className="tag">{state.notifications.length}</span>}>{state.notifications.length ? <OrderTable orders={state.notifications} onSelect={selectOrder}/> : <Empty icon="bolt" title="Нет активных уведомлений"/>}</Section></div>}
          {activePage === 'demand' && <div className="flow"><DriverMap state={state} order={order}/><Section title="Зоны с наибольшим спросом"><DemandBars demand={state.demand} zone={state.zone}/></Section><Section title="Данные по зонам"><DemandTable demand={state.demand}/></Section></div>}
          {activePage === 'history' && <div className="report-page"><AnalyticsPanel state={state} ask={() => { go('assistant'); void sendCommand('Разбери смену') }}/></div>}
          {activePage === 'profile' && <div className="flow">{profilePanel}
            <details className="report-details"><summary>История и журнал</summary><AnalyticsPanel state={state}/>
              <Section title="Журнал команд" action={<ExportButton/>}><History history={state.history}/></Section></details></div>}
          {activePage === 'assistant' && <Assistant history={state.history} connection={model} onSettings={() => go('ai')}/>}
          {activePage === 'ai' && voicePanel}
          {activePage === 'diagnostics' && <Diagnostics state={state} socket={socket}/>}
        </>}
      </main>

      <footer className="command-dock"><div className="command-dock-inner"><button className={`mic-button ${micActive ? 'active' : ''}`} disabled={!state} onClick={() => void toggleMic()} aria-label={micLabel} title={micLabel} aria-pressed={micActive}><Icon name={canInterrupt ? 'pause' : 'mic'} size={23}/></button>
        <div className="command-status" aria-live="polite"><strong>{voicePrompt}</strong><span>{lastResponse || (micActive ? 'Скажите «Прими заказ» или «Где больше заказов?»' : 'Включите микрофон или введите команду')}</span></div>
        <form onSubmit={submitCommand} className="command-form"><label className="sr-only" htmlFor="command">Команда</label><input id="command" value={command} onChange={event => setCommand(event.target.value)} placeholder="Например: только от 300 рублей" autoComplete="off" maxLength={240} disabled={!state}/><button className="icon-button" aria-label="Отправить команду" title="Отправить команду" disabled={!state || !command.trim() || busy}><Icon name="send" size={18}/></button></form>
      </div></footer>
    </div>
    {captions}
  </div>
}

export default App
