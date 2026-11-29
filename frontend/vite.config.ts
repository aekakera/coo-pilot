import { defineConfig, loadEnv } from 'vite'
import { offlineShell } from './offline-shell'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, '.', '')
  const target = env.DRIVE_COPILOT_BACKEND || 'http://127.0.0.1:8000'
  return {
    plugins: [offlineShell()],
    server: {
      host: '127.0.0.1',
      proxy: {
        '/api': { target, changeOrigin: true, ws: true },
        '/ws': { target, changeOrigin: true, ws: true },
      },
    },
  }
})
