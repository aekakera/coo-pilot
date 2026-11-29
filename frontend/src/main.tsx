/// <reference types="vite/client" />
import { StrictMode, useEffect, useState } from 'react'
import { createRoot } from 'react-dom/client'
import App from './App'
import './styles.css'
import './offline.css'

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
  return <main className="offline-view">
    <img src="/icons/drive-192.png" width="64" height="64" alt=""/>
    <h1>Нет подключения</h1>
    <p>Когда появится интернет, здесь откроется смена с актуальными заказами.</p>
    <button className="button primary" onClick={() => window.location.reload()}>Проверить связь</button>
  </main>
}

createRoot(document.getElementById('root')!).render(<StrictMode><NetworkRoot /></StrictMode>)

if (import.meta.env.PROD && window.isSecureContext && 'serviceWorker' in navigator) {
  window.addEventListener('load', () => {
    void navigator.serviceWorker.register('/sw.js', { updateViaCache: 'none' }).catch(error => {
      console.warn('Автономный запуск недоступен.', error)
    })
  })
}
