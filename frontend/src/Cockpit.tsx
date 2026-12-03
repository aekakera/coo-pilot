import { useEffect, useState } from 'react'
import { api, RequestError } from './api'
import type { AnalyticsReport, ExpenseInput, HistoryItem, Order, Period, State } from './api'
import { Icon } from './Icon'
import { dayLabel, ExpenseForm, MaintenancePanel, ReportHistory, ReportOverview, reportPeriods } from './FinancePanels'
import { useLocale } from './locale'
import { expenseDraft, observeFinance, queueExpense, savedFinances, saveReport, uploadExpense } from './offlineFinance'
import { duration, km, money, number, time, zoneName } from './Panels'

export function ShiftBrief({ state, busy, onToggle, onGoal }: {
  state: State; busy: boolean; onToggle: () => void; onGoal: () => void
}) {
  const { t } = useLocale()
  const shift = state.cockpit
  const goal = shift?.goal ?? state.profile.earnings_goal ?? 0
  const earnings = shift?.available ? shift.earnings : state.stats.earnings
  const progress = goal > 0 && earnings !== null ? Math.min(100, 100 * earnings / goal) : null
  return <section className="shift-brief" aria-label={t("Текущая смена")}>
    <div className="brief-header">
      <span>{t(state.shift.demo ? "Учебная смена" : "Смена")}<time>{time(state.now).slice(0,5)}</time></span>
      <button className="brief-toggle" disabled={busy || state.progress >= 1} onClick={onToggle}>
        <Icon name={state.playing ? 'pause' : 'play'} size={17}/>{state.progress >= 1 ? t("Завершена") : state.playing ? t("Пауза") : t("Начать смену")}
      </button>
    </div>
    <div className="brief-value"><div><small>{t("Выручка смены")}</small><strong>{money(earnings)}</strong></div>
      <div><small>{t("Время смены")}</small><strong>{shift?.elapsed_s ? duration(shift.elapsed_s) : t("0 мин")}</strong></div></div>
    <button className="brief-goal" onClick={onGoal}>
      <span>{goal ? `Цель ${money(goal)}` : t("Задать цель")}</span>
      <span>{progress !== null && shift ? shift.remaining ? `Осталось ${money(shift.remaining)}` : t("Достигнута") : ''}<Icon name="forward" size={15}/></span>
    </button>
    {progress !== null && <div className="goal-track" role="progressbar" aria-label={t("Прогресс выручки")} aria-valuenow={Math.round(progress)}><i style={{ transform: `scaleX(${progress / 100})` }}/></div>}
  </section>
}

export function ZoneCue({ state, onOpen }: { state: State; onOpen: () => void }) {
  const { t } = useLocale()
  const zone = state.cockpit?.zone
  if (!zone) return null
  return <button className="zone-cue" onClick={onOpen}>
    <span className="zone-mark"><Icon name="pin" size={19}/></span>
    <span><strong>{zoneName(zone.zone)}</strong><small>{zone.historical ? t("Выделяется по истории") : `${number(zone.orders)} заказов в последнем срезе`}</small></span>
    <Icon name="forward" size={18}/>
  </button>
}

export function OrderEconomics({ order, detailed = false }: { order: Order; detailed?: boolean }) {
  const { t } = useLocale()
  if (!order.estimate) return null
  const { profit, duration_s, cost_per_km } = order.estimate
  return <div className="order-economics">
    <div><span>{t("После расходов · оценка")}</span><strong data-loss={profit < 0}>{money(profit)}</strong></div>
    <div><span>{t("С подачей")}</span><strong>{duration(duration_s)}</strong></div>
    <div><span>{t("После расходов за час")}</span><strong>{money(order.net_hour)}{t("/ч")}</strong></div>
    <div><span>{t("После расходов за километр")}</span><strong>{number(order.net_km)} {t("₽/км")}</strong></div>
    {detailed && <><div><span>{t("Расходы при")} {number(cost_per_km)} {t("₽/км")}</span><strong>{money(order.estimated_cost)}</strong></div>
      <div><span>{t("Дорога до подачи · оценка")}</span><strong>{km(order.estimate.pickup_road_m)}</strong></div></>}
  </div>
}

export function ChatThread({ history }: { history: HistoryItem[] }) {
  const { t } = useLocale()
  const messages = history.filter(item => item.action === 'command' || item.action === 'info').slice(-16)
  return <div className="assistant-thread" role="log" aria-label={t("Переписка о смене")}>
    {messages.map((item, index) => <div key={`${item.ts}-${index}`} className={`message ${item.speaker === 'driver' ? 'driver-message' : 'assistant-message'}`}>
      <span>{item.speaker === 'driver' ? t("Вы") : t("Помощник")} · {time(item.ts).slice(0,5)}</span><p>{item.text}</p>
    </div>)}
  </div>
}

export const reportQuestion = (period: Period) => 'Объясни выручку, прибыль и расходы ' + {
  day: 'за день', week: 'за неделю', month: 'за 30 дней',
}[period]

