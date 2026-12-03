import { useLocale } from './locale'
import { useEffect, useRef, useState } from 'react'
import type { Order, SceneOffer, SceneState, State } from './api'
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

export function DemoOfferList({ scene, accept, busy, selected }: {
  scene: SceneState; accept: (id: string) => void; busy: boolean; selected?: string;
}) {
  const { t } = useLocale()
  const selectedOffer = useRef<HTMLElement>(null)
  useEffect(() => { selectedOffer.current?.scrollIntoView({ block: 'nearest' }) }, [selected])
  return <section className="demo-offers" aria-label={t("Заказы рядом")}>
    <header><h2>{scene.paused ? t("Симуляция на паузе") : scene.running ? t("Заказы рядом") : t("Симуляция завершена")}</h2></header>
    {!scene.offers.length && <p className="demo-muted" role="status">{scene.paused ? t("Продолжите симуляцию, чтобы получать заказы.")
      : scene.running ? t("Ждём следующий заказ…") : t("Начните новую симуляцию.")}</p>}
    {scene.last_trip && !scene.trip && <div className="demo-trip-strip" role="status"><Icon name="check"/><span>{t("Поездка завершена")}</span><strong>{money(scene.last_trip.order.price)}</strong></div>}
    {scene.offers.map(order => <article className="driver-ticket" key={order.order_id}
      ref={selected === order.order_id ? selectedOffer : undefined} aria-current={selected === order.order_id ? 'true' : undefined}>
      <div className="ticket-price"><strong>{money(order.price)}</strong><span>{t("Оценка")} {money(order.profit_hour)}{t("/ч")}</span></div>
      <div className="driver-route"><span><small>{t("Подача")}</small>{order.pickup}</span><span><small>{t("Назначение")}</small>{order.destination}</span></div>
      <div className="demo-offer-meta"><span>{order.pickup_m < 1000 ? order.pickup_m + (" " + t("м")) : km(order.pickup_m)} {t("до подачи")}</span><span>{duration(order.route_s)} {t("в пути")}</span></div>
      <button className="driver-cta" disabled={busy || !scene.running || !!scene.trip} onClick={() => accept(order.order_id)}>{t("Принять")}</button>
    </article>)}
  </section>
}

export function DemoRide({ state, scene, voice, chat, resume, returnToOrders }: {
  state: State; scene: SceneState; voice: () => void; chat: () => void;
  resume: { disabled: boolean; run: () => void }; returnToOrders: () => void;
}) {
  const { t } = useLocale()
  const [expanded, setExpanded] = useState(false)
  useEffect(() => {
    if (!expanded) return
    const collapse = (event: KeyboardEvent) => { if (event.key === 'Escape') setExpanded(false) }
    window.addEventListener('keydown', collapse)
    return () => window.removeEventListener('keydown', collapse)
  }, [expanded])
  const trip = scene.trip ?? scene.last_trip
  if (!trip) return <div className="demo-no-ride"><p>{scene.stopped ? t("Симуляция завершена.") : t("Поездка пока не началась.")}</p><button className="driver-cta" onClick={returnToOrders}>{t("К заказам")}</button></div>
  const remaining = scene.trip?.remaining_s ?? 0
  const total = trip.ends_at_s - trip.started_at_s
  return <section className={'demo-ride' + (expanded ? ' demo-map-expanded' : '')}>
    <div className="demo-ride-map"><DriverMap state={state} order={demoMapOrder(trip.order)} tripProgress={1 - remaining / total} tripExpanded={expanded}/>
      <button className="demo-map-resize" aria-expanded={expanded} onClick={() => setExpanded(current => !current)}>
        <Icon name={expanded ? 'collapse' : 'expand'} size={17}/>{expanded ? t("Свернуть карту") : t("Развернуть карту")}
      </button>
    </div>
    <section className="demo-ride-sheet">
      <div className="copilot-handle" aria-hidden="true"/>
      <div className="demo-ride-countdown">
        <div><strong>{scene.paused ? t("Поездка на паузе") : scene.trip ? t("В пути") : t("Поездка завершена")}</strong><small>{scene.trip ? t("До завершения поездки") : t("Выручка за поездку")}</small></div>
        <b>{scene.trip ? demoTime(remaining) : money(trip.order.price)}</b>
        <progress value={total - remaining} max={total} aria-label={t("Ход поездки")}/>
      </div>
      <div className="demo-ride-stop"><Icon name="pin"/><div><strong>{trip.order.destination}</strong><small>{t("Точка назначения ·")} {km(trip.order.distance_m)}</small></div></div>
      {scene.trip ? <div className="demo-ride-actions">
        {scene.paused
          ? <button className="driver-cta" disabled={resume.disabled} onClick={resume.run}><Icon name="play" size={18}/>{t("Продолжить")}</button>
          : <button className="driver-cta" onClick={voice}><Icon name="wave" size={18}/>{t("Голос")}</button>}
        <button onClick={chat}><Icon name="chat" size={18}/>{t("Чат")}</button>
      </div>
        : <button className="driver-cta" onClick={returnToOrders}>{t("К заказам")}</button>}
    </section>
  </section>
}

export function DemoChat({ scene }: { scene: SceneState | null }) {
  const { t } = useLocale()
  return <>
    {scene?.trip && <div className="demo-trip-strip"><Icon name="car"/><span><strong>{scene.paused ? t("Поездка на паузе") : t("В пути")}</strong><small>{scene.trip.order.pickup} → {scene.trip.order.destination}</small></span><b>{demoTime(scene.trip.remaining_s)}</b></div>}
    <div className="demo-chat-thread" aria-live="polite">
      {scene?.chat.map((item, index) => <div key={index} data-driver={item.speaker === 'driver'}><span>{item.speaker === 'driver' ? t("Вы") : t("Копилот")}</span><p>{item.text}</p></div>)}
    </div>
  </>
}
