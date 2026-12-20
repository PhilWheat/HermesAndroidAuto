# Hermes Auto

A personal **Android Auto** app that brings a self-hosted
[Hermes](https://hermesagent.com) agent into the car — over your existing
Tailscale connection, with nothing routed through any third-party service.

On the head unit you get your **five most recent conversations** for the
configured profile, as native Android Auto messaging conversations:

- **Tap a conversation, hit Reply, and speak.** Android Auto's own voice
  recognition (on-device on modern Pixels) transcribes from the car mic; the
  text is submitted to that exact Hermes session.
- **"Hermes is working…"** marks the turn while the agent runs, and the reply
  appears in the conversation — **and is spoken aloud** by the app through the
  car's voice channel, using the phone's local text-to-speech engine.
- **The compose button** (header, top right) starts a brand-new conversation:
  it appears at the top of the list and the least-recently-used one rolls off.
- **A messaging notification** also carries each reply, with voice-reply and
  mark-read actions, for when you're in another app on the head unit.

The phone app is configuration-only: gateway address, credentials, profile,
and the spoken-reply voice. Everything conversational lives on the car screen.

```
car mic ──Android Auto host ASR──▶ transcribed text
   ──WS: session.resume + prompt.submit──▶ Hermes gateway ──▶ your session
   ◀── message.complete ── conversation update + spoken reply (on-device TTS)
                                  + MessagingStyle notification
```

## How it talks to Hermes

The app speaks the same gateway Webapp API the Hermes Desktop and mobile apps
use. Verified against a live Hermes 1.0.7 gateway and the open-source
`NousResearch/hermes-agent` contracts:

| Piece | Detail |
|---|---|
| Login | `POST /auth/password-login` (`provider: basic`) → 12 h session cookie; transparent re-login on expiry |
| Session list | `GET /api/sessions?limit=20` → interactive-only filter (skips `cron`/`tool` automations, archived, hidden; newest first, top 5) |
| Transcripts | `GET /api/sessions/{id}/messages?inline_images=false` (last 3 rows per conversation) |
| WebSocket | `POST /api/auth/ws-ticket` (single-use, 30 s TTL) → dial `/api/ws?ticket=…` — JSON-RPC `hermes-gateway-v1` |
| Speaking into a session | **`session.resume {session_id, profile}` first** — the authority refuses a `prompt.submit` naming a session this connection has not attached to — then `prompt.submit {session_id, profile, text}`; the terminal `message.complete` event carries the reply |
| New conversations | `session.create {profile, source: "gui", title}` → the new session id |
| Health | `GET /api/status`, `GET /api/profiles` |

Two hard-won protocol notes, in case you're writing your own client: the
WebSocket handshake needs both the session cookie **and** a freshly minted
ticket, and a lost connection settles any in-flight turn as failed instead of
leaving the UI stuck (the app also runs a 30 s ping keepalive to detect
half-open connections while driving).

## Build

Requirements: JDK 17+ (built with the Android Studio JBR 25), Android SDK with
`platforms;android-37.2` and `build-tools;36.0.0`.

```powershell
.\gradlew.bat :app:assembleDebug        # app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat :app:testDebugUnitTest     # 60 JVM tests
```

Toolchain: AGP 9.4.0 (built-in Kotlin), Kotlin 2.3.21, compileSdk 37.2,
targetSdk 36, minSdk 34. Dependencies: androidx.car.app 1.8.0 (templated
messaging), OkHttp 5.5.1, kotlinx-serialization, androidx.security-crypto.

The app intentionally declares `android:usesCleartextTraffic="true"`: the
Hermes gateway Webapp serves plain HTTP, and every address it talks to is
user-configured tailnet/LAN traffic already encrypted by WireGuard.

## Set up on the phone

1. Install the debug APK (`adb install -r app-debug.apk`).
2. Open **Hermes Auto** and enter:
   - **Gateway address** — the Tailscale-reachable URL of your Hermes gateway
     Webapp, e.g. `http://100.x.y.z:9119` (tailnet IP) or your
     `https://host.tailnet.ts.net` if you run `tailscale serve`.
   - **Username / password** — your gateway's basic-auth account.
   - **Profile** — which agent profile's sessions to list.
3. Tap **Test connection** — you should see *"Gateway running — profile 'x'
   available"*. Tap **Save**.
4. Grant **notification access** to Hermes Auto (Settings → Notifications →
   Special app access → Notification access).
5. For sideloaded apps: in the Android Auto settings (on Android 14+ they live
   at *Settings → Connected devices → Connection preferences → Android
   Auto*), unlock developer mode (tap the *Version* row about ten times),
   then enable **Unknown sources** in ⋮ → Developer settings. On recent
   Androids the standalone Android Auto app no longer appears in the
   launcher — its settings moved into the OS.

## Using it in the car

- Open the **Hermes Auto app icon** in the car's app grid — not the
  "Messages" hub. (If the icon is missing, enable it in the launcher's
  customize-apps list.)
- Tap a conversation → **Reply** → speak. The reply arrives back in the
  conversation, spoken aloud, typically after the same processing delay you
  see on the desktop.
- **Compose** (top-right) → "New conversation" appears at the top, the oldest
  row rolls off → tap it → say anything to begin.
- In a new conversation the host may confirm once before the first reply;
  every reply after that goes straight to voice capture.

### Choosing the spoken voice

The phone settings screen has a **Spoken voice** picker with a **Preview**
button — it lists every voice the phone's TTS engine offers (the system
settings page hides this list on recent Androids) and plays a sample on the
same audio channel the car replies use.