export function AnalyticsPanel({ state, ask }: { state: State; ask?: (period: Period) => void }) {
  const { t } = useLocale()
  const [period, setPeriod] = useState<Period>('day')
  const [report, setReport] = useState<AnalyticsReport | null>(null)
  const [problem, setProblem] = useState('')
  const [retry, setRetry] = useState(0)
  const [saving, setSaving] = useState(false)
  const [editing, setEditing] = useState(false)
  const [notice, setNotice] = useState('')
  const [saved, setSaved] = useState(savedFinances)
  const day = state.now.slice(0, 10)
  const { dataset, shift_id } = state.shift
  const reportTick = Math.floor((state.cockpit?.elapsed_s ?? 0) / 60)
  useEffect(() => observeFinance(() => setSaved(savedFinances())), [])
  useEffect(() => {
    const request = new AbortController()
    setProblem('')
    void api<AnalyticsReport>(`analytics?period=${period}`, { signal: request.signal })
      .then(data => {
        if (!request.signal.aborted) { setReport(data); saveReport(data) }
      })
      .catch(error => { if (!request.signal.aborted) setProblem(error.message) })
    return () => request.abort()
  }, [period, dataset, shift_id, day, state.run_id, reportTick, state.stats.completed, state.profile.cost_per_km, retry])
  const current = report?.period === period && report.dataset === dataset && report.shift_id === shift_id
    && report.day === day && report.run_id === state.run_id && (!report.as_of || report.as_of <= state.now) ? report : null
  const queued = current && saved.find(item => item.draft?.storage_scope === current.storage_scope
    && item.draft?.shift_id === shift_id && item.draft?.day === day)

  async function save(entry: ExpenseInput) {
    if (!current || saving) return
    setSaving(true); setProblem(''); setNotice('')
    let stored = false
    try {
      let draft = expenseDraft(current, entry)
      try { draft = queueExpense(current, entry); stored = true } catch { /* Online save can continue without local storage. */ }
      setReport(await uploadExpense(draft, period))
      setEditing(false)
      setNotice('Расходы обновлены')
    } catch (error) {
      if (error instanceof RequestError && (error.status === 409 || error.status === 422)) {
        setProblem(error.message); setEditing(false); setRetry(value => value + 1)
      } else if (stored) {
        setNotice('Расходы сохранены на устройстве. После подключения отправим их в эту смену.')
        setEditing(false)
      } else setProblem('Не удалось сохранить расходы.')
    } finally { setSaving(false) }
  }

  return <section className="report" aria-label={t(ask ? 'Аналитика водителя' : 'История поездок и смен')}>
    <div className="report-nav"><div className="report-period" aria-label={t('Период отчёта')}>
      {reportPeriods.map(([id, label]) => <button key={id} aria-pressed={id === period}
        onClick={() => { setEditing(false); setNotice(''); setPeriod(id) }}>{t(label)}</button>)}
      </div>{state.shift.demo && <b className="demo-label">{t("Учебные данные")}</b>}
    </div>
    {problem && <div className="report-status" role="alert">{t(problem)} <button className="text-button" onClick={() => setRetry(n => n + 1)}>{t('Повторить')}</button></div>}
    {notice && <div className="report-status" role="status">{t(notice)}</div>}
    {!current && !problem && <div className="report-loading" role="status">{t('Собираем отчёт…')}</div>}
    {current && ask && <>
      <ReportOverview report={current}/>
      <div className="report-expenses"><div><h2>{t('Расходы за')} {dayLabel(current.day)}</h2>
        <small>{t('Внесённые расходы заменят оценку за этот день.')}</small></div>
        <button className="button secondary" aria-expanded={editing}
          onClick={() => setEditing(!editing)}>{t(queued?.draft ? 'Проверить черновик' : current.today_expense ? 'Изменить' : 'Внести')}</button>
      </div>
      {queued?.draft && <p className="report-note" role="status">{t(queued.conflict
        ? 'Серверный отчёт изменился. Сверьте черновик с текущими расходами и сохраните снова.'
        : 'Черновик расходов ожидает синхронизации.')}</p>}
      {editing && <ExpenseForm key={current.day} initial={queued?.draft ?? current.today_expense} saving={saving} submit={entry => void save(entry)}/>}
      <MaintenancePanel key={[current.storage_scope, state.run_id].join(':')} report={current}/>
      <div className="report-advice"><Icon name="wave" size={22}/><div>
        <h2>{t('Совет по вашим сменам')}</h2><p>{t(current.tip_code === 'estimated' ? 'Проверьте расходы за дни с поездками.'
          : current.tip_code === 'best_day' ? 'Сравните поездки по расстоянию до подачи.' : 'Для анализа нужны подтверждённые поездки.')}</p>
        </div><button className="text-button" onClick={() => ask(period)}>{t('В помощнике')} <Icon name="arrow" size={16}/></button>
      </div>
    </>}
    {current && !ask && <ReportHistory report={current}/>}
  </section>
}
