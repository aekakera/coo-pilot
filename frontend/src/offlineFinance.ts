import { api, post, RequestError } from './api'
import type { AnalyticsReport, ExpenseInput, Period } from './api'

type Scope = Pick<AnalyticsReport, 'storage_scope' | 'dataset' | 'shift_id' | 'day'>
export type ExpenseDraft = Scope & ExpenseInput & { operation_id: string; expected_revision: number; observed_at?: string }
export interface SavedFinance {
  key: string
  reports: Partial<Record<Period, AnalyticsReport>>
  draft?: ExpenseDraft
  conflict?: boolean
  savedAt: number
}

const PREFIX = 'drive-finance-v1:'
const UPDATED = 'drive-finance-updated'
const keyFor = (scope: Scope) => [scope.storage_scope, scope.dataset, scope.shift_id, scope.day].join(':')

function read(key: string) {
  try { return JSON.parse(localStorage.getItem(PREFIX + key) || 'null') as SavedFinance | null } catch { return null }
}

function write(item: SavedFinance) {
  localStorage.setItem(PREFIX + item.key, JSON.stringify(item))
  window.dispatchEvent(new Event(UPDATED))
}

export function observeFinance(update: () => void) {
  window.addEventListener(UPDATED, update)
  window.addEventListener('storage', update)
  return () => { window.removeEventListener(UPDATED, update); window.removeEventListener('storage', update) }
}

export function savedFinances() {
  try {
    return Object.keys(localStorage).filter(key => key.startsWith(PREFIX))
      .map(key => read(key.slice(PREFIX.length))).filter((item): item is SavedFinance => item !== null)
      .sort((a, b) => b.savedAt - a.savedAt)
  } catch { return [] }
}

function copyReport(report: AnalyticsReport) {
  // Keep the figures, dates and counts. Hide identifiers from private orders in the saved copy.
  const orders = report.demo ? report.orders : report.orders.map((order, index) => ({ ...order, order_id: String(index + 1) }))
  return { ...report, driver_id: '', orders }
}

export function saveReport(report: AnalyticsReport) {
  if (!report.storage_scope) return
  const key = keyFor(report)
  const item: SavedFinance = read(key) ?? { key, reports: {}, savedAt: 0 }
  const old = item.reports[report.period]
  if (old && old.run_id === report.run_id && old.expense_revision > report.expense_revision) return
  try {
    write({ ...item, savedAt: Date.now(), reports: { ...item.reports, [report.period]: copyReport(report) } })
    for (const expired of savedFinances().filter(entry => !entry.draft).slice(12)) localStorage.removeItem(PREFIX + expired.key)
  } catch { /* The online report is still available when local storage is full or disabled. */ }
}

export function expenseDraft(report: AnalyticsReport, amounts: ExpenseInput): ExpenseDraft {
  const { storage_scope, dataset, shift_id, day, expense_revision, as_of } = report
  return { ...amounts, storage_scope, dataset, shift_id, day,
    operation_id: crypto.randomUUID(), expected_revision: expense_revision, observed_at: as_of }
}

export function queueExpense(report: AnalyticsReport, amounts: ExpenseInput) {
  const key = keyFor(report)
  const item = read(key) ?? { key, reports: { [report.period]: copyReport(report) }, savedAt: Date.now() }
  const draft = expenseDraft(report, amounts)
  write({ ...item, draft, conflict: false })
  return draft
}

function finishDraft(draft: ExpenseDraft, conflict: boolean) {
  const item = read(keyFor(draft))
  if (item?.draft?.operation_id !== draft.operation_id) return
  write({ ...item, draft: conflict ? draft : undefined, conflict })
}

export async function uploadExpense(draft: ExpenseDraft, period: Period = 'day') {
  let report
  try { report = await post<AnalyticsReport>(`analytics/expenses?period=${period}`, draft) }
  catch (error) {
    if (error instanceof RequestError && (error.status === 409 || error.status === 422)) finishDraft(draft, true)
    throw error
  }
  saveReport(report)
  finishDraft(draft, false)
  return report
}

let sync: Promise<void> | null = null

export async function syncExpenses(currentReport?: AnalyticsReport) {
  if (!savedFinances().some(item => item.draft && !item.conflict)) return
  if (sync) return sync
  sync = (async () => {
    const current = currentReport ?? await api<AnalyticsReport>('analytics?period=day')
    saveReport(current)
    const item = read(keyFor(current))
    if (!item?.draft || item.conflict || item.draft.observed_at && current.as_of && item.draft.observed_at > current.as_of) return
    await uploadExpense(item.draft)
  })()
  try { await sync } finally { sync = null }
}
