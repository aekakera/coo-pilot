import { useCallback, useEffect, useRef, useState } from 'react'
import { api, apiResponse } from './api'
import type { SceneState, Speech, State } from './api'
import type { AppLanguage } from './locale'

export type AgentMode = 'manual' | 'confirm' | 'autonomous'
export type AgentScope = 'scene' | 'replay'
export type AgentScreen = 'shift' | 'orders' | 'history' | 'assistant' | 'profile' | 'scene' | 'editor'
export type AgentPhase = 'idle' | 'planning' | 'executing' | 'verifying' | 'awaiting_confirmation'
  | 'answering' | 'offline' | 'error' | 'stopped' | 'autonomous'

export interface AgentRules {
  min_fare: number | null
  max_pickup_km: number | null
  min_net_per_km: number | null
  min_net_per_hour: number | null
  max_trip_minutes: number | null
  max_empty_km: number | null
  preferred_zones: string[]
  auto_decline?: boolean
}

export interface AgentStatus {
  configured: boolean
  model: string | null
  mode: AgentMode
  enabled: boolean
  remember: boolean
  rules: AgentRules
  phase: AgentPhase
  pending: { id: string; summary: string; expires_in: number } | null
  activity: { at: string; label: string; status: 'verified' | 'pending' | 'rejected' | 'failed' | 'cancelled' }[]
  notice: { id: string; text: string } | null
}

export type AgentSettingsPatch = Partial<Pick<AgentStatus, 'mode' | 'enabled' | 'remember'>> & {
  rules?: Partial<AgentRules>
  clear_memory?: boolean
}

export type AgentViewEffect =
  | { id: string; name: 'navigate'; screen: AgentScreen }
  | { id: string; name: 'show_order' | 'show_route'; order_id: string }

export interface AgentResult {
  text: string
  language: AppLanguage
  source: 'gigachat' | 'rules' | 'unavailable'
  speech?: Speech | null
  state?: State
  scene?: SceneState
  agent: AgentStatus
  effects?: (AgentViewEffect | { id: string; name: 'copy_prompt'; text: string })[]
}

interface AgentTurn {
  turn_id: string
  text: string
  order_id?: string
  real_ts?: string
  scope: AgentScope
  screen: AgentScreen
  language: AppLanguage
}

type AgentEvent =
  | { type: 'phase'; phase: AgentPhase }
  | { type: 'result'; result: AgentResult }
  | { type: 'error'; detail: string }
type ResultHandler = (result: AgentResult, signal: AbortSignal) => void | Promise<void>
type OperationKind = 'turn' | 'decision' | 'settings' | 'cancel'
interface Operation {
  kind: OperationKind
  controller: AbortController
  turnId?: string
  stop?: boolean
}

function jsonRequest(body: unknown, signal: AbortSignal): RequestInit {
  return { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal }
}

function eventFromFrame(frame: string): AgentEvent | undefined {
  const data = frame.split(/\r?\n/).filter(line => line.startsWith('data:'))
    .map(line => line.slice(5).trimStart()).join('\n')
  if (!data) return
  const event = JSON.parse(data) as AgentEvent
  if (event.type === 'error') throw new Error(event.detail)
  return event
}

async function streamTurn(turn: AgentTurn, signal: AbortSignal, onPhase: (phase: AgentPhase) => void) {
  const request = jsonRequest(turn, signal)
  const response = await apiResponse('agent/run', {
    ...request, headers: { ...request.headers, Accept: 'text/event-stream' },
  })
  if (!response.headers.get('content-type')?.includes('text/event-stream')) {
    return await response.json() as AgentResult
  }
  if (!response.body) throw new Error('Ответ прервался. Повторите запрос.')
  const reader = response.body.getReader()
  const decoder = new TextDecoder()
  let buffer = ''
  try {
    while (true) {
      const { done, value } = await reader.read()
      buffer += decoder.decode(value, { stream: !done })
      let end = /\r?\n\r?\n/.exec(buffer)
      while (end) {
        const event = eventFromFrame(buffer.slice(0, end.index))
        buffer = buffer.slice(end.index + end[0].length)
        if (event?.type === 'result') return event.result
        if (event?.type === 'phase') onPhase(event.phase)
        end = /\r?\n\r?\n/.exec(buffer)
      }
      if (done) {
        const event = eventFromFrame(buffer)
        if (event?.type === 'result') return event.result
        throw new Error('Ответ прервался. Повторите запрос.')
      }
    }
  } finally {
    void reader.cancel().catch(() => undefined)
    reader.releaseLock()
  }
}

