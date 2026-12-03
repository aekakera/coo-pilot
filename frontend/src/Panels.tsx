import { useLocale } from './locale'
import { useState } from 'react'
import type { CSSProperties, FormEvent, ReactNode } from 'react'
import type { Demand, HistoryItem, ModelConnection, Order, Profile, State } from './api'
import { Icon } from './Icon'
import type { IconName } from './Icon'
import { browserRecognitionAvailable, microphoneAvailable, voiceAvailable } from './voice'

const decimal = new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 1 })
const integer = new Intl.NumberFormat('ru-RU', { maximumFractionDigits: 0 })
const providerNames: Record<string, string> = { zipformer: 'Zipformer (локально)', vosk: 'Vosk (локально)', groq: 'Groq Whisper' }

export const number = (value: number | null | undefined) => value == null ? '—' : decimal.format(value)
export const money = (value: number | null | undefined) => value == null ? '—' : `${integer.format(value)} ₽`
export const km = (meters: number | null | undefined) => meters == null ? '—' : `${number(meters / 1000)} км`
export const duration = (seconds: number | null | undefined) => seconds == null ? '—' : `${number(Math.round(seconds / 60))} мин`
export const time = (value?: string | null) => value ? /[T ](\d{2}:\d{2}:\d{2})/.exec(value)?.[1] ?? value : '—'
export const zoneName = (zone?: string | null) => zone === 'other' ? 'Прочие зоны' : zone && /^\d+$/.test(zone) ? `Зона ${zone}` : zone || '—'

export function Section({ title, children, action, className = '' }: { title: string; children: ReactNode; action?: ReactNode; className?: string }) {
  return <section className={`panel ${className}`}><header className="panel-head"><h2>{title}</h2>{action}</header>{children}</section>
}

export function Empty({ icon, title, children }: { icon: IconName; title: string; children?: ReactNode }) {
  return <div className="empty"><span className="empty-icon"><Icon name={icon} size={25} /></span><strong>{title}</strong>{children && <p>{children}</p>}</div>
}

export function Stat({ label, value, detail }: { label: string; value: ReactNode; detail?: string }) {
  return <div className="stat"><span>{label}</span><strong>{value}</strong>{detail && <small>{detail}</small>}</div>
}

type Command = (command: string, orderId?: string) => void

