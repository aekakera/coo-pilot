import { useEffect, useState } from 'react'
import type { CSSProperties, FormEvent } from 'react'
import { api, expenseCategories, post } from './api'
import type { AnalyticsReport, ExpenseCategory, ExpenseInput, MaintenanceItem, MaintenanceKind } from './api'
import { Icon } from './Icon'
import { useLocale } from './locale'
import { km, money, time } from './Panels'

const expenseLabels: Record<ExpenseCategory, string> = {
  fuel: 'Топливо', commission: 'Комиссия', depreciation: 'Амортизация', repair: 'Ремонт', other: 'Другие расходы',
}
const costBasis = {
  recorded: 'По учтённым расходам', estimated: 'Расходы оценены по пробегу',
  mixed: 'Часть расходов оценена по пробегу', unknown: 'Расходы неизвестны',
}
const maintenanceLabels: Record<MaintenanceKind, string> = {
  oil: 'Замена масла', tires: 'Шины', inspection: 'Техосмотр', other: 'Другое обслуживание',
}
const deadlines = { scheduled: 'Запланировано', due: 'Сегодня', overdue: 'Просрочено', done: 'Выполнено' }

export const reportPeriods = [['day', 'День'], ['week', '7 дней'], ['month', '30 дней']] as const
export const dayLabel = (date: string) => date.slice(8, 10) + '.' + date.slice(5, 7)
const rubles = new Intl.NumberFormat('ru-RU', { style: 'currency', currency: 'RUB', minimumFractionDigits: 0, maximumFractionDigits: 2 })
const amount = (value: number | null | undefined) => value == null ? '—' : rubles.format(value)

export function ReportOverview({ report }: { report: AnalyticsReport }) {
  const { t } = useLocale()
  const costNote = report.rides === 0 && report.expense_days === 0 && report.available
    ? 'Поездок и записей расходов пока нет.' : costBasis[report.cost_basis] ?? costBasis.unknown
  return <>
    <div className="report-overview">
      <div><span>{t('Прибыль после расходов')}</span><strong>{amount(report.profit)}</strong><small>{t(costNote)}</small></div>
      <div><span>{t('Выручка')}</span><b>{amount(report.earnings)}</b></div>
      <div><span>{t('Расходы')}</span><b>{amount(report.cost)}</b></div>
    </div>
    {!report.available && <p className="report-note">{t('В этом наборе нет подтверждённых исходов заказов.')}</p>}
    <ExpenseChart report={report}/>
    <details className="report-details"><summary>{t('Показатели работы')}</summary><dl className="finance-breakdown">
      <div><dt>{t('Выручка в час')}</dt><dd>{amount(report.earnings_per_hour)}</dd></div>
      <div><dt>{t('Прибыль в час')}</dt><dd>{amount(report.profit_per_hour)}</dd></div>
      <div><dt>{t('Выручка за км')}</dt><dd>{amount(report.earnings_per_km)}</dd></div>
      <div><dt>{t('Прибыль за км')}</dt><dd>{amount(report.profit_per_km)}</dd></div>
      <div><dt>{t('Средняя цена заказа')}</dt><dd>{amount(report.average_fare)}</dd></div>
      <div><dt>{t('Расстояние')} · {t('оценка')}</dt><dd>{km(report.distance_m)}</dd></div>
    </dl>{report.available && report.earnings_per_hour == null && <p>{t('От 15 мин смены')}</p>}</details>
    <details className="report-details"><summary>{t('Учтённые расходы')}</summary><dl className="finance-breakdown">
      {expenseCategories.map(key => <div key={key}><dt>{t(expenseLabels[key])}</dt><dd>{amount(report.expenses?.[key])}</dd></div>)}
    </dl></details>
  </>
}

function ExpenseChart({ report }: { report: AnalyticsReport }) {
  const { t } = useLocale()
  if (report.period === 'day' || !report.series.some(entry => entry.earnings || entry.cost)) return null
  const max = Math.max(1, ...report.series.flatMap(entry => [entry.earnings ?? 0, entry.cost ?? 0]))
  return <figure className="earnings-chart" data-week={report.period === 'week'}>
    <figcaption>{t('Выручка и расходы по дням')}</figcaption>
    <div className="finance-legend"><span>{t('Выручка')}</span><span>{t('Расходы')}</span></div>
    <div className="earnings-bars">
      {report.series.map(entry => {
        const label = `${dayLabel(entry.day)} · ${t('Выручка')} ${amount(entry.earnings)} · ${t('Расходы')} ${amount(entry.cost)}`
        return <div key={entry.day} title={label} aria-label={label} role="img">
          <time className="finance-week-day" dateTime={entry.day}>{dayLabel(entry.day)}</time>
          <div className="finance-cost-pair">
            {[entry.earnings, entry.cost].map((value, i) => <i key={i} style={{ '--bar-size': `${100 * (value ?? 0) / max}%` } as CSSProperties}/>)}
          </div>
          <span className="finance-week-amount">{amount(entry.earnings)}</span>
        </div>
      })}
    </div>
    <div className="earnings-dates"><span>{dayLabel(report.series[0].day)}</span><span>{dayLabel(report.day)}</span></div>
  </figure>
}

