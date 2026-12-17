// Lets the phone install the page as an app. Nothing is cached: the orbs
// live on the laptop, so every request goes there.
self.addEventListener('install', () => self.skipWaiting())
self.addEventListener('activate', event => event.waitUntil(self.clients.claim()))
self.addEventListener('fetch', () => {})
