import { createContext, useContext, useEffect, useState } from 'react'
import type { ReactNode } from 'react'
import { sakha } from './sah'

export type AppLanguage = 'ru' | 'sah'
type Voice = 'auto' | 'device'

function stored(key: string) {
  try { return localStorage.getItem('drive-' + key) } catch { return null }
}

function store(key: string, value: string) {
  try { localStorage.setItem('drive-' + key, value) } catch { /* The preference still applies in this tab. */ }
}

const defaultName = 'Копилот'
const speedOptions = [.85, 1, 1.12, 1.25] as const
const voiceNames = [defaultName, 'Помощник', 'Ассистент'] as const
type VoiceName = typeof voiceNames[number]
type VoiceSpeed = typeof speedOptions[number]
const translateRu = (text: string) => text
const translateSah = (text: string) => sakha[text] ?? text

function usePreferences() {
  const [language, chooseLanguage] = useState<AppLanguage>(() => stored('language') === 'sah' ? 'sah' : 'ru')
  const [driving, setDriving] = useState(() => stored('driving') === 'yes')
  const [voice, selectVoice] = useState<Voice>(() => stored('voice-choice') === 'device' ? 'device' : 'auto')
  const [voiceSpeed, selectVoiceSpeed] = useState<VoiceSpeed>(() => {
    const saved = Number(stored('voice-speed'))
    return speedOptions.find(speed => speed === saved) ?? 1.12
  })
  const [voiceName, selectVoiceName] = useState<VoiceName>(() => voiceNames.find(name => name === stored('voice-name')) ?? defaultName)
  const [wakeRequired, setWakeRequired] = useState(() => stored('voice-wake') === 'yes')
  useEffect(() => { document.documentElement.lang = language }, [language])
  return {
    language, chooseLanguage(next: AppLanguage) { chooseLanguage(next); store('language', next) },
    driving, setDriving(next: boolean) { setDriving(next); store('driving', next ? 'yes' : 'no') },
    voice, selectVoice(next: Voice) { selectVoice(next); store('voice-choice', next) },
    voiceSpeed, selectVoiceSpeed(next: VoiceSpeed) { selectVoiceSpeed(next); store('voice-speed', String(next)) },
    voiceName, selectVoiceName(next: VoiceName) { selectVoiceName(next); store('voice-name', next) },
    wakeRequired, setWakeRequired(next: boolean) { setWakeRequired(next); store('voice-wake', next ? 'yes' : 'no') },
    t: language === 'sah' ? translateSah : translateRu,
  }
}

const LocaleContext = createContext<ReturnType<typeof usePreferences> | null>(null)

export function LocaleProvider({ children }: { children: ReactNode }) {
  const prefs = usePreferences()
  return <LocaleContext.Provider value={prefs}>{children}</LocaleContext.Provider>
}

export function useLocale() {
  const prefs = useContext(LocaleContext)
  if (!prefs) throw new Error('LocaleProvider is required.')
  return prefs
}

export function LanguageSelect() {
  const { language, chooseLanguage, t } = useLocale()
  return <select className="theme-select" aria-label={t('Язык')} value={language} onChange={event => {
    chooseLanguage(event.target.value === 'sah' ? 'sah' : 'ru')
  }}>
    <option value="ru" lang="ru">Русский</option>
    <option value="sah" lang="sah">Саха тыла</option>
  </select>
}

export function VoicePreferences() {
  const prefs = useLocale()
  const { t } = prefs
  if (prefs.language === 'sah') return <p className="report-note">{t('Голос на саха тыла недоступен. Используйте чат.')}</p>
  return <div className="voice-preferences">
    <label className="driver-setting"><span>Имя для обращения</span>
      <select value={prefs.voiceName} onChange={event => prefs.selectVoiceName(event.target.value as VoiceName)}>
        {voiceNames.map(name => <option key={name}>{name}</option>)}
      </select>
    </label>
    <label className="driver-setting"><span>Голос ответа</span>
      <select value={prefs.voice} onChange={event => prefs.selectVoice(event.target.value as Voice)}>
        <option value="auto">Автоматически</option><option value="device">Русский голос устройства</option>
      </select>
    </label>
    <label className="driver-setting"><span>Скорость речи</span>
      <select value={prefs.voiceSpeed} onChange={event => prefs.selectVoiceSpeed(Number(event.target.value) as VoiceSpeed)}>
        {speedOptions.map(speed => <option key={speed} value={speed}>{speed}×</option>)}
      </select>
    </label>
    <label className="driver-setting"><span>Начинать фразу с имени</span>
      <input type="checkbox" checked={prefs.wakeRequired} onChange={event => prefs.setWakeRequired(event.target.checked)}/>
    </label>
  </div>
}
