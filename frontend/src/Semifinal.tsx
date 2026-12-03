import { useEffect, useRef, useState } from 'react'
import { Icon } from './Icon'
import { fetchLocal, post, SEMIFINAL, useSemifinalVoice, type Speech } from './semifinalVoice'
import './semifinal.css'

type Source = { dataset: string; shift: string; start: string; training: boolean }
type Offer = { id: string; fare: number | null; pickup_m: number | null; trip_m: number | null;
  trip_s: number | null; origin: string | null; destination: string | null; source: string }
type Run = { id: string; phase: 'running' | 'finished' | 'saved'; seconds: number; duration: number;
  recoverable?: boolean; ts?: string; zone?: string | null; feed?: Offer[]; notifications?: Offer[];
  pending?: Speech[]; conditions?: { min_fare: number; max_pickup_km: number | null; excluded_zone: string | null };
  decisions?: Record<string, { action: string; bid: number | null }> }
type Config = { version: string; sources: Source[]; run: Run | null; voice: { stt: string[]; tts: string[] }; ready: boolean }

const sourceValue = (source: Source) => source.dataset + ':' + source.shift
const decimal = new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 2 })
const money = (fare: number) => decimal.format(fare) + ' ₽'
const distance = (metres: number) => metres < 1000 ? metres + ' м' : decimal.format(metres / 1000) + ' км'
const elapsed = (seconds: number) => [Math.floor(seconds / 60), seconds % 60].map(n => String(n).padStart(2, '0')).join(':')
const sttName: Record<string, string> = { zipformer: 'Zipformer', vosk: 'Vosk' }
const ttsName: Record<string, string> = { supertonic: 'Supertonic 3', vits: 'VITS', piper: 'Piper', espeak: 'eSpeak NG' }

