import { useEffect, useState } from 'react'
import type { ExpenseInput, Period } from './api'
import { dayLabel, ExpenseForm, ReportHistory, ReportOverview, reportPeriods } from './FinancePanels'
import { LanguageSelect, useLocale } from './locale'
import { observeFinance, queueExpense, savedFinances } from './offlineFinance'
import { useAppearance } from './Appearance'

export function OfflineDriver({ retry }: { retry: () => void }) {
  const { t } = useLocale()
  const appearance = useAppearance()
  const [items, setItems] = useState(savedFinances)
  const [key, setKey] = useState<string>()
  const [period, setPeriod] = useState<Period>('day')
  const [editing, setEditing] = useState(false)
  const [error, setError] = useState('')
  useEffect(() => observeFinance(() => setItems(savedFinances())), [])
  const selected = items.find(item => item.key === key) ?? items[0]
  const report = selected?.reports[period] ?? selected?.reports.day ?? selected?.reports.week ?? selected?.reports.month

  function save(amounts: ExpenseInput) {
    if (!report || selected.conflict) return
    try { queueExpense(report, amounts); setEditing(false); setError('') }
    catch { setError('Не удалось сохранить расходы на устройстве.') }
  }

  return <main className="offline-driver driver-app">
    <header className="driver-header"><h1>{t('Нет подключения')}</h1><LanguageSelect/></header>
    <div className="driver-body">
      <button className="button secondary" onClick={retry}>{t('Проверить связь')}</button>
      <label className="driver-setting"><span>{t('Оформление')}</span>{appearance}</label>
      {report ? <section className="report" aria-label={t('Сохранённые отчёты')}>
        <p className="report-note">{t('Сохранённый отчёт')} · {new Date(selected.savedAt).toLocaleString('ru-RU')}</p>
        {items.length > 1 && <label className="driver-setting"><span>{t('Смена')}</span>
          <select value={selected.key} onChange={event => {
            setKey(event.target.value); setPeriod('day'); setEditing(false); setError('')
          }}>{items.map(item => {
            const snapshot = item.reports.day ?? item.reports.week ?? item.reports.month
            return snapshot && <option key={item.key} value={item.key}>{dayLabel(snapshot.day)} · № {snapshot.shift_id}{item.draft ? ' •' : ''}</option>
          })}</select>
        </label>}
        <div className="report-period" aria-label={t('Период отчёта')}>
          {reportPeriods.filter(([id]) => selected.reports[id]).map(([id, label]) => <button key={id}
            aria-pressed={report.period === id} onClick={() => { setPeriod(id); setEditing(false) }}>{t(label)}</button>)}
        </div>
        <ReportOverview report={report}/>
        <ReportHistory report={report} anonymous={!report.demo}/>
        {selected.draft && <p className="report-status" role="status">{t(selected.conflict
          ? 'Черновик сохранён. Проверьте сумму в аналитике при подключении.'
          : 'Расходы сохранены на устройстве. После подключения отправим их в эту смену.')}</p>}
        {error && <p role="alert">{t(error)}</p>}
        {editing && !selected.conflict
          ? <ExpenseForm key={selected.key} initial={selected.draft ?? report.today_expense} saving={false} submit={save} label={t('Сохранить на устройстве')}/>
          : !selected.conflict && <button className="button secondary" onClick={() => setEditing(true)}>{t(selected.draft ? 'Изменить черновик' : 'Внести расходы')}</button>}
      </section> : <p className="report-note">{t('На устройстве пока нет отчётов. Для первого отчёта подключитесь к интернету.')}</p>}
    </div>
  </main>
}
