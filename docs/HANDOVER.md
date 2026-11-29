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
```

## Runbook

| Task | Command |
|---|---|
| Build | `./gradlew :app:assembleDebug` (JDK 17+, Android SDK in `local.properties`) → `app/build/outputs/apk/debug/app-debug.apk` |
| Install | `adb install app-debug.apk`, place the widget, enter server URL + `SYNC_KEY` in the app |

| Symptom | Cause | Fix |
|---|---|---|
| Widget missing from a cover-screen picker | a configure activity is declared | keep `android:configure` out |
| Taps fail when away | phone not on LAN/WireGuard | connect; taps are never queued |
| Goal differs from Garmin Connect | Garmin changed the goal rule | adjust `garmin_status()` on the server |

## Decisions

- **2026-08-19** No configure activity (cover-display pickers exclude widgets that need setup); settings in the app.
- **2026-08-19** Coffee buttons log straight to Garmin through the server's ledger; offline taps fail fast.
- **2026-08-19** Cleartext HTTP allowed because transport is LAN/WireGuard.

## Assumptions

- The server exposes `/status`, `/sync`, `/add` with the v2 delta-based sync.
- Debug-signed APK is fine for personal sideloading.
