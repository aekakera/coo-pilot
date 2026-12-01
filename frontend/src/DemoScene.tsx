import { useCallback, useEffect, useState } from 'react'
import { api, post } from './api'
import type { Order, SceneConfig, SceneEditorState, SceneEvent, SceneOffer, SceneState, State } from './api'
import { DriverMap } from './DriverMap'
import { Icon } from './Icon'
import { duration, km, money } from './Panels'
import './demo-scene.css'

export function appIsInstalled() {
  return window.matchMedia('(display-mode: standalone)').matches ||
    (navigator as Navigator & { standalone?: boolean }).standalone === true
}

export function demoTime(seconds: number) {
  return Math.floor(seconds / 60) + ':' + String(seconds % 60).padStart(2, '0')
}

export const demoMapOrder = (order: SceneOffer): Order => ({
  ...order, from_zone: order.pickup, to_zone: order.destination, trip_distance_m: order.distance_m,
  trip_duration_s: order.route_s, recommended_price: null, score: 0, eligible: true, reasons: [],
  bid: null, bid_probability: null, net_hour: order.profit_hour, net_km: null, estimated_cost: order.price - order.profit,
  source: 'demo', expires_at: null,
})

export function DemoOfferList({ scene, accept, busy }: { scene: SceneState; accept: (id: string) => void; busy: boolean }) {
  return <section className="demo-offers" aria-label="Доступные демозаказы">
    <header><h2>{scene.running ? 'Заказы рядом' : 'Симуляция завершена'}</h2><span className="demo-tag">DEMO</span></header>
    {!scene.offers.length && <p className="demo-muted" role="status">{scene.running ? 'Ждём следующий заказ…' : 'Начните новую симуляцию.'}</p>}
    {scene.last_trip && !scene.trip && <div className="demo-trip-strip" role="status"><Icon name="check"/><span>Поездка завершена</span><strong>{money(scene.last_trip.order.price)}</strong></div>}
    {scene.offers.map(order => <article className="driver-ticket" key={order.order_id}>
      <div className="ticket-price"><strong>{money(order.price)}</strong><span>Оценка {money(order.profit_hour)}/ч</span></div>
      <div className="driver-route"><span>{order.pickup}</span><span>{order.destination}</span></div>
      <div className="demo-offer-meta"><span>{order.pickup_m < 1000 ? order.pickup_m + ' м' : km(order.pickup_m)} до подачи</span><span>{duration(order.route_s)} в пути</span></div>
      <button className="driver-cta" disabled={busy || !!scene.trip} onClick={() => accept(order.order_id)}>Принять</button>
    </article>)}
  </section>
}

export function DemoRide({ state, scene, voice, chat, returnToOrders }: {
  state: State; scene: SceneState; voice?: () => void; chat?: () => void; returnToOrders: () => void;
}) {
  const [expanded, setExpanded] = useState(false)
  useEffect(() => {
    if (!expanded) return
    const collapse = (event: KeyboardEvent) => { if (event.key === 'Escape') setExpanded(false) }
    window.addEventListener('keydown', collapse)
    return () => window.removeEventListener('keydown', collapse)
  }, [expanded])
  const trip = scene.trip ?? scene.last_trip
  if (!trip) return <div className="demo-no-ride"><p>Поездка пока не началась.</p><button className="driver-cta" onClick={returnToOrders}>К заказам</button></div>
  const remaining = scene.trip?.remaining_s ?? 0
  const total = trip.ends_at_s - trip.started_at_s
  return <section className={'demo-ride' + (expanded ? ' demo-map-expanded' : '')}>
    <div className="demo-ride-map"><DriverMap state={state} order={demoMapOrder(trip.order)} tripProgress={1 - remaining / total} tripExpanded={expanded}/>
      <button className="demo-map-resize" aria-expanded={expanded} onClick={() => setExpanded(current => !current)}>
        <Icon name={expanded ? 'collapse' : 'expand'} size={17}/>{expanded ? 'Свернуть карту' : 'Развернуть карту'}
      </button>
    </div>
    <section className="demo-ride-sheet">
      <div className="copilot-handle" aria-hidden="true"/>
      <div className="demo-ride-countdown">
        <div><strong>{scene.trip ? 'В пути' : 'Поездка завершена'}</strong><small>{scene.trip ? 'До завершения поездки' : 'Выручка за поездку'}</small></div>
        <b>{scene.trip ? demoTime(remaining) : money(trip.order.price)}</b>
        <progress value={total - remaining} max={total} aria-label="Ход поездки"/>
      </div>
      <div className="demo-ride-stop"><Icon name="pin"/><div><strong>{trip.order.destination}</strong><small>Точка назначения · {km(trip.order.distance_m)}</small></div></div>
      {scene.trip && voice && chat ? <div className="demo-ride-actions"><button className="driver-cta" onClick={voice}><Icon name="wave" size={18}/>Голос</button><button onClick={chat}><Icon name="chat" size={18}/>Чат</button></div>
        : <button className="driver-cta" onClick={returnToOrders}>К заказам</button>}
    </section>
  </section>
}

