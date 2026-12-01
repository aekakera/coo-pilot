import { useEffect, useRef, useState } from 'react'
import type { CSSProperties, ReactNode } from 'react'
import type { Order, SceneState, State } from './api'
import { Icon } from './Icon'
import type { IconName } from './Icon'
import { duration, Empty, History, km, money, number, time, zoneName } from './Panels'
import { DriverMap } from './DriverMap'
import { InstallOptions } from './Appearance'
import { AnalyticsPanel, ChatThread, OrderEconomics, ShiftBrief, ZoneCue } from './Cockpit'
import { DemoChat, DemoOfferList, DemoRide, demoTime } from './DemoScene'
import './driver.css'

type Screen = 'live' | 'my-orders' | 'profile' | 'orders' | 'assistant' | 'history' | 'settings' | 'records' | 'offer' | 'bid' | 'notifications' | 'map' | 'filters' | 'voice' | 'simulation' | 'demo' | 'ride'
const titles: Record<Screen, string> = {
  live: 'Эфир', 'my-orders': 'Ваши заказы', profile: 'Профиль водителя',
  orders: 'Заказы рядом', assistant: 'Drivee AI', history: 'Аналитика', settings: 'Настройки', records: 'История и журнал',
  offer: 'Детали заказа', bid: 'Ставка', notifications: 'Смарт-уведомления', map: 'Карта спроса',
  filters: 'Параметры заказов', voice: 'Настройки помощника', simulation: 'Архивная смена', demo: 'Симуляция', ride: 'Поездка',
}
const tabs = [
  ['live', 'Эфир', 'car'], ['my-orders', 'Заказы', 'history'], ['profile', 'Профиль', 'user'],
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
  const [saved, setSaved] = useState(false)
  return <form className="copilot-profile" onChange={() => setSaved(false)} onSubmit={event => {
    event.preventDefault()
    const data = new FormData(event.currentTarget)
    for (const [key] of profileFields) {
      localStorage.setItem('drive-local-profile-' + key, String(data.get(key) ?? '').trim())
    }
    setSaved(true)
  }}>
    <p>Данные для профиля в симуляции.</p>
    {profileFields.map(([key, label, placeholder], index) => <div key={key}>
      {(index === 0 || index === 3) && <h2>{index === 0 ? 'Личные данные' : 'Автомобиль'}</h2>}
      <label>{label}<input name={key} placeholder={placeholder} type={key === 'phone' ? 'tel' : 'text'} maxLength={90}
        defaultValue={localStorage.getItem('drive-local-profile-' + key) ?? ''}/></label>
    </div>)}
    <button className="driver-cta">Сохранить</button>
    {saved && <span role="status">Профиль сохранён на устройстве.</span>}
    <SettingRow icon="settings" label="Настройки" onClick={settings}/>
  </form>
}

function Route({ order }: { order: Order }) {
  return <div className="driver-route"><span>{zoneName(order.from_zone)}</span><span>{zoneName(order.to_zone)}</span></div>
}

function pickupDistance(order: Order) {
  return order.pickup_m != null && order.pickup_m < 1000 ? number(order.pickup_m) + ' м' : km(order.pickup_m)
}

