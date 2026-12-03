import { useLocale } from './locale'
import { useCallback, useEffect, useRef, useState } from 'react'
import L from 'leaflet'
import 'leaflet/dist/leaflet.css'
import './DriverMap.css'
import type { Order, State } from './api'
import { Icon } from './Icon'

type Point = L.LatLngTuple
type Road = { points: Point[]; km: number; minutes: number; provider: '2gis' | 'osrm' }
const overview: Point = [62.027, 129.733]
const config = import.meta.env
const tileUrl = config.VITE_MAP_TILE_URL || 'https://tile.openstreetmap.org/{z}/{x}/{y}.png'
const router = config.VITE_MAP_ROUTER || 'https://routing.openstreetmap.de/routed-car'
const attribution = '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a>'
let lastRouteAt = 0

function point(lat?: number | null, lon?: number | null): Point | null {
  return typeof lat === 'number' && Math.abs(lat) <= 90 && typeof lon === 'number' && Math.abs(lon) <= 180 ? [lat, lon] : null
}

function label(text: string) {
  const node = document.createElement('span')
  node.textContent = text
  return node
}

function pin(layer: L.LayerGroup, location: Point, text: string, color: string) {
  L.circleMarker(location, { radius: 8, color: 'white', weight: 3, fillOpacity: 1, fillColor: color })
    .bindTooltip(label(text)).addTo(layer)
}

function roadResult(coordinates: unknown, metres: number, seconds: number, provider: Road['provider']): Road {
  if (!Array.isArray(coordinates) || coordinates.length < 2 || !Number.isFinite(metres) ||
      !Number.isFinite(seconds) || metres < 0 || seconds < 0) throw new Error('Invalid route')
  const points = coordinates.map(pair => {
    if (!Array.isArray(pair)) throw new Error('Invalid route point')
    const xy = point(pair[0], pair[1])
    if (!xy) throw new Error('Invalid route point')
    return xy
  })
  return { points, km: metres / 1000, minutes: Math.max(1, Math.round(seconds / 60)), provider }
}

async function twoGisRoute(path: string, signal: AbortSignal): Promise<Road> {
  const points = path.split(';').map(pair => {
    const [lon, lat] = pair.split(',').map(Number)
    return { lat, lon }
  })
  const response = await fetch('/api/map/route', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ points }), signal,
  })
  if (!response.ok) throw new Error('2GIS routing unavailable')
  const route = await response.json()
  return roadResult(route.points, route.distance_m, route.duration_s, '2gis')
}

async function openRoute(path: string, signal: AbortSignal): Promise<Road> {
  const response = await fetch(router + '/route/v1/driving/' + path + '?overview=full&geometries=geojson', { signal, credentials: 'omit' })
  if (!response.ok) throw new Error('OSRM routing unavailable')
  const data = await response.json()
  const route = data.routes?.[0]
  if (data.code !== 'Ok' || !Array.isArray(route?.geometry?.coordinates)) throw new Error('Invalid OSRM result')
  return roadResult(route.geometry.coordinates.map((pair: unknown) =>
    Array.isArray(pair) ? [pair[1], pair[0]] : null), route.distance, route.duration, 'osrm')
}

export function DriverMap({ state, order, compact = false, overviewOnly = false, promptLocation = true, tripProgress, tripExpanded = false }: {
  state: State; order?: Order | null; compact?: boolean; overviewOnly?: boolean; promptLocation?: boolean; tripProgress?: number; tripExpanded?: boolean;
}) {
  const has2Gis = state.diagnostics.map_provider === '2gis'
  const training = !!state.shift.demo
  return <MapPanel key={state.shift.dataset + ':' + state.shift.shift_id + ':' + has2Gis} demand={tripProgress == null ? state.demand : []} order={order} compact={compact} has2Gis={has2Gis}
    overviewOnly={overviewOnly} training={training} has2GisRouting={state.diagnostics.route_provider === '2gis'}
    selectedZone={tripProgress == null ? state.cockpit?.zone?.zone : undefined}
    orders={tripProgress == null ? state.orders : []} tripProgress={tripProgress} tripExpanded={tripExpanded} promptLocation={promptLocation}/>
}