export default function Semifinal() {
  const [config, setConfig] = useState<Config | null>(null)
  const [run, setRun] = useState<Run | null>(null)
  const [selected, setSelected] = useState('')
  const [provider, setProvider] = useState('')
  const [device, setDevice] = useState('')
  const [outputDevice, setOutputDevice] = useState('')
  const [devices, setDevices] = useState<MediaDeviceInfo[]>([])
  const [problem, setProblem] = useState('')
  const [busy, setBusy] = useState(false)
  const [connected, setConnected] = useState(true)
  const folder = useRef<HTMLInputElement>(null)
  const runningId = run?.phase === 'running' ? run.id : undefined
  const voice = useSemifinalVoice(runningId, provider, device, outputDevice)
  const voiceRef = useRef(voice)
  voiceRef.current = voice
  const source = config?.sources.find(item => sourceValue(item) === selected)
  const canStart = Boolean(source && voice.micReady && voice.soundReady && voice.status !== 'idle' && config?.voice.tts.length)

  async function load() {
    try {
      const current = await fetchLocal<Config>('', { signal: AbortSignal.timeout(1800) })
      setConfig(current)
      setSelected(previous => previous || (current.sources[0] ? sourceValue(current.sources[0]) : ''))
      setProvider(previous => previous || current.voice.stt[0] || '')
      setRun(current.run)
      setProblem('')
      setConnected(true)
    } catch (error) {
      setConnected(false)
      setProblem(error instanceof Error ? error.message : 'Стенд недоступен.')
    }
  }

  useEffect(() => { void load() }, [])
  useEffect(() => {
    folder.current?.setAttribute('webkitdirectory', '')
  }, [run?.phase])
  useEffect(() => {
    if (!navigator.mediaDevices) return
    void navigator.mediaDevices.enumerateDevices().then(items => setDevices(
      items.filter(item => ['audioinput', 'audiooutput'].includes(item.kind)
        && item.label && !['default', 'communications', ''].includes(item.deviceId))))
      .catch(() => undefined)
  }, [voice.micReady, voice.status])
  useEffect(() => {
    if (!runningId) return
    const active = new AbortController()
    let timer = 0
    async function refresh() {
      try {
        const next = await fetchLocal<Run>('/run/' + runningId, {
          signal: AbortSignal.any([active.signal, AbortSignal.timeout(1100)]),
        })
        if (active.signal.aborted) return
        setConnected(true)
        setRun(next)
        if (next.phase === 'finished') {
          voiceRef.current.finish()
          return
        }
        if (next.pending?.[0]) voiceRef.current.offer(next.pending[0])
      } catch {
        if (active.signal.aborted) return
        setConnected(false)
        // A stopped process loses the active timer, with the recorded part kept in SQLite.
        const config = await fetchLocal<Config>('', { signal: AbortSignal.any([active.signal, AbortSignal.timeout(1000)]) }).catch(() => null)
        if (!active.signal.aborted && config?.run?.phase === 'saved') {
          voiceRef.current.finish()
          setRun(config.run)
          setConnected(true)
          return
        }
      }
      if (!active.signal.aborted) timer = window.setTimeout(refresh, 300)
    }
    void refresh()
    return () => { active.abort(); window.clearTimeout(timer) }
  }, [runningId])

  async function importShift(files: FileList | null) {
    if (!files?.length) return
    const form = new FormData()
    for (const file of files) {
      if (/\.(zip|csv)$/i.test(file.name)
          && (files.length === 1 || /^(feed_snapshots|smart_notifications|orders|zone_distances)\.csv$/i.test(file.name))) {
        form.append('file', file, file.webkitRelativePath || file.name)
      }
    }
    setBusy(true)
    try {
      const result = await fetchLocal<{ sources: Source[] }>('/import', { method: 'POST', body: form })
      if (!result.sources.length) throw new Error('В файлах нет смен для воспроизведения.')
      setSelected(sourceValue(result.sources[0]))
      setConfig(previous => previous && ({ ...previous,
        sources: [...previous.sources.filter(item => item.dataset !== result.sources[0].dataset), ...result.sources] }))
      setProblem('')
    } catch (error) {
      setProblem(error instanceof Error ? error.message : 'Не удалось импортировать смену.')
    } finally { setBusy(false) }
  }

  async function start(restart = false) {
    if (busy || (restart ? !run?.recoverable : !canStart || !source)) return
    setBusy(true)
    try {
      const offset_min = -new Date().getTimezoneOffset()
      const next = restart
        ? await fetchLocal<Run>('/restart', post({ run_id: run!.id }))
        : await fetchLocal<Run>('/start', post({ dataset: source!.dataset, shift: source!.shift, offset_min }))
      setProblem('')
      setRun(next)
    } catch (error) {
      setProblem(error instanceof Error ? error.message : 'Не удалось начать прогон.')
    } finally { setBusy(false) }
  }

  const voiceStatus = !connected ? 'Нет связи' : voice.playing ? 'Отвечает'
    : voice.status === 'capturing' ? 'Слушает вас' : voice.status === 'transcribing' ? 'Разбирает команду'
    : voice.status === 'listening' ? 'Слушает' : 'Микрофон выключен'
  const stage = runningId ? 'Смена идёт' : run?.phase === 'finished' ? 'Смена завершена' : 'Подготовка'
  const filters = run?.conditions
  const orders = run?.feed ?? []
  const notices = run?.notifications ?? []
  const zone = run?.zone
  const zones = [...new Set(orders.flatMap(order => [order.origin, order.destination]).filter(Boolean))].filter(item => item !== zone)

  return <main className="semifinal" data-stage={run?.phase ?? 'setup'}>
    <header className="semi-header">
      <span className="semi-logo"><Icon name="brand" size={22}/></span>
      <span>Drive Copilot</span>
      <span className="semi-header-context">HACK-the-ICE · Drivee</span>
      <span className="semi-stage"><i data-active={Boolean(runningId)}/>{stage}</span>
    </header>

    {runningId ? <>
      <div className="semi-run-head">
        <div><h1>Смена</h1><p>{run?.ts} · 1×</p></div>
        <div className="semi-clock" aria-label="Время смены">{elapsed(run?.seconds ?? 0)}<small> / 10:00</small></div>
      </div>
      <progress className="semi-progress" aria-label="Прогресс смены" value={run?.seconds ?? 0} max={600}/>
      <div className="semi-run-grid">
        <section className="semi-region" aria-labelledby="zone-title">
          <div className="semi-panel-title"><Icon name="pin"/><h2 id="zone-title">Схема зон</h2></div>
          <div className="semi-zone-grid">
            <div className="semi-location"><Icon name="navigation" size={26}/><div>Зона водителя<strong>{zone ?? 'Нет данных'}</strong></div></div>
            {zones.length > 0 && <div className="semi-zones" aria-label="Зоны в текущей ленте">{zones.slice(0, 9).map(item =>
              <span key={item}><Icon name="pin" size={14}/>{item}</span>)}</div>}
          </div>
          <div className="semi-voice" data-speaking={voice.playing} role="status">
            <span className="semi-voice-icon"><Icon name={voice.playing ? 'wave' : 'mic'} size={23}/></span>
            <div><h2>Копилот</h2><strong id="semi-voice-status">{voiceStatus}</strong></div>
          </div>
          <div className="semi-phrases">
            {voice.heard && <p><span>Вы</span>{voice.heard}</p>}
            {voice.said && <p><span>Копилот</span>{voice.said}</p>}
            {(voice.problem || problem) && <p className="semi-error" role="status">{voice.problem || problem}</p>}
            {voice.status === 'idle' && connected && <button className="semi-button" onClick={voice.enableMic}><Icon name="mic"/> Подключить микрофон</button>}
          </div>
        </section>
        <section className="semi-feed" aria-labelledby="feed-title">
          <div className="semi-panel-title"><Icon name="list"/><h2 id="feed-title">Лента заказов</h2><span>{orders.length}</span></div>
          {filters && (filters.min_fare > 0 || filters.max_pickup_km != null || filters.excluded_zone) && <div className="semi-filters">
            {filters.min_fare > 0 && <span>От {money(filters.min_fare)}</span>}
            {filters.max_pickup_km != null && <span>Подача до {decimal.format(filters.max_pickup_km)} км</span>}
            {filters.excluded_zone && <span>Без зоны {filters.excluded_zone}</span>}
          </div>}
          {notices.length > 0 && <div className="semi-notices"><Icon name="bell"/><strong>Уведомления</strong>
            {notices.map(notice => <div key={notice.id}>{notice.id}{notice.fare != null && ' · ' + money(notice.fare)}</div>)}</div>}
          <div className="semi-orders">
            {orders.length ? orders.map(order => <OrderRow key={order.id} order={order} decision={run?.decisions?.[order.id]}/>)
              : <p className="semi-empty">В ленте пока нет заказов</p>}
          </div>
        </section>
      </div>
      {!connected && <a className="semi-button" href={SEMIFINAL + '/run/' + runningId + '/log.csv'} download>Скачать записанную часть</a>}
    </> : <div className="semi-setup">
      <div className="semi-setup-intro"><h1>{run?.phase === 'finished' ? 'Смена завершена' : 'Подготовка к смене'}</h1>
        <p>10 минут в реальном времени. После старта говорите в микрофон.</p></div>
      {run && <section className="semi-card semi-recovery">
        <div><h2>{run.phase === 'finished' ? 'Журнал готов' : 'Журнал записанной части'}</h2>
          <p>Сказанные реплики этой смены</p></div>
        <a className="semi-button semi-primary" href={SEMIFINAL + '/run/' + run.id + '/log.csv'} download><Icon name="download"/> Скачать log.csv</a>
        {run.recoverable && !canStart && <p>Проверьте микрофон и звук перед перезапуском.</p>}
        {run.recoverable && canStart && <button className="semi-button" disabled={busy} onClick={() => void start(true)}><Icon name="restart"/> Перезапустить один раз</button>}
      </section>}
      <div className="semi-setup-grid">
        <section className="semi-card">
          <div className="semi-panel-title"><Icon name="list"/><h2>Источник смены</h2></div>
          <label className="semi-label">Запись
            <select value={selected} onChange={event => setSelected(event.target.value)} disabled={busy || !config}>
              {(!config || !config.sources.length) && <option value="">Нет записей</option>}
              {config?.sources.map(item => <option key={sourceValue(item)} value={sourceValue(item)}>
                {item.training ? 'Тренировочная' : 'Импортированная'} · {item.shift} · {item.start.slice(0, 10)}
              </option>)}
            </select>
          </label>
          <div className="semi-import">
            <label className="semi-button" aria-disabled={busy}><Icon name="upload"/> ZIP или CSV
              <input type="file" accept=".csv,.zip" multiple disabled={busy} aria-label="Импорт ZIP или CSV"
                onChange={event => { void importShift(event.target.files); event.target.value = '' }}/>
            </label>
            <label className="semi-button" aria-disabled={busy}>Папка
              <input type="file" multiple ref={node => { folder.current = node; node?.setAttribute('webkitdirectory', '') }}
                disabled={busy} aria-label="Импорт папки" onChange={event => { void importShift(event.target.files); event.target.value = '' }}/>
            </label>
          </div>
        </section>
        <section className="semi-card">
          <div className="semi-panel-title"><Icon name="wave"/><h2>Голос</h2></div>
          {devices.some(item => item.kind === 'audioinput') && <label className="semi-label">Вход
            <select value={device} onChange={event => { voice.finish(); setDevice(event.target.value) }}>
              <option value="">Системный микрофон</option>
              {devices.filter(item => item.kind === 'audioinput')
                .map(item => <option key={item.deviceId} value={item.deviceId}>{item.label}</option>)}
            </select>
          </label>}
          {'setSinkId' in HTMLMediaElement.prototype && devices.some(item => item.kind === 'audiooutput') && <label className="semi-label">Выход
            <select value={outputDevice} onChange={event => { voice.resetSound(); setOutputDevice(event.target.value) }}>
              <option value="">Системные динамики</option>
              {devices.filter(item => item.kind === 'audiooutput')
                .map(item => <option key={item.deviceId} value={item.deviceId}>{item.label}</option>)}
            </select>
          </label>}
          {config && <p className="semi-engines">{sttName[provider] ?? 'Распознавание недоступно'} · {
            ttsName[config.voice.tts[0]] ?? 'Озвучивание недоступно'}</p>}
          <div className="semi-voice-buttons">
            <button type="button" className="semi-button" onClick={voice.enableMic} disabled={!provider}><Icon name={voice.micReady ? 'check' : 'mic'}/> Микрофон</button>
            <button type="button" className="semi-button" onClick={voice.checkSound} disabled={!config?.voice.tts.length || voice.playing}><Icon name={voice.soundReady ? 'check' : 'speaker'}/> Звук</button>
          </div>
          <p className="semi-check" aria-live="polite">{voice.status === 'idle' ? 'Подключите микрофон и проверьте звук.'
            : voice.micReady ? 'Микрофон распознал: ' + voice.heard : 'Скажите «проверка микрофона».'}</p>
        </section>
      </div>
      {(problem || voice.problem) && <p className="semi-error" role="status">{problem || voice.problem}</p>}
      <div className="semi-start">
        <button className="semi-button semi-primary" onClick={() => void start()} disabled={!canStart || busy || Boolean(run?.phase === 'saved' && run.seconds < 600)}>
          <Icon name="play"/> Начать смену
        </button>
        {!connected && <button className="semi-button" onClick={() => void load()}>Повторить подключение</button>}
      </div>
    </div>}
  </main>
}

function OrderRow({ order, decision }: { order: Offer; decision?: { action: string; bid: number | null } }) {
  const metrics = [
    order.pickup_m != null ? 'Подача ' + distance(order.pickup_m) : '',
    order.trip_m != null ? distance(order.trip_m) : '',
    order.trip_s != null ? Math.max(1, Math.round(order.trip_s / 60)) + ' мин' : '',
  ].filter(Boolean)
  return <article className="semi-order" data-order={order.id} data-decision={decision?.action}>
    <div><span className="semi-order-id">Заказ {order.id}</span>
      <strong>{[order.origin, order.destination].filter(Boolean).join(' → ') || 'Зоны не указаны'}</strong>
      {metrics.length > 0 && <small>{metrics.join(' · ')}</small>}</div>
    <div className="semi-order-fare">
      {order.fare != null ? <strong>{money(order.fare)}</strong> : <small>Цена неизвестна</small>}
      {decision && <small>{decision.action === 'accept' ? 'Принят' : decision.action === 'skip' ? 'Пропущен'
        : decision.bid != null ? 'Ставка ' + money(decision.bid) : 'Ставка сохранена'}</small>}
    </div>
  </article>
}