export function useAgent(active: boolean, scope: AgentScope) {
  const [snapshots, setSnapshots] = useState<Partial<Record<AgentScope, AgentStatus | null>>>({})
  const [phase, setPhase] = useState<AgentPhase | null>(null)
  const [operation, setOperation] = useState<OperationKind | null>(null)
  const [error, setError] = useState('')
  const [stopUnconfirmed, setStopUnconfirmed] = useState(false)
  const current = useRef<Operation | null>(null)
  const revision = useRef(0)
  const stopRequested = useRef(false)
  const status = snapshots[scope] ?? null
  const checked = snapshots[scope] !== undefined
  const record = useCallback((key: AgentScope, next: AgentStatus) => {
    setSnapshots(previous => ({ ...previous, [key]: next }))
  }, [])

  useEffect(() => {
    if (!active) return
    let activePoll: AbortController | null = null
    let timer = 0
    let mounted = true
    async function poll() {
      if (!mounted) return
      let delay = 1400
      if (!current.current && !stopRequested.current && !document.hidden) {
        const mark = revision.current
        const controller = new AbortController()
        activePoll = controller
        const timeout = window.setTimeout(() => controller.abort(), 5000)
        try {
          const next = await api<AgentStatus>(`agent?scope=${scope}`, { signal: controller.signal })
          if (mounted && mark === revision.current && !controller.signal.aborted) record(scope, next)
        } catch {
          delay = 6000
          if (mounted) setSnapshots(previous => previous[scope] !== undefined ? previous : { ...previous, [scope]: null })
        }
        finally {
          window.clearTimeout(timeout)
        }
      }
      if (mounted) timer = window.setTimeout(poll, delay)
    }
    void poll()
    return () => {
      mounted = false
      activePoll?.abort()
      window.clearTimeout(timer)
    }
  }, [active, record, scope])

  useEffect(() => () => current.current?.controller.abort(), [])

  const perform = useCallback(async (next: Operation, task: (signal: AbortSignal) => Promise<void>) => {
    if (current.current && next.kind !== 'cancel') return
    if (current.current?.kind === 'cancel' && (!next.stop || current.current.stop)) return
    current.current?.controller.abort()
    revision.current++
    current.current = next
    const { signal } = next.controller
    setOperation(next.kind)
    setPhase(next.kind === 'turn' ? 'planning' : null)
    setError('')
    let timedOut = false
    const timer = window.setTimeout(() => {
      timedOut = true
      next.controller.abort()
    }, next.kind === 'turn' ? 27000 : 8500)
    try {
      await task(signal)
      return !signal.aborted
    }
    catch (problem) {
      if (!signal.aborted || timedOut) {
        setError(next.kind === 'cancel' && stopRequested.current
          ? 'Связь прервалась. Повторите остановку.'
          : timedOut ? 'Копилот не ответил вовремя. Повторите вопрос.'
          : problem instanceof Error ? problem.message : 'Запрос не выполнен. Попробуйте ещё раз.')
      }
    } finally {
      window.clearTimeout(timer)
      if (current.current === next) {
        current.current = null
        setOperation(null)
        setPhase(null)
      }
    }
  }, [])

  const run = useCallback((turn: AgentTurn, onResult: ResultHandler) => perform({
    kind: 'turn', controller: new AbortController(), turnId: turn.turn_id,
  }, async signal => {
    const result = await streamTurn(turn, signal, next => { if (!signal.aborted) setPhase(next) })
    if (signal.aborted) return
    record(turn.scope, result.agent)
    await onResult(result, signal)
  }), [perform, record])

  const decide = useCallback((confirmation_id: string, accept: boolean, onResult: ResultHandler) => perform({
    kind: 'decision', controller: new AbortController(),
  }, async signal => {
    const result = await api<AgentResult>('agent/decision', jsonRequest({ confirmation_id, accept }, signal))
    if (signal.aborted) return
    record(scope, result.agent)
    await onResult(result, signal)
  }), [perform, record, scope])

  const save = useCallback((patch: AgentSettingsPatch) => perform({
    kind: 'settings', controller: new AbortController(),
  }, async signal => {
    const next = await api<AgentStatus>('agent/settings', jsonRequest({ ...patch, scope }, signal))
    if (!signal.aborted) record(scope, next)
  }), [perform, record, scope])

  const cancel = useCallback((stop: boolean) => {
    if (current.current?.kind === 'cancel' && (!stop || current.current.stop)) return
    const turn_id = current.current?.turnId
    if (stop) {
      stopRequested.current = true
      setStopUnconfirmed(true)
    }
    return perform({ kind: 'cancel', controller: new AbortController(), stop }, async signal => {
      const next = await api<AgentStatus>('agent/cancel', jsonRequest({ turn_id, stop }, signal))
      if (signal.aborted) return
      record(scope, next)
      if (stop) {
        if (next.enabled) throw new Error('Помощник ещё включён.')
        const other = scope === 'scene' ? 'replay' : 'scene'
        setSnapshots(previous => previous[other] ? {
          ...previous, [other]: { ...previous[other], enabled: false, phase: 'stopped', pending: null, notice: null },
        } : previous)
        stopRequested.current = false
        setStopUnconfirmed(false)
      }
    })
  }, [perform, record, scope])

  const acknowledge = useCallback(async (scope: AgentScope, id: string, applied: boolean, signal: AbortSignal) => {
    const next = await api<AgentStatus>('agent/effect', jsonRequest({ id, applied }, signal))
    if (!signal.aborted) record(scope, next)
  }, [record])

  return {
    status, checked, phase: phase ?? status?.phase ?? 'idle', operation, error, stopUnconfirmed,
    blocked: stopUnconfirmed || status?.enabled === false, run, decide, save, cancel, acknowledge,
  }
}
