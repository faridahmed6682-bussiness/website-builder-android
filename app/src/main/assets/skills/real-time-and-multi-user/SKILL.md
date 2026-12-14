---
name: real-time-and-multi-user
description: Real-time WebSockets, SSE live sync, multiplayer game loops, and collaborative canvases.
triggers: websocket, realtime, multiplayer, chat, collaborative, live sync
---

# Real-Time & Multi-User Skill
1. Multiplex WebSockets on the same HTTP server on port 3000 (never open a separate port).
2. Keep authoritative state on the server and broadcast typed delta events to connected clients.
