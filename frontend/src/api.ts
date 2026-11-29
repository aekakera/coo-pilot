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
  stt_provider: string
}

export interface ModelConnection {
  status: 'ready' | 'offline' | 'unconfigured'
  provider: string | null
  model: string | null
  local: boolean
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

export interface State {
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
  stats: {
    completed: number
    earnings: number | null
    commands: number
    mean_words: number | null
    median_voice_ms: number | null
  }
  diagnostics: {demo_only?: boolean; llm: string[]; stt: string[]; languages: string[]; tts?: string[]}
  speech: Speech[]
  muted_until: string | null
}

export async function api<T>(path: string, init?: RequestInit): Promise<T> {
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
    throw new Error(message)
  }
  return await response.json() as T
}

export function post<T>(path: string, body: unknown): Promise<T> {
  return api<T>(path, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) })
}
