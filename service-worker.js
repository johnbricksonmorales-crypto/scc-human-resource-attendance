// Cache static app resources for offline navigation; never cache API responses.
const CACHE_NAME = "people-events-shell-v24";
const APP_SHELL = [
  "/",
  "/index.html",
  "/checkin.html",
  "/styles.css",
  "/app.js",
  "/checkin.js",
  "/privacy.html",
  "/terms.html",
  "/cookies.html",
  "/cookie-notice.js",
  "/manifest.webmanifest",
  "/app-icon-192.png",
  "/app-icon-512.png",
  "/columban.png",
  "/vendor/qrcode.min.js",
  "/vendor/jsQR.js"
];

// Pre-cache the app shell and activate this worker immediately after installation.
self.addEventListener("install", event => {
  event.waitUntil((async () => {
    const cache = await caches.open(CACHE_NAME);
    await cache.addAll(APP_SHELL);
    await self.skipWaiting();
  })());
});

// Remove older app-shell caches so installed clients use the current release.
self.addEventListener("activate", event => {
  event.waitUntil((async () => {
    const keys = await caches.keys();
    await Promise.all(keys
      .filter(key => key.startsWith("people-events-shell-") && key !== CACHE_NAME)
      .map(key => caches.delete(key)));
    await self.clients.claim();
  })());
});

// Serve same-origin static files from cache when offline, while bypassing APIs.
self.addEventListener("fetch", event => {
  const request = event.request;
  if (request.method !== "GET") return;
  const url = new URL(request.url);
  if (url.origin !== self.location.origin || url.pathname.startsWith("/api/")) return;

  if (request.mode === "navigate") {
    const fallback = url.pathname.endsWith(".html") ? url.pathname : "/";
    event.respondWith(fetch(request).catch(async () =>
      (await caches.match(fallback)) || (await caches.match("/")) || Response.error()
    ));
    return;
  }

  event.respondWith((async () => {
    const cached = await caches.match(request);
    try {
      const response = await fetch(request);
      if (response.ok) {
        const cache = await caches.open(CACHE_NAME);
        await cache.put(request, response.clone());
      }
      return response;
    } catch (error) {
      if (cached) return cached;
      throw error;
    }
  })());
});