export function DemoChat({ scene }: { scene: SceneState | null }) {
  return <>
    {scene?.trip && <div className="demo-trip-strip"><Icon name="car"/><span><strong>Демо-поездка</strong><small>{scene.trip.order.pickup} → {scene.trip.order.destination}</small></span><b>{demoTime(scene.trip.remaining_s)}</b></div>}
    {!scene?.chat.length && <div className="assistant-intro"><span className="assistant-symbol"><Icon name="wave" size={28}/></span><h2>Чем помочь?</h2></div>}
    <div className="demo-chat-thread" aria-live="polite">
      {scene?.chat.map((item, index) => <div key={index} data-driver={item.speaker === 'driver'}><span>{item.speaker === 'driver' ? 'Вы' : 'Копилот'}</span><p>{item.text}</p></div>)}
    </div>
  </>
}

const parameters = [
  ['arrival_min_s', 'Появление от, с', 1, 120], ['arrival_max_s', 'Появление до, с', 1, 120],
  ['trip_s', 'Поездка, с', 1, 600], ['offer_ttl_s', 'Заказ доступен, с', 5, 600],
  ['duration_s', 'Длительность сцены, с', 60, 3600], ['max_offers', 'Заказов в ленте', 1, 12],
] as const
const eventValues = [
  ['price', 'Стоимость, ₽', 1, 100000], ['pickup_m', 'До подачи, м', 0, 100000],
  ['distance_m', 'Длина маршрута, м', 1, 500000], ['route_s', 'Время маршрута, с', 60, 18000],
] as const
const coordinates = [
  ['pickup_lat', 'Широта подачи', 90], ['pickup_lon', 'Долгота подачи', 180],
  ['destination_lat', 'Широта назначения', 90], ['destination_lon', 'Долгота назначения', 180],
] as const

function NumericField({ label, value, min, max, step = 1, update }: {
  label: string; value: number | null; min: number; max: number; step?: number | 'any'; update: (value: number | null) => void;
}) {
  return <label>{label}<input type="number" min={min} max={max} step={step} value={value === null || !Number.isFinite(value) ? '' : value}
    onChange={event => update(event.target.value === '' ? null : event.target.valueAsNumber)}/></label>
}

function validNumber(value: number, min: number, max: number) {
  return Number.isInteger(value) && value >= min && value <= max
}

function validScene(draft: SceneConfig) {
  return parameters.every(([key, , min, max]) => validNumber(draft[key], min, max)) &&
    draft.arrival_min_s <= draft.arrival_max_s && draft.orders.every(event => event.pickup.trim() && event.destination.trim() &&
      eventValues.every(([key, , min, max]) => validNumber(event[key], min, max)) &&
      (event.at_s === null || validNumber(event.at_s, 0, draft.duration_s - 1)) &&
      coordinates.every(([key, , limit]) => event[key] === null || Number.isFinite(event[key]) && Math.abs(event[key]!) <= limit) &&
      (event.pickup_lat === null) === (event.pickup_lon === null) &&
      (event.destination_lat === null) === (event.destination_lon === null))
}

