import { useCallback, useEffect, useRef, useState } from 'react'
import type { CSSProperties, ReactNode, RefObject } from 'react'
import type { AgentScope, AgentScreen, AgentViewEffect } from './agent'
import type { Order, SceneState, State } from './api'
import { Icon } from './Icon'
import type { IconName } from './Icon'
import { duration, Empty, History, km, money, number, time, zoneName } from './Panels'
import { DriverMap } from './DriverMap'
import { InstallOptions } from './Appearance'
import { LanguageSelect, useLocale } from './locale'
import { AnalyticsPanel, ChatThread, OrderEconomics, ShiftBrief, ZoneCue, reportQuestion } from './Cockpit'
import { DemoChat, DemoOfferList, DemoRide, demoMapOrder, demoTime } from './DemoScene'
import './driver.css'

type Screen = 'live' | 'my-orders' | 'profile' | 'orders' | 'assistant' | 'history' | 'settings' | 'records' | 'offer' | 'bid' | 'notifications' | 'map' | 'filters' | 'voice' | 'simulation' | 'demo' | 'ride'
const titles: Record<Screen, string> = {
  live: 'Эфир', 'my-orders': 'Ваши заказы', profile: 'Профиль водителя',
  orders: 'Заказы рядом', assistant: 'Копилот', history: 'Аналитика', settings: 'Настройки', records: 'История и журнал',
  offer: 'Детали заказа', bid: 'Ставка', notifications: 'Смарт-уведомления', map: 'Карта спроса',
  filters: 'Параметры заказов', voice: 'Настройки помощника', simulation: 'Архивная смена', demo: 'Заказы', ride: 'Поездка',
}
const agentScreens: Partial<Record<Screen, AgentScreen>> = {
  'my-orders': 'orders', orders: 'orders', notifications: 'orders', offer: 'orders', bid: 'orders',
  profile: 'profile', settings: 'profile', filters: 'profile', voice: 'profile',
  assistant: 'assistant', history: 'history', records: 'history', demo: 'scene', ride: 'scene',
}
const driverScreens: Partial<Record<AgentScreen, Screen>> = {
  shift: 'live', orders: 'orders', history: 'history', assistant: 'assistant', profile: 'profile', scene: 'demo',
}
const usesScene = (screen: Screen, id: string) => screen === 'ride' || screen === 'demo' || screen === 'assistant' && id === 'scene'
const agentScope = (screen: Screen, id: string) => usesScene(screen, id) || screen === 'voice' && id === 'scene' ? 'scene' : 'replay'
const tabs = [
  ['live', 'Эфир', 'car'], ['orders', 'Заказы', 'list'], ['assistant', 'Копилот', 'wave'], ['profile', 'Профиль', 'user'],
] as const
const profileFields = [
  ['name', 'Имя и фамилия', 'Введите имя'],
  ['phone', 'Телефон', '+7 000 000-00-00'],
  ['city', 'Город', 'Ваш город'],
  ['car', 'Марка и модель', 'Например, Kia Rio'],
  ['plate', 'Госномер', 'А 000 АА 00'],
  ['license', 'Водительское удостоверение', 'Серия и номер'],
] as const

function DriverProfile({ settings }: { settings: () => void }) {
  const { t } = useLocale()
  const [saved, setSaved] = useState(false)
  return <form className="copilot-profile" onChange={() => setSaved(false)} onSubmit={event => {
    event.preventDefault()
    const data = new FormData(event.currentTarget)
    for (const [key] of profileFields) {
      localStorage.setItem('drive-local-profile-' + key, String(data.get(key) ?? '').trim())
    }
    setSaved(true)
  }}>
    <p>{t("Данные для профиля в симуляции.")}</p>
    {profileFields.map(([key, label, placeholder], index) => <div key={key}>
      {(index === 0 || index === 3) && <h2>{index === 0 ? t("Личные данные") : t("Автомобиль")}</h2>}
      <label>{t(label)}<input name={key} placeholder={t(placeholder)} type={key === 'phone' ? 'tel' : 'text'} maxLength={90}
        defaultValue={localStorage.getItem('drive-local-profile-' + key) ?? ''}/></label>
    </div>)}
    <button className="driver-cta">{t("Сохранить")}</button>
    {saved && <span role="status">{t("Профиль сохранён на устройстве.")}</span>}
    <SettingRow icon="settings" label={t("Настройки")} onClick={settings}/>
  </form>
}