export function Opportunity({ order, isRecommended, playing, progress, onCommand, busy }: {
  order: Order | null; isRecommended: boolean; playing: boolean; progress: number; onCommand: Command; busy: boolean;
}) {
  const { t } = useLocale()
  const [customBid, setCustomBid] = useState('')
  const [bidOpen, setBidOpen] = useState(false)
  const label = progress >= 1 ? 'Смена завершена' : playing ? 'Ожидаем подходящий заказ' : 'Смена на паузе'
  return <section className="panel opportunity">
    <header className="panel-head"><h2>{order && !isRecommended ? t("Выбранный заказ") : t("Советуем этот заказ")}</h2>
      {order && <span className={`tag ${isRecommended ? 'highlight' : ''}`}>{isRecommended && <Icon name="bolt" size={13} />}№ {order.order_id}</span>}
    </header>
    {order ? <>
      <div className="offer-top">
        <div className="offer-fare"><span>{t("Цена пассажира")}</span><strong>{money(order.price)}</strong></div>
        <div className="score" style={{ '--score': `${Math.min(100, Math.max(0, order.score))}%` } as CSSProperties}>
          <div><strong>{Math.round(order.score)}</strong><span>/100</span></div><small>{t("Выгодность")}</small>
        </div>
      </div>
      <div className="offer-route">
        <span><i className="route-dot start" /><span><small>{t("Откуда")}</small>{zoneName(order.from_zone)}</span></span>
        <span><i className="route-dot finish" /><span><small>{t("Куда")}</small>{zoneName(order.to_zone)}</span></span>
      </div>
      <div className="offer-metrics">
        <div><Icon name="pin" size={16}/><span>{t("Подача")}<strong>{km(order.pickup_m)}</strong></span></div>
        <div><Icon name="route" size={16}/><span>{t("Поездка")}<strong>{km(order.trip_distance_m)}</strong></span></div>
        <div><Icon name="clock" size={16}/><span>{t("В пути")}<strong>{duration(order.trip_duration_s)}</strong></span></div>
      </div>
      <div className="offer-detail">
        {order.estimate && <div className="offer-net"><strong>{money(order.estimate.profit)}</strong><span>{t("после расходов · оценка")}</span><strong>{duration(order.estimate.duration_s)}</strong><span>{t("с подачей")}</span></div>}
        {order.reasons.length > 0 && <p>{order.reasons.join(' · ')}</p>}
        {order.bid_probability != null && <div><span>{t("Успех похожих ставок")} {Math.round(order.bid_probability * 100)}%</span></div>}
      </div>
      {order.decision ? <p className="order-decision"><Icon name={order.decision === 'bid' ? 'check' : 'next'} size={16}/>{order.decision === 'bid' ? t("Ставка записана") : t("Заказ пропущен")}</p> : <div className="offer-actions">
        <button className="button primary" disabled={busy} onClick={() => onCommand('Бери', order.order_id)}><Icon name="check" size={19} />{t("Принять")}</button>
        <button className="button secondary" disabled={busy} onClick={() => onCommand('Пропусти', order.order_id)}><Icon name="next" size={18}/>{t("Пропустить")}</button>
        {order.bid != null && order.bid !== order.price && <button className="button secondary" disabled={busy} onClick={() => onCommand(`Ставь ${order.bid}`, order.order_id)}>{money(order.bid)}<span className="button-note">{t("Ставка")}</span></button>}
        <button className="button secondary" onClick={() => setBidOpen(value => !value)} aria-expanded={bidOpen}>{t("Своя ставка")}</button>
      </div>}
      {bidOpen && !order.decision && <form className="bid-form" onSubmit={event => { event.preventDefault(); onCommand(`Ставь ${customBid}`, order.order_id); setBidOpen(false) }}>
        <label htmlFor="bid-amount">{t("Сумма ставки, ₽")}</label><input id="bid-amount" value={customBid} onChange={event => setCustomBid(event.target.value)} type="number" min="1" step="1" required /><button className="button secondary" disabled={busy}>{t("Поставить")}</button>
      </form>}
    </> : <Empty icon="wheel" title={label}>{progress >= 1 ? t("Запустите смену заново, чтобы повторить сценарий.") : playing ? t("Copilot предложит заказ, который подходит под ваши условия.") : t("Запустите симулятор, чтобы увидеть заказы и подсказки.")}</Empty>}
  </section>
}

export function OrderTable({ orders, current, onSelect }: { orders: Order[]; current?: string; onSelect: (id: string) => void }) {
  const { t } = useLocale()
  if (!orders.length) return <Empty icon="list" title={t("Заказов пока нет")}>{t("Новые предложения появятся по ходу смены.")}</Empty>
  return <div className="table-scroll"><table className="data-table orders-table"><thead><tr><th>{t("Маршрут")}</th><th>{t("Цена")}</th><th>{t("Подача")}</th><th>{t("В пути")}</th><th>{t("Оценка")}</th><th><span className="sr-only">{t("Открыть заказ")}</span></th></tr></thead>
    <tbody>{orders.map(order => <tr key={order.order_id} data-current={order.order_id === current}>
      <td><button className="route-button" onClick={() => onSelect(order.order_id)}><strong>{zoneName(order.from_zone)} <Icon name="arrow" size={13}/> {zoneName(order.to_zone)}</strong><small>№ {order.order_id}{order.decision ? ` · ${order.decision === 'bid' ? t("Ставка записана") : t("Пропущен")}` : ''}</small></button></td>
      <td className="numeric strong">{money(order.price)}</td><td>{km(order.pickup_m)}</td><td>{duration(order.trip_duration_s)}</td>
      <td><span className={`order-score ${order.eligible ? 'good' : ''}`}>{Math.round(order.score)}</span></td>
      <td><button className="icon-button row-arrow" onClick={() => onSelect(order.order_id)} aria-label={`Открыть заказ ${order.order_id}`}><Icon name="arrow" size={16}/></button></td>
    </tr>)}</tbody></table></div>
}

