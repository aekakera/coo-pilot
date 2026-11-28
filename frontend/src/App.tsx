import { useCallback, useEffect, useRef, useState } from 'react'
import type { ChangeEvent, FormEvent } from 'react'
import { api, post } from './api'
import type { Profile, Shift, Speech, State } from './api'
import { Icon } from './Icon'
import type { IconName } from './Icon'
import { AISettings, DemandBars, DemandTable, Diagnostics, Empty, History, Opportunity, OrderTable, Preferences, Section, Stat, money, time, zoneName } from './Panels'
import { VoiceInput, VoiceOutput, browserRecognitionAvailable } from './voice'
import { Locale, getLabel, useLabel } from './locale'

const pages = [
  { id: 'shift', label: 'Пульт смены', icon: 'wheel' },
  { id: 'simulator', label: 'Симулятор', icon: 'play' },
  { id: 'orders', label: 'Лента заказов', icon: 'list' },
  { id: 'demand', label: 'Аналитика спроса', icon: 'chart' },
  { id: 'history', label: 'История', icon: 'history' },
  { id: 'profile', label: 'Предпочтения', icon: 'settings' },
  { id: 'ai', label: 'Настройки ИИ', icon: 'bot' },
  { id: 'diagnostics', label: 'Диагностика', icon: 'activity' },
] as const satisfies readonly { id: string; label: string; icon: IconName }[]

type Page = (typeof pages)[number]['id']
type PlaybackAction = 'play' | 'pause' | 'restart' | 'speed'
type VoiceState = 'idle' | 'listening' | 'transcribing'
type SocketState = 'connecting' | 'live' | 'polling'
type CommandResult = {text: string; speech: Speech | null}

const messageOf = (error: unknown) => error instanceof Error ? error.message : 'Возникла ошибка. Попробуйте ещё раз.'
const shiftKey = (shift: Shift) => JSON.stringify([shift.dataset, shift.shift_id])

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
  return <div className="brand"><span className="brand-mark"><i/><i/><i/></span><span>Drive<span className="brand-secondary"> Copilot</span></span></div>
}

function ShiftProgress({ state }: { state: State }) {
  const t = useLabel()
  const percent = Math.max(0, Math.min(100, (state.progress || 0) * 100))
  return <div className="shift-progress"><div className="progress-line" role="progressbar" aria-label={t('shift_progress', 'Ход смены')} aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(percent)}><i style={{ width: `${percent}%` }}/></div><div className="range-label numeric"><span>{time(state.shift.shift_start).slice(0, 5)}</span><span>{time(state.shift.shift_end).slice(0, 5)}</span></div></div>
}

function Playback({ state, busy, onChange }: { state: State; busy: boolean; onChange: (action: PlaybackAction, speed?: number) => void }) {
  const t = useLabel()
  const finished = state.progress >= 1
  const restart = t('restart', 'Перезапустить смену')
  return <div className="playback"><button className="button primary" onClick={() => onChange(state.playing ? 'pause' : 'play')} disabled={busy || finished}><Icon name={state.playing ? 'pause' : 'play'} size={19}/>{state.playing ? t('pause', 'Пауза') : t('play', 'Запустить')}</button>
    <button className="icon-button frame" title={restart} aria-label={restart} onClick={() => onChange('restart')} disabled={busy}><Icon name="restart" size={19}/></button>
    <label className="speed"><span className="sr-only">Скорость воспроизведения</span><select value={state.speed} onChange={event => onChange('speed', Number(event.target.value))} disabled={busy}>{Array.from(new Set([0.5, 1, 2, 5, 10, 20, state.speed])).sort((a, b) => a - b).map(speed => <option key={speed} value={speed}>{speed}×</option>)}</select></label>
  </div>
}

function ImportButton({ busy, onImport }: { busy: boolean; onImport: (event: ChangeEvent<HTMLInputElement>) => void }) {
  const t = useLabel()
  const label = t('import_zip', 'Импорт ZIP')
  return <label className={`button secondary file-button ${busy ? 'disabled' : ''}`}><Icon name="upload" size={17}/><span>{label}</span><input type="file" accept=".zip,application/zip" disabled={busy} onChange={onImport} aria-label={label}/></label>
}

function ExportButton() {
  const t = useLabel()
  return <a className="button secondary" href="/api/log.csv" download="log.csv"><Icon name="download" size={17}/>{t('export_log', 'Скачать log.csv')}</a>
}

