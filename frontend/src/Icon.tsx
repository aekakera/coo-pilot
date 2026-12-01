import type { ReactNode } from 'react'

// Lucide geometry from 44bfe3f3ba0ec3667e1d282aa639e9f1c9bfb975 (see public/licenses/lucide.txt).
const drawing = {
  brand: <path d="m12 6 6.5 11-6.5-2-6.5 2Z" fill="currentColor" strokeWidth="0"/>,
  bell: <><path d="M10.268 21a2 2 0 0 0 3.464 0"/><path d="M3.262 15.326A1 1 0 0 0 4 17h16a1 1 0 0 0 .74-1.673C19.41 13.956 18 12.499 18 8A6 6 0 0 0 6 8c0 4.499-1.411 5.956-2.738 7.326"/></>,
  back: <path d="m14 5-7 7 7 7"/>,
  forward: <path d="m9 18 6-6-6-6"/>,
  wave: <><path d="M2 10v3"/><path d="M6 6v11"/><path d="M10 3v18"/><path d="M14 8v7"/><path d="M18 5v13"/><path d="M22 10v3"/></>,
  keyboard: <><rect x="2" y="5" width="20" height="14" rx="3"/><path d="M6 9h.1m4 0h.1m4 0h.1m4 0h.1M6 12h.1m4 0h.1m4 0h.1m4 0h.1M8 15h8"/></>,
  phone: <><rect x="7" y="3" width="10" height="18" rx="2"/><path d="M11 17.5h2"/></>,
  user: <><circle cx="12" cy="8" r="3"/><path d="M5 20v-1.5a4.5 4.5 0 0 1 4.5-4.5h5a4.5 4.5 0 0 1 4.5 4.5V20"/></>,
  wheel: <><circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="2.5"/><path d="m3.5 9 6.2 2m10.8-2-6.2 2M12 14.5V21"/></>,
  list: <><rect x="4" y="5" width="16" height="14" rx="2"/><path d="M8 10h8m-8 4h5"/></>,
  chart: <><path d="M12 16v5"/><path d="M16 14.639V21"/><path d="M20 10.656V21"/><path d="m22 3-8.646 8.646a.5.5 0 0 1-.708 0L9.354 8.354a.5.5 0 0 0-.707 0L2 15"/><path d="M4 18.463V21"/><path d="M8 14.656V21"/></>,
  history: <><path d="M3 12a9 9 0 1 1 3 6.7M3 7v5h5m4-5v5l3 2"/></>,
  settings: <><path d="M10 5H3"/><path d="M12 19H3"/><path d="M14 3v4"/><path d="M16 17v4"/><path d="M21 12h-9"/><path d="M21 19h-5"/><path d="M21 5h-7"/><path d="M8 10v4"/><path d="M8 12H3"/></>,
  activity: <><rect x="3" y="5" width="18" height="14" rx="2"/><path d="M5.5 12h3l2-3 2.5 6 2-3h3.5"/></>,
  mic: <><path d="M12 19v3"/><path d="M19 10v2a7 7 0 0 1-14 0v-2"/><rect x="9" y="2" width="6" height="13" rx="3"/></>,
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
  expand: <path d="M8 3H5a2 2 0 0 0-2 2v3m13-5h3a2 2 0 0 1 2 2v3M3 16v3a2 2 0 0 0 2 2h3m8 0h3a2 2 0 0 0 2-2v-3"/>,
  collapse: <path d="M3 8h3a2 2 0 0 0 2-2V3m8 0v3a2 2 0 0 0 2 2h3M3 16h3a2 2 0 0 1 2 2v3m8 0v-3a2 2 0 0 1 2-2h3"/>,
  pin: <><path d="M12 21s6-5.1 6-11a6 6 0 1 0-12 0c0 5.9 6 11 6 11z"/><circle cx="12" cy="10" r="2"/></>,
  route: <><path d="M9 5h8.5a1 1 0 010 7h-11a1 1 0 000 7H15"/><circle cx="18" cy="19" r="3"/><circle cx="6" cy="5" r="3"/></>,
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
  car: <><path d="m21 8-2 2-1.5-3.7A2 2 0 0 0 15.646 5H8.4a2 2 0 0 0-1.903 1.257L5 10 3 8"/><path d="M7 14h.01"/><path d="M17 14h.01"/><rect width="18" height="8" x="3" y="10" rx="2"/><path d="M5 18v2"/><path d="M19 18v2"/></>,
  chat: <path d="M2.992 16.342a2 2 0 0 1 .094 1.167l-1.065 3.29a1 1 0 0 0 1.236 1.168l3.413-.998a2 2 0 0 1 1.099.092 10 10 0 1 0-4.777-4.719"/>,
  more: <><circle cx="12" cy="12" r="1"/><circle cx="19" cy="12" r="1"/><circle cx="5" cy="12" r="1"/></>,
  up: <><path d="m5 12 7-7 7 7"/><path d="M12 19V5"/></>,
  navigation: <polygon points="3 11 22 2 13 21 11 13 3 11"/>,
} satisfies Record<string, ReactNode>

export type IconName = keyof typeof drawing

export function Icon({ name, size = 20 }: { name: IconName; size?: number }) {
  return <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.7" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">{drawing[name]}</svg>
}
