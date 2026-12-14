---
name: pwa-integration
description: Full Progressive Web App (PWA) compliance: manifest.webmanifest, Service Worker offline caching, icons, and install prompt.
triggers: pwa, offline, service worker, manifest, installable, mobile app
---

# PWA Integration Skill
1. Provide valid manifest.webmanifest (name, short_name, start_url, display: 'standalone', theme_color, 192x192 & 512x512 icons).
2. Register Service Worker (sw.js) with network-first for HTML documents and cache-first for static assets.
3. Listen for 'beforeinstallprompt' on window and provide a working Install App button + offline indicator.
