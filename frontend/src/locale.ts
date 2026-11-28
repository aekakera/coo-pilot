import { createContext, useContext } from 'react'

export const Locale = createContext<Record<string, string>>({})

export function getLabel(strings: Record<string, string> | undefined, key: string, fallback: string) {
  return strings && Object.hasOwn(strings, key) ? strings[key] || fallback : fallback
}

export function useLabel() {
  const strings = useContext(Locale)
  return (key: string, fallback: string) => getLabel(strings, key, fallback)
}