export function DemandBars({ demand, zone }: { demand: Demand[]; zone: string | null }) {
  const { t } = useLocale()
  const latest = demand.filter(item => item.orders != null)
  const historical = latest.length === 0
  const data = historical ? demand.filter(item => item.average_orders != null) : latest
  if (!data.length) return <Empty icon="chart" title={t("Ждём данные о спросе")}>{t("Рейтинг зон появится, когда станет доступен срез смены.")}</Empty>
  const volume = (item: Demand) => (historical ? item.average_orders : item.orders) ?? 0
  const selected = [...data].sort((a, b) => volume(b) - volume(a)).slice(0, 5)
  const ceiling = Math.max(1, ...selected.map(volume))
  return <div className="demand-chart" aria-label={t("Число заказов по зонам")}>
    {selected.map((item, index) => <div className="demand-row" key={item.zone}>
      <div className="demand-label"><span>{zoneName(item.zone)}{item.zone === zone && <span className="current-zone">{t("вы здесь")}</span>}</span><strong>{number(volume(item))}</strong></div>
      <div className="demand-track"><div className={`demand-bar ${index === 0 ? 'leading' : ''}`} style={{ width: `${Math.max(0, volume(item)) * 100 / ceiling}%` }} /></div>
    </div>)}
    <small className="chart-caption">{historical ? t("Среднее число заказов по прошлым срезам") : `Заказы в последнем доступном срезе · ${time(selected[0]?.slot_start).slice(0, 5)}`}</small>
  </div>
}

export function DemandTable({ demand }: { demand: Demand[] }) {
  const { t } = useLocale()
  if (!demand.length) return <Empty icon="chart" title={t("Нет доступных срезов спроса")} />
  return <div className="table-scroll"><table className="data-table"><thead><tr><th>{t("Зона")}</th><th>{t("Заказы")}</th><th>{t("Водители")}</th><th>{t("Среднее заказов")}</th><th>{t("Расстояние")}</th><th>{t("Срез")}</th></tr></thead><tbody>
    {[...demand].sort((a, b) => (b.orders ?? -1) - (a.orders ?? -1)).map(item => <tr key={item.zone}><td className="strong">{zoneName(item.zone)}</td><td>{number(item.orders)}</td><td>{number(item.drivers_in_feed)}</td><td>{number(item.average_orders)}</td><td>{item.distance_km == null ? '—' : `${number(item.distance_km)} км`}</td><td className="numeric">{time(item.slot_start)}</td></tr>)}
  </tbody></table></div>
}

const actions: Record<string, string> = { announce: 'Заказ', recommend: 'Рекомендация', info: 'Ответ', command: 'Команда' }

function activityName(speaker: string) {
  return speaker === 'driver' ? 'Водитель' : 'Copilot'
}

export function History({ history, compact = false }: { history: HistoryItem[]; compact?: boolean }) {
  const { t } = useLocale()
  if (!history.length) return <Empty icon="history" title={t("Команд пока нет")}/>
  const items = [...history].reverse()
  return <ol className={`history-list ${compact ? 'compact' : ''}`}>
    {(compact ? items.slice(0, 4) : items).map((item, index) => <li key={`${item.ts}-${item.real_ts}-${index}`}>
      <span className={`history-symbol ${item.speaker === 'driver' ? '' : 'assistant'}`}><Icon name={item.speaker === 'driver' ? 'mic' : 'bot'} size={17}/></span>
      <div className="history-body"><div><strong>{activityName(item.speaker)}</strong><span>{actions[item.action] || item.action}</span>{!compact && item.spoken && <span className="tag">{t("Голос")}</span>}</div><p>{item.text}</p>{!compact && (item.order_id || item.bid !== null) && <small>{item.order_id ? `Заказ № ${item.order_id}` : ''}{item.bid !== null ? ` · ${money(item.bid)}` : ''}</small>}</div>
      <time className="numeric">{time(item.ts)}</time>
    </li>)}
  </ol>
}

