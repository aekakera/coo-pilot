export interface Shift {
  shift_id: string
  driver_id: string
  shift_start: string
  shift_end: string
  dataset: string
  dataset_name?: string
  demo?: boolean
}

export interface Order {
  pickup_lat?: number | null
  pickup_lon?: number | null
  destination_lat?: number | null
  destination_lon?: number | null
  order_id: string
  from_zone: string
  to_zone: string
  price: number
  pickup_m: number | null
  trip_distance_m: number | null
  trip_duration_s: number | null
  recommended_price: number | null
  score: number
  eligible: boolean
  reasons: string[]
  bid: number | null
  bid_probability: number | null
  net_hour: number | null
  net_km: number | null
  estimated_cost: number
  estimate?: {pickup_road_m: number; duration_s: number; profit: number; cost_per_km: number} | null
  source: string
  expires_at: string | null
  decision?: 'bid' | 'skip' | null
}

export interface Demand {
  zone_lat?: number | null
  zone_lon?: number | null
  zone: string
  orders: number | null
  drivers_in_feed: number | null
  average_orders: number | null
  distance_km: number | null
  slot_start: string | null
}

export interface Profile {
  min_fare: number | null
  max_pickup_km: number | null
  excluded_zones: string[]
  cost_per_km: number
  earnings_goal: number
  stt_provider: string
}

export interface ModelConnection {
  status: 'ready' | 'offline' | 'unconfigured'
  provider: string | null
  model: string | null
  local: boolean
  code?: string | null
  functions?: boolean
  streaming?: boolean
}

export interface HistoryItem {
  ts: string
  speaker: string
  order_id: string | null
  action: string
  bid: number | null
  text: string
  real_ts: string | null
  spoken: boolean
}

export interface Speech {
  id: string
  text: string
  order_id: string | null
  action: string
  expires_at: string | null
}

export interface SceneEvent {
  id: number; pickup: string; destination: string; price: number; pickup_m: number;
  distance_m: number; route_s: number; at_s: number | null;
  pickup_lat: number | null; pickup_lon: number | null; destination_lat: number | null; destination_lon: number | null;
}

export type SceneOffer = Omit<SceneEvent, 'at_s'> & {
  order_id: string; remaining_s: number; profit: number; profit_hour: number;
}

export interface SceneConfig {
  arrival_min_s: number; arrival_max_s: number; offer_ttl_s: number; trip_s: number;
  duration_s: number; max_offers: number; automatic_replies: boolean; orders: SceneEvent[];
}

export interface DemoTrip {
  order: SceneOffer; started_at_s: number; ends_at_s: number;
}

export interface SceneState {
  demo: true; run_id: string; running: boolean; elapsed_s: number; offers: SceneOffer[];
  paused?: boolean; stopped?: boolean;
  trip: (DemoTrip & { remaining_s: number }) | null; last_trip: DemoTrip | null;
  earnings: number; completed: number; automatic_replies: boolean; speech: Speech[];
  chat: { speaker: 'driver' | 'assistant'; text: string }[];
}

export interface SceneEditorState {
  revision: number; config: SceneConfig; baseline: SceneConfig; prompt: string; scene: SceneState;
}

export interface State {
  run_id?: string
  shift: Shift
  now: string
  playing: boolean
  speed: number
  zone: string | null
  progress: number
  orders: Order[]
  recommendation: Order | null
  notifications: Order[]
  demand: Demand[]
  profile: Profile
  history: HistoryItem[]
  cockpit?: Cockpit
  stats: {
    completed: number
    earnings: number | null
    commands: number
    mean_words: number | null
    median_voice_ms: number | null
  }
  diagnostics: {demo_only?: boolean; llm: string[]; stt: string[]; languages: string[]; tts?: string[]; map_provider?: '2gis' | 'osm'; route_provider?: '2gis' | 'osrm'}
  speech: Speech[]
  muted_until: string | null
}

export interface Cockpit {
  earnings: number
  goal: number
  remaining: number
  elapsed_s: number
  available: boolean
  zone: {zone: string; orders: number; historical: boolean; orders_per_driver: number | null; slot_start: string | null} | null
}

export type Period = 'day' | 'week' | 'month'
export const expenseCategories = ['fuel', 'commission', 'depreciation', 'repair', 'other'] as const
export type ExpenseCategory = typeof expenseCategories[number]
export type ExpenseInput = Record<ExpenseCategory, number | null>
export type CostBasis = 'recorded' | 'mixed' | 'estimated' | 'unknown'
export type MaintenanceKind = 'oil' | 'tires' | 'inspection' | 'other'
export interface MaintenanceItem {
  id: string
  kind: MaintenanceKind
  due_day: string
  status: 'scheduled' | 'due' | 'overdue' | 'done'
}

export interface AnalyticsReport {
  period: Period
  demo: boolean
  available: boolean
  dataset: string
  driver_id: string
  shift_id: string
  day: string
  as_of?: string
  run_id?: string
  earnings: number | null
  profit: number | null
  cost: number | null
  distance_m: number | null
  elapsed_s: number
  earnings_per_hour: number | null
  earnings_per_km: number | null
  profit_per_hour: number | null
  profit_per_km: number | null
  average_fare: number | null
  cost_basis: CostBasis
  expenses: ExpenseInput
  fuel: number | null
  expense_days: number
  estimated_days: number
  today_expense: ExpenseInput | null
  expense_revision: number
  storage_scope: string
  series: {day: string; earnings: number | null; profit: number | null; cost: number | null; cost_basis: CostBasis}[]
  rides: number
  orders: {order_id: string; shift_id: string; at: string; earnings: number; distance_m: number | null}[]
  shifts: {shift_id: string; shift_start: string; shift_end: string}[]
  tip: string
  tip_code: 'none' | 'estimated' | 'best_day'
  tip_day: string | null
  tip_profit: number | null
}

export class RequestError extends Error {
  constructor(public readonly status: number, message: string) { super(message) }
}

export async function apiResponse(path: string, init?: RequestInit): Promise<Response> {
  const response = await fetch(`/api/${path}`, { ...init, credentials: 'same-origin' })
  if (!response.ok) {
    let message = `Запрос завершился с ошибкой ${response.status}`
    try {
      const body = await response.json()
      if (typeof body.detail === 'string') message = body.detail
      if (Array.isArray(body.detail)) {
        const fields = body.detail.map((item: { loc?: unknown[] }) => item.loc?.at(-1)).filter(Boolean)
        if (fields.length) message = `Проверьте поля: ${fields.join(', ')}`
      }
    } catch {
      if (response.status >= 500) message = 'Сервер недоступен. Попробуйте ещё раз.'
    }
    throw new RequestError(response.status, message)
  }
  return response
}

export async function api<T>(path: string, init?: RequestInit): Promise<T> {
  return await (await apiResponse(path, init)).json() as T
}

export function post<T>(path: string, body: unknown, signal?: AbortSignal): Promise<T> {
  return api<T>(path, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body), signal })
}
