/// <reference types="vite/client" />
import { lazy, StrictMode, Suspense, useEffect, useState } from 'react'
import { createRoot } from 'react-dom/client'
import App from './App'
import { LocaleProvider } from './locale'
import { OfflineDriver } from './OfflineDriver'
import './theme.css'
import './styles.css'
import './offline.css'
import './cockpit.css'

const semifinal = window.location.pathname === '/semifinal'
const Semifinal = lazy(() => import('./Semifinal'))

function NetworkRoot() {
  const [online, setOnline] = useState(navigator.onLine)
  useEffect(() => {
    const update = () => setOnline(navigator.onLine)
    window.addEventListener('online', update)
    window.addEventListener('offline', update)
    return () => {
      window.removeEventListener('online', update)
      window.removeEventListener('offline', update)
    }
  }, [])
  if (online) return <App />
  return <OfflineDriver retry={() => window.location.reload()}/>
}

createRoot(document.getElementById('root')!).render(<StrictMode><LocaleProvider>
  {semifinal ? <Suspense fallback={null}><Semifinal/></Suspense> : <NetworkRoot/>}
</LocaleProvider></StrictMode>)

if (!semifinal && import.meta.env.PROD && window.isSecureContext && 'serviceWorker' in navigator) {
  window.addEventListener('load', () => {
    void navigator.serviceWorker.register('/sw.js', { updateViaCache: 'none' }).catch(error => {
      console.warn('Автономный запуск недоступен.', error)
    })
  })
}