## Testing with the Desktop Head Unit (no car needed)

1. In Android Studio's SDK Manager → SDK Tools, install **Android Auto
   Desktop Head Unit Emulator**.
2. On the phone, in Android Auto's ⋮ menu, tap **Start head unit server**.
3. `adb forward tcp:5277 tcp:5277`
4. Run the DHU from `%LOCALAPPDATA%\Android\Sdk\extras\google\auto\`
   (`desktop-head-unit.exe --config <sdk>\extras\google\auto\config\default_720p.ini`).
   A car screen renders on the PC; mouse clicks drive it. Keep the phone
   unlocked while the head-unit server runs.

## Privacy & security notes

- **Credentials never leave the phone** except to your own gateway:
  they're stored with EncryptedSharedPreferences (Android Keystore) and sent
  only to the address you configure.
- **Spoken replies are fully local**: the app's text-to-speech uses the
  phone's on-device engine; reply text is never sent anywhere but your
  gateway.
- **Google relay, optional:** Android Auto's own spoken notification readout
  is governed by its *Notifications with Assistant* setting, whose enabling
  sends your message notifications to Google. The app does not depend on it —
  turn it off if you want the strictest containment; you lose only Android
  Auto's own relay of the notification, not the app's spoken replies.
- **No logging**: the app writes no log lines — no credentials, cookies, or
  tickets in logcat.
- Test fixtures in this repository are fully synthetic (fake hosts, fake
  credentials, fake conversations).

## Troubleshooting

| Symptom | Meaning / fix |
|---|---|
| "Gateway unreachable" on test | The gateway host or Tailscale is down — the message is accurate; check the host, then Tailscale on the phone. |
| Reply accepted but nothing happens | Upgrade the app: versions before the `session.resume` fix had turns refused silently by the gateway (`resume required`). |
| "No messages during this drive" | You opened Android Auto's *Messages* hub — that's the notification inbox, not the app. Open the Hermes Auto **app icon** in the app grid. |
| App missing from the car launcher | Enable Unknown sources (see setup step 5) and add it via the launcher's customize-apps list. |
| Notification shows on the phone but not the head unit | Android Auto's notification relay is host-dependent; the app's own spoken reply covers the in-app case regardless. |
| Preview button silent | It plays on the assistant audio channel — check the volume, and whether a projection session is routing audio elsewhere. |

## Repository layout

```
app/src/main/java/com/wheat/hermesauto/
  hermes/          REST client: login, sessions, transcripts, interactive filter
  gateway/         JSON-RPC WebSocket client (ws-ticket dialing, session resume,
                   reconnect backoff, disconnect settle)
  car/             CarAppService, sessions screen, runtime, spoken replies
  notifications/   MessagingStyle companion: voice reply + mark read
  settings/        Encrypted settings store, connection tester, voice prefs
app/src/test/      60 JVM tests (MockWebServer + a protocol-aware fake gateway)
docs/plans/        The implementation plan this app was built from
```
