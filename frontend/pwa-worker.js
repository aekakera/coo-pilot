// The build injects an immutable version and the exact local assets in this release.
const CACHE = 'drive-copilot-shell-' + __VERSION__;
const FILES = __FILES__;
const shellPaths = new Set(FILES);

self.addEventListener('install', event => {
  event.waitUntil((async () => {
    const cache = await caches.open(CACHE);
    await cache.addAll(FILES.map(url => new Request(url, { cache: 'reload' })));
    await self.skipWaiting();
  })());
});

self.addEventListener('activate', event => {
  event.waitUntil((async () => {
    for (const name of await caches.keys()) {
      if (name.startsWith('drive-copilot-shell-') && name !== CACHE) await caches.delete(name);
    }
    await self.clients.claim();
  })());
});

self.addEventListener('fetch', event => {
  const url = new URL(event.request.url);
  if (event.request.method !== 'GET' || url.origin !== self.location.origin) return;
  const entry = event.request.mode === 'navigate' && ['/', '/app', '/app/'].includes(url.pathname);
  if (!entry && !shellPaths.has(url.pathname)) return;
  event.respondWith((async () => {
    if (entry) {
      try { return await fetch(event.request); } catch { /* Open the saved shell offline. */ }
    }
    const cache = await caches.open(CACHE);
    return await cache.match(entry ? '/index.html' : url.pathname) || fetch(event.request);
  })());
});