export function ModelStatus({ connection }: { connection: ModelConnection | null }) {
  const { t } = useLocale()
  const problems: Record<string, string> = {
    authentication: 'Авторизация GigaChat не прошла',
    model_unavailable: 'Выбранная модель GigaChat недоступна',
    rate_limited: 'Достигнут лимит GigaChat',
    tls: 'Проверьте сертификат сервера',
  }
  const label = connection?.status === 'ready' ? 'GigaChat подключён' : connection?.status === 'offline'
    ? problems[connection.code ?? ''] ?? 'GigaChat временно недоступен'
    : connection?.status === 'unconfigured' ? 'GigaChat не настроен' : 'Проверяем связь'
  const name = connection?.model
  return <div className="model-status" role="status">
    <span className={`model-dot ${connection?.status === 'ready' ? 'ready' : ''}`}/>
    <span>{name && <strong>{name} </strong>}{t(label)}{connection?.status === 'ready' && connection.local ? (" " + t("· локально")) : ''}</span>
  </div>
}

export function Assistant({ history, connection, onSettings, controls }: {
  history: HistoryItem[]; connection: ModelConnection | null; onSettings: () => void; controls?: ReactNode;
}) {
  const { t } = useLocale()
  const messages = history.slice(-24)
  return <Section title={t("Копилот")} className="assistant-panel" action={<button className="icon-button frame" onClick={onSettings} aria-label={t("Настройки ИИ")}><Icon name="settings" size={18}/></button>}>
    <div className="assistant-header"><ModelStatus connection={connection}/></div>
    {controls}
    <div className="assistant-thread">
      {!messages.length && <p className="assistant-intro">{t("Задайте вопрос или скажите, что сделать в смене.")}</p>}
      {messages.map((item, index) => <div key={`${item.ts}-${index}`} className={`message ${item.speaker === 'driver' ? 'driver-message' : 'assistant-message'}`}>
        <span>{activityName(item.speaker)}</span><p>{item.text}</p>
      </div>)}
    </div>
  </Section>
}

export function Preferences({ profile, onSave, busy }: { profile: Profile; onSave: (profile: Partial<Profile>) => void; busy: boolean }) {
  const { t } = useLocale()
  function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    const amount = (key: string) => { const value = String(form.get(key) ?? '').trim(); return value ? Number(value) : null }
    onSave({ min_fare: amount('min_fare'), max_pickup_km: amount('max_pickup_km'), cost_per_km: amount('cost_per_km') ?? profile.cost_per_km, earnings_goal: amount('earnings_goal') ?? 0, excluded_zones: String(form.get('excluded_zones') ?? '').split(/[,\n]/).map(value => value.trim()).filter(Boolean) })
  }
  return <Section title={t("Предпочтения водителя")}><form className="settings-form" onSubmit={save}>
    <label>{t("Цель выручки за смену, ₽")}<input name="earnings_goal" type="number" min="0" max="1000000" step="1" defaultValue={profile.earnings_goal ?? 3000}/></label>
    <label>{t("Минимальная цена, ₽")}<input name="min_fare" type="number" min="0" max="100000" step="1" placeholder={t("Без ограничения")} defaultValue={profile.min_fare ?? ''}/></label>
    <label>{t("Подача до, км")}<input name="max_pickup_km" type="number" min="0.1" max="100" step="0.1" placeholder={t("Без ограничения")} defaultValue={profile.max_pickup_km ?? ''}/></label>
    <label>{t("Расходы на километр, ₽")}<input name="cost_per_km" type="number" min="0" max="200" step="0.1" defaultValue={profile.cost_per_km} required /></label>
    <label>{t("Исключённые зоны")}<input name="excluded_zones" placeholder={t("Номера зон через запятую")} defaultValue={profile.excluded_zones.join(', ')} /></label>
    <div className="settings-actions"><button className="button primary" disabled={busy}><Icon name="check" size={18}/>{t("Сохранить")}</button></div>
  </form></Section>
}

