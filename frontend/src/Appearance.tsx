import { useEffect, useState } from 'react'
import { Icon } from './Icon'
import { useLocale } from './locale'

type Theme = 'dark' | 'light' | 'night' | 'system'
const darkQuery = '(prefers-color-scheme: dark)'

export function useAppearance() {
  const { t } = useLocale()
  const [theme, setTheme] = useState<Theme>(() => {
    const saved = localStorage.getItem('drive-theme-choice')
    return saved === 'light' || saved === 'night' || saved === 'system' ? saved : 'dark'
  })
  useEffect(() => {
    const system = matchMedia(darkQuery)
    function sync() {
      const dark = theme === 'night' || theme === 'dark' || (theme === 'system' && system.matches)
      document.documentElement.dataset.theme = dark ? 'dark' : 'light'
      document.documentElement.dataset.night = String(theme === 'night')
      document.querySelector('meta[name="theme-color"]')?.setAttribute('content', theme === 'night' ? '#1e2426' : dark ? '#373c46' : '#ffffff')
    }
    sync()
    system.addEventListener('change', sync)
    return () => system.removeEventListener('change', sync)
  }, [theme])
  return <select className="theme-select" aria-label={t('Оформление')} value={theme} onChange={e => {
    const next = e.target.value as Theme
    localStorage.setItem('drive-theme-choice', next)
    setTheme(next)
  }}>
    <option value="dark">{t('Тёмное')}</option>
    <option value="light">{t('Светлое')}</option>
    <option value="night">{t('Ночное')}</option>
    <option value="system">{t('Как в системе')}</option>
  </select>
}

const installed = () => matchMedia('(display-mode: standalone)').matches ||
  !!(navigator as Navigator & { standalone?: boolean }).standalone

export function InstallOptions({ showWebLink = false }: { showWebLink?: boolean }) {
  const { t } = useLocale()
  return <div className="install-options">
    {showWebLink && <a href="/app"><Icon name="phone" size={20}/>{t("Открыть веб-приложение")}<Icon name="forward" size={16}/></a>}
    {!installed() && <details>
      <summary><Icon name="phone" size={20}/>{t("Установить на iPhone")}<Icon name="forward" size={16}/></summary>
      <p>{t("Откройте")} <a href="/app">{t("приложение")}</a> {t("в Safari. Нажмите «Поделиться» → «На экран „Домой“» → «Добавить».")}</p>
    </details>}
    <a href="/download/android">
      <Icon name="download" size={20}/>{t("Скачать для Android")}<Icon name="forward" size={16}/>
    </a>
  </div>
}
