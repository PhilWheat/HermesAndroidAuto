# Implementation Plan — Hermes on Android Auto

Approved design (2026-12-19): a personal Android Auto
messaging app that talks to a self-hosted Hermes agent gateway
over the phone's existing Tailscale connection. Head unit shows the last five
interactive sessions of the configured profile as native Android Auto
conversations; voice replies are transcribed by the Android Auto host
(on-device on modern Pixels); the transcribed text is submitted to the selected
Hermes session over the gateway WebSocket; Hermes' reply updates the
conversation and also arrives as a MessagingStyle notification. A visible
"Hermes is working" state covers request processing, and a compose action
starts brand-new conversations.

## Verified facts the implementation builds on

- Target: a Hermes 1.0.7+ gateway running in multiplex mode with basic
  username/password auth (the Webapp listener, e.g. port 9119).
- Login: `POST /auth/password-login` body `{"provider":"basic","username":...,"password":...}`
  → cookies `hermes_session_at` (12 h) + `hermes_session_rt` (30 d refresh).
- Login: `POST /auth/password-login` body `{"provider":"basic","username":...,"password":...}`
  → cookies `hermes_session_at` (12 h) + `hermes_session_rt` (30 d refresh).
- `GET /api/sessions?limit=N` → sessions with `id,title,preview,last_active,
  message_count,source,created_source,archived,hidden,pinned,unread,profile`.
- `GET /api/sessions/{id}/messages?inline_images=false` → transcript rows.
- `GET /api/status`, `GET /api/profiles` → health + profile discovery.
- Chat transport: WebSocket `/api/ws` (cookie-authenticated; plain GET 404s),
  JSON-RPC 2.0, host protocol `hermes-gateway-v1`: server pushes
  `{method:"event",params:{type,payload}}` frames (`gateway.ready` first),
  client calls methods with `{jsonrpc:"2.0",id,method,params}` and correlates
  responses by `id`. Session verbs: `session.resume`, `prompt.submit`
  (`{session_id, text}`), `session.events.since`; `gateway.ping` heartbeat.
  Exact canonical event/param shapes: consult the open-source
  `NousResearch/hermes-agent` repo (`tui_gateway/contracts/canonical*.py`)
  when implementing Task 5.
- The OpenAI-compatible API server is NOT used (it cannot continue sessions
  owned by Desktop/CLI; the webapp WebSocket can).
- Car UI: androidx.car.app 1.8.0, category `androidx.car.app.category.MESSAGING`,
  `minCarApiLevel 7`, `automotive_app_desc.xml` with `<uses name="notification"/>`
  + `<uses name="template"/>`, empty `NotificationListenerService` declared
  (launcher visibility on Android Auto 13+ requires notification access),
  `ConversationItem` list in a `ListTemplate`; host provides Play / Mark-read /
  Reply(voice) actions wired through `ConversationCallbackDelegate`
  (`sendTextReply`, `sendMarkAsRead`).
- No app-level mic/TTS: no RECORD_AUDIO permission; the car host does
  recognition and readout.

## Global constraints

- Toolchain: AGP 9.4.0, Gradle 9.6.0 (wrapper), JDK from Android Studio JBR
  (`C:\Program Files\Android\Android Studio\jbr`, JDK 25; AGP needs 17+),
  Kotlin 2.3.21, compileSdk 36, targetSdk 36, minSdk 34 (Pixel 9 personal app).
- Android SDK at `%LOCALAPPDATA%\Android\Sdk` (standard location, so Android
  Studio finds it too): cmdline-tools, platform-tools, platforms;android-36,
  build-tools;36.0.0.
- Test command: `.\gradlew.bat :app:testDebugUnitTest` (JVM unit tests).
  Build check: `.\gradlew.bat :app:assembleDebug`.
- TDD for all production code. Recorded-payload JSON fixtures in
  `app/src/test/resources/`. No production code without a failing test first.
- Package name: `com.wheat.hermesauto`.
- Credentials are the user's own, stored only in the app's private storage
  (EncryptedSharedPreferences) — never in git. Dev credentials appear in no
  committed file; tests use fixture JSON only.
- Kotlin everywhere (this is an Android app; the global "prefer C#" rule
  applies to data tooling, not Android development).

## Task 1: Build environment — Android SDK + Gradle 9.6 on this machine

Objective: make `sdkmanager`, an installed SDK platform, and a working Gradle
available so later tasks can build and run tests.

Steps:
1. Download Android commandline-tools for Windows from dl.google.com into
   `$env:TEMP\android-cmdline-tools.zip` (use the current `commandlinetools-win-*_latest.zip`
   filename; resolve via the repository manifest if the well-known URL 404s).
2. Extract to `%LOCALAPPDATA%\Android\Sdk\cmdline-tools\latest` (nested `cmdline-tools`
   dir corrected so `sdkmanager.bat` sits at `cmdline-tools\latest\bin\sdkmanager.bat`).
3. With `JAVA_HOME=C:\Program Files\Android\Android Studio\jbr`, run
   `sdkmanager --sdk_root=%LOCALAPPDATA%\Android\Sdk "platform-tools" "platforms;android-36" "build-tools;36.0.0"`
   with `--licenses` accepted (`yes |` pipe or `--licenses` pre-step).
