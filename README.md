# WaterH Widget (Android)

A home-screen widget for the [waterh_to_garmin](https://github.com/spogulis/waterh_to_garmin)
service. Shows today's water intake against Garmin's **dynamic** hydration goal
(base goal + estimated sweat loss from your activities — the auto-increase your
Fenix applies after workouts), with one-tap manual sync.

```
┌──────────────────────────────────┐
│ 1250 / 2950 ml                ↻  │
│ ████████████░░░░░░░░░░░░░░░░░░░  │
│ 42% · goal +550 sweat · 14:05    │
└──────────────────────────────────┘
```

- **Tap anywhere** on the widget → refresh from the server (`GET /status`).
- **Tap ↻** → run a WaterH → Garmin sync (`GET /sync`), then refresh.
- **Coffee buttons** (black ☕ / white / cappuccino, each with its own icon):
  one tap logs a configurable amount (`GET /add?ml=…`) straight into Garmin.
  Each button can be disabled and its ml amount set in the app's settings.
  Requires the server's delta-based sync (v2+), which never absorbs manual
  Garmin additions into the bottle total. Offline (no signal, WireGuard
  reconnecting) a tap is kept on the phone ("☕ 1 waiting for a connection")
  and sent as soon as there is a network, retried with backoff. Only for the
  day it was tapped: Garmin adds to today, so a coffee left from yesterday is
  dropped (the widget says so). Undo on a waiting coffee just forgets it. If
  the connection drops after a request was sent, it is not sent again (it may
  have been added): the widget asks you to check.
- Auto-refreshes every 30 minutes via WorkManager (network required; Doze may
  delay it — tap to force). A refresh that fails on the network (Wi-Fi ↔
  mobile + WireGuard switch) is retried after 30 s, 1, 2, 4 and 8 min while the
  last numbers stay with "· reconnecting…"; the error shows only after those
  retries, when the last numbers are over an hour old, or at once when the
  server itself answers with an error.
- No credentials on the phone: only the server URL and the `SYNC_KEY`.

## Requirements

- The waterh_to_garmin service running on your LAN with the `/status` endpoint
  (added alongside this widget — redeploy the service: `docker compose up -d --build`).
- The phone must reach the server: on home Wi-Fi or through your WireGuard
  tunnel. The app allows cleartext HTTP because the tunnel/LAN provides the
  transport; don't point it at a server across the public internet unless it's
  behind HTTPS.

## Cover displays (Motorola Razr and similar)

The widget deliberately declares **no** `android:configure` activity: cover-
screen widget pickers exclude widgets that require a setup step and ignore
`configuration_optional` (verified on a Razr 60 — dropping `configure` is
what made the widget appear in the external display's widget list; keyguard
category, small minimums, and previewImage alone did not). Settings live in
the app instead. There's also a full-screen dashboard (the launcher activity)
for running the app itself on a cover display.

## Build

Needs JDK 17+ and the Android SDK with platform 36 and build-tools 37 (set
`sdk.dir` in `local.properties`). On the desktop both live in `~/android`;
set `JAVA_HOME` to `~/android/jdk-21…` first:

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug
# → app/build/outputs/apk/debug/app-debug.apk
```

Unit tests cover the bottle protocol (with real captured bytes) and the
phone's queue of not-yet-uploaded sips. The Bluetooth session itself only runs
on a phone.

## Install & set up

1. Copy `app-debug.apk` to the phone (or `adb install app-debug.apk`) and
   install it — allow "install unknown apps" for your file manager when asked.
2. Long-press the home screen → **Widgets** → *WaterH Widget* → place it.
   The settings screen opens automatically.
3. Enter the server URL (e.g. `http://10.x.x.x:8000` — your LAN/WireGuard IP)
   and the `SYNC_KEY` from the server's `.env`. Hit **Test**, then **Save**.

Settings can be changed anytime by opening the *WaterH Widget* app.

## Reading the bottle directly (replaces the WaterH app)

The app can talk to the bottle over Bluetooth itself, so the WaterH app is no
longer needed (protocol: `docs/BLE_PROTOCOL.md` in waterh_to_garmin). Every
15 minutes, and when you tap sync, it:

1. connects to the bottle by its address (no scanning, no location permission),
2. reads the stored sips and moves their times onto the phone clock (the
   bottle's clock drifts; it's reset once it's more than a minute off),
3. **saves them on the phone first**, then tells the bottle to delete them,
4. uploads them to the server's `POST /bottle`; anything that fails to upload
   waits on the phone and goes up next time,
5. shows Garmin's total for today (water + coffee) on the bottle's screen.

Set up: settings → *Bottle over Bluetooth* → enter the address (nRF Connect
shows it, e.g. `A4:C1:38:3A:4A:D7`) → **Read bottle now** → allow *Nearby
devices*. The result line under it says what happened.

- **Uninstall the WaterH app** (or keep it force-stopped). Whoever reads the
  bottle first takes the sips, and the other never sees them.
- Switch the server to `WATER_SOURCE=bottle` any time: uninstall the WaterH app, run one
  last `/sync`, then switch. On that day the server adds the bottle sips on top of the cloud's.

## How the dynamic goal is computed

Garmin's hydration API reports the goal (`goalInML`) and the estimated sweat
loss (`sweatLossInML`). `goalInML` already includes the automatic sweat-loss
increase after activities, so it is used as-is; adding the sweat loss on top
would count it twice. The server's `/status` endpoint returns `goal_ml`
(= `goalInML`), `sweat_loss_ml` (display only, the "+550 sweat" text) and
`goal_base_ml` (= goal − sweat). If your Garmin Connect goal ever differs from
the widget's, Garmin changed the rule and `garmin_status()` in
`waterh_to_garmin.py` is the place to adjust.

The bottle gets the same goal. After each read, when Garmin's `goal_ml`
differs from the goal stored on the bottle, the phone writes it with the
clock + goal + reminder command, sending back the reminder schedule it just
read so your reminder settings stay as they are. Then it writes today's total,
so the % on the bottle's screen matches Garmin. If the bottle didn't report
its reminder schedule, the goal is left alone (writing it would reset the
reminders); the settings log then shows "goal not set: reminder schedule unknown".
