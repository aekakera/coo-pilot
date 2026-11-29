import type { ReactNode } from 'react'

const drawing = {
  brand: <path d="m12 6 6.5 11-6.5-2-6.5 2Z" fill="currentColor" strokeWidth="0"/>,
  bell: <><path d="M5 17h14l-2-3V9a5 5 0 0 0-10 0v5zM10 20c1 1 3 1 4 0"/></>,
  back: <path d="m14 5-7 7 7 7"/>,
  forward: <path d="m9 5 7 7-7 7"/>,
  wave: <path d="M3 10v4m4-8v12m5-15v18m5-15v12m4-8v4" strokeWidth="2.2"/>,
  keyboard: <><rect x="2" y="5" width="20" height="14" rx="3"/><path d="M6 9h.1m4 0h.1m4 0h.1m4 0h.1M6 12h.1m4 0h.1m4 0h.1m4 0h.1M8 15h8"/></>,
  phone: <><rect x="7" y="3" width="10" height="18" rx="2"/><path d="M11 17.5h2"/></>,
  user: <><circle cx="12" cy="8" r="3"/><path d="M5 20v-1.5a4.5 4.5 0 0 1 4.5-4.5h5a4.5 4.5 0 0 1 4.5 4.5V20"/></>,
  wheel: <><circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="2.5"/><path d="m3.5 9 6.2 2m10.8-2-6.2 2M12 14.5V21"/></>,
  list: <><rect x="4" y="5" width="16" height="14" rx="2"/><path d="M8 10h8m-8 4h5"/></>,
  chart: <><path d="M4 4v16h16M8 15l3-4 3 2 5-6"/><path d="M15 7h4v4"/></>,
  history: <><path d="M3 12a9 9 0 1 1 3 6.7M3 7v5h5m4-5v5l3 2"/></>,
  settings: <><path d="M4 7h16M4 12h16M4 17h16"/><path strokeWidth="3.3" d="M9 5.8v2.4m6 2.6v2.4m-5 2.6v2.4"/></>,
  activity: <><rect x="3" y="5" width="18" height="14" rx="2"/><path d="M5.5 12h3l2-3 2.5 6 2-3h3.5"/></>,
  mic: <><rect x="9" y="3" width="6" height="12" rx="3"/><path d="M6 11v1a6 6 0 0 0 12 0v-1m-6 7v3m-3 0h6"/></>,
  speaker: <><path d="M4 9h4l5-4v14l-5-4H4zM17 9a4 4 0 0 1 0 6m2-8a7 7 0 0 1 0 10"/></>,
  mute: <><path d="M4 9h4l5-4v14l-5-4H4zm12 1 5 5m0-5-5 5"/></>,
  play: <path d="m8 5 12 7-12 7z" fill="currentColor" strokeWidth="0"/>,
  pause: <path d="M9 5v14m6-14v14" strokeWidth="2.7"/>,
  restart: <><path d="M3 12a9 9 0 1 1 3 6.7M3 7v5h5"/></>,
  download: <><path d="M12 3v12m-4-4 4 4 4-4M5 16v4h14v-4"/></>,
  upload: <><path d="M12 15V3m-4 4 4-4 4 4M5 16v4h14v-4"/></>,
  arrow: <path d="M4 12h15m-6-6 6 6-6 6"/>,
  send: <><path d="m3 4 18 8-18 8 4-8zM7 12h14"/></>,
  chevron: <path d="m7 10 5 5 5-5"/>,
  pin: <><path d="M12 21s6-5.1 6-11a6 6 0 1 0-12 0c0 5.9 6 11 6 11z"/><circle cx="12" cy="10" r="2"/></>,
  route: <><circle cx="5" cy="17" r="2"/><circle cx="19" cy="7" r="2"/><path d="M7 17h7a2.5 2.5 0 0 0 0-5h-4a2.5 2.5 0 0 1 0-5h7"/></>,
  clock: <><circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/></>,
  check: <path d="m5 12 4 4 10-10"/>,
  next: <><path d="m5 6 8 6-8 6zM18 6v12"/></>,
  bot: <><rect x="4" y="7" width="16" height="13" rx="3"/><path d="M12 4v3m-4 5v2m8-2v2"/></>,
  menu: <path d="M4 6h16M4 12h16M4 18h16"/>,
  close: <path d="m6 6 12 12m0-12L6 18"/>,
  alert: <><path d="M12 3 2.8 20h18.4zM12 9v4m0 3v.1"/></>,
  circle: <circle cx="12" cy="12" r="9"/>,
  flag: <path d="M5 21V4h14l-3 4 3 4H5"/>,
  bolt: <path d="m13 2-8 12h6l-1 8 9-12h-6z"/>,
} satisfies Record<string, ReactNode>

export type IconName = keyof typeof drawing

export function Icon({ name, size = 20 }: { name: IconName; size?: number }) {
  return <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">{drawing[name]}</svg>
}
