import { createHash } from 'node:crypto'
import { readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'
import type { Plugin } from 'vite'

function filesIn(dir: string): string[] {
  return readdirSync(dir, { withFileTypes: true }).flatMap(entry => {
    const path = join(dir, entry.name)
    return entry.isDirectory() ? filesIn(path) : [path]
  })
}

export function offlineShell(): Plugin {
  return {
    name: 'drive-offline-shell',
    apply: 'build',
    writeBundle(output) {
      const dir = resolve(output.dir || 'dist')
      const worker = readFileSync(fileURLToPath(new URL('./pwa-worker.js', import.meta.url)), 'utf8')
      const digest = createHash('sha256').update(worker)
      const urls = filesIn(dir)
        .map(path => '/' + relative(dir, path).split(sep).join('/'))
        .filter(path => path !== '/sw.js' && !path.endsWith('.map')).sort()
      for (const url of urls) digest.update(url).update(readFileSync(join(dir, url.slice(1))))
      const code = worker.replace('__VERSION__', JSON.stringify(digest.digest('hex').slice(0, 16)))
                         .replace('__FILES__', JSON.stringify(urls))
      writeFileSync(join(dir, 'sw.js'), code)
    },
  }
}