export function AISettings({ state, onSave, busy, connection, onCheck }: {
  state: State; onSave: (profile: Partial<Profile>) => void; busy: boolean;
  connection: ModelConnection | null; onCheck: () => void;
}) {
  const { t, language } = useLocale()
  const { profile, diagnostics } = state
  const backends = diagnostics.stt
  const selectedProvider = backends.includes(profile.stt_provider) || profile.stt_provider === 'browser' ? profile.stt_provider : 'auto'
  function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    onSave({ stt_provider: String(form.get('stt_provider')) })
  }
  return <div className="flow"><Section title={t("Модель помощника")} action={<button className="button secondary" onClick={onCheck} disabled={!connection}><Icon name="restart" size={16}/>{t("Проверить связь")}</button>}>
    <div className="assistant-header"><ModelStatus connection={connection}/></div>
  </Section>{language === 'ru' && <Section title={t("Голос помощника")}><form className="settings-form" onSubmit={save}>
    <label>{t("Распознавание речи")}<select name="stt_provider" defaultValue={selectedProvider}><option value="auto">{t("Автоматически")}</option><option value="browser" disabled={!browserRecognitionAvailable()}>{t("Распознавание в браузере")}</option>{backends.map(provider => <option key={provider} value={provider}>{providerNames[provider] ?? provider}</option>)}</select></label>
    <p className="settings-note">{t("Команды и ответы на русском. Нажмите микрофон и скажите «Прими заказ» или «Где больше заказов?».")}</p>
    <div className="settings-actions"><button className="button primary" disabled={busy}><Icon name="check" size={18}/>{t("Сохранить")}</button></div>
  </form></Section>}</div>
}

export function Diagnostics({ state, socket }: { state: State; socket: string }) {
  const { t } = useLocale()
  const diagnostics = state.diagnostics
  const runtime = [
    ['Сервер', socket === 'live' ? 'WebSocket подключён' : 'Обновление по HTTP'],
    ['LLM', diagnostics.llm.join(', ') || 'Доступны команды по правилам'],
    ['Распознавание на сервере', diagnostics.stt.map(provider => providerNames[provider] ?? provider).join(', ') || 'Не настроено'],
    ['Распознавание в браузере', browserRecognitionAvailable() ? 'Доступно' : 'Недоступно'],
    ['Микрофон', microphoneAvailable() ? 'Доступен с разрешения' : 'Недоступен'],
    ['Озвучивание', [...(diagnostics.tts ?? []), ...(voiceAvailable() ? ['Системный голос'] : [])].join(', ') || 'Голос не найден'],
  ]
  return <div className="page-columns"><Section title={t("Подключения")}><dl className="diagnostics-list">{runtime.map(([key, value]) => <div key={key}><dt>{key}</dt><dd>{value}</dd></div>)}</dl></Section>
    <Section title={t("Замеры этой смены")}><div className="stats-strip diagnostics-stats"><Stat label={t("Команды")} value={state.stats.commands}/><Stat label={t("Средняя длина ответа")} value={number(state.stats.mean_words)} detail="слов"/><Stat label={t("Медиана голосового отклика")} value={state.stats.median_voice_ms == null ? '—' : `${number(state.stats.median_voice_ms)} мс`} /></div><p className="diagnostic-note">{t("Голосовой замер идёт от конца речи водителя до начала звучания ответа.")}</p></Section>
  </div>
}
