# Hand-over

Details: [README.md](../README.md).

## Architecture

Android app (Kotlin, Gradle) with a home-screen widget and a full-screen dashboard. It talks only to the
waterh_to_garmin service over LAN/WireGuard with the server URL and `SYNC_KEY`; no other credentials on the phone.

```mermaid
flowchart LR
  W["Widget / dashboard<br/>WorkManager refresh every 30 min"] -->|GET /status| S["waterh_to_garmin :8000"]
  W -->|GET /sync| S
  W -->|GET /add?ml=… (coffee buttons, undo = negative)| S
  S --> G["Garmin Connect"]
  B["WaterH bottle"] -->|BLE, every 15 min + sync tap| BW["BottleWorker / BottleGatt"]
  BW -->|POST /bottle| S
  BW -->|today's total for its screen| B
```

Bottle path: `BottleProtocol` (pure Kotlin, unit-tested) → `BottleGatt` (one BLE session) → `BottleWorker`
(schedule, upload). Sips are saved in `PendingSips` (SharedPreferences, `commit()`) **before** the bottle is
told to delete them, and leave the phone only after the server answers 200.

## Runbook

| Task | Command |
|---|---|
| Build + tests | `./gradlew :app:testDebugUnitTest :app:assembleDebug` (JDK 17+, SDK platform 36 + build-tools 37 in `local.properties`; desktop: `~/android`) → `app/build/outputs/apk/debug/app-debug.apk` |
| Install | `adb install app-debug.apk`, place the widget, enter server URL + `SYNC_KEY` in the app |

| Symptom | Cause | Fix |
|---|---|---|
| Widget missing from a cover-screen picker | a configure activity is declared | keep `android:configure` out |
| Taps fail when away | phone not on LAN/WireGuard | connect; taps are never queued |
| Goal differs from Garmin Connect | Garmin changed the goal rule | adjust `garmin_status()` on the server |
| "bottle not reachable" | out of range, or the WaterH app holds the connection | normal when away; otherwise uninstall/force-stop WaterH |
| "0 new sips" with no battery, or "⚠ bottle didn't answer" | connected and wrote, but no notification came back (cause still open, first seen 2026-12-13 on 1.8.0) | read the step log under **Read bottle now** (1.8.1+): `<<` lines are bottle replies, `>>` our writes; no `<<` at all means notifications never arrived |
| "N waiting (…)" | server unreachable or refused the batch | sips stay on the phone and retry each run; check the message |
| Sips missing | WaterH app read them first | only one reader may run |

## Decisions

- **2026-12-13** The phone no longer sends the bottle's today counter (tag 04) with uploads. After every read it
  writes Garmin's total (cloud + coffee) onto that counter for the display, so comparing it with the bottle sips
  only produced false "differs by N ml" warnings. The server still accepts `bottle_today` if sent.

- **2026-12-13** Read the bottle directly over BLE instead of relying on the WaterH app. Connect by address (no
  scan, so only `BLUETOOTH_CONNECT`); WorkManager every 15 min (its minimum, no foreground service). Sips are saved
  on the phone before the bottle ack, uploaded to `POST /bottle`, and the bottle clock is reset when off by >60 s.
- **2026-12-13** compileSdk 36 / build-tools 37 to match the SDK installed on the desktop (targetSdk stays 35).

- **2026-08-19** No configure activity (cover-display pickers exclude widgets that need setup); settings in the app.
- **2026-08-19** Coffee buttons log straight to Garmin through the server's ledger; offline taps fail fast.
- **2026-08-19** Cleartext HTTP allowed because transport is LAN/WireGuard.

## Assumptions

- The server exposes `/status`, `/sync`, `/add` with the v2 delta-based sync.
- Debug-signed APK is fine for personal sideloading.