4. Download `gradle-9.6.0-bin.zip` from services.gradle.org into
   `$env:TEMP`, extract to `E:\tools\gradle-9.6.0` (or `%LOCALAPPDATA%\gradle-dist`).

Expected: `sdkmanager --list_installed` shows platform-tools,
platforms;android-36, build-tools;36.0.0; `gradle-9.6.0\bin\gradle.bat --version`
prints Gradle 9.6.0 under the JBR JVM.

Commit: none (environment only; record in ledger). `local.properties` (sdk.dir)
is created in Task 2 and is git-ignored.

## Task 2: Project scaffold that assembles

Objective: a minimal Gradle Android project whose debug APK builds.

Steps (configuration — TDD-exempt):
1. `settings.gradle.kts` with pluginManagement (google+mavenCentral repos),
   dependencyResolutionManagement, `rootProject.name = "HermesAndroidAuto"`,
   include `:app`.
2. Root `build.gradle.kts` declaring AGP 9.4.0 + Kotlin 2.3.21 +
   kotlin-plugin-compose plugin versions via `plugins { id(...) version ... apply false }`.
3. `gradle/wrapper/*`: generated by `E:\tools\gradle-9.6.0\bin\gradle.bat wrapper --gradle-version 9.6.0`
   (with JAVA_HOME=JBR). Include `gradlew.bat`, `gradlew`.
4. `app/build.gradle.kts`: android block (namespace `com.wheat.hermesauto`,
   compileSdk 36, minSdk 34, targetSdk 36), built-in Kotlin via AGP 9, compose
   plugin, release minify off, unit-test config; dependencies:
   `androidx.car.app:app:1.8.0`, `androidx.car.app:app-projected:1.8.0`,
   Compose BOM + activity/material, `androidx.core:core-ktx`,
   OkHttp (5.x stable), `kotlinx-serialization-json`, `androidx.security:security-crypto`,
   JUnit4, OkHttp MockWebServer (test).
5. Minimal `AndroidManifest.xml` (INTERNET permission, launcher activity),
   `MainActivity` with a trivial Compose "Hermes Auto" text, resource strings/icons.
6. Write `local.properties` with `sdk.dir` (git-ignored).

Expected: `.\gradlew.bat :app:assembleDebug` exits 0 and
`app\build\outputs\apk\debug\app-debug.apk` exists. First run also verifies
Gradle wrapper self-download works with the JBR.

Commit: `Scaffold Android app project (AGP 9.4, compose, car-app 1.8)`.

## Task 3: HermesClient REST — login, status, sessions list (TDD)

Objective: network layer for REST endpoints with cookie auth, plus the
interactive-session filter that yields the last five sessions.

Interfaces produced (consumed by Tasks 5–8):
- `HermesConfig(baseUrl, username, password, profileName)`
- `HermesClient` (OkHttp, kotlinx-serialization): `login()`, `status()`,
  `sessions(limit)` → `List<SessionSummary>`, transparent re-login on 401.
- `SessionSummary(id, title, preview, lastActiveMs, unread, pinned, model,
  source, archived, hidden)`
- `SessionFilter.selectInteractive(sessions, count=5)`: exclude
  `source` in {cron, tool} (keep `local`/`desktop`-created interactive chats),
  exclude `archived`/`hidden`, sort by `lastActiveMs` desc, take 5.

RED: `HermesClientTest` (MockWebServer):
- login posts `provider=basic` credentials to `/auth/password-login`,
  captures the `hermes_session_at` cookie and sends it on `/api/sessions`;
- parses the recorded sessions payload fixture (captured 2026-12-19 from the
  live instance, trimmed to 8 rows including a `source:"cron"` row and an
  `archived:true` row) into `SessionSummary` fields;
- 401 on sessions triggers exactly one re-login then succeeds.
RED: `SessionFilterTest`:
- keeps `local` sessions ordered by last activity desc;
- drops `cron`/`tool`-source sessions, archived, hidden;
- takes at most five.

GREEN: implement client + models + filter.
Expected: `.\gradlew.bat :app:testDebugUnitTest` green; build green.

Commit: `Hermes REST client: login, session list, interactive filter (TDD)`.

## Task 4: Session transcript for conversation prefill (TDD)

Objective: fetch a session's recent messages and map them to a
conversation-readout model.

Interfaces produced (consumed by Task 6): `SessionMessages(id, messages)`,
`ChatMessage(sender, body, receivedAtMs, isRead)`, plus
`HermesClient.sessionMessages(id, limit)`.

RED: `TranscriptTest` with a recorded `/api/sessions/{id}/messages`
fixture: parses rows into user/assistant `ChatMessage` ordered oldest→newest
(`ConversationItem` requires oldest first), skips non-user/assistant rows,
drops `[image]` placeholders from body, handles empty transcript.
GREEN: implement.
Expected: unit suite green.

Commit: `Session transcript parsing (TDD)`.

## Task 5: Gateway WebSocket client — prompt submit + completion events (TDD)

