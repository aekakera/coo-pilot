import { useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import type { Order, State } from './api'
import { Icon } from './Icon'
import type { IconName } from './Icon'
import { duration, Empty, History, km, money, number, time, zoneName } from './Panels'
import { DriverMap } from './DriverMap'
import { InstallOptions } from './Appearance'
import { AnalyticsPanel, ChatThread, driverPrompts, OrderEconomics, ShiftBrief, ZoneCue } from './Cockpit'
import './driver.css'

type Screen = 'orders' | 'assistant' | 'history' | 'settings' | 'offer' | 'bid' | 'notifications' | 'map' | 'filters' | 'voice' | 'simulation'
const titles: Record<Screen, string> = {
  orders: 'Смена', assistant: 'Drivee AI', history: 'Аналитика', settings: 'Настройки',
  offer: 'Детали заказа', bid: 'Ставка', notifications: 'Смарт-уведомления', map: 'Карта спроса',
  filters: 'Параметры заказов', voice: 'Настройки помощника', simulation: 'Симулятор',
}
const tabs = [
  ['orders', 'Смена', 'wheel'], ['assistant', 'Помощник', 'mic'], ['history', 'Аналитика', 'chart'], ['settings', 'Ещё', 'menu'],
] as const

function Route({ order }: { order: Order }) {
  return <div className="driver-route"><span>{zoneName(order.from_zone)}</span><span>{zoneName(order.to_zone)}</span></div>
}

function Metrics({ order }: { order: Order }) {
  return <div className="driver-metrics">{([
    ['wheel', order.pickup_m != null && order.pickup_m < 1000 ? number(order.pickup_m) + ' м' : km(order.pickup_m), 'до подачи'],
    ['clock', duration(order.trip_duration_s), 'в пути'], ['pin', km(order.trip_distance_m), 'маршрут'],
  ] as const).map(([icon, value, unit]) => <div key={unit} title={value + ' ' + unit}><Icon name={icon} size={18}/><strong>{value}</strong><small>{unit}</small></div>)}</div>
}

function OrderTicket({ order, expanded, busy, recommended, onOpen, onAccept }: {
  order: Order; expanded?: boolean; busy: boolean; recommended: boolean; onOpen: () => void; onAccept: () => void;
}) {
  return <article className="driver-ticket" data-detailed={!!expanded}>
    <div className="ticket-price"><strong>{money(order.price)}</strong><span className={recommended ? 'ticket-recommended' : ''}>{recommended ? 'Рекомендуем' : '№ ' + order.order_id}</span></div>
    <Route order={order}/>
    <Metrics order={order}/>
    <OrderEconomics order={order} detailed={expanded}/>
    {!expanded && <>
      {!order.eligible && order.reasons[0] && <p className="pickup-line">{order.reasons[0]}</p>}
      <div className="ticket-actions"><button disabled={busy || !!order.decision} onClick={onAccept}>{order.decision === 'bid' ? 'Ставка записана' : order.decision === 'skip' ? 'Пропущен' : 'Принять'}</button><button onClick={onOpen} aria-label={'Детали заказа ' + order.order_id}><Icon name="forward"/></button></div></>}
  </article>
}

function SettingRow({ icon, label, value, onClick }: { icon: IconName; label: string; value?: string; onClick?: () => void }) {
  const content = <><Icon name={icon} size={19}/><span>{label}</span><small>{value}</small>{onClick && <Icon name="forward" size={16}/>}</>
  return onClick ? <button className="driver-setting" onClick={onClick}>{content}</button> : <div className="driver-setting">{content}</div>
}

function BidEditor({ order, busy, send }: { order: Order; busy: boolean; send: (value: number) => void }) {
  const suggested = Math.max(1, Math.round(order.bid ?? order.price))
  const [amount, setAmount] = useState(String(suggested))
  const value = Number(amount)
  const valid = Number.isInteger(value) && value >= 1 && value <= 100000
  const lo = Math.max(1, Math.floor(Math.min(suggested, order.price) * .7 / 10) * 10)
  const hi = Math.max(lo + 1, suggested, Math.ceil(order.price * 1.3 / 10) * 10)
  return <div className="bid-view"><div className="bid-passenger">Цена для пассажира<strong>{money(order.price)}</strong></div>
    {order.bid != null && <button className="bid-advice" onClick={() => setAmount(String(suggested))}><Icon name="circle"/><span>Рекомендуемая ставка</span><strong>{money(suggested)}</strong></button>}
    <section className="bid-slider"><h2>Ваша ставка</h2><div><button aria-label="Уменьшить ставку" onClick={() => setAmount(String(Math.max(1, (value || 1) - 10)))}>−</button><label><input aria-label="Сумма ставки" inputMode="numeric" type="number" min="1" max="100000" value={amount} onChange={e => setAmount(e.target.value)}/> ₽</label><button aria-label="Увеличить ставку" onClick={() => setAmount(String(Math.min(100000,(value || 0) + 10)))}>+</button></div>
      <input type="range" aria-label="Выбрать ставку" min={lo} max={hi} value={Math.min(hi, Math.max(lo,value))} onChange={e => setAmount(e.target.value)}/><footer><span>{money(lo)}</span><span>{money(hi)}</span></footer></section>
    <section className="bid-details"><h2>Детали заказа</h2><Route order={order}/><Metrics order={order}/></section>
    <button className="driver-cta" disabled={busy || !!order.decision || !valid} onClick={() => send(value)}>{order.decision ? 'Заказ обработан' : 'Сделать ставку' + (valid ? ' ' + money(value) : '')}</button>
  </div>
}

interface Props {
  state: State; busy: boolean; sound: boolean; toggleSound: () => void; togglePlayback: () => void;
  command: (text: string, id?: string) => void; mic: boolean; toggleMic: () => void; voiceLabel: string;
  reply: string; feedback: ReactNode; filters: ReactNode; voice: ReactNode; simulation: ReactNode;
  appearance: ReactNode; showDashboard: boolean;
}

export function DriverApp(p: Props) {
  const { state } = p
  const entry = () => {
    const saved = window.history.state?.driver
    if (saved && Object.prototype.hasOwnProperty.call(titles, saved.screen)) {
      return { screen: saved.screen as Screen, id: String(saved.id || '') }
    }
    return { screen: 'orders' as Screen, id: '' }
  }
  const [{ screen, id }, setEntry] = useState(entry)
  useEffect(() => {
    const restore = () => { setEntry(entry()); window.scrollTo(0, 0) }
    window.addEventListener('popstate', restore)
    return () => window.removeEventListener('popstate', restore)
  }, [])
  const [text, setText] = useState('')
  const go = (next: Screen, orderId = '') => {
    if (screen === next && id === orderId) return
    const driver = { screen: next, id: orderId }
    window.history.pushState({driver}, '')
    setEntry(driver)
    window.scrollTo(0, 0)
  }
  const openOrder = (order: Order, target: 'offer' | 'bid') => go(target, order.order_id)
  const current = [...state.orders, ...state.notifications].find(o => o.order_id === id)
  const best = state.recommendation
  const back = () => window.history.back()
  const homeTab = tabs.some(([key]) => key === screen)
  const conversationEnd = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (screen === 'assistant') conversationEnd.current?.scrollIntoView({ block: 'nearest' })
  }, [screen, state.history.length, p.reply])
  const showTickets = (orders: Order[]) => orders.length ? orders.map(o => <OrderTicket key={o.order_id} order={o} busy={p.busy} recommended={o.order_id === best?.order_id} onOpen={() => openOrder(o,'offer')} onAccept={() => p.command('Бери',o.order_id)}/>) : <Empty icon="list" title="Заказов пока нет"/>
  useEffect(() => {
    if (!p.mic) return
    const exit = () => { if (document.hidden) p.toggleMic() }
    document.addEventListener('visibilitychange', exit)
    return () => document.removeEventListener('visibilitychange', exit)
  }, [p.mic, p.toggleMic])
  return <div className={'driver-app view-' + screen}>
    <header className="driver-header">{!homeTab && <button aria-label="Назад" onClick={back}><Icon name="back"/></button>}<h1>{titles[screen]}</h1>
      {screen === 'orders' && <button aria-label="Смарт-уведомления" onClick={() => go('notifications')}><Icon name="bell"/>{state.notifications.length > 0 && <i/>}</button>}
      {screen === 'assistant' && <button aria-label="Настройки помощника" onClick={() => go('voice')}><Icon name="settings"/></button>}</header>
    <main className="driver-body" key={screen}>{p.feedback}
      {screen === 'orders' && <>
        <ShiftBrief state={state} busy={p.busy} onToggle={p.togglePlayback} onGoal={() => go('filters')}/>
        <div className="feed-map"><DriverMap state={state} order={best} compact/></div>
        <section className="feed-sheet" aria-labelledby="feed-title">
          <ZoneCue state={state} onOpen={() => go('map')}/>
          <div className="driver-caption"><h2 id="feed-title">Заказы <span>{state.orders.length}</span></h2><button onClick={() => go('filters')}><Icon name="settings" size={17}/>Фильтры</button></div>
          <div className="driver-feed">{showTickets(state.orders)}</div>
        </section></>}
      {screen === 'notifications' && (state.notifications.length ? showTickets(state.notifications) : <Empty icon="bell" title="Уведомлений пока нет"/>)}
      {screen === 'map' && <DriverMap state={state}/>}
      {screen === 'assistant' && <div className="driver-assistant">
        {best && <div className="spoken-card assistant-pick"><Icon name="wave" size={22}/><div><h2>Совет по заказу</h2><p>{best.reasons.join(' · ')}</p></div><button className="button secondary" onClick={() => openOrder(best,'offer')}>Заказ</button></div>}
        <ChatThread history={state.history}/>
        {p.reply && !state.history.some(item => item.speaker === 'assistant' && item.text === p.reply) && <div className="driver-answer" role="status">{p.reply}</div>}
        <div ref={conversationEnd}/>
      </div>}
      {(screen === 'bid' || screen === 'offer') && (current ? screen === 'bid' ? <BidEditor key={current.order_id} order={current} busy={p.busy} send={v => p.command('Ставь ' + v,current.order_id)}/> : <><OrderTicket expanded order={current} recommended={best?.order_id === current.order_id} busy={p.busy} onOpen={() => {}} onAccept={() => {}}/><section className="bid-details"><h2>Заказ № {current.order_id}</h2><p>{current.reasons.join(' · ')}</p><DriverMap state={state} order={current} compact/></section><div className="offer-choice"><button className="driver-cta" disabled={p.busy || !!current.decision} onClick={() => p.command('Бери',current.order_id)}>Принять за {money(current.price)}</button><button disabled={p.busy || !!current.decision} onClick={() => openOrder(current,'bid')}>Своя ставка</button></div></> : <Empty icon="clock" title="Заказ уже покинул ленту"/>)}
      {screen === 'history' && <><AnalyticsPanel state={state} ask={() => { go('assistant'); p.command('Разбери смену') }}/>
        <details className="report-details"><summary>Журнал команд</summary><History history={state.history}/><a className="export-log" href="/api/log.csv" download>Скачать журнал <Icon name="download" size={17}/></a></details>
        <SettingRow icon="history" label="Выбрать смену" onClick={() => go('simulation')}/></>}
      {screen === 'settings' && <><div className="driver-profile"><span><Icon name="user" size={29}/></span><div><strong>Водитель {state.shift.driver_id}</strong><small>{state.shift.dataset_name || state.shift.dataset}</small></div></div>
        <h2 className="driver-group">Параметры заказов</h2><SettingRow icon="circle" label="Минимальная цена" value={money(state.profile.min_fare)} onClick={() => go('filters')}/><SettingRow icon="route" label="До места подачи" value={state.profile.max_pickup_km == null ? 'Любая' : number(state.profile.max_pickup_km) + ' км'} onClick={() => go('filters')}/><SettingRow icon="settings" label="Все фильтры" onClick={() => go('filters')}/>
        <h2 className="driver-group">Помощник</h2><button className="driver-setting" role="switch" aria-checked={p.sound} onClick={p.toggleSound}><Icon name="speaker" size={19}/><span>Звуковые подсказки</span><i className="driver-switch"/></button><SettingRow icon="mic" label="Голос и модель" value="Русский" onClick={() => go('voice')}/>
        <h2 className="driver-group">Смена</h2><SettingRow icon="pin" label="Карта спроса" onClick={() => go('map')}/><SettingRow icon="wheel" label="Симулятор" onClick={() => go('simulation')}/><SettingRow icon="chart" label="Цель выручки" value={state.profile.earnings_goal ? money(state.profile.earnings_goal) : 'Не задана'} onClick={() => go('filters')}/>
        <h2 className="driver-group">Приложение</h2><label className="driver-setting"><Icon name="phone" size={19}/><span>Оформление</span>{p.appearance}</label>
        {p.showDashboard && <a className="driver-setting" href="/?view=dashboard"><Icon name="activity" size={19}/><span>Пульт смены</span><Icon name="forward" size={16}/></a>}<InstallOptions/></>}
      {screen === 'filters' && p.filters}{screen === 'voice' && p.voice}{screen === 'simulation' && p.simulation}
      {p.reply && ['orders','bid','offer'].includes(screen) && <div className="driver-answer" role="status">{p.reply}</div>}
    </main>
    {screen === 'assistant' && <div className="assistant-dock">
      <div className="quick-commands" aria-label="Быстрые команды">
        {driverPrompts.map(([label, command]) => <button key={label} disabled={p.busy} onClick={() => p.command(command)}>{label}</button>)}
        {best && <><button disabled={p.busy} onClick={() => p.command('Бери', best.order_id)}>Принять {money(best.price)}</button><button disabled={p.busy} onClick={() => p.command('Пропусти', best.order_id)}>Пропустить</button><button onClick={() => openOrder(best,'bid')}>Своя ставка</button></>}
      </div>
      <form className="assistant-compose" onSubmit={e => { e.preventDefault(); if (text.trim() && !p.busy) { p.command(text); setText('') } }}>
        <button type="button" className="assistant-mic" aria-label={p.mic ? 'Выключить микрофон' : 'Включить микрофон'} aria-pressed={p.mic} title={p.voiceLabel} onClick={p.toggleMic}><Icon name={p.mic ? 'wave' : 'mic'} size={22}/></button>
        <input aria-label="Команда" placeholder="Спросите о смене" value={text} maxLength={240} onChange={e => setText(e.target.value)}/>
        <button aria-label="Отправить команду" disabled={p.busy || !text.trim()}><Icon name="send" size={20}/></button>
      </form>
    </div>}
    <nav className="driver-tabbar" aria-label="Основная навигация">{tabs.map(([key,label,icon]) => <button key={key} aria-current={screen === key ? 'page' : undefined} onClick={() => go(key)}><span><Icon name={icon} size={22}/></span>{label}</button>)}</nav>
  </div>
}
