# Hermes Auto

A personal **Android Auto** app that brings a self-hosted
[Hermes](https://hermesagent.com) agent into the car — over your existing
Tailscale connection, with nothing routed through any third-party service.

The car side is a **media app** — a framework `MediaBrowserService` +
`MediaSession`, the same mechanism Snipd and other voice apps use — which is
the only shape Android Auto accepts for sideloaded apps on real head units.
That gives you:

- **Your five most recent sessions** for the configured profile as browse
  rows, plus **Talk to Hermes** and **New session** rows.
- **Tap Talk, speak, done.** The phone's microphone listens (the platform's
  speech recognition, on-device where the device offers it), the card shows
  **Listening…** with your words as they arrive, and the text is submitted
  to the focused session — the newest one, or whichever you opened.
- **"Hermes is working…"** marks the turn on the player card and shows the
  question; the reply is **spoken aloud** through the car's assistant voice
  channel using the phone's on-device text-to-speech, and lands in the
  session's transcript.
- **Open a session row** to read its transcript; opening a session makes it
  the dictation target.
- **New session** creates a fresh conversation and focuses it; the
  least-recently-used one rolls off the list.
- **Steering-wheel play/pause** (on cars that have it) toggles talk/cancel;
  Android Auto's own voice search and the drive keyboard deliver text
  straight into the focused session.

The phone app is configuration-only: gateway address, credentials, profile,
the spoken-reply voice, and the microphone permission. Everything
conversational lives on the car screen.

```
phone mic ──SpeechRecognizer (on-device STT where available)──▶ text
   ──WS: session.resume + prompt.submit──▶ Hermes gateway ──▶ your session
   ◀── message.complete ── spoken reply (on-device TTS) + transcript update
```

## Why a media app

Two hard-won facts shape the architecture:

1. **Android Auto rejects sideloaded Car App Library apps on real head
   units.** The *Unknown sources* toggle only admits sideloaded **media**
   apps; the host's validator refuses template/messaging apps installed
   outside the store (an `adb install`ed app presents
   `installerPackageName=null`, which the template path rejects — confirmed
   against the decompiled validator). The Desktop Head Unit skips that
   check, which is why a template build can look perfect on DHU and never
   appear in the car at all.
2. **The car's microphone never reaches third-party apps.** It is routed
   only to the head unit's own assistant (via Car App Library). Dictation
   therefore uses the **phone's** microphone — exactly what Snipd does — and
   Android Auto's voice-search text arrives through `onPlayFromSearch`.

So the car surface is a framework media browser: the browse tree carries the
rows, and the player card mirrors the state machine (idle → listening →
working → error) with the question and status lines a driver can glance at.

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

Requirements: JDK 17+ (built with the Android Studio JBR), Android SDK with
`platforms;android-37.2` and build-tools.

```powershell
.\gradlew.bat :app:assembleDebug          # app\build\outputs\apk\debug\app-debug.apk
.\gradlew.bat :app:testDebugUnitTest      # 57 JVM tests
```

Toolchain: AGP 9.4.0 (built-in Kotlin), Kotlin 2.3.21, Gradle 9.6,
compileSdk 37.2, targetSdk 36, minSdk 34. Dependencies: OkHttp 5.5.1,
kotlinx-serialization, androidx.security-crypto, and Compose — the last one
for the phone settings UI only. There is deliberately **no `androidx.car.app`**
dependency: the car surface is framework media APIs (see above).

The app intentionally declares `android:usesCleartextTraffic="true"`: the
Hermes gateway Webapp serves plain HTTP, and every address it talks to is
user-configured tailnet/LAN traffic already encrypted by WireGuard. The
manifest also declares `<queries>` for the speech-recognition services —
without it, Android 11+ package visibility blocks the app from binding to
the system's recognizer and dictation fails instantly.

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
4. **Allow the microphone** when the app asks — dictation needs it. (The app
   requests it on launch; you can re-grant it under App info → Permissions.)
5. For sideloaded apps: in the Android Auto settings (on Android 14+ they live
   at *Settings → Connected devices → Connection preferences → Android
   Auto*), unlock developer mode (tap the *Version* row about ten times),
   then enable **Unknown sources** in ⋮ → Developer settings. On recent
   Androids the standalone Android Auto app no longer appears in the
   launcher — its settings moved into the OS.

## Using it in the car