Objective: `HermesSocket` speaking JSON-RPC `hermes-gateway-v1` over
OkHttp WebSocket: connect with session cookie, `gateway.ready` handshake,
`gateway.ping` heartbeat, `session.resume(session_id)`, `prompt.submit
(session_id, text)`, and event dispatch ending in a completion callback
that carries Hermes' final reply text.

Interface produced (consumed by Tasks 6–7):
`HermesSocket.connect()`, `.submit(sessionId, text, onWorking, onComplete)`,
`.close()`.

Before implementing: pull the canonical contract shapes from the
NousResearch/hermes-agent source (`tui_gateway/contracts/canonical*.py` on
GitHub) to pin exact method params and completion-event payloads; record
what was found in the ledger (a Ruling if the live 1.0.7 instance differs).

RED: `HermesSocketTest` with MockWebServer WebSocket upgrade:
- outgoing `prompt.submit` frame is valid JSON-RPC with params
  `{session_id, text}` and a unique id;
- `gateway.ready` event arms the client; a completion event (per the
  contract pinned above) resolves the submit callback with the reply text
  and clears the working state;
- unrecognized frames are ignored without breaking the stream;
- reconnect: connection loss schedules a re-connect attempt.
GREEN: implement.
Expected: unit suite green.

Commit: `Gateway WebSocket client for prompt submit (TDD)`.

## Task 6: Car app — sessions list screen with ConversationItems

Objective: the Android Auto surface. `HermesCarAppService` (MESSAGING
category, minCarApiLevel 7) → `HermesCarSession` → `SessionsScreen`
rendering a `ListTemplate` whose five `ConversationItem`s come from
`SessionFilter` + `HermesClient`; `ConversationCallbackDelegate.sendTextReply`
submits via `HermesSocket` and shows the working state;
`sendMarkAsRead` clears unread; completion refreshes the list; replies also
fire the notification path (Task 7).

Manifest: CarAppService + intent-filter category
`androidx.car.app.category.MESSAGING`, `automotive_app_desc.xml`
(notification + template), empty NotificationListenerService,
`MainActivity` retained as the phone settings entry later.

RED (JVM-mapped logic, no car-model objects in the test): `CarStateTest`
for a plain `SessionsUiState` reducer: initial loading; sessions loaded
(5 rows, titles, unread badges); reply submitted → working row state;
completion event → reply appended + working cleared; error state.
GREEN: reducer implementation + the car screen/adapter code that maps
reducer state to `ListTemplate`/`ConversationItem` (thin, untested) +
`HostValidator` (ALLOW_ALL_HOSTS in debug).
Expected: unit suite green; `:app:assembleDebug` green.

Commit: `Android Auto sessions list with voice reply submit`.

## Task 7: MessagingStyle notifications + voice reply from notifications

Objective: the required notification-powered messaging companion.
On Hermes reply while the conversation isn't on screen: post a
MessagingStyle notification (CarExtender) for the conversation with the
reply; RemoteInput voice reply on the notification routes the text into the
same submit path; mark-read action clears unread. Conversation visible →
importance lowered (no HUN).

RED: `ReplyIntentTest`: the RemoteInput reply bundle extracts the
transcribed text and the session id from the reply Intent; mark-read
intent parses. GREEN: `HermesReplyReceiver` + `NotificationCenter`
implementation; POST_NOTIFICATIONS runtime request in MainActivity.
Expected: unit suite green; assemble green.

Commit: `MessagingStyle notifications with voice reply`.

## Task 8: Phone settings UI + credential storage

Objective: Compose settings screen — base URL, username, password, profile
picker (default `default`), connection test button — persisted via
EncryptedSharedPreferences; validation of URL form; a `ConnectionTester`
that runs login + status and reports OK/failure reason.

RED: `SettingsRepositoryTest` (Robolectric-free JVM where feasible):
save/load round-trip via an in-memory fake; URL normalization (adds
`http://` when scheme missing, strips trailing slash); invalid URL
rejected; profile defaults to `default`.
GREEN: repository + Compose screen wired to MainActivity.
Expected: unit suite green; assemble green.

Commit: `Settings UI with encrypted credential storage`.

## Task 9: Hardening + README + full-suite verification

Objective: end-to-end robustness and documentation.
Reconnect/backoff on WS loss; explicit error surfaces for Tailscale-down /
gateway-down / auth-failed in the car UI (MessageTemplate) and settings
test output; working-state CarToast; unread refresh when the car screen
resumes; README covering: dev instance URL, phone Tailscale URL setup,
granting notification access, DHU (Desktop Head Unit) testing steps,
sideload steps for the Pixel 9, and Android Auto "Unknown sources" note.
No new production code without failing tests where logic changes; config/
docs are exempt.
Expected: `.\gradlew.bat :app:testDebugUnitTest` fully green;
`:app:assembleDebug` green; README complete.

Commit: `Hardening, error states, README`.

## Final review

Whole-branch review per executing-plans: fresh code-reviewer subagent over
the full diff (BASE = root commit 642a2f9), fix Critical/Important findings
via TDD in one pass, ledger minors, then finishing-a-development-branch.