function MapPanel({ demand, order, compact, training, selectedZone, orders, has2Gis, has2GisRouting, overviewOnly, tripProgress, tripExpanded, promptLocation }: {
  demand: State['demand']; order?: Order | null; compact: boolean; training: boolean; selectedZone?: string; orders: Order[]; has2Gis: boolean;
  has2GisRouting: boolean; overviewOnly: boolean;
  tripProgress?: number; tripExpanded: boolean; promptLocation: boolean;
}) {
  const { t } = useLocale()
  const isTrip = tripProgress != null
  const container = useRef<HTMLDivElement>(null)
  const locationPrompt = useRef<HTMLDialogElement>(null)
  const map = useRef<L.Map | null>(null)
  const request = useRef<AbortController | null>(null)
  const tripMarker = useRef<L.Marker | null>(null)
  const gpsWatch = useRef<number | null>(null)
  const centerGps = useRef(false)
  const [expanded, setExpanded] = useState(!compact && !overviewOnly)
  const [manual, setManual] = useState<{ start: Point | null; end: Point | null } | null>(null)
  const [gps, setGps] = useState<Point | null>(null)
  const [gpsPending, setGpsPending] = useState(false)
  const [showDemand, setShowDemand] = useState(!compact && !isTrip)
  const [road, setRoad] = useState<Road | null>(null)
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')
  const [tileError, setTileError] = useState(false)
  const [tileProvider, setTileProvider] = useState(has2Gis ? '2gis' : 'osm')
  const start = manual ? manual.start : point(order?.pickup_lat, order?.pickup_lon)
  const end = manual ? manual.end : point(order?.destination_lat, order?.destination_lon)
  const canSendRoute = training || isTrip || !!manual
  const startKey = start?.join(',') ?? ''
  const endKey = end?.join(',') ?? ''
  const routePath = start && end ? [start, end].map(([lat, lon]) => `${lon.toFixed(6)},${lat.toFixed(6)}`).join(';') : ''
  const routeTooShort = !!(start && end && L.latLng(start).distanceTo(end) < 10)
  const geoDemand = demand.flatMap(d => {
    const xy = point(d.zone_lat, d.zone_lon)
    return xy && d.orders != null ? [{ xy, name: d.zone, orders: d.orders }] : []
  })
  const demandKey = JSON.stringify(geoDemand)
  const selectedPoint = demand.find(d => d.zone === selectedZone)
  const zoneKey = JSON.stringify(point(selectedPoint?.zone_lat, selectedPoint?.zone_lon))
  const nearby = orders.filter(o => o.order_id !== order?.order_id && !o.decision).slice(0, 6)
    .flatMap(o => point(o.pickup_lat, o.pickup_lon) ? [{ xy: point(o.pickup_lat, o.pickup_lon)!, price: o.price, id: o.order_id }] : [])
  const nearbyKey = JSON.stringify(nearby)
  const initial = useRef<Point>(start || end || point(selectedPoint?.zone_lat, selectedPoint?.zone_lon) || geoDemand[0]?.xy || overview)
  const [initialView, setInitialView] = useState(!start && !end && !geoDemand.length)

  useEffect(() => {
    if (!container.current) return
    const instance = L.map(container.current, { zoomControl: false, scrollWheelZoom: false, attributionControl: false })
      .setView(initial.current, 13)
    map.current = instance
    L.control.attribution({ prefix: false }).addTo(instance)
    if (overviewOnly) instance.attributionControl?.setPosition('bottomleft')
    L.control.zoom({position:'topright', zoomInTitle:'Приблизить', zoomOutTitle:'Отдалить'}).addTo(instance)
    const makeTiles = (use2Gis: boolean) => L.tileLayer(use2Gis
      ? '/api/map/tiles/{z}/{x}/{y}.png' + (window.devicePixelRatio >= 1.5 ? '?hd=1' : '') : tileUrl, {
      attribution: use2Gis ? '&copy; 2ГИС' : attribution, maxZoom: 19, minZoom: 2,
      referrerPolicy: 'strict-origin-when-cross-origin',
    }).on('tileload', () => setTileError(false))
    let activeTiles = makeTiles(has2Gis)
    let failures = 0
    let fallback = false
    activeTiles.on('tileerror', () => {
      if (!has2Gis || fallback) { setTileError(true); return }
      if (++failures < 3) return
      fallback = true
      activeTiles.remove()
      setTileProvider('osm')
      activeTiles = makeTiles(false).on('tileerror', () => setTileError(true)).addTo(instance)
    }).addTo(instance)
    const observer = new ResizeObserver(() => {
      if (map.current === instance) instance.invalidateSize({ pan: false })
    })
    observer.observe(container.current)
    instance.on('dragstart', () => setInitialView(false))
    return () => {
      observer.disconnect()
      tripMarker.current = null
      map.current = null
      instance.stop().remove()
      request.current?.abort()
      if (gpsWatch.current !== null) navigator.geolocation.clearWatch(gpsWatch.current)
    }
  }, [has2Gis, overviewOnly])

  useEffect(() => {
    if (tripExpanded) map.current?.scrollWheelZoom.enable()
    else map.current?.scrollWheelZoom.disable()
  }, [tripExpanded, has2Gis])

  useEffect(() => {
    const dialog = locationPrompt.current
    if (overviewOnly && promptLocation && dialog && !localStorage.getItem('copilot-location-explained') && !dialog.open) {
      dialog.showModal()
    }
  }, [overviewOnly, promptLocation])

  useEffect(() => {
    const instance = map.current
    if (!instance || !showDemand) return
    const layer = L.layerGroup().addTo(instance)
    const zones = JSON.parse(demandKey) as typeof geoDemand
    const max = zones.reduce((n, z) => Math.max(n, z.orders), 1)
    for (const z of zones) {
      const intensity = z.orders / max
      L.circleMarker(z.xy, {radius: 8 + 17 * intensity, className:'map-zone', fillColor:'#146414', color:'#146414', weight:1, fillOpacity:0.1 + 0.45 * intensity})
        .bindTooltip(label('Зона ' + z.name + ' · заказов ' + z.orders)).addTo(layer)
    }
    return () => { layer.remove() }
  }, [demandKey, showDemand])

  useEffect(() => {
    const instance = map.current
    if (!instance) return
    const layer = L.layerGroup().addTo(instance)
    for (const mark of JSON.parse(nearbyKey) as typeof nearby) {
      L.circleMarker(mark.xy, { radius: 5, weight: 2, color: '#fff', fillColor: '#373c46', fillOpacity: 1 })
        .bindTooltip(label(`Заказ № ${mark.id} · ${mark.price} ₽`)).addTo(layer)
    }
    const zone = JSON.parse(zoneKey) as Point | null
    if (zone && selectedZone) {
      L.circleMarker(zone, { radius: 10, weight: 2, color: '#146414', fillColor: '#96ea28', fillOpacity: .82 })
        .bindTooltip(label('Зона ' + selectedZone)).addTo(layer)
    }
    return () => { layer.remove() }
  }, [nearbyKey, zoneKey, selectedZone])

  useEffect(() => {
    const instance = map.current
    if (!instance) return
    const layer = L.layerGroup().addTo(instance)
    if (gps) pin(layer, gps, 'Вы здесь', '#1675bd')
    return () => { layer.remove() }
  }, [gps])

  useEffect(() => {
    const instance = map.current
    if (!instance) return
    const layer = L.layerGroup().addTo(instance)
    if (start) pin(layer, start, manual ? 'Начало маршрута' : 'Подача', '#146414')
    if (end) pin(layer, end, manual ? 'Конец маршрута' : 'Назначение', '#373c46')
    if (!manual && start && end) instance.fitBounds([start, end], { padding: [24, 24], maxZoom: 15, animate: false })
    else if (!manual && (start || end)) instance.setView((start || end)!, 15, { animate: false })
    request.current?.abort()
    setRoad(null)
    setLoading(false)
    setError('')
    return () => { layer.remove(); request.current?.abort() }
  }, [startKey, endKey, Boolean(manual)])

  useEffect(() => {
    const instance = map.current
    if (!instance) return
    const points = road?.points ?? (isTrip && start && end ? [start, end] : null)
    if (!points) return
    const border = L.polyline(points, { className:'map-path-border', color:'#fff', weight:9, interactive:false, opacity:.95, dashArray: road ? undefined : '6 8' }).addTo(instance)
    const line = L.polyline(points, { className:'map-path', color:'#146414', weight:5, opacity:1, dashArray: road ? undefined : '6 8', interactive:false }).addTo(instance)
    instance.fitBounds(line.getBounds(), { padding: [35, 38], maxZoom: 16, animate: false })
    return () => { line.remove(); border.remove() }
  }, [road, isTrip, startKey, endKey])

  useEffect(() => {
    const instance = map.current
    if (!instance || tripProgress == null || !start || !end) return
    const points = road?.points ?? [start, end]
    const position = Math.min(points.length - 1, Math.max(0, tripProgress * (points.length - 1)))
    const index = Math.min(points.length - 2, Math.floor(position))
    const first = points[index], last = points[index + 1]
    const ratio = position - index
    const location: Point = [first[0] + (last[0] - first[0]) * ratio, first[1] + (last[1] - first[1]) * ratio]
    if (tripMarker.current) tripMarker.current.setLatLng(location)
    else {
      const arrow = document.createElement('span')
      tripMarker.current = L.marker(location, { icon: L.divIcon({ className: 'ride-map-marker', html: arrow,
          iconSize: [28, 28], iconAnchor: [14, 14] }), title: 'Учебная поездка', zIndexOffset: 500 }).addTo(instance)
    }
    const angle = Math.atan2(last[1] - first[1], last[0] - first[0]) * 180 / Math.PI
    tripMarker.current.getElement()?.style.setProperty('--ride-bearing', angle + 'deg')
  }, [tripProgress, road, startKey, endKey])

  function showTripRoute() {
    if (!start || !end || !map.current) return
    map.current.fitBounds(road?.points ?? [start, end], { padding: [35, 38], maxZoom: 16,
      animate: !window.matchMedia('(prefers-reduced-motion: reduce)').matches })
  }

  function locate() {
    if (!navigator.geolocation || !window.isSecureContext) { setError('Для геолокации нужен HTTPS и доступ к местоположению.'); return }
    if (gps) { map.current?.setView(gps, 16); return }
    if (gpsWatch.current !== null) return
    centerGps.current = true
    setGpsPending(true)
    setError('')
    gpsWatch.current = navigator.geolocation.watchPosition(result => {
      const here: Point = [result.coords.latitude, result.coords.longitude]
      setGps(here)
      setGpsPending(false)
      if (centerGps.current) { map.current?.setView(here, 16); centerGps.current = false; setInitialView(false) }
    }, problem => {
      setError(problem.code === 1 ? 'Доступ к геолокации закрыт в настройках устройства.' : 'Устройство пока не определило местоположение.')
      setGpsPending(false)
      if (gpsWatch.current !== null) navigator.geolocation.clearWatch(gpsWatch.current)
      gpsWatch.current = null
    }, { enableHighAccuracy:true, timeout:12000, maximumAge:10000 })
  }

  function dismissLocation() {
    localStorage.setItem('copilot-location-explained', '1')
    locationPrompt.current?.close()
  }

  function pick(field: 'start' | 'end') {
    const center = map.current?.getCenter()
    if (center) setManual({ ...(manual ?? (training || isTrip ? { start, end } : { start: null, end: null })),
      [field]: [center.lat, center.lng] })
  }

  const buildRoute = useCallback(async () => {
    if (!canSendRoute || !routePath || (request.current && !request.current.signal.aborted)) return
    if (routeTooShort) { setError('Разнесите начало и конец маршрута минимум на 10 метров.'); return }
    if (Date.now() - lastRouteAt < 1100) { setError('Повторите запрос через секунду.'); return }
    lastRouteAt = Date.now()
    request.current?.abort()
    const controller = new AbortController()
    request.current = controller
    const timeout = window.setTimeout(() => controller.abort('timeout'), 12000)
    setLoading(true)
    setRoad(null)
    setError('')
    try {
      if (has2GisRouting && (training || isTrip)) {
        try {
          setRoad(await twoGisRoute(routePath, controller.signal))
          return
        } catch {
          if (controller.signal.aborted) throw controller.signal.reason
        }
      }
      setRoad(await openRoute(routePath, controller.signal))
    } catch {
      if (!controller.signal.aborted || controller.signal.reason === 'timeout') setError('Не удалось построить маршрут. Проверьте сеть и близость точек к дороге.')
    } finally {
      clearTimeout(timeout)
      if (controller === request.current) {
        request.current = null
        setLoading(false)
      }
    }
  }, [canSendRoute, has2GisRouting, isTrip, routePath, routeTooShort, training])

  const hasManualPoints = !!manual
  useEffect(() => {
    if (!expanded || !(training || isTrip) || hasManualPoints || !routePath || routeTooShort) return
    const timer = window.setTimeout(buildRoute, Math.max(0, 1150 - (Date.now() - lastRouteAt)))
    return () => window.clearTimeout(timer)
  }, [expanded, training, isTrip, hasManualPoints, routePath, routeTooShort, buildRoute])

  return <section aria-label={t("Рабочая карта")} className={'driver-map ' + (overviewOnly ? 'map-live' : expanded ? 'map-expanded' : 'map-compact')}>
    <div className="map-stage">
      <div ref={container} className="map-canvas" aria-label={tileProvider === '2gis' ? t("Интерактивная карта 2ГИС") : t("Интерактивная карта OpenStreetMap")}/>
      {!expanded && initialView && <span className="map-overview">{t("Якутск · обзор")}</span>}
      {expanded && !isTrip && <span aria-hidden="true" className="map-crosshair"/>}
      {isTrip ? <><span className="map-overview">{road ? (road.provider === '2gis' ? 'Маршрут · 2ГИС' : 'Маршрут · OSRM') : t("Схема маршрута")}</span>
        {start && end && <button className="map-trip-fit" onClick={showTripRoute} title={t("Показать весь маршрут")} aria-label={t("Показать весь маршрут")}><Icon name="pin" size={19}/></button>}</>
        : <button type="button" className="map-location" onClick={locate} aria-label={t("Моё местоположение")} disabled={gpsPending}><Icon name="pin" size={20}/></button>}
      {compact && <button type="button" className="map-expand" aria-expanded={expanded} onClick={() => setExpanded(!expanded)}>{expanded ? t("Свернуть") : t("Карта")} <Icon name="chevron" size={14}/></button>}
    </div>
    {tileError && <p className="map-message" role="status">{t("Подложка карты недоступна. Проверьте интернет.")}</p>}
    {error && <p className="map-message" role="alert">{t(error)}</p>}
    {overviewOnly && <dialog ref={locationPrompt} className="map-location-dialog" aria-labelledby="map-location-title"
      onCancel={dismissLocation}>
      <span className="map-location-badge" aria-hidden="true"><Icon name="pin" size={25}/></span>
      <small>{t("Точная геолокация")}</small>
      <h2 id="map-location-title">{t("Получайте заказы рядом")}</h2>
      <p>{t("Разрешите доступ, чтобы показать ваше положение и маршрут подачи, когда у заказа есть координаты.")}</p>
      <button className="driver-cta" onClick={() => { dismissLocation(); locate() }}>{t("Разрешить геолокацию")}</button>
      <button className="map-location-later" onClick={dismissLocation}>{t("Не сейчас")}</button>
    </dialog>}
    {expanded && !isTrip && <div className="map-details">
      <div className="map-heading"><strong>{manual ? t("Свой маршрут") : start || end ? t("Маршрут заказа") : t("Свой маршрут")}</strong><span>{road ? (road.provider === '2gis' ? '2ГИС' : 'OSRM') : initialView ? t("Обзор Якутска") : t("Автомобиль")}</span></div>
      {!canSendRoute && <p>{t("Для маршрута выберите две точки на карте.")}</p>}
      {!(start && end) && <p>{t("Совместите перекрестие с точкой на карте и выберите начало или конец.")}</p>}
      <div className="map-actions"><button onClick={() => pick('start')}>{start ? t("Сменить начало") : t("Начало здесь")}</button><button onClick={() => pick('end')}>{end ? t("Сменить конец") : t("Конец здесь")}</button>{manual && <button onClick={() => setManual(null)}>{t("Сбросить")}</button>}</div>
      <button className="map-route" onClick={buildRoute} disabled={!canSendRoute || !start || !end || loading}>{loading ? t("Строим маршрут…") : road ? t("Обновить маршрут") : t("Построить маршрут")}</button>
      {road && <p className="map-result" role="status"><strong>{road.km < 1 ? Math.round(road.km * 1000) + (" " + t("м")) : road.km.toLocaleString('ru-RU', { maximumFractionDigits:1 }) + (" " + t("км"))}</strong> {t("· около")} {road.minutes} {t("мин без учёта пробок")}</p>}
      {geoDemand.length > 0 ? <label><input type="checkbox" checked={showDemand} onChange={e => setShowDemand(e.target.checked)}/> {t("Спрос по зонам ·")} {geoDemand.length}</label> : <div className="map-simulation"><strong>{t("Спрос в симуляции")}</strong><span>{t("Зоны без координат")}</span><ul>{demand.slice(0, 3).map(d => <li key={d.zone}>{t("Зона")} {d.zone}<b>{d.orders ?? '—'}</b></li>)}</ul>{demand.length > 0 && <small>{t("Заказы за последний опубликованный интервал")}</small>}</div>}
    </div>}
  </section>
}