- Open the **Hermes Auto** icon in the car's app grid.
- Tap **Talk to Hermes** → the card shows **Listening…** → speak. Your words
  appear live; when you stop, the text goes to the focused session.
- **Hermes is working…** shows the question being answered. The reply is
  spoken aloud on the assistant voice channel (check its volume) and lands in
  the session's transcript.
- **New session** → a fresh conversation focuses at the top; the oldest row
  rolls off. Tap it and talk to begin.
- Dictation failures surface as a message on the idle card — never a crash:
  "Didn't catch that" means nothing was heard, and the microphone message
  means the permission needs re-granting.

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

> Caveat: the DHU does not enforce the real head unit's sideload
> validation. Use it to iterate on the browse tree and card states — but a
> real car remains the final judge of whether an app is accepted.

## Diagnostics: the dictation probe

`app/src/androidTest/java/com/wheat/hermesauto/DictationProbeTest.kt`
exercises the whole dictation chain on a real phone — recognition-service
package visibility, the microphone permission, recognizer creation and
binding on the main thread — logging every step under the `HermesRepro`
tag. The Gradle connected-test task can leave the device in a surprising
state after a failure, so run the probe directly:

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app\build\outputs\apk\debug\app-debug.apk
adb install -r app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
adb shell pm grant com.wheat.hermesauto android.permission.RECORD_AUDIO
adb shell am instrument -w com.wheat.hermesauto.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s HermesRepro HermesAuto
```

A healthy run logs the recognition services as visible,
`RECORD_AUDIO granted: true`, `startListening returned normally`, and
`onReadyForSpeech` within a few hundred milliseconds (a silent room then
ends the probe with recognizer error 7, `ERROR_NO_MATCH` — expected).

## Privacy & security notes

- **Credentials never leave the phone** except to your own gateway:
  they're stored with EncryptedSharedPreferences (Android Keystore) and sent
  only to the address you configure.
- **Spoken replies are fully local**: the app's text-to-speech uses the
  phone's on-device engine; reply text is never sent anywhere but your
  gateway.
- **Dictation** goes through the system's speech-recognition service —
  on-device where the platform provides an on-device engine, otherwise the
  system recognizer, which may use the network. That choice belongs to the
  system's speech service, not to this app; the app itself transmits no
  audio anywhere.
- **Diagnostics stay on the phone**: logcat carries lifecycle state, row
  counts, and recognizer error codes — never credentials, cookies, session
  tickets, or conversation text. (Failure diagnostics can include the
  gateway address you configured.)
- Test fixtures in this repository are fully synthetic (fake hosts, fake
  credentials, fake conversations).

## Troubleshooting

| Symptom | Meaning / fix |
|---|---|
| "Gateway unreachable" on test | The gateway host or Tailscale is down — check the host, then Tailscale on the phone. |
| "Didn't catch that — press Talk to try again" | The recognizer ran but heard nothing (or failed). Check the mic isn't blocked; the exact error code is in logcat under `HermesAuto`. |
| "Open Hermes Auto on your phone and allow the microphone" | The RECORD_AUDIO permission was revoked — re-grant it (the app asks on launch). |
| "The microphone is busy" | A previous dictation session still holds the recognizer — wait a moment, or reconnect Android Auto. |
| App missing from the car launcher | Enable Unknown sources (setup step 5) and add it via the launcher's customize-apps list. |
| App shows on the DHU but never in the car | The car's sideload validation rejected it — the media-app shape is the accepted one (see "Why a media app"). |
| Preview button silent | It plays on the assistant audio channel — check the volume, and whether a projection session is routing audio elsewhere. |

## Repository layout

```
app/src/main/java/com/wheat/hermesauto/
  MainActivity.kt    phone settings: gateway, credentials, profile, voice,
                     microphone permission
  hermes/            REST client: login, sessions, transcripts, interactive filter
  gateway/           JSON-RPC WebSocket client (ws-ticket dialing, session resume,
                     reconnect backoff, disconnect settle)
  car/               HermesMediaService (browse tree + player card),
                     DictationController (phone-mic dictation),
                     MediaSurfaceState (pure phase mapping), CarRuntime,
                     CarStateReducer, CarSpeaker (assistant-channel TTS)
  settings/          Encrypted settings store, connection tester, voice prefs
app/src/test/        57 JVM tests (MockWebServer + a protocol-aware fake gateway)
app/src/androidTest/ DictationProbeTest: on-device dictation-chain diagnostic
docs/plans/          The implementation plan this app was built from
```