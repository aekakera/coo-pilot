import { useEffect, useState } from 'react'
import { Icon } from './Icon'

type Theme = 'dark' | 'light' | 'system'
const darkQuery = '(prefers-color-scheme: dark)'

export function useAppearance() {
  const [theme, setTheme] = useState<Theme>(() => {
    const saved = localStorage.getItem('drive-theme')
    return saved === 'light' || saved === 'system' ? saved : 'dark'
  })
  useEffect(() => {
    const system = matchMedia(darkQuery)
    function sync() {
      const dark = theme === 'dark' || (theme === 'system' && system.matches)
      document.documentElement.dataset.theme = dark ? 'dark' : 'light'
      document.querySelector('meta[name="theme-color"]')?.setAttribute('content', dark ? '#373c46' : '#f4f5f7')
    }
    sync()
    localStorage.setItem('drive-theme', theme)
    system.addEventListener('change', sync)
    return () => system.removeEventListener('change', sync)
  }, [theme])
  return <select className="theme-select" aria-label="Оформление" value={theme} onChange={e => setTheme(e.target.value as Theme)}>
    <option value="dark">Тёмное</option>
    <option value="light">Светлое</option>
    <option value="system">Как в системе</option>
  </select>
}

const installed = () => matchMedia('(display-mode: standalone)').matches ||
  !!(navigator as Navigator & { standalone?: boolean }).standalone

export function InstallOptions({ showWebLink = false }: { showWebLink?: boolean }) {
  return <div className="install-options">
    {showWebLink && <a href="/app"><Icon name="phone" size={20}/>Открыть веб-приложение<Icon name="forward" size={16}/></a>}
    {!installed() && <details>
      <summary><Icon name="phone" size={20}/>Установить на iPhone<Icon name="forward" size={16}/></summary>
      <p>Откройте <a href="/app">приложение</a> в Safari. Нажмите «Поделиться» → «На экран „Домой“» → «Добавить».</p>
    </details>}
    <a href="https://github.com/aekakera/drive-copilot/releases/latest/download/DriveCopilot.apk">
      <Icon name="download" size={20}/>Скачать для Android<Icon name="forward" size={16}/>
    </a>
  </div>
}