export function DemoSceneEditor({ scene, updateScene }: { scene: SceneState | null; updateScene: (value: SceneState) => void }) {
  const [saved, setSaved] = useState<SceneEditorState | null>(null)
  const [draft, setDraft] = useState<SceneConfig | null>(null)
  const [saving, setSaving] = useState(false)
  const [pending, setPending] = useState(false)
  const [error, setError] = useState('')
  const [status, setStatus] = useState('')
  const [expanded, setExpanded] = useState<number | null>(null)
  const load = useCallback(async () => {
    setError('')
    try {
      const current = await api<SceneEditorState>('scene/editor')
      setSaved(current)
      setDraft(current.config)
      updateScene(current.scene)
    } catch (problem) { setError(String(problem instanceof Error ? problem.message : problem)) }
  }, [updateScene])
  useEffect(() => { void load() }, [load])
  const dirty = saved?.config !== draft
  const valid = draft && validScene(draft)
  useEffect(() => {
    if (!saved || !draft || !dirty || !valid || saving || error) return
    const timer = window.setTimeout(async () => {
      setSaving(true)
      try {
        const next = await post<SceneEditorState>('scene/editor', { revision: saved.revision, config: draft })
        setSaved(next)
        setDraft(current => current === draft ? next.config : current)
        updateScene(next.scene)
        setStatus('')
      } catch (problem) { setError(String(problem instanceof Error ? problem.message : problem)) }
      finally { setSaving(false) }
    }, 350)
    return () => window.clearTimeout(timer)
  }, [saved, draft, dirty, valid, saving, error, updateScene])
  const change = (mutate: (value: SceneConfig) => SceneConfig) => {
    setStatus('')
    setDraft(current => current ? mutate(current) : current)
  }
  const changeEvent = (id: number, fields: Partial<SceneEvent>) => change(value => ({
    ...value, orders: value.orders.map(event => event.id === id ? { ...event, ...fields } : event),
  }))
  const newEvent = (template?: SceneEvent) => {
    if (!saved || !draft || draft.orders.length >= 24) return
    const id = Math.max(0, ...draft.orders.map(order => order.id), ...saved.baseline.orders.map(order => order.id)) + 1
    const source = template ?? saved.baseline.orders[0]
    change(value => ({ ...value, orders: [...value.orders, { ...source, id, at_s: null }] }))
    setExpanded(id)
  }
  const trigger = async (id: number) => {
    setPending(true)
    try {
      const result = await post<SceneEditorState>('scene/editor/trigger', { event_id: id })
      updateScene(result.scene)
      setStatus('Заказ добавлен в ленту.')
    } catch (problem) { setStatus(String(problem instanceof Error ? problem.message : problem)) }
    finally { setPending(false) }
  }
  const resetRun = async (start: boolean) => {
    setPending(true)
    try {
      updateScene(await post<SceneState>('scene/editor/reset', { start }))
      setStatus(start ? 'Новый прогон начался.' : 'Прогон сброшен.')
    } catch (problem) { setStatus(String(problem instanceof Error ? problem.message : problem)) }
    finally { setPending(false) }
  }
  const copy = async () => {
    if (!saved?.prompt) return
    try { await navigator.clipboard.writeText(saved.prompt); setStatus('Промпт скопирован.') }
    catch {
      const field = document.querySelector<HTMLTextAreaElement>('.studio-events textarea')
      if (field && field.parentElement instanceof HTMLDetailsElement) {
        field.parentElement.open = true
        field.focus()
        field.select()
        if (document.execCommand('copy')) { setStatus('Промпт скопирован.'); return }
      }
      setStatus('Скопируйте выделенный промпт.')
    }
  }
  if (!draft || !saved) return <div className="studio-loading" role="status">{error || 'Открываем редактор сцены…'}{error && <button onClick={load}>Повторить</button>}</div>
  const selection = draft.orders.find(order => order.id === expanded) ?? draft.orders[0]
  return <div className="scene-studio">
    <header className="studio-top"><div><span>Drive Copilot</span><h1>Редактор демосцены</h1></div><a href="/app">Открыть демосцену</a></header>
    <main className="studio-layout">
      <aside className="studio-tools studio-settings" aria-label="Параметры сцены">
        <section><h2>Параметры</h2><div className="studio-fields">{parameters.map(([key, label, min, max]) =>
          <NumericField key={key} label={label} min={min} max={max} value={draft[key]} update={v => change(value => ({ ...value, [key]: v ?? NaN }))}/>)}</div>
          <label className="studio-switch"><input type="checkbox" checked={draft.automatic_replies} onChange={e => change(value => ({ ...value, automatic_replies: e.target.checked }))}/>Автоматические реплики</label>
          {selection && <div className="studio-inline-preview"><span>Предпросмотр события</span><strong>{money(selection.price || 0)}</strong><p>{selection.pickup} → {selection.destination}</p></div>}
        </section>
        <section><h2>Прогон</h2><div className="studio-event-actions">
          <button onClick={() => void resetRun(true)} disabled={dirty || pending || !!error}>Начать заново</button>
          <button onClick={() => void resetRun(false)} disabled={pending || !scene?.running && !scene?.trip}>Сбросить прогон</button>
        </div></section>
        <section><h2>Правки</h2>
          <p role="status">{error || (!valid ? 'Проверьте значения полей.' : saving || dirty ? 'Применяем значения…' : 'Актуальные значения сохранены.')}</p>
          {error && <button onClick={load}>Загрузить сохранённое</button>}
          <button onClick={() => change(() => saved.baseline)} disabled={saving}>Вернуть исходную сцену</button>
          <a className="studio-java" href="/api/scene/android-source">Скачать Java-код Android <Icon name="download" size={16}/></a>
        </section>
      </aside>
      <div className="studio-preview">
        <iframe className="studio-phone" src="/app?preview=1" title="Телефон · живая демосцена" allow="microphone; geolocation"/>
      </div>
      <aside className="studio-tools studio-events" aria-label="События и экспорт">
        <section><div className="studio-heading"><h2>События заказов</h2><button aria-label="Добавить событие" disabled={draft.orders.length >= 24} onClick={() => newEvent()}>Добавить</button></div>
          {draft.orders.map(event => <details key={event.id} open={expanded === event.id} onToggle={e => {
            if (e.currentTarget.open) setExpanded(event.id)
            else setExpanded(id => id === event.id ? null : id)
          }}><summary>{event.pickup || 'Подача'} → {event.destination || 'Назначение'}</summary>
            <div className="studio-fields">
              <label>Подача<input value={event.pickup} maxLength={60} onChange={e => changeEvent(event.id, { pickup: e.target.value })}/></label>
              <label>Назначение<input value={event.destination} maxLength={60} onChange={e => changeEvent(event.id, { destination: e.target.value })}/></label>
              {eventValues.map(([key, label, min, max]) => <NumericField key={key} label={label} value={event[key]} min={min} max={max} update={v => changeEvent(event.id, { [key]: v ?? NaN })}/>)}
              <label>Появление<select value={event.at_s === null ? 'random' : 'fixed'} onChange={e => changeEvent(event.id, { at_s: e.target.value === 'fixed' ? 0 : null })}><option value="random">Случайное</option><option value="fixed">По времени</option></select></label>
              {event.at_s !== null && <NumericField label="Секунда появления" value={event.at_s} min={0} max={draft.duration_s - 1} update={v => changeEvent(event.id, { at_s: v ?? NaN })}/>}
              {coordinates.map(([key, label, limit]) => <NumericField key={key} label={label} value={event[key]} min={-limit} max={limit} step="any" update={v => changeEvent(event.id, { [key]: v })}/>)}
            </div>
            <div className="studio-event-actions">
              <button onClick={() => void trigger(event.id)} disabled={!scene?.running || pending || dirty || !!error}>Запустить сейчас</button>
              <button onClick={() => newEvent(event)} disabled={draft.orders.length >= 24}>Дублировать</button>
              <button onClick={() => change(value => ({ ...value, orders: value.orders.filter(item => item.id !== event.id) }))}>Удалить</button>
            </div>
          </details>)}
        </section>
        <section><h2>Промпт для GPT</h2><button className="studio-primary" onClick={() => void copy()} disabled={dirty || !saved.prompt || !!error}>Скопировать промпт</button>
          {saved.prompt && <details><summary>Посмотреть промпт</summary><textarea value={saved.prompt} readOnly aria-label="Промпт с правками"/></details>}
          <p role="status">{status || 'В промпт входят только правки к исходной сцене.'}</p>
        </section>
      </aside>
    </main>
  </div>
}