function Metrics({ order }: { order: Order }) {
  return <div className="driver-metrics">{([
    ['car', pickupDistance(order), 'до подачи'],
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
  return onClick ? <button type="button" className="driver-setting" onClick={onClick}>{content}</button> : <div className="driver-setting">{content}</div>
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
  stopMic: () => void; micLabel: string; canInterrupt: boolean;
  reply: string; feedback: ReactNode; filters: ReactNode; voice: ReactNode; simulation: ReactNode;
  appearance: ReactNode; showDashboard: boolean; captions: ReactNode;
  scene: SceneState | null; sceneAction: (action: 'start' | 'accept' | 'voice', body?: object) => Promise<void>;
  setSceneScope: (active: boolean) => void; editorAvailable: boolean;
}

export function DriverApp(p: Props) {
  const { state, scene, setSceneScope } = p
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
  const go = (next: Screen, orderId = '') => {
    if (screen === next && id === orderId) return
    const driver = { screen: next, id: orderId }
    window.history.pushState({driver}, '')
    setEntry(driver)
    setSceneScope(next === 'ride' || next === 'demo' || next === 'assistant' && orderId === 'scene')
    window.scrollTo(0, 0)
  }
  const demoChat = screen === 'assistant' && id === 'scene'
  const sceneScope = demoChat || screen === 'ride' || screen === 'demo'
  useEffect(() => { setSceneScope(sceneScope) }, [sceneScope, setSceneScope])
  const lastOpenedTrip = useRef<string | null>(null)
  const tripId = scene?.trip?.order.order_id
  useEffect(() => {
    if (!tripId || lastOpenedTrip.current === tripId) return
    if (screen === 'demo' || demoChat) {
      lastOpenedTrip.current = tripId
      go('ride')
    } else if (screen === 'ride') lastOpenedTrip.current = tripId
  }, [screen, demoChat, tripId])
  const openScene = () => {
    go(scene?.trip ? 'ride' : 'demo')
    if (!scene?.running && !scene?.trip) void p.sceneAction('start')
  }
  const sceneAssistant = (voice = false) => {
    go('assistant', 'scene')
    if (voice && !p.mic) p.toggleMic()
  }
  const sceneLanding = screen === 'live' && state.shift.demo && !state.playing
  const editorLink = p.editorAvailable && window.top === window.self && <a className="demo-action-link" href="/app?editor=1" target="_blank" rel="noopener">Редактор сцены <Icon name="forward" size={14}/></a>
  const openOrder = (order: Order, target: 'offer' | 'bid') => go(target, order.order_id)
  const current = [...state.orders, ...state.notifications].find(o => o.order_id === id)
  const best = state.recommendation
  const hasConversation = !!p.reply || state.history.some(item => item.action === 'command' || item.action === 'info')
  const back = () => window.history.back()
  const homeTab = tabs.some(([key]) => key === screen)
  const activeTab = screen === 'my-orders' || screen === 'history' ? 1
    : ['profile', 'settings', 'records', 'filters', 'voice', 'simulation'].includes(screen) ? 2 : 0
  const tabStyle = { '--driver-selected': activeTab } as CSSProperties
  const hasEnded = state.progress >= 1
  const recorded = state.orders.filter(order => order.decision === 'bid')
  const conversationEnd = useRef<HTMLDivElement>(null)
  useEffect(() => {
    if (screen === 'assistant' && (demoChat ? scene?.chat.length : hasConversation))
      conversationEnd.current?.scrollIntoView({ block: 'nearest', behavior: 'instant' })
  }, [screen, demoChat, hasConversation, state.history.length, p.reply, scene?.chat.length])
  const showTickets = (orders: Order[]) => orders.length ? orders.map(o => <OrderTicket key={o.order_id} order={o} busy={p.busy} recommended={o.order_id === best?.order_id} onOpen={() => openOrder(o,'offer')} onAccept={() => p.command('Бери',o.order_id)}/>) : <Empty icon="list" title="Заказов пока нет"/>
  useEffect(() => {
    if (!p.mic) return
    const exit = () => { if (document.hidden) p.stopMic() }
    document.addEventListener('visibilitychange', exit)
    return () => document.removeEventListener('visibilitychange', exit)
  }, [p.mic, p.stopMic])
  const assistantButton = <button className="copilot-voice" aria-label="Открыть помощника" onClick={() => {
    if (sceneLanding && (scene?.running || scene?.trip)) sceneAssistant()
    else go('assistant')
  }}><Icon name="wave" size={23}/>{sceneLanding && <span>Помощник</span>}</button>
  const navigation = <nav className="driver-tabbar" aria-label="Основная навигация" style={tabStyle}>
    <span className="driver-tab-indicator" aria-hidden="true"/>
    {tabs.map(([key,label,icon], index) => <button key={key} aria-current={activeTab === index ? 'page' : undefined}
      onClick={() => go(key)}><span><Icon name={icon} size={22}/></span>{label}</button>)}
  </nav>
  return <div className={'driver-app view-' + screen + (sceneLanding ? ' view-live-demo' : '')} data-demo-chat={demoChat}>
    {screen !== 'live' && <header className="driver-header">{!homeTab && <button aria-label="Назад" onClick={screen === 'ride' ? () => go('demo') : screen === 'demo' ? () => go('live') : back}><Icon name="back"/></button>}<h1>{demoChat ? 'Копилот' : titles[screen]}</h1>
      {(screen === 'demo' || screen === 'ride') && <span className="demo-tag">DEMO</span>}
      {screen === 'orders' && <><button className="driver-ai-shortcut" aria-label="Открыть помощника" onClick={() => go('assistant')}><Icon name="wave" size={17}/>Помощник</button><button aria-label="Смарт-уведомления" onClick={() => go('notifications')}><Icon name="bell"/>{state.notifications.length > 0 && <i/>}</button></>}
      {screen === 'assistant' && <button aria-label="Настройки помощника" onClick={() => go('voice')}><Icon name="settings"/></button>}</header>}
    <main className="driver-body" key={screen}>{!sceneLanding && p.feedback}
      {screen === 'live' && <>
        <div className="copilot-controls">
        <div className="copilot-top"><h1 aria-label="Эфир Drive Copilot">{sceneLanding ? 'Эфир' : 'coo-pilot'}</h1>{sceneLanding ? <span className="demo-tag">DEMO</span> : <span><Icon name="pin" size={17}/>Якутск</span>}</div>
        <section className="copilot-shift" aria-labelledby="copilot-shift-title">
          <div className="copilot-handle" aria-hidden="true"/>
          {sceneLanding ? <>
            {p.feedback}
            <h2 id="copilot-shift-title">Демосмена</h2><p>{scene?.trip ? 'Поездка продолжается. Помощник доступен в пути.' : scene?.running ? 'Откройте ленту, чтобы выбрать заказ.' : 'Примите заказ и совершите пробную поездку по Якутску.'}</p>
            <button className="driver-cta" disabled={p.busy || !scene} onClick={openScene}>{scene?.trip ? 'Вернуться к поездке' : scene?.running ? 'Открыть симуляцию' : 'Начать симуляцию'}</button>
            <div className="demo-actions">{editorLink}<button type="button" className="demo-action-link" onClick={() => go('orders')}>Архивные заказы<Icon name="forward" size={14}/></button></div>
          </> : <>
          <h2 id="copilot-shift-title">{state.playing ? 'Вы на линии' : hasEnded ? 'Смена завершена' : 'Начать смену'}</h2>
          <p>{state.playing ? 'Подбираем заказы по выгоде.' : hasEnded ? 'Посмотрите итоги или повторите смену.' : 'Выйдите на линию, когда будете готовы.'}</p>
          <button className={state.playing ? 'copilot-stop' : 'driver-cta'} disabled={p.busy} onClick={p.togglePlayback}>
            {state.playing ? 'Завершить смену' : hasEnded ? 'Начать заново' : 'Выйти на линию'}
          </button>
          <div className="copilot-shortcuts">
            <button onClick={() => go('orders')}><strong><Icon name="clock" size={17}/>Заказы рядом{state.orders.length > 0 && ` · ${state.orders.length}`}</strong><small>Подобраны по выгоде</small></button>
            <button onClick={() => go('history')}><strong><Icon name="chart" size={17}/>Выплаты</strong><small>Итоги смены</small></button>
          </div>
          <small className="copilot-source">{state.shift.demo ? 'Демо · синтетические данные' : 'Симуляция · данные кейса Drivee'} · {time(state.now)}</small>
          </>}
        </section>
        {sceneLanding && <div className="copilot-panel-footer">{assistantButton}{navigation}</div>}
        </div>
        <div className="copilot-map"><DriverMap state={sceneLanding ? { ...state, orders: [], demand: [], cockpit: undefined } : state} order={sceneLanding ? null : best} overviewOnly promptLocation={!sceneLanding}/></div>
      </>}
      {screen === 'demo' && (scene ? <>
        {scene.trip && <SettingRow icon="car" label="Вернуться к поездке" value={demoTime(scene.trip.remaining_s)} onClick={() => go('ride')}/>}
        <DemoOfferList scene={scene} accept={order_id => void p.sceneAction('accept', { order_id })} busy={p.busy}/>
        <div className="demo-actions">{scene.running ? <button className="demo-action-link" onClick={() => sceneAssistant()}><Icon name="wave" size={18}/>Копилот</button>
          : <button className="demo-action-link" disabled={p.busy} onClick={openScene}>Начать симуляцию</button>}{editorLink}</div>
      </> : <p className="demo-muted" role="status">Открываем симуляцию…</p>)}
      {screen === 'ride' && scene && <DemoRide state={state} scene={scene} voice={() => sceneAssistant(true)} chat={() => sceneAssistant()} returnToOrders={() => go('demo')}/>}
      {screen === 'my-orders' && <>
        <p className="copilot-orders-note">Здесь появятся принятые и завершённые поездки.</p>
        {recorded.length > 0 && <div className="driver-feed">{showTickets(recorded)}</div>}
        {state.stats.completed > 0 && <SettingRow icon="history" label="Завершённые поездки" value={String(state.stats.completed)} onClick={() => go('records')}/>}
        {recorded.length === 0 && state.stats.completed === 0 && <div className="copilot-orders-empty">
          <span className="assistant-symbol"><Icon name="history" size={24}/></span>
          <h2>Заказов пока нет</h2><p>Выйдите на линию, чтобы получить первый заказ.</p>
          <button className="driver-cta" onClick={() => go('live')}>Перейти в эфир</button>
        </div>}
      </>}
      {screen === 'profile' && <DriverProfile settings={() => go('settings')}/>}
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
        {demoChat ? <DemoChat scene={scene}/> : <>
        {!hasConversation && <div className="assistant-intro"><span className="assistant-symbol"><Icon name="wave" size={28}/></span><h2>Чем помочь?</h2></div>}
        <ChatThread history={state.history}/>
        {p.reply && !state.history.some(item => item.speaker === 'assistant' && item.text === p.reply) && <div className="driver-answer" role="status">{p.reply}</div>}
        </>}
        <div ref={conversationEnd}/>
      </div>}
      {(screen === 'bid' || screen === 'offer') && (current ? screen === 'bid' ? <BidEditor key={current.order_id} order={current} busy={p.busy} send={v => p.command('Ставь ' + v,current.order_id)}/> : <><OrderTicket expanded order={current} recommended={best?.order_id === current.order_id} busy={p.busy} onOpen={() => {}} onAccept={() => {}}/><section className="bid-details"><h2>Заказ № {current.order_id}</h2><p>{current.reasons.join(' · ')}</p><DriverMap state={state} order={current} compact/></section><div className="offer-choice"><button className="driver-cta" disabled={p.busy || !!current.decision} onClick={() => p.command('Бери',current.order_id)}>Принять за {money(current.price)}</button><button disabled={p.busy || !!current.decision} onClick={() => openOrder(current,'bid')}>Своя ставка</button></div></> : <Empty icon="clock" title="Заказ уже покинул ленту"/>)}
      {screen === 'history' && <AnalyticsPanel state={state} ask={() => { go('assistant'); p.command('Разбери смену') }}/>}
      {screen === 'records' && <><AnalyticsPanel state={state}/>
        <details className="report-details"><summary>Журнал команд</summary><History history={state.history}/></details>
        <a className="export-log" href="/api/log.csv" download>Скачать журнал <Icon name="download" size={17}/></a></>}
      {screen === 'settings' && <><div className="driver-profile"><span><Icon name="user" size={29}/></span><div><strong>Водитель {state.shift.driver_id}</strong><small>{state.shift.dataset_name || state.shift.dataset}</small></div></div>
        <h2 className="driver-group">Параметры заказов</h2><SettingRow icon="circle" label="Минимальная цена" value={money(state.profile.min_fare)} onClick={() => go('filters')}/><SettingRow icon="route" label="До места подачи" value={state.profile.max_pickup_km == null ? 'Любая' : number(state.profile.max_pickup_km) + ' км'} onClick={() => go('filters')}/><SettingRow icon="settings" label="Все фильтры" onClick={() => go('filters')}/>
        <h2 className="driver-group">Помощник</h2><button className="driver-setting" role="switch" aria-checked={p.sound} onClick={p.toggleSound}><Icon name="speaker" size={19}/><span>Звуковые подсказки</span><i className="driver-switch"/></button><SettingRow icon="mic" label="Голос и модель" value="Русский" onClick={() => go('voice')}/>
        <h2 className="driver-group">Смена</h2><SettingRow icon="pin" label="Карта спроса" onClick={() => go('map')}/><SettingRow icon="wheel" label="Симулятор" onClick={() => go('simulation')}/><SettingRow icon="chart" label="Цель выручки" value={state.profile.earnings_goal ? money(state.profile.earnings_goal) : 'Не задана'} onClick={() => go('filters')}/>
        <SettingRow icon="history" label="История и журнал" onClick={() => go('records')}/>
        <h2 className="driver-group">Приложение</h2><label className="driver-setting"><Icon name="phone" size={19}/><span>Оформление</span>{p.appearance}</label>
        {p.showDashboard && <a className="driver-setting" href="/?view=dashboard"><Icon name="activity" size={19}/><span>Пульт смены</span><Icon name="forward" size={16}/></a>}<InstallOptions/></>}
      {screen === 'filters' && p.filters}{screen === 'voice' && <>{p.voice}<button type="button" className="driver-setting" role="switch" aria-checked={!!scene?.automatic_replies}
        disabled={!scene || p.busy} onClick={() => void p.sceneAction('voice', { automatic_replies: !scene?.automatic_replies })}><Icon name="speaker" size={19}/><span>Автоматические реплики в демо</span><i className="driver-switch"/></button></>}{screen === 'simulation' && p.simulation}
      {p.reply && ['orders','bid','offer'].includes(screen) && <div className="driver-answer" role="status">{p.reply}</div>}
    </main>
    {screen === 'assistant' && <div className="assistant-dock">
      {p.captions}
      <form className="assistant-compose" onSubmit={e => { e.preventDefault(); if (text.trim() && !p.busy) { p.command(text); setText('') } }}>
        <button type="button" className="assistant-mic" aria-label={p.micLabel} aria-pressed={p.mic} title={p.micLabel} onClick={p.toggleMic}><Icon name={p.canInterrupt ? 'pause' : p.mic ? 'wave' : 'mic'} size={22}/></button>
        <input aria-label="Команда" placeholder={p.voiceLabel} value={text} maxLength={240} onChange={e => setText(e.target.value)} enterKeyHint="send"/>
        <button className="assistant-send" aria-label="Отправить команду" disabled={p.busy || !text.trim()}><Icon name="up" size={20}/></button>
      </form>
    </div>}
    {screen !== 'assistant' && p.captions}
    {homeTab && !sceneLanding && assistantButton}
    {!sceneLanding && navigation}
  </div>
}
