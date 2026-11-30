import { useEffect, useState } from 'react'
import type { CSSProperties, FormEvent } from 'react'
import { api, post } from './api'
import type { AnalyticsReport, ExpenseInput, HistoryItem, Order, Period, State } from './api'
import { Icon } from './Icon'
import { duration, km, money, number, time, zoneName } from './Panels'

export const driverPrompts = [
  ['Сравнить заказы', 'Сравни заказы'],
  ['Куда поехать', 'Куда лучше поехать?'],
  ['Разобрать смену', 'Разбери смену'],
  ['До цели', 'Сколько осталось до цели?'],
] as const

export function ShiftBrief({ state, busy, onToggle, onGoal }: {
  state: State; busy: boolean; onToggle: () => void; onGoal: () => void
}) {
  const shift = state.cockpit
  const goal = shift?.goal ?? state.profile.earnings_goal ?? 0
  const earnings = shift?.available ? shift.earnings : state.stats.earnings
  const progress = goal > 0 && earnings !== null ? Math.min(100, 100 * earnings / goal) : null
  return <section className="shift-brief" aria-label="Текущая смена">
    <div className="brief-header">
      <span>{state.shift.demo ? <b className="demo-label">DEMO</b> : 'Смена'}<time>{time(state.now).slice(0,5)}</time></span>
      <button className="brief-toggle" disabled={busy || state.progress >= 1} onClick={onToggle}>
        <Icon name={state.playing ? 'pause' : 'play'} size={17}/>{state.progress >= 1 ? 'Завершена' : state.playing ? 'Пауза' : 'Начать смену'}
      </button>
    </div>
    <div className="brief-value"><div><small>Выручка смены</small><strong>{money(earnings)}</strong></div>
      <div><small>Время смены</small><strong>{shift?.elapsed_s ? duration(shift.elapsed_s) : '0 мин'}</strong></div></div>
    <button className="brief-goal" onClick={onGoal}>
      <span>{goal ? `Цель ${money(goal)}` : 'Задать цель'}</span>
      <span>{progress !== null && shift ? shift.remaining ? `Осталось ${money(shift.remaining)}` : 'Достигнута' : ''}<Icon name="forward" size={15}/></span>
    </button>
    {progress !== null && <div className="goal-track" role="progressbar" aria-label="Прогресс выручки" aria-valuenow={Math.round(progress)}><i style={{ transform: `scaleX(${progress / 100})` }}/></div>}
  </section>
}

export function ZoneCue({ state, onOpen }: { state: State; onOpen: () => void }) {
  const zone = state.cockpit?.zone
  if (!zone) return null
  return <button className="zone-cue" onClick={onOpen}>
    <span className="zone-mark"><Icon name="pin" size={19}/></span>
    <span><strong>{zoneName(zone.zone)}</strong><small>{zone.historical ? 'Выделяется по истории' : `${number(zone.orders)} заказов в последнем срезе`}</small></span>
    <Icon name="forward" size={18}/>
  </button>
}

export function OrderEconomics({ order, detailed = false }: { order: Order; detailed?: boolean }) {
  if (!order.estimate) return null
  const { profit, duration_s, cost_per_km } = order.estimate
  return <div className="order-economics">
    <div><span>После расходов · оценка</span><strong data-loss={profit < 0}>{money(profit)}</strong></div>
    <div><span>С подачей</span><strong>{duration(duration_s)}</strong></div>
    <div><span>После расходов за час</span><strong>{money(order.net_hour)}/ч</strong></div>
    <div><span>После расходов за километр</span><strong>{number(order.net_km)} ₽/км</strong></div>
    {detailed && <><div><span>Расходы при {number(cost_per_km)} ₽/км</span><strong>{money(order.estimated_cost)}</strong></div>
      <div><span>Дорога до подачи · оценка</span><strong>{km(order.estimate.pickup_road_m)}</strong></div></>}
  </div>
}

export function ChatThread({ history }: { history: HistoryItem[] }) {
  const messages = history.filter(item => item.action === 'command' || item.action === 'info').slice(-16)
  return <div className="assistant-thread" role="log" aria-label="Переписка о смене">
    {messages.map((item, index) => <div key={`${item.ts}-${index}`} className={`message ${item.speaker === 'driver' ? 'driver-message' : 'assistant-message'}`}>
      <span>{item.speaker === 'driver' ? 'Вы' : 'Помощник'} · {time(item.ts).slice(0,5)}</span><p>{item.text}</p>
    </div>)}
  </div>
}

const periods: [Period, string][] = [['day', 'День'], ['week', '7 дней'], ['month', '30 дней']]
const dayLabel = (date: string) => date.slice(8,10) + '.' + date.slice(5,7)

function EarningsChart({ report }: { report: AnalyticsReport }) {
  if (!report.available || report.period === 'day' || !report.series.some(d => d.earnings)) return null
  const max = Math.max(1, ...report.series.map(d => d.earnings ?? 0))
  return <figure className="earnings-chart"><figcaption>Выручка по дням</figcaption>
    <div className="earnings-bars">
      {report.series.map(d => <div key={d.day} title={`${dayLabel(d.day)} · ${money(d.earnings)}`} aria-label={`${dayLabel(d.day)} · ${money(d.earnings)}`}>
        <i style={{ '--bar-height': `${100 * (d.earnings ?? 0) / max}%` } as CSSProperties}/></div>)}
    </div>
    <div className="earnings-dates"><span>{dayLabel(report.series[0].day)}</span>{report.series.length > 1 && <span>{dayLabel(report.day)}</span>}</div>
  </figure>
}

