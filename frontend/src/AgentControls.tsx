import { useLocale } from './locale'
import { useState } from 'react'
import type { FormEvent } from 'react'
import type { AgentMode, AgentPhase, AgentRules, AgentSettingsPatch, AgentStatus } from './agent'
import { Icon } from './Icon'
import { Section, time } from './Panels'
import './agent.css'

const modes = {
  manual: 'Только советы',
  confirm: 'С подтверждением',
  autonomous: 'Автоматически на тренировке',
} satisfies Record<AgentMode, string>

const phaseLabel: Record<AgentPhase, string> = {
  idle: 'Готов помочь',
  planning: 'Разбираю запрос…',
  executing: 'Выполняю…',
  verifying: 'Проверяю результат…',
  awaiting_confirmation: 'Нужно подтверждение',
  answering: 'Готовлю ответ…',
  offline: 'Модель недоступна',
  error: 'Действие не выполнено',
  stopped: 'Помощник выключен',
  autonomous: 'Автоматический режим',
}

const activityLabel = {
  verified: 'Выполнено',
  pending: 'Ожидало подтверждения',
  rejected: 'Отклонено',
  failed: 'Ошибка',
  cancelled: 'Отменено',
} satisfies Record<AgentStatus['activity'][number]['status'], string>

export function AgentControls({ status, phase, busy, canCancel, stopUnconfirmed, error, onDecide, onCancel }: {
  status: AgentStatus; phase: AgentPhase; busy: boolean; canCancel: boolean; stopUnconfirmed: boolean; error: string;
  onDecide: (id: string, accept: boolean) => void; onCancel: (stop: boolean) => void
}) {
  const { t } = useLocale()
  const pending = status.enabled && !stopUnconfirmed ? status.pending : null
  const canStop = stopUnconfirmed || status.enabled && (status.mode === 'autonomous' || canCancel || !!pending)
  const label = stopUnconfirmed ? error ? 'Остановка не подтверждена' : 'Остановка помощника' : !status.enabled ? phaseLabel.stopped
    : phase === 'idle' ? modes[status.mode] : phaseLabel[phase]
  return <section className="agent-controls" aria-label={t("Управление Копилотом")}>
    <div className="agent-state">
      <span role="status"><Icon name="wave" size={17}/>{t(label)}</span>
      {canStop && <div className="agent-actions">
        {canCancel && !stopUnconfirmed && <button type="button" className="button secondary" onClick={() => onCancel(false)}>{t("Отменить запрос")}</button>}
        <button type="button" className="button agent-stop" disabled={busy && stopUnconfirmed} onClick={() => onCancel(true)}>{t("Остановить")}</button>
      </div>}
    </div>
    {error && <p className="settings-note agent-error" role="alert">{t(error)}</p>}
    {pending && <div className="agent-confirmation">
      <p>{t(pending.summary)}</p>
      <div className="agent-actions">
        <button type="button" className="button primary" disabled={busy || pending.expires_in <= 0} onClick={() => onDecide(pending.id, true)}>{t("Подтвердить")}</button>
        <button type="button" className="button secondary" disabled={busy} onClick={() => onDecide(pending.id, false)}>{t("Отклонить")}</button>
      </div>
    </div>}
  </section>
}

const thresholds = [
  ['min_fare', 'Минимальная цена, ₽', 100_000, 1],
  ['max_pickup_km', 'Максимальная подача, км', 100, 'any'],
  ['min_net_per_km', 'Минимальный чистый доход, ₽/км', 10_000, 'any'],
  ['min_net_per_hour', 'Минимальный чистый доход, ₽/ч', 100_000, 'any'],
  ['max_trip_minutes', 'Максимальная поездка, мин', 240, 'any'],
  ['max_empty_km', 'Максимальный холостой пробег, км', 100, 'any'],
] as const satisfies readonly [keyof AgentRules, string, number, number | 'any'][]

