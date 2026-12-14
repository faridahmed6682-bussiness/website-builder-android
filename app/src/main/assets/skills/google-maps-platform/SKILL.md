---
name: google-maps-platform
description: Interactive maps, geolocation, route planning, places search, and geocoding.
triggers: map, google maps, gps, location, coordinates, directions, routing
---

# Google Maps Platform Skill
1. KEYLESS EMBEDS FIRST (free-only, no card): use keyless iframe embeds ONLY — OpenStreetMap export/embed.html or Google Maps embed (www.google.com/maps/embed, or www.google.com/maps with output=embed; maps.google.com also works). Validate the URL against that allowlist and reject everything else — never fake a map with a static image, and never require an API key. When no embed URL is set, show the "not set yet" note with where to paste the embed link.
2. Load the Maps JS API ONLY when the owner explicitly provides a billing-enabled key — never reach for a key by default; Leaflet/OpenStreetMap is the fallback when no key is given.
3. Handle browser geolocation permission gracefully with manual coordinate/address fallback.