function Route({ order }: { order: Order }) {
  const { t } = useLocale()
  return <div className="driver-route">
    <span><small>{t("Подача")}</small>{zoneName(order.from_zone)}</span>
    <span><small>{t("Назначение")}</small>{zoneName(order.to_zone)}</span>
  </div>
}

function pickupDistance(order: Order) {
  return order.pickup_m != null && order.pickup_m < 1000 ? number(order.pickup_m) + ' м' : km(order.pickup_m)
}

function Metrics({ order }: { order: Order }) {
  const { t } = useLocale()
  return <div className="driver-metrics">{([
    ['car', pickupDistance(order), 'до подачи'],
    ['clock', duration(order.trip_duration_s), 'в пути'], ['pin', km(order.trip_distance_m), 'маршрут'],
  ] as const).map(([icon, value, unit]) => <div key={unit} title={value + ' ' + t(unit)}><Icon name={icon} size={18}/><strong>{value}</strong><small>{t(unit)}</small></div>)}</div>
}

function OrderTicket({ order, expanded, busy, recommended, onOpen, onAccept }: {
  order: Order; expanded?: boolean; busy: boolean; recommended: boolean; onOpen: () => void; onAccept: () => void;
}) {
  const { t } = useLocale()
  return <article className="driver-ticket" data-detailed={!!expanded}>
    <div className="ticket-price"><strong>{money(order.price)}</strong><span className={recommended ? 'ticket-recommended' : ''}>{recommended ? t("Рекомендуем") : '№ ' + order.order_id}</span></div>
    <Route order={order}/>
    <Metrics order={order}/>
    <OrderEconomics order={order} detailed={expanded}/>
    {!expanded && <>
      {!order.eligible && order.reasons[0] && <p className="pickup-line">{order.reasons[0]}</p>}
      <div className="ticket-actions"><button disabled={busy || !!order.decision} onClick={onAccept}>{order.decision === 'bid' ? t("Ставка записана") : order.decision === 'skip' ? t("Пропущен") : t("Принять")}</button><button onClick={onOpen} aria-label={(t("Детали заказа") + " ") + order.order_id}><Icon name="forward"/></button></div></>}
  </article>
}

function SettingRow({ icon, label, value, onClick }: { icon: IconName; label: string; value?: string; onClick?: () => void }) {
  const content = <><Icon name={icon} size={19}/><span>{label}</span><small>{value}</small>{onClick && <Icon name="forward" size={16}/>}</>
  return onClick ? <button type="button" className="driver-setting" onClick={onClick}>{content}</button> : <div className="driver-setting">{content}</div>
}

function BidEditor({ order, busy, send }: { order: Order; busy: boolean; send: (value: number) => void }) {
  const { t } = useLocale()
  const suggested = Math.max(1, Math.round(order.bid ?? order.price))
  const [amount, setAmount] = useState(String(suggested))
  const value = Number(amount)
  const valid = Number.isInteger(value) && value >= 1 && value <= 100000
  const lo = Math.max(1, Math.floor(Math.min(suggested, order.price) * .7 / 10) * 10)
  const hi = Math.max(lo + 1, suggested, Math.ceil(order.price * 1.3 / 10) * 10)
  return <div className="bid-view"><div className="bid-passenger">{t("Цена для пассажира")}<strong>{money(order.price)}</strong></div>
    {order.bid != null && <button className="bid-advice" onClick={() => setAmount(String(suggested))}><Icon name="circle"/><span>{t("Рекомендуемая ставка")}</span><strong>{money(suggested)}</strong></button>}
    <section className="bid-slider"><h2>{t("Ваша ставка")}</h2><div><button aria-label={t("Уменьшить ставку")} onClick={() => setAmount(String(Math.max(1, (value || 1) - 10)))}>−</button><label><input aria-label={t("Сумма ставки")} inputMode="numeric" type="number" min="1" max="100000" value={amount} onChange={e => setAmount(e.target.value)}/> ₽</label><button aria-label={t("Увеличить ставку")} onClick={() => setAmount(String(Math.min(100000,(value || 0) + 10)))}>+</button></div>
      <input type="range" aria-label={t("Выбрать ставку")} min={lo} max={hi} value={Math.min(hi, Math.max(lo,value))} onChange={e => setAmount(e.target.value)}/><footer><span>{money(lo)}</span><span>{money(hi)}</span></footer></section>
    <section className="bid-details"><h2>{t("Детали заказа")}</h2><Route order={order}/><Metrics order={order}/></section>
    <button className="driver-cta" disabled={busy || !!order.decision || !valid} onClick={() => send(value)}>{order.decision ? t("Заказ обработан") : t("Сделать ставку") + (valid ? ' ' + money(value) : '')}</button>
  </div>
}