export function ExpenseForm({ initial, saving, submit, label }: {
  initial: ExpenseInput | null; saving: boolean; submit: (entry: ExpenseInput) => void; label?: string
}) {
  const { t } = useLocale()
  function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const form = new FormData(event.currentTarget)
    const fields = expenseCategories.map(key => [key, form.get(key) === '' ? null : Number(form.get(key))] as const)
    submit(Object.fromEntries(fields) as ExpenseInput)
  }
  return <form className="expenses-form" onSubmit={save}>
    {expenseCategories.map(key => <label key={key}>{t(expenseLabels[key])}, ₽
      <input name={key} type="number" inputMode="decimal" min="0" max="100000" step=".01" defaultValue={initial?.[key] ?? ''}/>
    </label>)}
    <p>{t('Пустые поля оставляют статью неизвестной. Если все поля пусты, используется оценка по пробегу.')}</p>
    <button className="button primary" disabled={saving}>{label ?? t('Сохранить расходы')}</button>
  </form>
}

export function ReportHistory({ report, anonymous = false }: { report: AnalyticsReport; anonymous?: boolean }) {
  const { t } = useLocale()
  return <>
    <details className="report-details"><summary>{t('Смены')} <span>{report.shifts.length}</span></summary>
      <ol>{report.shifts.map(shift => <li key={shift.shift_id}><strong>{t('Смена')} № {shift.shift_id}</strong>
        <span>{dayLabel(shift.shift_start)} · {time(shift.shift_start).slice(0, 5)}–{time(shift.shift_end).slice(0, 5)}</span></li>)}</ol>
    </details>
    <details className="report-details"><summary>{t('Завершённые заказы')} <span>{report.rides}</span></summary>
      {report.orders.length ? <ol>{report.orders.map(order => <li key={order.shift_id + ':' + order.order_id}>
        <div><strong>{anonymous ? t('Поездка') : '№ ' + order.order_id}</strong><small>{dayLabel(order.at)} · {time(order.at).slice(0, 5)} · {km(order.distance_m)}</small></div><b>{money(order.earnings)}</b>
      </li>)}</ol> : <p>{t('За выбранный период поездок нет.')}</p>}
    </details>
  </>
}

export function MaintenancePanel({ report }: { report: AnalyticsReport }) {
  const { t } = useLocale()
  const [items, setItems] = useState<MaintenanceItem[]>([])
  const [problem, setProblem] = useState('')
  const [busy, setBusy] = useState(false)
  const [retry, setRetry] = useState(0)
  const { storage_scope, day } = report
  useEffect(() => {
    const request = new AbortController()
    void api<{items: MaintenanceItem[]}>('analytics/maintenance', { signal: request.signal })
      .then(data => { if (!request.signal.aborted) setItems(data.items) })
      .catch(() => { if (!request.signal.aborted) setProblem('Не удалось открыть список обслуживания.') })
    return () => request.abort()
  }, [storage_scope, day, retry])

  async function change(endpoint: string, patch: object) {
    if (busy) return
    setBusy(true); setProblem('')
    try {
      const result = await post<{items: MaintenanceItem[]}>(endpoint, { ...patch, storage_scope })
      setItems(result.items)
    } catch (error) {
      setProblem(error instanceof Error ? error.message : 'Не удалось сохранить напоминание.')
    } finally { setBusy(false) }
  }

  function create(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const fields = new FormData(event.currentTarget)
    void change('analytics/maintenance', {
      kind: fields.get('kind'), due_day: fields.get('due'), operation_id: crypto.randomUUID(),
    })
  }

  const due = items.filter(item => item.status === 'due' || item.status === 'overdue').length
  return <details className="report-details">
    <summary>{t('Обслуживание автомобиля')}{due > 0 && <span className="finance-due">{due} · {t('Пора обслужить')}</span>}</summary>
    {problem && <p role="alert">{t(problem)} <button className="text-button" onClick={() => { setProblem(''); setRetry(n => n + 1) }}>{t('Повторить')}</button></p>}
    {items.length > 0 && <ol>{items.map(item => <li key={item.id}>
      <div><strong>{t(maintenanceLabels[item.kind])}</strong>
        <small>{item.due_day} · {t(deadlines[item.status])}</small></div>
      {item.status !== 'done' && <button className="button secondary" disabled={busy}
        onClick={() => void change(`analytics/maintenance/${item.id}/complete`, {})}>{t('Отметить выполненным')}</button>}
    </li>)}</ol>}
    <form className="expenses-form maintenance-form" onSubmit={create}>
      <label>{t('Вид обслуживания')}<select name="kind">{Object.entries(maintenanceLabels).map(([id, label]) => <option value={id} key={id}>{t(label)}</option>)}</select></label>
      <label>{t('Дата')}<input type="date" name="due" required defaultValue={day}/></label>
      <button className="button secondary" disabled={busy}><Icon name="bell" size={16}/>{t('Добавить напоминание')}</button>
    </form>
  </details>
}
