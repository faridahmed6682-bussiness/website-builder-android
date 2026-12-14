# ওয়েবসাইট বিল্ডার (Website Builder Agent — Android)

বাংলা-প্রথম Android অ্যাপ: ওয়েবসাইট বিল্ডার এজেন্টের মোবাইল সংস্করণ।
[English below](#english).

## কী কী আছে

- **চ্যাট + টুল কলিং** — বাংলায় বলুন বা লিখুন; মোড: ওয়েব বিল্ডার, সাধারণ
  সহকারী, ছবি বানানো, ওয়েব সার্চ। `＋` বোতামে ছবি/ফাইল যোগ, মাইকে বলে লেখা।
- **ওয়েবসাইট তৈরি** — প্রিভিউ (ফোন/ডেস্কটপ ভিউ) ও ফাইল ট্যাবে তৈরি
  প্রজেক্টের ফাইল দেখা ও সম্পাদনা।
- **লাইভ কল** — উপরের বারে শুধু 📞 আইকন; ট্যাপে কল স্ক্রিন খোলে, কল
  ব্যাকগ্রাউন্ডেও চলে (নোটিফিকেশনসহ), কথায় কাজও করানো যায়।
- **সাব-এজেন্ট টিম** — লাইভ অ্যাক্টিভিটি তালিকায় কে কী করছে দেখা যায়।
- **ব্যাকগ্রাউন্ড কাজ** — অ্যাপ বন্ধ/স্ক্রিন অফ থাকলেও কাজ চলতে থাকে,
  শেষ হলে বা উত্তরের দরকার হলে নোটিফিকেশন আসে।
- **ইন-অ্যাপ ব্রাউজার** — সহকারী নিজে ওয়েবসাইট ঘেঁটে কাজ করে; চাইলে
  নিজে চালিয়েও নিতে পারবেন।
- **কানেক্টর** — GitHub যুক্ত হয় ডিভাইস-কোড দিয়ে (একবার OAuth App
  Client ID বসাতে হয়) অথবা PAT বসিয়ে; Gmail/Calendar/Drive শুধু পড়ার
  জন্য, নিজের Google Cloud Android Client ID বসিয়ে যুক্ত করতে হয়।
  Facebook Page, Supabase, Railway, Stripe, Sentry, Figma এখনো আসছে —
  কার্ডে কারণ দেখায়, এখন যুক্ত করা যায় না। WhatsApp শুধু wa.me শেয়ার
  শর্টকাট (বার্তা আসে না)। সংযোগ সাইন-ইন অ্যাকাউন্টের সঙ্গে বাঁধা:
  অন্য অ্যাকাউন্টে সাইন ইন করলে আগের সংযোগ মুছে না গিয়ে আলাদা করে
  রাখা হয়, ওই অ্যাকাউন্টে ফিরলেই আবার পাওয়া যায়।
- **কী ও ফ্রি মডেল** — নিজের Gemini/Groq/OpenRouter কী (কী ট্যাব) অথবা
  কী-ছাড়া ফ্রি মডেল; হালকা কাজ ফোন থেকেই সরাসরি চলে, ভারী যাচাই/MCP
  কাজ যায় Render সার্ভারে (অ্যাপ খুললেই সার্ভার জাগানো হয়)।
- **সাইন ইন** — Firebase Auth (Google), ওয়েবসাইটের একই প্রজেক্ট;
  সাইন ইন থাকলে চ্যাট Firestore-এ সিঙ্ক হয়। অ্যাপের সেটিংস/পছন্দ
  সিঙ্ক হয় না — সেগুলো শুধু এই ফোনেই থাকে। প্রতি-চ্যাট অবস্থা অ্যাপ
  বন্ধ করে খুললেও থাকে।

## ইনস্টল

1. GitHub রিপোর **Releases** থেকে সবশেষ রিলিজের
   `website-builder-release.apk` ডাউনলোড করুন।
2. ফাইলটি খুলে ইনস্টল করুন। প্রথমবার Android "অজানা উৎস থেকে ইনস্টল"
   অনুমতি চাইতে পারে — ব্রাউজার/ফাইল অ্যাপের জন্য অনুমতি দিন।
3. দরকার: Android 8.0 (API 26) বা তার উপরে। রিলিজ APK শুধু
   arm64-v8a ফোনের জন্য তৈরি।
4. আপডেট: নতুন রিলিজের APK আবার ইনস্টল করলেই হবে — তবে সাইনিং কী
   বদলে গেলে (নিচে দেখুন) Android আপডেট নেবে না; তখন পুরোনো অ্যাপ
   আনইনস্টল করে নতুনটি বসাতে হবে (চ্যাট/কী মুছে যাবে, তাই আগে সাইন ইন
   করে সিঙ্ক থাকা ভালো)।

## GitHub Actions রিলিজ

- `main`-এ প্রতিটি পুশে (বা Actions ট্যাব থেকে হাতে চালালে)
  `.github/workflows/android-release.yml` চলে: ইউনিট টেস্ট →
  release APK বিল্ড → সাইনিং ফিঙ্গারপ্রিন্ট যাচাই →
  `v1.0.<run নম্বর>` ট্যাগে GitHub Release, সঙ্গে release APK,
  `SHA256SUMS.txt` ও `APK_SIZES.txt`।
- টেস্ট বা বিল্ড ফেল করলে রিলিজ প্রকাশ হয় না।

## সাইনিং সিক্রেট (স্থায়ী কী)

সিক্রেট না থাকলে প্রতিটি CI রানে অস্থায়ী debug কী দিয়ে সাইন হয় —
SHA-1 প্রতিবার বদলায়, ফলে Google সাইন-ইন ভাঙে এবং পুরোনো APK-র
উপরে আপডেটও বসে না। স্থায়ী সাইনিংয়ের জন্য রিপোর
**Settings → Secrets and variables → Actions**-এ এই ৪টি সিক্রেট দিন
(৪টিই দিলে স্থায়ী সাইনিং চালু হবে; একটাও না দিলে সতর্কবার্তা দিয়ে অস্থায়ী debug কী দিয়ে সাইন হবে (prerelease); আংশিক (১–৩টি) দিলে বিল্ড ফেল করবে। তবে ৪টিই দিয়ে ভুল পাসওয়ার্ড/alias দিলে বিল্ড ফেল করবে, যাতে ভুল কী দিয়ে APK চুপচাপ প্রকাশ না হয়):

| সিক্রেট | মান |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | keystore ফাইলের base64 (`base64 -w0 pinned.keystore`) |
| `ANDROID_KEYSTORE_PASSWORD` | keystore-এর পাসওয়ার্ড |
| `ANDROID_KEY_ALIAS` | কী-এর alias |
| `ANDROID_KEY_PASSWORD` | কী-এর পাসওয়ার্ড |

keystore ফাইল ও পাসওয়ার্ড কখনো রিপোতে কমিট করবেন না (`.gitignore`-এ
`*.jks`/`*.keystore` বন্ধ করা আছে) এবং keystore-এর ব্যাকআপ নিজের কাছে
নিরাপদে রাখুন — হারালে একই সাইনিংয়ে আর আপডেট দেওয়া যাবে না।

## Firebase SHA-1 (Google সাইন-ইন)

1. Actions রানের **Summary**-তে (এবং লগের notice-এ) APK-র
   `SHA-1` ও `SHA-256` ছাপা হয়।
2. Firebase Console → ওয়েবসাইটের একই প্রজেক্ট → Project settings →
   Android অ্যাপ `com.farid.websitebuilder` → **Add fingerprint**-এ
   দুটোই যোগ করুন। সাইনিং কী বদলালে নতুন ফিঙ্গারপ্রিন্ট আবার যোগ
   করতে হবে, নাহলে Google সাইন-ইন কাজ করবে না।
3. সেখান থেকে `google-services.json` ডাউনলোড করে `app/` ফোল্ডারে
   রাখুন (ফাইলটি থাকলেই Firebase চালু হয়; না থাকলে অ্যাপ লোকাল
   মোডে চলে, সাইন-ইন থাকে না)।

## পুশ নোটিফিকেশন (FCM)

অ্যাপ FCM টোকেন নিবন্ধন করে Firestore-এর
`nexus_users/{uid}/devices/{tokenHash}` ডকে (সাইন ইন থাকলেই আপলোড হয়;
সাইন ইন পরে হলে তখনই আপলোড হয়)। পুশ পাঠানোর কাজ সার্ভারের: ওয়েবসাইট
সার্ভার (firebase-admin) ওই ডকগুলো থেকে `token` পড়ে data payload পাঠাবে —
বিস্তারিত নিচে English অংশে "Push notifications (FCM)"। সার্ভিস-অ্যাকাউন্ট
কী কখনো অ্যাপে বা এই রিপোতে রাখবেন না; ওটা শুধু সার্ভারের env-তে থাকবে।

## নিজে বিল্ড

JDK 17 ও Gradle 8.11.1 লাগবে (রিপোতে wrapper jar নেই, তাই Android
Studio দিয়ে খুলুন অথবা নিজের Gradle ব্যবহার করুন):

```bash
gradle :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

স্থানীয়ভাবে স্থায়ী কী দিয়ে সাইন করতে চাইলে একই ৪টি মান env হিসেবে
দিন, তবে base64-এর বদলে ফাইলের পথ: `ANDROID_KEYSTORE_PATH`,
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`।

---

<a id="english"></a>

# Website Builder Agent — Android (English)

Bengali-first Android app: the mobile version of the website-builder agent.

## Features

- **Chat + tool calling** — type or speak in Bengali; modes: web builder,
  general assistant, image creation, web search. `＋` attaches a photo/file,
  the mic dictates.
- **Website building** — preview (phone/desktop view) and a Files tab to
  browse and edit the generated project.
- **Live call** — a single 📞 icon in the top bar opens the call screen;
  the call keeps running in the background (with a notification) and spoken
  commands execute tools.
- **Subagent team** — live activity list showing who is doing what.
- **Background work** — turns keep running with the app closed or screen
  off; a notification arrives when done or when input is needed.
- **In-app browser** — the agent browses and acts on websites itself; you
  can take over manually.
- **Connectors** — GitHub connects via device code (needs a one-time
  OAuth App Client ID) or a pasted PAT; Gmail/Calendar/Drive are
  read-only and need your own Google Cloud Android Client ID.
  Facebook Page, Supabase, Railway, Stripe, Sentry and Figma are
  coming soon — their cards say why and cannot be connected yet.
  WhatsApp is only a wa.me share shortcut (no receiving). Connections
  are bound to the signed-in account: signing in with a different
  account quarantines (never deletes) the previous account's
  connections, and they return when that account signs in again.
- **Keys + free models** — your own Gemini/Groq/OpenRouter keys (Keys tab)
  or keyless free models; light work runs phone-direct, heavy verify/MCP
  goes to the Render server (woken when the app opens). Web page reading
  falls back to the free Jina AI reader when a direct fetch fails; an
  optional Jina AI key (Keys tab) only raises its rate limit. Web search
  uses Google Search grounding on your own Gemini key; without one (or on
  free lanes) it is a free DuckDuckGo search, labelled not grounding.
- **Sign-in** — Firebase Auth (Google), same project as the website;
  chats sync to Firestore while signed in. App settings/preferences
  do not sync — they stay on this phone only. Per-chat state survives
  closing and reopening the app.

## Install

1. Download `website-builder-release.apk` from the latest **Release** on
   GitHub (that's the one for normal phones; `website-builder-debug.apk`
   is for testing and runs on every CPU type).
2. Open the file and install. Android may ask for "install from unknown
   sources" permission for your browser/file app the first time.
3. Requires Android 8.0 (API 26) or newer. The release APK is built for
   arm64-v8a phones only.
4. To update, install the newer release APK over the old one — unless the
   signing key changed (see below), in which case Android refuses the
   update and you must uninstall first (chats/keys are wiped, so sign in
   and sync beforehand).

## GitHub Actions release

- Every push to `main` (or a manual run from the Actions tab) runs
  `.github/workflows/android-release.yml`: unit tests → debug + release
  APKs → signing-fingerprint verification → a GitHub Release tagged
  `v1.0.<run number>` with both APKs, `SHA256SUMS.txt` and
  `APK_SIZES.txt` (exact byte/MiB sizes, also in the run Summary).
- If tests or the build fail, no release is published.

## Signing secrets (pinned key)

With no secrets, each CI run signs with an ephemeral debug key — the
SHA-1 changes every run, which breaks Google sign-in and prevents
installing updates over the previous APK. For pinned signing, add these
four secrets under **Settings → Secrets and variables → Actions**
(all four together enable pinned signing; a partial or empty set does not fail the build — it warns and falls back to ephemeral debug signing. A complete set with a wrong password/alias does fail, so a wrongly-signed APK is never published silently):

| Secret | Value |
|---|---|
| `ANDROID_KEYSTORE_BASE64` | base64 of the keystore file (`base64 -w0 pinned.keystore`) |
| `ANDROID_KEYSTORE_PASSWORD` | keystore password |
| `ANDROID_KEY_ALIAS` | key alias |
| `ANDROID_KEY_PASSWORD` | key password |

Never commit the keystore or its passwords (`.gitignore` blocks
`*.jks`/`*.keystore`), and keep a safe backup of the keystore — if it is
lost, updates can never be signed with the same key again.

## Firebase SHA-1 (Google sign-in)

1. Each Actions run prints the APK `SHA-1` and `SHA-256` in its
   **Summary** (and as log notices).
2. Firebase Console → the same project as the website → Project
   settings → Android app `com.farid.websitebuilder` → **Add
   fingerprint**: add both. If the signing key ever changes, add the new
   fingerprints again or Google sign-in will not work.
3. Download `google-services.json` from there into `app/` (Firebase is
   enabled only when the file is present; without it the app runs in
   local mode with no sign-in).

## Push notifications (FCM)

Client side (this repo, already wired):

- `firebase-messaging-ktx` + `bg/PushService` (manifest
  `MESSAGING_EVENT`, default channel `agent_done`) receive pushes and
  token refreshes; inert when `google-services.json` is absent.
- `bg/PushTokenRegistrar` stores the token in EncryptedSharedPreferences
  (never logged) and uploads it to Firestore
  `nexus_users/{uid}/devices/{sha256(token)}` with fields `token`,
  `ownerUid`, `platform`, `deviceModel`, `androidSdk`, `appVersion`,
  `updatedAtMs`. Upload happens on app start / token refresh while
  signed in, or immediately when a sign-in completes; signed-out tokens
  stay on-device until then. Re-registering the same device overwrites
  the same doc.
- Firestore rules must allow a signed-in user to write only their own
  `nexus_users/{uid}/devices/*` docs (same owner rule as the rest of
  `nexus_users/{uid}`); the server reads them with the Admin SDK, which
  bypasses rules.

Sender side (website server repo, not this app):

1. Credentials: Firebase service account for the same project as the
   website, supplied to the server only via its existing
   `FIREBASE_SERVICE_ACCOUNT_JSON` env var (Render dashboard). Never put
   the service-account key in this repo, the APK, or chat. No new secret
   is needed if that env var is already set for durable memory.
2. On a job event for user `uid`, read `nexus_users/{uid}/devices` with
   firebase-admin Firestore, collect each doc's `token`.
3. Send a **data** payload (not notification payload, so
   `PushService.onMessageReceived` runs in every app state and the
   deep-link extras are honoured) via `getMessaging().sendEach(...)` /
   FCM HTTP v1, e.g. data: `title`, `body`, `type`
   (`agent_done`/`agent_failed`/`needs_input`), `chat_id`, `job_id`,
   `needs_input` (`"true"` raises priority). All values must be strings.
4. Prune: delete device docs whose send result is
   `messaging/registration-token-not-registered` or
   `messaging/invalid-registration-token`; keep docs on transient
   errors. The app re-uploads on next start/sign-in, but only when the
   token or uid changed, so do not delete docs for other errors.

## Build locally

Needs JDK 17 and Gradle 8.11.1 (the repo has no wrapper jar, so open it
in Android Studio or use your own Gradle):

```bash
gradle :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

To sign locally with the pinned key, set the same four values as env
vars, with a file path instead of base64: `ANDROID_KEYSTORE_PATH`,
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`.
