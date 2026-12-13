# ওয়েবসাইট বিল্ডার (Website Builder Agent — Android)

Android app version of the website-builder agent. Bengali-first UI, chat + tool
calling, website building with preview/files, in-app browser automation,
background agent work with notifications, live voice call (background too),
subagent team with live activity feed, one-click connectors (GitHub, Gmail,
Calendar, Drive, Facebook Page, Supabase, Railway, Stripe, Sentry, Figma).

- Light work runs phone-direct (own Gemini/Groq/OpenRouter keys + keyless free
  lanes); heavy verify/MCP goes to the Render site API.
- Firebase Auth (Google) + Firestore preferences, same project as the website.
  Add `app/google-services.json` from Firebase console to enable sign-in.
- APK: every push to `main` builds debug+release APK via GitHub Actions and
  publishes a GitHub Release with the APKs attached.