function App() {
  const { state, setState, socket, error: sessionError, retry } = useSession()
  const [page, setPage] = useState<Page>('shift')
  const [driverMode, setDriverMode] = useState(false)
  const [shifts, setShifts] = useState<Shift[]>([])
  const [selectedId, setSelectedId] = useState<string>()
  const [drawer, setDrawer] = useState(false)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState('')
  const [error, setError] = useState('')
  const [command, setCommand] = useState('')
  const [lastResponse, setLastResponse] = useState('')
  const [voiceState, setVoiceState] = useState<VoiceState>('idle')
  const [micActive, setMicActive] = useState(false)
  const [sound, setSound] = useState(true)
  const [speaking, setSpeaking] = useState(false)
  const voiceInput = useRef<VoiceInput | null>(null)
  const voiceOutput = useRef<VoiceOutput | null>(null)
  const speechIds = useRef(new Set<string>())
  const busyRef = useRef(false)
  const micRef = useRef(false)
  const preferences = state?.profile
  const ttsLanguage = preferences?.tts_lang ?? 'ru'
  const backendTts = state?.diagnostics.tts?.includes(ttsLanguage === 'sah' ? 'sah' : 'piper') ?? false

  const loadShifts = useCallback(async () => {
    const data = await api<{shifts: Shift[]}>('shifts')
    setShifts(data.shifts)
  }, [])
  const sessionReady = !!state
  useEffect(() => { if (sessionReady) void loadShifts().catch(problem => setError(messageOf(problem))) }, [sessionReady, loadShifts])

  useEffect(() => {
    voiceOutput.current = new VoiceOutput({ synthesize: backendTts ? async (text, lang, signal) => {
      const result = await fetch('/api/tts', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ text, lang }), signal })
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
  useEffect(() => { stopMic() }, [preferences?.stt_lang, preferences?.stt_provider, stopMic])

  const outputSpeech = useCallback((speech: Speech) => {
    if (speechIds.current.has(speech.id)) return
    speechIds.current.add(speech.id)
    if (speechIds.current.size > 3000) speechIds.current.delete(speechIds.current.values().next().value!)
    if (!sound || !voiceOutput.current) return
    void voiceOutput.current.speak(speech.text, ttsLanguage, {
      beforeStart: async () => {
        try { return (await post<{ valid: boolean }>(`speech/${encodeURIComponent(speech.id)}/check`, {})).valid }
        catch { return false }
      },
      onStart: real_ts => {
        setSpeaking(true)
        void post(`speech/${encodeURIComponent(speech.id)}/start`, { real_ts }).catch(problem => setError(messageOf(problem)))
      },
      onEnd: () => setSpeaking(false),
      onError: message => { setSpeaking(false); setError(message) },
    }).then(started => { if (!started) setSpeaking(false) }).catch(problem => { setSpeaking(false); setError(messageOf(problem)) })
  }, [sound, ttsLanguage])

  useEffect(() => {
    if (!state?.speech.length) return
    const unplayed = state.speech.filter(speech => !speechIds.current.has(speech.id))
    // При ускоренном воспроизведении оставляем только последнюю актуальную реплику.
    for (const speech of unplayed.slice(0, -1)) speechIds.current.add(speech.id)
    const latest = unplayed.at(-1)
    if (latest) outputSpeech(latest)
  }, [state?.speech, outputSpeech])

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
    if (!trimmed) return
    return run(async () => {
      const result = await post<CommandResult>('command', { text: trimmed, order_id, real_ts })
      setLastResponse(result.text)
      if (result.speech) outputSpeech(result.speech)
      if (socket !== 'live') setState(await api<State>('state'))
    })
  }, [outputSpeech, run, setState, socket])

  const commandHandler = useRef(sendCommand)
  useEffect(() => { commandHandler.current = sendCommand }, [sendCommand])

  async function toggleMic() {
    if (micRef.current) { stopMic(); return }
    if (!state || busy) return
    setError('')
    voiceOutput.current?.warm()
    const { stt_lang: lang, stt_provider } = state.profile
    const backendAvailable = state.diagnostics.stt.some(provider => provider !== 'browser' && (lang === 'ru' ? provider !== 'sakha' : provider === 'sakha'))
    const useBackend = (stt_provider !== 'browser' && backendAvailable) || !browserRecognitionAvailable() || lang !== 'ru'
    const backendProvider = stt_provider === 'browser' || (lang !== 'ru' && stt_provider !== 'sakha') ? 'auto' : stt_provider
    if (useBackend && !backendAvailable) {
      setError('Распознавание речи недоступно. Выберите движок в настройках ИИ или введите команду текстом.')
      return
    }
    const input = new VoiceInput({ lang, provider: useBackend ? 'backend' : 'browser',
      onTranscript: ({ text, endedAt }) => { void commandHandler.current(text, undefined, endedAt) },
      onStatus: setVoiceState,
      onError: message => { setError(message); stopMic() },
      onSpeechStart: () => { voiceOutput.current?.stop(); setSpeaking(false) },
      transcribe: async (wav, language, signal) => {
        const form = new FormData()
        form.set('file', wav, 'voice.wav')
        form.set('lang', language)
        form.set('provider', backendProvider)
        const result = await api<{text: string}>('transcribe', { method: 'POST', body: form, signal })
        return result.text
      },
    })
    voiceInput.current = input
    micRef.current = true
    setMicActive(true)
    try { await input.start() } catch (problem) { setError(messageOf(problem)); stopMic() }
  }

  function changePlayback(action: PlaybackAction, speed?: number) {
    voiceOutput.current?.warm()
    void run(async () => {
      if (action === 'restart' || action === 'pause') voiceOutput.current?.stop()
      if (action === 'restart') { setSelectedId(undefined); setLastResponse('') }
      setState(await post<State>('playback', { action, speed }))
    })
  }

  function changeShift(event: ChangeEvent<HTMLSelectElement>) {
    const [dataset, shift_id] = JSON.parse(event.currentTarget.value) as [string, string]
    void run(async () => {
      voiceOutput.current?.stop()
      setState(await post<State>('shift', { dataset, shift_id }))
      setSelectedId(undefined)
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
        voiceOutput.current?.stop()
        setState(await post<State>('shift', { shift_id: first.shift_id, dataset: first.dataset ?? result.dataset }))
        setSelectedId(undefined)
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
    if (sound) { voiceOutput.current?.stop(); setSpeaking(false) } else voiceOutput.current?.warm()
    setSound(!sound)
  }

  const activePage = driverMode ? 'shift' : page
  const strings = state?.profile.ui_lang === 'sah' ? state.ui_strings : undefined
  const t = (key: string, fallback: string) => getLabel(strings, key, fallback)
  const activeSection = pages.find(item => item.id === activePage)!
  const activeTitle = t(`nav_${activeSection.id}`, activeSection.label)
  const order = state ? (!driverMode ? [...state.orders, ...state.notifications].find(item => item.order_id === selectedId) ?? null : null) ?? state.recommendation : null
  const connectionText = socket === 'live' ? 'Связь активна' : state && !sessionError ? 'Связь по HTTP' : sessionError ? 'Сервер недоступен' : 'Подключение'
  const voicePrompt = voiceState === 'transcribing' ? t('transcribing', 'Распознаю речь…') : voiceState === 'listening' ? t('listening', 'Слушаю вас') : speaking ? t('speaking', 'Copilot отвечает') : t('voice_chat', 'Голос и команды')

  return <Locale.Provider value={strings ?? {}}><div className={`app-shell ${driverMode ? 'driver-mode' : ''}`}>
    {!driverMode && <aside className={`sidebar ${drawer ? 'open' : ''}`}>
      <Brand />
      <nav aria-label="Разделы приложения">{pages.map(item => <button type="button" key={item.id} className={page === item.id ? 'nav-button current' : 'nav-button'} aria-current={page === item.id ? 'page' : undefined} onClick={() => go(item.id)}><Icon name={item.icon} size={19}/><span>{t(`nav_${item.id}`, item.label)}</span></button>)}</nav>
      <div className="sidebar-foot"><span className={`status-dot ${socket === 'live' ? 'green' : ''}`}/><span>{connectionText}</span><small>v0.1</small></div>
    </aside>}
    {drawer && !driverMode && <button className="drawer-overlay" aria-label="Закрыть меню" onClick={() => setDrawer(false)}/>}
    <div className="workspace">
      <header className="topbar">
        <div className="topbar-start">{driverMode ? <Brand /> : <><button className="icon-button menu-button" onClick={() => setDrawer(!drawer)} aria-label="Открыть меню" aria-expanded={drawer}><Icon name="menu"/></button><span className="breadcrumb"><Icon name="wheel" size={17}/><span>{t('workstation', 'Рабочее место')}</span><i/> <strong>{activeTitle}</strong></span></>}</div>
        <div className="topbar-end"><div className="mode-switch" aria-label="Режим приложения"><button onClick={() => setDriverMode(false)} aria-pressed={!driverMode}>{t('mode_demo', 'Демо')}</button><button onClick={() => { setDriverMode(true); setDrawer(false) }} aria-pressed={driverMode}>{t('mode_driver', 'Водитель')}</button></div><button className={`icon-button frame sound-button ${sound ? '' : 'off'}`} onClick={toggleSound} aria-label={sound ? 'Выключить звук' : 'Включить звук'} title={sound ? 'Выключить звук' : 'Включить звук'}><Icon name={sound ? 'speaker' : 'mute'} size={19}/></button></div>
      </header>

      <main className="workspace-content">
        <div className="page-heading"><div>{activePage === 'shift' && state && <div className="shift-state"><span className={`status-dot ${state.playing ? 'green' : ''}`}/>{state.playing ? t('shift_playing', 'Смена идёт') : state.progress >= 1 ? t('shift_finished', 'Смена завершена') : t('shift_paused', 'Смена на паузе')}{state.shift.demo && <span className="demo-chip">{t('demo_data', 'Демо-данные')}</span>}</div>}<h1>{driverMode ? t('driver_title', 'Водительский режим') : activeTitle}</h1></div>{!driverMode && (activePage === 'shift' || activePage === 'simulator') && <ImportButton busy={busy} onImport={importFile}/>} {!driverMode && activePage === 'history' && <ExportButton/>}</div>
        {(error || sessionError || notice) && <div role={error || sessionError ? 'alert' : 'status'} className={`feedback ${error || sessionError ? 'error' : ''}`}><Icon name={error || sessionError ? 'alert' : 'check'} size={18}/><span>{error || sessionError || notice}</span>{sessionError && <button className="text-button" onClick={retry}>Переподключить</button>}{!sessionError && <button className="icon-button" aria-label="Закрыть сообщение" onClick={() => { setError(''); setNotice('') }}><Icon name="close" size={16}/></button>}</div>}
        {!state ? <Section title="Симулятор"><Empty icon="wheel" title={sessionError ? 'Нет связи с сервером' : 'Подключаемся к смене'}>{sessionError ? 'После восстановления соединения данные загрузятся автоматически.' : 'Загружаем данные симулятора.'}</Empty></Section> : <>
          {(activePage === 'shift' || activePage === 'simulator') && <section className="shift-card" aria-label="Управление сменой">
            <div className="shift-card-inner"><div className="clock-block"><span>{t('shift_time', 'Время смены')}</span><strong className="numeric">{time(state.now)}</strong></div>
              {!driverMode && <div className="shift-identity"><label htmlFor="shift-select">{t('shift', 'Смена')}</label><select id="shift-select" value={shiftKey(state.shift)} disabled={busy} onChange={changeShift}>{!shifts.some(shift => shiftKey(shift) === shiftKey(state.shift)) && <option value={shiftKey(state.shift)}>{state.shift.shift_id}</option>}{shifts.map(shift => <option key={shiftKey(shift)} value={shiftKey(shift)}>{shift.demo || shift.dataset === 'demo' ? `${t('mode_demo', 'Демо')} · ` : shift.dataset_name ? `${shift.dataset_name} · ` : ''}{shift.shift_id}</option>)}</select></div>}
              <Playback state={state} busy={busy} onChange={changePlayback}/>
            </div><ShiftProgress state={state}/>
          </section>}

          {activePage === 'shift' && <>
            {!driverMode && <div className="stats-strip shift-stats" aria-label="Показатели смены"><Stat label="Выручка" value={money(state.stats.earnings)}/><Stat label="Поездки" value={state.stats.completed}/><Stat label="В ленте" value={state.orders.length}/><Stat label="Текущая зона" value={zoneName(state.zone)} /></div>}
            <div className="overview-grid">
              <Opportunity key={order?.order_id ?? 'empty'} order={order} isRecommended={!!order && order.order_id === state.recommendation?.order_id} playing={state.playing} progress={state.progress} busy={busy} onCommand={sendCommand} driver={driverMode}/>
              {!driverMode && <Section title="Спрос по зонам" action={<button className="text-button" onClick={() => go('demand')}>Все зоны <Icon name="arrow" size={15}/></button>}><DemandBars demand={state.demand} zone={state.zone}/></Section>}
              {!driverMode && <Section title="Лента заказов" action={<button className="text-button" onClick={() => go('orders')}>Вся лента <Icon name="arrow" size={15}/></button>}><OrderTable orders={state.orders.slice(0, 5)} current={order?.order_id} onSelect={selectOrder}/></Section>}
              {!driverMode && <Section title="Последние реплики" action={<button className="text-button" onClick={() => go('history')}>История <Icon name="arrow" size={15}/></button>}><History history={state.history} compact/></Section>}
            </div>
          </>}

          {activePage === 'simulator' && <div className="page-columns"><Section title="Параметры смены"><dl className="diagnostics-list"><div><dt>Набор данных</dt><dd>{state.shift.dataset_name || state.shift.dataset}</dd></div><div><dt>Идентификатор</dt><dd>{state.shift.shift_id}</dd></div><div><dt>Водитель</dt><dd>{state.shift.driver_id}</dd></div><div><dt>Начало</dt><dd>{state.shift.shift_start}</dd></div><div><dt>Конец</dt><dd>{state.shift.shift_end}</dd></div></dl></Section><Section title="Журнал оценки" action={<ExportButton/>}><p className="diagnostic-note">CSV содержит реплики с фактическими отметками речи в формате организаторов.</p><History history={state.history} compact/></Section></div>}
          {activePage === 'orders' && <div className="flow"><Section title="Доступные заказы" action={<span className="tag">{state.orders.length}</span>}><OrderTable orders={state.orders} current={order?.order_id} onSelect={selectOrder}/></Section><Section title="Смарт-уведомления" action={<span className="tag">{state.notifications.length}</span>}>{state.notifications.length ? <OrderTable orders={state.notifications} onSelect={selectOrder}/> : <Empty icon="bolt" title="Нет активных уведомлений"/>}</Section></div>}
          {activePage === 'demand' && <div className="flow"><Section title="Зоны с наибольшим спросом"><DemandBars demand={state.demand} zone={state.zone}/></Section><Section title="Данные по зонам"><DemandTable demand={state.demand}/></Section></div>}
          {activePage === 'history' && <Section title="Журнал взаимодействия"><History history={state.history}/></Section>}
          {activePage === 'profile' && <Preferences key={JSON.stringify([state.profile.min_fare, state.profile.max_pickup_km, state.profile.cost_per_km, state.profile.excluded_zones])} profile={state.profile} onSave={saveProfile} busy={busy}/>}
          {activePage === 'ai' && <AISettings key={JSON.stringify([state.profile.ui_lang, state.profile.stt_provider, state.profile.stt_lang, state.profile.tts_lang])} state={state} onSave={saveProfile} busy={busy}/>}
          {activePage === 'diagnostics' && <Diagnostics state={state} socket={socket}/>}
        </>}
      </main>

      <footer className="command-dock"><div className="command-dock-inner"><button className={`mic-button ${micActive ? 'active' : ''}`} disabled={!state} onClick={() => void toggleMic()} aria-label={micActive ? 'Выключить микрофон' : 'Включить микрофон'} title={micActive ? 'Выключить микрофон' : 'Включить микрофон'} aria-pressed={micActive}><Icon name="mic" size={23}/></button>
        <div className="command-status"><strong>{voicePrompt}</strong><span aria-live="polite">{lastResponse || 'Нажмите на микрофон или введите команду'}</span></div>
        <form onSubmit={submitCommand} className="command-form"><label className="sr-only" htmlFor="command">Команда</label><input id="command" value={command} onChange={event => setCommand(event.target.value)} placeholder="Например: только от 300 рублей" autoComplete="off" maxLength={240} disabled={!state}/><button className="icon-button" aria-label="Отправить команду" title="Отправить команду" disabled={!state || !command.trim() || busy}><Icon name="send" size={18}/></button></form>
      </div></footer>
    </div>
  </div></Locale.Provider>
}

export default App