interface Props {
  state: State; busy: boolean; sound: boolean; toggleSound: () => void; togglePlayback: () => void;
  command: (text: string, id?: string) => void; mic: boolean; toggleMic: () => void; voiceLabel: string;
  ask: (text: string) => void; conversationBusy: boolean; conversationBlocked: boolean;
  agentControls: ReactNode; autonomousStop: ReactNode; driverEffect: RefObject<DriverEffectHandler | null>;
  stopMic: () => void; micLabel: string; canInterrupt: boolean;
  reply: string; feedback: ReactNode; filters: ReactNode; voice: ReactNode; simulation: ReactNode;
  appearance: ReactNode; showDashboard: boolean; captions: ReactNode;
  scene: SceneState | null; sceneAction: (action: 'start' | 'accept' | 'voice', body?: object) => Promise<void>;
  setSceneScope: (active: boolean, screen: AgentScreen, scope: AgentScope) => void; editorAvailable: boolean;
}

export type DriverEffectHandler = (effect: AgentViewEffect, scope: AgentScope, state: State | null, scene: SceneState | null) => boolean

export function DriverApp(p: Props) {
  const { state, scene, setSceneScope } = p
  const { t, language, driving, setDriving } = useLocale()
  const entry = () => {
    const saved = window.history.state?.driver
    if (saved && Object.prototype.hasOwnProperty.call(titles, saved.screen)) {
      return { screen: saved.screen as Screen, id: String(saved.id || '') }
    }
    return { screen: 'live' as Screen, id: '' }
  }
  const [{ screen, id }, setEntry] = useState(entry)
  useEffect(() => {
    const restore = () => { setEntry(entry()); window.scrollTo(0, 0) }
    window.addEventListener('popstate', restore)
    return () => window.removeEventListener('popstate', restore)
  }, [])
  const [text, setText] = useState('')
  const [characters, setCharacters] = useState(false)
  const inputRef = useRef<HTMLInputElement>(null)
  function insert(letter: string) {
    const field = inputRef.current
    if (!field) return
    const start = field.selectionStart ?? text.length
    const end = field.selectionEnd ?? start
    const updated = text.slice(0, start) + letter + text.slice(end)
    if (updated.length > 240) return
    setText(updated)
    requestAnimationFrame(() => { field.focus(); field.setSelectionRange(start + 1, start + 1) })
  }
  const go = useCallback((next: Screen, orderId = '') => {
    if (screen === next && id === orderId) return
    const driver = { screen: next, id: orderId }
    window.history.pushState({driver}, '')
    setEntry(driver)
    setSceneScope(usesScene(next, orderId), agentScreens[next] ?? 'shift', agentScope(next, orderId))
    window.scrollTo(0, 0)
  }, [screen, id, setSceneScope])
  const demoChat = screen === 'assistant' && id === 'scene'
  useEffect(() => {
    const active = driving ? !!scene?.trip || usesScene(screen, id) : usesScene(screen, id)
    setSceneScope(active, driving ? 'assistant' : agentScreens[screen] ?? 'shift', active ? 'scene' : agentScope(screen, id))
  }, [screen, id, setSceneScope, driving, !!scene?.trip])
  useEffect(() => {
    p.driverEffect.current = (effect, scope, currentState, currentScene) => {
      if (effect.name === 'navigate') {
        const destination = driverScreens[effect.screen]
        if (!destination || destination === 'demo' && !currentScene) return false
        if (scope === 'scene' && effect.screen === 'orders') go('demo')
        else go(destination, destination === 'assistant' && scope === 'scene' ? 'scene' : '')
        return true
      }
      if (scope === 'scene') {
        if (currentScene?.trip?.order.order_id === effect.order_id) {
          go('ride')
          return true
        }
        if (!currentScene?.offers.some(order => order.order_id === effect.order_id)) return false
        go('demo', effect.name === 'show_route' ? 'route:' + effect.order_id : effect.order_id)
        return true
      }
      const visibleOrders = [...(currentState?.orders ?? []), ...(currentState?.notifications ?? [])]
      if (!visibleOrders.some(order => order.order_id === effect.order_id)) return false
      go('offer', effect.name === 'show_route' ? 'route:' + effect.order_id : effect.order_id)
      return true
    }
    return () => { p.driverEffect.current = null }
  }, [go, p.driverEffect])
  const lastOpenedTrip = useRef<string | null>(null)
  const tripId = scene?.trip?.order.order_id
  useEffect(() => {
    if (!tripId || lastOpenedTrip.current === tripId) return
    if (screen === 'demo' || demoChat) {
      lastOpenedTrip.current = tripId
      go('ride')
    } else if (screen === 'ride') lastOpenedTrip.current = tripId
  }, [screen, demoChat, tripId, go])
  const openScene = () => {
    go(scene?.trip ? 'ride' : 'demo')
    if (scene?.paused || !scene?.running && !scene?.trip) void p.sceneAction('start')
  }
  const sceneAssistant = (voice = false) => {
    go('assistant', 'scene')
    if (voice && !p.mic) p.toggleMic()
  }
  const sceneLanding = screen === 'live' && state.shift.demo && !state.playing
  const editorLink = p.editorAvailable && window.top === window.self && <a className="demo-action-link" href="/app?editor=1" target="_blank" rel="noopener">{t("Редактор сценария")} <Icon name="forward" size={14}/></a>
  const openOrder = (order: Order, target: 'offer' | 'bid') => go(target, order.order_id)
  const routeRequested = id.startsWith('route:')
  const orderId = routeRequested ? id.slice('route:'.length) : id
  const current = [...state.orders, ...state.notifications].find(o => o.order_id === orderId)
  const best = state.recommendation
  const hasConversation = !!p.reply || state.history.some(item => item.action === 'command' || item.action === 'info')
  const hasMessages = demoChat ? !!scene?.chat.length : hasConversation
  const back = () => {
    if (screen === 'ride') go('demo')
    else if (screen === 'demo') go('live')
    else if (screen === 'assistant' && demoChat) go(scene?.trip ? 'ride' : 'demo')
    else window.history.back()
  }
  const homeTab = tabs.some(([key]) => key === screen)
  const activeTab = screen === 'assistant' || screen === 'voice' ? 2 :
    ['orders', 'my-orders', 'notifications', 'offer', 'bid', 'demo', 'ride', 'filters'].includes(screen) ? 1 :
      ['profile', 'settings', 'history', 'records', 'simulation'].includes(screen) ? 3 : 0
  const tabStyle = { '--driver-selected': activeTab } as CSSProperties
  const hasEnded = state.progress >= 1
  const recorded = state.orders.filter(order => order.decision === 'bid')
  const previewOrder = screen === 'demo' && routeRequested ? scene?.offers.find(order => order.order_id === orderId) : undefined
  const offerRoute = useRef<HTMLElement>(null)
  useEffect(() => {
    if (screen === 'offer' && routeRequested) offerRoute.current?.scrollIntoView({ block: 'center' })
  }, [screen, id, routeRequested])
  const conversationEnd = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (screen === 'assistant' && (demoChat ? scene?.chat.length : hasConversation))
      conversationEnd.current?.scrollIntoView({ block: 'nearest', behavior: 'instant' })
  }, [screen, demoChat, hasConversation, state.history.length, p.reply, scene?.chat.length])
  const showTickets = (orders: Order[]) => orders.length ? orders.map(o => <OrderTicket key={o.order_id} order={o} busy={p.busy} recommended={o.order_id === best?.order_id} onOpen={() => openOrder(o,'offer')} onAccept={() => p.command('Бери',o.order_id)}/>) : <Empty icon="list" title={t("Заказов пока нет")}/>
  useEffect(() => {
    if (!p.mic) return
    const exit = () => { if (document.hidden) p.stopMic() }
    document.addEventListener('visibilitychange', exit)
    return () => document.removeEventListener('visibilitychange', exit)
  }, [p.mic, p.stopMic])
  const trainingActive = !!(scene?.running || scene?.paused || scene?.trip) && !state.playing
  const navigation = <nav className="driver-tabbar" aria-label={t("Основная навигация")} style={tabStyle}>
    <span className="driver-tab-indicator" aria-hidden="true"/>
    {tabs.map(([key,label,icon], index) => <button key={key} aria-current={activeTab === index ? 'page' : undefined}
      aria-label={key === 'assistant' ? t("Открыть помощника") : undefined}
      onClick={() => {
        if (key === 'assistant' && trainingActive) sceneAssistant()
        else if (key === 'orders' && trainingActive && screen !== 'orders') go('demo')
        else go(key)
      }}><span><Icon name={icon} size={21}/></span>{t(label)}</button>)}
  </nav>
  if (driving) {
    const route = scene?.trip?.order ? demoMapOrder(scene.trip.order) : previewOrder ? demoMapOrder(previewOrder) : routeRequested ? current : null
    return <div className="driver-app view-driving">
      <header className="driver-header"><h1>{t('Режим вождения')}</h1></header>
      <main className="driver-body">
        <div className="driving-route" inert aria-hidden="true"><DriverMap state={state} order={route} compact overviewOnly={!route} promptLocation={false}/></div>
        <section className="driving-actions" aria-label={t('Копилот')}>
          <strong>{scene?.trip ? t('Поездка') + ' · ' + demoTime(scene.trip.remaining_s) : t('Копилот')}</strong>
          {p.agentControls}
          <button type="button" className="driver-cta" disabled={language === 'sah' || p.conversationBlocked}
            aria-pressed={p.mic} onClick={p.toggleMic}>
            <Icon name={p.canInterrupt ? 'pause' : 'mic'} size={23}/>{t(p.micLabel)}
          </button>
          {language === 'sah' && <p className="report-note">{t('Для чата остановитесь.')}</p>}
          {p.captions}
          <button type="button" className="button secondary" onClick={() => setDriving(false)}>{t('Завершить режим вождения')}</button>
        </section>
      </main>
    </div>
  }
  return <div className={'driver-app view-' + screen + (sceneLanding ? ' view-live-demo' : '')} data-demo-chat={demoChat}>
    {screen !== 'live' && <header className="driver-header">{(!homeTab || demoChat) && <button aria-label={t("Назад")} onClick={back}><Icon name="back"/></button>}<h1>{t(titles[screen])}</h1>
      {(screen === 'demo' || screen === 'ride' || screen === 'assistant' && demoChat) && <span className="demo-tag">{t("Тренировка")}</span>}
      {screen === 'orders' && <button aria-label={t("Смарт-уведомления")} onClick={() => go('notifications')}><Icon name="bell"/>{state.notifications.length > 0 && <i/>}</button>}
      {screen === 'assistant' && <button aria-label={t("Настройки помощника")} onClick={() => go('voice', demoChat ? 'scene' : '')}><Icon name="settings"/></button>}</header>}
    <main className="driver-body" key={screen}>{!sceneLanding && p.feedback}
      {screen !== 'assistant' && p.autonomousStop}
      {screen === 'live' && <>
        <div className="copilot-controls">
        <div className="copilot-top"><h1 aria-label={t("Эфир Drive Copilot")}>{t("Смена")}</h1><span><Icon name="pin" size={17}/>{t("Якутск")}</span></div>
        <section className="copilot-shift" aria-labelledby="copilot-shift-title">
          <div className="copilot-handle" aria-hidden="true"/>
          {sceneLanding ? <>
            {p.feedback}
            <h2 id="copilot-shift-title">{t("Учебная смена")}</h2><p>{scene?.paused ? t("Симуляция на паузе.") : scene?.trip ? t("Поездка продолжается. Помощник доступен в пути.") : scene?.running ? t("Откройте ленту, чтобы выбрать заказ.") : t("Выберите заказ и проверьте Копилота в поездке по Якутску.")}</p>
            <button className="driver-cta" disabled={p.busy || !scene} onClick={openScene}>{scene?.paused ? t("Продолжить симуляцию") : scene?.trip ? t("Вернуться к поездке") : scene?.running ? t("Открыть симуляцию") : t("Начать симуляцию")}</button>
            <div className="demo-actions">{editorLink}<button type="button" className="demo-action-link" onClick={() => go('orders')}>{t("Архивные заказы")}<Icon name="forward" size={14}/></button></div>
          </> : <>
          <h2 id="copilot-shift-title">{state.playing ? t("Вы на линии") : hasEnded ? t("Смена завершена") : t("Начать смену")}</h2>
          <p>{state.playing ? t("Подбираем заказы по выгоде.") : hasEnded ? t("Посмотрите итоги или повторите смену.") : t("Выйдите на линию, когда будете готовы.")}</p>
          <button className={state.playing ? 'copilot-stop' : 'driver-cta'} disabled={p.busy} onClick={p.togglePlayback}>
            {state.playing ? t("Завершить смену") : hasEnded ? t("Начать заново") : t("Выйти на линию")}
          </button>
          <div className="copilot-shortcuts">
            <button onClick={() => go('orders')}><strong><Icon name="clock" size={17}/>{t("Заказы рядом")}{state.orders.length > 0 && ` · ${state.orders.length}`}</strong><small>{t("Подобраны по выгоде")}</small></button>
            <button onClick={() => go('history')}><strong><Icon name="chart" size={17}/>{t('Выручка')}</strong><small>{money(state.cockpit?.available ? state.cockpit.earnings : state.stats.earnings)}</small></button>
          </div>
          <small className="copilot-source">{state.shift.demo ? t("Учебные данные") : t("Архивная смена")} · {time(state.now)}</small>
          </>}
        </section>
        {sceneLanding && <div className="copilot-panel-footer">{navigation}</div>}
        </div>
        <div className="copilot-map"><DriverMap state={sceneLanding ? { ...state, orders: [], demand: [], cockpit: undefined } : state} order={sceneLanding ? null : best} overviewOnly promptLocation={!sceneLanding}/></div>
      </>}
      {screen === 'demo' && (scene ? <>
        {scene.trip && <SettingRow icon="car" label={t("Вернуться к поездке")} value={demoTime(scene.trip.remaining_s)} onClick={() => go('ride')}/>}
        {previewOrder && <DriverMap state={state} order={demoMapOrder(previewOrder)} compact/>}
        <DemoOfferList scene={scene} accept={order_id => void p.sceneAction('accept', { order_id })} busy={p.busy} selected={routeRequested ? undefined : id}/>
        <div className="demo-actions">{scene.running ? <button className="demo-action-link" onClick={() => sceneAssistant()}><Icon name="wave" size={18}/>{t("Копилот")}</button>
          : <button className="demo-action-link" disabled={p.busy} onClick={openScene}>{scene.paused ? t("Продолжить симуляцию") : t("Начать симуляцию")}</button>}{editorLink}</div>
      </> : <p className="demo-muted" role="status">{t("Открываем симуляцию…")}</p>)}
      {screen === 'ride' && scene && <DemoRide state={state} scene={scene} voice={() => sceneAssistant(true)} chat={() => sceneAssistant()}
        resume={{ disabled: p.busy, run: () => void p.sceneAction('start') }} returnToOrders={() => go('demo')}/>}
      {screen === 'my-orders' && <>
        <p className="copilot-orders-note">{t("Здесь появятся принятые и завершённые поездки.")}</p>
        {recorded.length > 0 && <div className="driver-feed">{showTickets(recorded)}</div>}
        {state.stats.completed > 0 && <SettingRow icon="history" label={t("Завершённые поездки")} value={String(state.stats.completed)} onClick={() => go('records')}/>}
        {recorded.length === 0 && state.stats.completed === 0 && <div className="copilot-orders-empty">
          <span className="assistant-symbol"><Icon name="history" size={24}/></span>
          <h2>{t("Заказов пока нет")}</h2><p>{t("Выйдите на линию, чтобы получить первый заказ.")}</p>
          <button className="driver-cta" onClick={() => go('live')}>{t("Перейти в эфир")}</button>
        </div>}
      </>}
      {screen === 'profile' && <><DriverProfile settings={() => go('settings')}/>
        <div className="profile-shortcuts">
          <SettingRow icon="history" label={t("Ваши заказы")} onClick={() => go('my-orders')}/>
          <SettingRow icon="chart" label={t("Аналитика")} onClick={() => go('history')}/>
        </div></>}
      {screen === 'orders' && <>
        <ShiftBrief state={state} busy={p.busy} onToggle={p.togglePlayback} onGoal={() => go('filters')}/>
        <section className="feed-sheet" aria-labelledby="feed-title">
          <div className="driver-caption"><h2 id="feed-title">{t("Заказы")} <span>{state.orders.length}</span></h2><button onClick={() => go('filters')}><Icon name="settings" size={17}/>{t("Фильтры")}</button></div>
          <div className="driver-feed">{showTickets(state.orders)}</div>
          <ZoneCue state={state} onOpen={() => go('map')}/>
        </section></>}
      {screen === 'notifications' && (state.notifications.length ? showTickets(state.notifications) : <Empty icon="bell" title={t("Уведомлений пока нет")}/>)}
      {screen === 'map' && <DriverMap state={state}/>}
      {screen === 'assistant' && <div className="driver-assistant">
        {p.agentControls}
        <div className="assistant-intro" data-thread={hasMessages} data-listening={p.mic} data-speaking={p.canInterrupt}>
          <div className="assistant-orb" aria-hidden="true">
            <Icon name={language === 'sah' ? 'chat' : p.mic || p.canInterrupt ? 'wave' : 'mic'} size={32}/>
          </div>
          {!hasMessages && <h2>{t('Чем помочь?')}</h2>}
          {(p.mic || p.canInterrupt) && <p className="assistant-live-label" aria-live="polite">{p.voiceLabel}</p>}
        </div>
        {demoChat ? <DemoChat scene={scene}/> : <>
        <ChatThread history={state.history}/>
        {p.reply && !state.history.some(item => item.speaker === 'assistant' && item.text === p.reply) && <div className="driver-answer" role="status">{p.reply}</div>}
        </>}
        <div ref={conversationEnd}/>
      </div>}
      {(screen === 'bid' || screen === 'offer') && !current && <Empty icon="clock" title={t("Заказ уже покинул ленту")}/>}
      {screen === 'bid' && current && <BidEditor key={current.order_id} order={current} busy={p.busy}
        send={value => p.command('Ставь ' + value, current.order_id)}/>}
      {screen === 'offer' && current && <>
        <section className="bid-details" ref={offerRoute}>
          <DriverMap state={state} order={current} compact/>
        </section>
        <OrderTicket expanded order={current} recommended={best?.order_id === current.order_id} busy={p.busy} onOpen={() => {}} onAccept={() => {}}/>
      </>}
      {screen === 'history' && <AnalyticsPanel state={state} ask={period => { go('assistant'); p.ask(reportQuestion(period)) }}/>}
      {screen === 'records' && <><AnalyticsPanel state={state}/>
        <details className="report-details"><summary>{t("Журнал команд")}</summary><History history={state.history}/></details>
        <a className="export-log" href="/api/log.csv" download>{t("Скачать журнал")} <Icon name="download" size={17}/></a></>}
      {screen === 'settings' && <><div className="driver-profile"><span><Icon name="user" size={29}/></span><div><strong>{t("Водитель")} {state.shift.driver_id}</strong><small>{state.shift.dataset_name || state.shift.dataset}</small></div></div>
        <h2 className="driver-group">{t("Параметры заказов")}</h2><SettingRow icon="circle" label={t("Минимальная цена")} value={money(state.profile.min_fare)} onClick={() => go('filters')}/><SettingRow icon="route" label={t("До места подачи")} value={state.profile.max_pickup_km == null ? t('Любая') : number(state.profile.max_pickup_km) + ' км'} onClick={() => go('filters')}/><SettingRow icon="settings" label={t("Все фильтры")} onClick={() => go('filters')}/>
        <h2 className="driver-group">{t("Помощник")}</h2><button className="driver-setting" role="switch" aria-checked={p.sound && language === 'ru'} disabled={language === 'sah'} onClick={p.toggleSound}><Icon name="speaker" size={19}/><span>{t("Звуковые подсказки")}</span><i className="driver-switch"/></button><SettingRow icon="mic" label={t("Голос и модель")} value={language === 'sah' ? t('Чат') : 'Русский'} onClick={() => go('voice')}/>
        <h2 className="driver-group">{t("Смена")}</h2><SettingRow icon="pin" label={t("Карта спроса")} onClick={() => go('map')}/><SettingRow icon="wheel" label={t("Симулятор")} onClick={() => go('simulation')}/><SettingRow icon="chart" label={t("Цель выручки")} value={state.profile.earnings_goal ? money(state.profile.earnings_goal) : t('Не задана')} onClick={() => go('filters')}/>
        <SettingRow icon="chart" label={t('Аналитика')} onClick={() => go('history')}/>
        <SettingRow icon="history" label={t("История и журнал")} onClick={() => go('records')}/>
        <h2 className="driver-group">{t("Приложение")}</h2><label className="driver-setting"><Icon name="phone" size={19}/><span>{t("Оформление")}</span>{p.appearance}</label>
        <label className="driver-setting"><span>{t('Язык приложения')}</span><LanguageSelect/></label>
        <button type="button" className="driver-setting" role="switch" aria-checked={false} onClick={() => setDriving(true)}>
          <Icon name="wheel" size={19}/><span>{t('Режим вождения')}</span><i className="driver-switch"/>
        </button>
        {p.showDashboard && <a className="driver-setting" href="/?view=dashboard"><Icon name="activity" size={19}/><span>{t("Пульт смены")}</span><Icon name="forward" size={16}/></a>}<InstallOptions/></>}
      {screen === 'filters' && p.filters}{screen === 'voice' && <>{p.voice}<button type="button" className="driver-setting" role="switch" aria-checked={!!scene?.automatic_replies}
        disabled={!scene || p.busy} onClick={() => void p.sceneAction('voice', { automatic_replies: !scene?.automatic_replies })}><Icon name="speaker" size={19}/><span>{t("Автоматические реплики на тренировке")}</span><i className="driver-switch"/></button></>}{screen === 'simulation' && p.simulation}
      {p.reply && ['orders','bid','offer'].includes(screen) && <div className="driver-answer" role="status">{p.reply}</div>}
    </main>
    {screen === 'offer' && current && <footer className="offer-choice">
      <button className="driver-cta" disabled={p.busy || !!current.decision}
        onClick={() => p.command('Бери', current.order_id)}>{t("Принять за")} {money(current.price)}</button>
      <button disabled={p.busy || !!current.decision} onClick={() => openOrder(current, 'bid')}>{t("Своя ставка")}</button>
      <button disabled={p.busy || !!current.decision} onClick={() => p.command('Пропусти', current.order_id)}>{t("Пропустить")}</button>
    </footer>}
    {screen === 'assistant' && <div className="assistant-dock">
      {p.captions}
      {language === 'sah' && <div className="sah-compose-options">
        <p>{t('Якутский доступен в чате.')}</p>
        <button type="button" className="button secondary" aria-expanded={characters} onClick={() => setCharacters(!characters)}>{t('Буквы саха тыла')}</button>
        {characters && <div className="sah-keyboard">
          {[...'ҔҤӨҺҮҕҥөһү'].map(letter => <button key={letter} type="button" disabled={p.conversationBlocked}
            onPointerDown={event => event.preventDefault()} onClick={() => insert(letter)}>{letter}</button>)}
        </div>}
      </div>}
      <form className="assistant-compose" data-text-only={language === 'sah'} onSubmit={e => {
        e.preventDefault()
        if (text.trim() && !p.conversationBusy && !p.conversationBlocked) { p.ask(text); setText('') }
      }}>
        {language !== 'sah' && <button type="button" className="assistant-mic" aria-label={t(p.micLabel)} aria-pressed={p.mic} title={t(p.micLabel)}
          disabled={(p.conversationBusy || p.conversationBlocked) && !p.mic && !p.canInterrupt}
          onClick={p.toggleMic}><Icon name={p.canInterrupt ? 'pause' : p.mic ? 'wave' : 'mic'} size={22}/></button>}
        <input ref={inputRef} lang={language} aria-label={t("Сообщение")} placeholder={t("Сообщение")} value={text} maxLength={240} onChange={e => setText(e.target.value)} enterKeyHint="send"
          disabled={p.conversationBlocked}/>
        <button className="assistant-send" aria-label={t("Отправить команду")} disabled={p.conversationBusy || p.conversationBlocked || !text.trim()}><Icon name="up" size={20}/></button>
      </form>
    </div>}
    {screen !== 'assistant' && p.captions}
    {!sceneLanding && screen !== 'offer' && navigation}
  </div>
}