export function AgentSettings({ status, busy, stopUnconfirmed, error, onSave }: {
  status: AgentStatus; busy: boolean; stopUnconfirmed: boolean; error: string; onSave: (patch: AgentSettingsPatch) => void;
}) {
  const { t } = useLocale()
  const [reset, setReset] = useState(false)
  function save(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const data = new FormData(event.currentTarget)
    const rules: Partial<AgentRules> = {}
    for (const [field] of thresholds) {
      const value = String(data.get(field) ?? '').trim()
      rules[field] = value === '' ? null : Number(value)
    }
    rules.preferred_zones = String(data.get('preferred_zones') ?? '').split(',').map(value => value.trim()).filter(Boolean)
    rules.auto_decline = data.has('auto_decline')
    onSave({ mode: data.get('mode') as AgentMode, enabled: data.has('enabled'), remember: data.has('remember'), rules })
  }
  return <Section title={t("Управление Копилотом")}>
    <form className="settings-form agent-settings" onSubmit={save}>
      <label>{t("Режим")}<select name="mode" defaultValue={status.mode}>
        <option value="manual">{t(modes.manual)}</option>
        <option value="confirm">{t(modes.confirm)}</option>
        <option value="autonomous">{t(modes.autonomous)}</option>
      </select></label>
      <p className="settings-note agent-mode-note">{status.configured ? '' : (t("Без модели доступны действия по правилам.") + " ")}
        {t("Автоматический режим действует в открытой симуляции, если задан хотя бы один порог.")}</p>
      <label className="agent-checkbox"><input type="checkbox" name="enabled" defaultChecked={status.enabled}/>{t("Помощник включён")}</label>
      <label className="agent-checkbox"><input type="checkbox" name="remember" defaultChecked={status.remember}/>{t("Запоминать предпочтения")}</label>
      <details className="agent-rules">
        <summary>{t("Правила выбора заказов")}</summary>
        <div className="agent-rules-grid">
          {thresholds.map(([field, label, max, step]) => <label key={field}>{t(label)}<input type="number" name={field}
            defaultValue={status.rules[field] ?? ''} min="0" max={max} step={step} placeholder={t("Без ограничения")}/></label>)}
          <label>{t("Предпочтительные зоны")}<input name="preferred_zones" defaultValue={status.rules.preferred_zones.join(', ')} placeholder={t("Через запятую")}/></label>
          <label className="agent-checkbox"><input type="checkbox" name="auto_decline" defaultChecked={status.rules.auto_decline ?? false}/>{t("Пропускать заказы вне правил")}</label>
        </div>
      </details>
      <div className="settings-actions agent-actions">
        <button className="button primary" disabled={busy || stopUnconfirmed}><Icon name="check" size={18}/>{t("Сохранить")}</button>
        {!reset && <button type="button" className="button secondary" disabled={busy || stopUnconfirmed} onClick={() => setReset(true)}>{t("Сбросить память")}</button>}
      </div>
      {reset && <div className="agent-reset">
        <p className="settings-note">{t("Будут удалены правила и переписка агента.")}</p>
        <div className="agent-actions">
          <button type="button" className="button secondary" disabled={busy || stopUnconfirmed}
            onClick={() => { onSave({ clear_memory: true }); setReset(false) }}>{t("Сбросить")}</button>
          <button type="button" className="button secondary" onClick={() => setReset(false)}>{t("Отмена")}</button>
        </div>
      </div>}
      {error && <p className="settings-note agent-error" role="alert">{error}</p>}
    </form>
    {!!status.activity.length && <details className="agent-log">
      <summary>{t("Действия Копилота")}</summary>
      <ol>{[...status.activity].sort((a, b) => b.at.localeCompare(a.at)).slice(0, 20).map((activity, index) => <li key={activity.at + index}>
        <span>{t(activity.label)}</span>
        <small>{t(activityLabel[activity.status])} · {time(activity.at)}</small>
      </li>)}</ol>
    </details>}
  </Section>
}