export function AnalyticsPanel({ state, ask }: { state: State; ask?: () => void }) {
  const [period, setPeriod] = useState<Period>('day')
  const [report, setReport] = useState<AnalyticsReport | null>(null)
  const [problem, setProblem] = useState('')
  const [retry, setRetry] = useState(0)
  const [saving, setSaving] = useState(false)
  const [editing, setEditing] = useState(false)
  const [notice, setNotice] = useState('')
  const currentDay = state.now.slice(0,10)
  const { dataset, shift_id } = state.shift
  const reportTick = Math.floor((state.cockpit?.elapsed_s ?? 0) / 60)
  useEffect(() => {
    const request = new AbortController()
    setProblem('')
    void api<AnalyticsReport>(`analytics?period=${period}`, { signal: request.signal })
      .then(data => { if (!request.signal.aborted) setReport(data) })
      .catch(error => { if (!request.signal.aborted) setProblem(error.message) })
    return () => request.abort()
  }, [period, dataset, shift_id, currentDay, reportTick, state.stats.completed, state.profile.cost_per_km, retry])
  const current = report?.period === period && report.dataset === dataset && report.shift_id === shift_id && report.day === currentDay ? report : null

  async function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!current || saving) return
    const form = new FormData(event.currentTarget)
    const amount = (key: string) => form.get(key) === '' ? null : Number(form.get(key))
    const entry: ExpenseInput = { fuel: amount('fuel'), other: amount('other') }
    setSaving(true); setProblem(''); setNotice('')
    try {
      await post<AnalyticsReport>(`analytics/expenses?period=${period}`, { ...entry, dataset, shift_id, day: current.day })
      setRetry(value => value + 1)
      setEditing(false)
      setNotice('Расходы обновлены')
    } catch (error) {
      setProblem(error instanceof Error ? error.message : 'Не удалось сохранить расходы.')
    } finally { setSaving(false) }
  }

  return <section className="report" aria-label={ask ? "Аналитика водителя" : "История поездок и смен"}>
    <div className="report-nav"><div className="report-period" aria-label="Период отчёта">{periods.map(([id, label]) => <button key={id} aria-pressed={id === period} onClick={() => { setEditing(false); setNotice(''); setPeriod(id) }}>{label}</button>)}</div>
      {state.shift.demo && <b className="demo-label">DEMO</b>}</div>
    {problem && <div className="report-status" role="alert">{problem} <button className="text-button" onClick={() => setRetry(n => n + 1)}>Повторить</button></div>}
    {notice && <div className="report-status" role="status">{notice}</div>}
    {!current && !problem && <div className="report-loading" role="status">Собираем отчёт…</div>}
    {current && ask && <>
      <div className="report-overview">
        <div><span>Прибыль после расходов</span><strong>{money(current.profit)}</strong><small>{current.cost === null ? 'Расходы неизвестны' : `Расходы ${money(current.cost)}${current.estimated_days ? ' · часть рассчитана по км' : ''}`}</small></div>
        <div><span>Выручка</span><b>{money(current.earnings)}</b></div>
        <div><span>Выручка в час</span><b>{money(current.earnings_per_hour)}</b>{current.available && current.earnings_per_hour === null && <small>От 15 мин смены</small>}</div>
        <div><span>Топливо · внесено</span><b>{money(current.fuel)}</b></div>
        <div><span>Расстояние · оценка</span><b>{km(current.distance_m)}</b></div>
      </div>
      {!current.available && <p className="report-note">В этом наборе нет подтверждённых исходов заказов.</p>}
      <EarningsChart report={current}/>
      <div className="report-expenses"><div><h2>Расходы за {dayLabel(current.day)}</h2><small>За этот день они заменят расчёт по километражу.</small></div>
        <button className="button secondary" aria-expanded={editing} onClick={() => setEditing(!editing)}>{current.today_expense ? 'Изменить' : 'Внести'}</button></div>
      {editing && <form className="expenses-form" key={current.day} onSubmit={save}>
        <label>Топливо, ₽<input name="fuel" type="number" min="0" max="100000" step="1" defaultValue={current.today_expense?.fuel ?? ''}/></label>
        <label>Другие, ₽<input name="other" type="number" min="0" max="100000" step="1" defaultValue={current.today_expense?.other ?? ''}/></label>
        <p>Пустые поля вернут расчёт по километражу.</p><button className="button primary" disabled={saving}>Сохранить расходы</button>
      </form>}
      <div className="report-advice"><Icon name="wave" size={22}/><div><h2>Совет по вашим сменам</h2><p>{current.tip}</p></div><button className="text-button" onClick={ask}>В помощнике <Icon name="arrow" size={16}/></button></div>
    </>}
    {current && !ask && <>
      <details className="report-details"><summary>Смены <span>{current.shifts.length}</span></summary><ol>{current.shifts.map(s => <li key={s.shift_id}><strong>Смена № {s.shift_id}</strong><span>{dayLabel(s.shift_start.slice(0,10))} · {time(s.shift_start).slice(0,5)}–{time(s.shift_end).slice(0,5)}</span></li>)}</ol></details>
      <details className="report-details"><summary>Завершённые заказы <span>{current.rides}</span></summary>
        {current.orders.length ? <ol>{current.orders.map(o => <li key={o.shift_id + ':' + o.order_id}><div><strong>№ {o.order_id}</strong><small>{dayLabel(o.at.slice(0,10))} · {time(o.at).slice(0,5)} · {km(o.distance_m)}</small></div><b>{money(o.earnings)}</b></li>)}</ol> : <p>За выбранный период поездок нет.</p>}</details>
    </>}
  </section>
}
