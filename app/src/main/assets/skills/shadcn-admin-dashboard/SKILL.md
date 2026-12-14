---
name: shadcn-admin-dashboard
description: Clean React 19 + TypeScript + Tailwind v4 + Firebase modular Admin Dashboard starter (Overview, Analytics, Tables, Settings, Auth). Zero mock data, zero Clerk.
triggers: shadcn admin dashboard, shadcn, admin, dashboard, typescript
---

# Shadcn-Admin Clean Dashboard Starter

Use `server/agent/templates/shadcn-admin/` as the clean starter structure for multi-view SaaS / admin / analytics dashboards running in Vite or in-browser Sandpack React mode.

## Structure
- `src/App.tsx` — responsive sidebar + header navigation (`overview`, `analytics`, `tables`, `settings`, `auth`)
- `src/lib/firebase.ts` — Firebase modular Auth + Firestore client using runtime/environment config with safe unconfigured status fallback
- `src/features/overview.tsx` — real Firestore-backed KPI & transaction overview + interactive add-record form
- `src/features/analytics.tsx` — interactive timeframe selector + computed metric breakdown bars from live records (or honest empty state)
- `src/features/tables.tsx` — searchable, sortable, filterable records table with CSV export
- `src/features/settings.tsx` — workspace & threshold configuration persisted via Firestore (when signed in)
- `src/features/auth.tsx` — Firebase Email/Password sign-in, sign-up, and sign-out

## Firebase setup (first use)
The template ships `firebase.json`, `firestore.rules`,
`firestore.indexes.json` and `.env.example` at the template root. Copy
`.env.example` to `.env` and fill in the six Firebase web-config vars it
names (`VITE_FIREBASE_API_KEY`, `VITE_FIREBASE_AUTH_DOMAIN`,
`VITE_FIREBASE_PROJECT_ID`, `VITE_FIREBASE_STORAGE_BUCKET`,
`VITE_FIREBASE_MESSAGING_SENDER_ID`, `VITE_FIREBASE_APP_ID`) — without
them the dashboard shows its unconfigured state. Before first use, from
the generated project directory, publish the rules/indexes with
`firebase deploy --only firestore` (or paste them into the Firebase
console: Firestore Database > Rules / Indexes). Without them the dashboard
fails on first use: the records query (`where('userId', '==', uid)` +
`orderBy('createdAtMs', 'desc')`) needs the `admin_records (userId ASC,
createdAtMs DESC)` composite index, and a fresh project in production mode
denies every read/write. The rules scope `admin_records` and
`admin_settings` to the signed-in user (`request.auth.uid`).

## Hard Rules
- **Zero Mock Data**: Do not invent hardcoded fake rows, placeholder customers, or synthetic charts. Show honest loading, empty, and unconfigured states until the user adds real data or connects Firebase.
- **Zero Clerk**: Never import `@clerk/clerk-react`, `@clerk/nextjs`, or any Clerk provider. Authentication uses Firebase Auth or custom server-backed sessions.
- **360px Mobile-First & Accessible**: Collapsible mobile drawer navigation, semantic landmarks (`<aside>`, `<header>`, `<main>`), explicit `<label>` controls, and high-contrast surfaces.
