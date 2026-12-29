**🇬🇧 English** | **[🇷🇺 Русский](ARCHITECTURE.md)**

# Technical Architecture — KC97 Cockpit Launcher (v4.2)

## 1. Target Platform & Design Philosophy

Designed specifically for aftermarket KTE Android head units (tested on **KTE KC97 / X20G_CJ01_KTE**, MediaTek MT6797 Helio X20, 4 GB RAM, real **Android 8.0 Oreo API 26**, `2000×1200` @ `240 dpi` display).

Core design principle — **zero external dependencies and zero WebViews**:
- Entire UI is constructed programmatically using native Android `View` and `Canvas` APIs.
- Avoiding AndroidX, Gradle bloat, and Chromium WebViews keeps pure bytecode around **~150 KB** (**~1.8 MB** total signed APK including 78 uncompressed offline studio Russian voice MP3 clips across 3 voice packs), idle CPU near **0%**, and active RAM footprint around **~45–55 MB**.
- A persistent base copy is installed under `/kuser/app/KC97CarLauncher/KC97CarLauncher.apk` (leaving `dm-verity` `/system` untouched) so `PackageManager` grants `FLAG_SYSTEM` on boot, while `/ksys/etc/accwhitelist.conf` and `/ksys/etc/recentlist.conf` protect the process across `ACC OFF` sleep cycles.

---

## 2. Source Code Modules

| Class | Responsibility |
|---|---|
| `MainActivity` | Thin UI client (`CockpitForegroundService.UiObserver`): RHD/LHD responsive dashboard layout (67% map on left with center-edge controls + 33% telemetry on right; bottom 51% dock + 49% media deck), tappable `tvCheckEngineBadge` (`⚠ Check`) & `tvCameraBanner` («🚫 Камеры здесь нет»), 4-category settings hub, Diagnostics / Trip Summary / OTA dialogs, auto-night brightness, and managed DVR autostart/minimize. |
| `ProvisioningReceiver` | Non-exported (`android:exported="false"`, `WRITE_SECURE_SETTINGS`) provisioning receiver invoked strictly by `root/ADB` during `install.ps1` (blocked for all third-party apps): updates Wi-Fi ADB toggle, strict IPv4 Home Wi-Fi config, and OBD MAC. |
| `CockpitForegroundService` | Primary background engine (`IMPORTANCE_LOW`): pauses cleanly on `ACTION_SCREEN_OFF` (closing GPS/OBD/logger without `stopSelf()`) and wakes autonomously on `ACTION_SCREEN_ON`, owning `LocationManager`, `ObdBridgeManager`, `SpeedCameraManager`, `RouteManager`, `TripLogger`, `VehicleHealthMonitor`, 1 Hz GPS+OBD tunnel speed watchdog, and `MT6797` adaptive thermal control (`65°C / 56°C`). Survives `MainActivity` destruction under Navigator. |
| `VehicleHealthMonitor` | Fresh-sample-sequenced voice & visual vehicle health monitor: engine overheat (`≥ 108°C` across ≥ 2 distinct fresh `0105` readings, reset `≤ 104°C`), alternator charge drop (`< 12.2 V` across ≥ 2 fresh `ATRV` readings & ≥ 8 s @ `≥ 600 RPM`), moving with raised handbrake (`≥ 12 km/h` × 3 s), and active Check Engine MIL (`PID 0101` — strictly once per ACC session without reconnect spam). |
| `CrashHandler` | Uncaught exception logger saving timestamped stack traces to `/sdcard/KC97Logs/crash_*.txt` (retains 15 newest files). |
| `BackupManager` | Synchronous (`commit()`) export & restore of all 4 `SharedPreferences` + `user_cameras.txt` + `ignored_cameras.txt` to `/sdcard/KC97Logs/kc97_backup.json`, immediately reloading live `ObdBridgeManager` stats & subsystems via `reloadAfterBackupRestore()`. |
| `OtaUpdater` | 1-tap GitHub Releases (`/latest`) updater: atomic APK download, `packageName` + `versionCode` + exact **signing certificate SHA-256** verification, detached root installer (`nohup ... &`) with `.bak` backup, `/kuser/app/KC97CarLauncher/KC97CarLauncher.apk` sync, automatic rollback on `pm install -r` failure, and automatic `MainActivity` relaunch. |
| `NativeMapView` | Multi-threaded raster tile renderer for Yandex Maps (EPSG:3395) with dedicated disk vs. network thread pools + retry backoff, automatic corrupt-tile deletion & network re-fetch, atomic `.tmp` + `fsync` writes, live traffic (`jgo`), route polylines, speed camera markers, and `ColorMatrix` night dimming. |
| `ObdBridgeManager` | Process-wide single-instance (`INSTANCE_LOCK` + `sppConnectGate`) ELM327 v1.5 poller over `/dev/socket/goc_spp` (exact 12-byte MAC frame) + `/data/goc/bt_conf.ini` auto-discovery + `127.0.0.1:35000` TCP bridge + Speed-Density fuel computer with multi-tank `calib_km`/`calib_liters` window, `≈` GPS-fallback fuel tagging, and `finally` / `ACTION_SCREEN_OFF` teardown. |
| `CarMediaListenerService` | `NotificationListenerService` + `MediaSessionManager` + background `MediaBrowser` cold-start `▶ Play` wakeup (with `cancelPendingPlayFallbacks` on pause/sleep) + `WRITE_SECURE_SETTINGS` self-heal + `su 0 dumpsys media_session` fallback: metadata, cover art, live `getQueue()` playlist, `skipToQueueItem()`, and native Like `♥` (`PlaybackState.CustomAction` / `Rating`) for Yandex Music & Spotify. |
| `MediaIconButton` | Custom vector Canvas renderer for oversized `PREV`, `PLAY`, `PAUSE`, `NEXT`, `MINUS`, `PLUS`, `HEART_OUTLINE`, and `HEART_FILLED` buttons. |
| `SpeedCameraManager` | Direction-aware 420 m speed camera warner (dynamic `computeDynamicCorridorHalfWidthM` `d²/2R` highway curve corridor & narrow city filter, `190 m` multi-pole intersection deduplication, honest `SPEED=0` generic voice, `+9 km/h` margin, 3 bundled `STORED` Russian voice packs), `# DB_EPOCH` freshness selection, and validated atomic GitHub Raw sync. |
| `RouteManager` | Nominatim geocoder, `hasFix()`-guarded Home/Work favorites, exact `pointToSegmentMeters` polyline segment tracking, active OSRM preservation when offline, `RouteChangeListener` live map refresh, `routeGen` cancellation guard, and offline Chuy–Boom–Issyk-Kul corridor router. |
| `OfflineMapUpdater` | On-device Wi-Fi downloader for missing regional & `z=14` Boom Gorge offline tiles. |
| `TripLogger` | Silent 1 Hz CSV telemetry black box (`/sdcard/KC97Logs/*.csv`, 30-day retention) with 1-tap Share export. |
| `CarStatusView` / `AppDrawerDialog` | Dynamic top-down car graphic (headlights, brake lights, reverse) and 6-column dark app drawer. |

---

## 3. ELM327 OBD-II over `/dev/socket/goc_spp` (SD-968)

On KTE head units using the external **SD-968** UART Bluetooth module (`/dev/ttyMT3`, daemon `/ksys/bin/sdsdk968`), Android's standard `com.android.bluetooth` service is stripped, but SPP access is exposed through a world-accessible Unix socket:
- Socket path: `/dev/socket/goc_spp` (`srwxrwxrwx`, usable without root).
- **Critical `sdsdk968` binary detail (`sub_97c0` @ `0x0097e8`):** when `spp_handle == 0` after reboot/sleep, the daemon checks `cmp r1, #0xc` (`len == 12`)! You MUST write **strictly 12 ASCII bytes of the MAC address WITHOUT `\r\n`** (e.g., `"AABBCCDDEEFF"`) and wait `~4.5 s` for `bt_spp_connect` (`0x18b9c`) to open the RFCOMM channel. Appending `\r\n` (14 bytes) skips `bt_spp_connect`, while sending `AT#SP` to `/dev/goc_serial` triggers Apple iAP and forces `KteBTService` to kill/restart `sdsdk968`.
- Auto-MAC discovery: `ObdBridgeManager` automatically parses `/data/goc/bt_conf.ini` (`[PAIRSTLIST]`) to discover the paired `OBDII` adapter address.
- Once connected, the socket behaves as a raw transparent serial link to ELM327.

### Reliable Honda ECU Reconnect Cycle (ISO 9141-2)
1. Adapter setup: `ATZ` → `ATE0` → `ATL0` → `ATS0` → `ATSP0`.
2. Battery voltage query `ATRV` (works even in `ACC` / ignition OFF).
3. ECU handshake (`handshakeEcu`):
   - `ATPC` (close stale protocol session) → `ATSP0` → `0100` with a full `12 s` deadline.
   - Crucial Android 8 `LocalSocket` detail: read timeouts throw plain `IOException("Try again")` (`EAGAIN`) instead of `SocketTimeoutException`; `sendCmd` catches this and continues waiting up to the full deadline so Honda's 5-baud `BUS INIT: ...` (~4.5–5 s) never aborts prematurely.
4. On ECU loss (`NO DATA` / `UNABLE` / `ERROR` when engine stops), stats are persisted immediately, the badge turns yellow (`connecting = true`), and clean protocol handshakes resume automatically on next ignition ON.

### Transparent TCP Bridge (`127.0.0.1:35000`)
- Thread `OBD-TcpBridge` listens on `127.0.0.1:35000`.
- When an external scanner (such as Car Scanner ELM OBD2) connects, the launcher saves fuel stats, releases `goc_spp`, pipes bytes bidirectionally (`TCP ↔ goc_spp`), and automatically resumes telemetry polling once the external client disconnects.

---

## 4. Speed-Density Fuel Consumption Model

For ECUs without PID `0110` (MAF) or `015E` (Fuel Rate) — verified on **Honda Stream RN3 (K20A, `0100 = 4100BE3EA801`)** — fuel rate is computed via the ideal-gas Speed-Density equation using `010B` (MAP, kPa), `010C` (RPM), `010F` (IAT, °C), and `010D` (Vehicle Speed, km/h):

$$\text{MAF}_{\text{est}}\text{ (g/s)} = \frac{\text{RPM} \cdot \text{MAP}_{\text{kPa}}}{T_{\text{IAT (K)}}} \cdot V_{\text{eng (L)}} \cdot \text{VE} \cdot 0.02904$$

$$\text{Fuel Rate (L/h)} = \text{MAF}_{\text{est}} \cdot \frac{3600}{14.7 \cdot 745} \approx \text{MAF}_{\text{est}} \cdot 0.3287$$

- Constant `0.02904` derives directly from the 4-stroke ideal gas law: $\frac{1000 \cdot 28.97}{8.3145 \cdot 120000} \approx 0.029036$.
- **Log-Calibrated `VE(MAP, RPM)` Curve (fitted across 72 real CSV trip logs on Honda K20A RN3):** piecewise-linear manifold-pressure curve (`0.460` at `≤ 20 kPa` → `0.505` at `30 kPa` → `0.575` at `45 kPa` → `0.650` at `55 kPa` → `0.785` at `75 kPa` → `0.845` at `≥ 95 kPa`) scaled by RPM modifier (`0.970..1.030` across `600..7000 RPM`), `0103` cold open-loop enrichment, and user `±30%` trim / multi-tank `calib_km` & `calib_liters` pump calibration.
- **DFCO (Deceleration Fuel Cut-Off):** when `RPM > 1200`, `MAP ≤ 22 kPa`, and `Speed > 15 km/h` (or `fuelSys == 4`), instant fuel rate clamps to `0.0 L/h`.
- **Persistence:** `total_km`, `total_liters`, `calib_km`, and `calib_liters` are flushed to `SharedPreferences` (`kc97_obd_stats`) every 15 seconds, on ECU disconnect, on `ACC OFF` sleep, and in `onPause()` / `onDestroy()`.

---

## 5. Coolant Thresholds & Anti-Drift Speed Filter

### Coolant Temperature (`0105`, °C = byte - 40)
- `< 50°C` — 🔵 Blue (`#38BDF8` / `#0D2842`)
- `50 .. 98°C` — 🟢 Green (`#4ADE80` / `#0F2920`)
- `99 .. 107°C` — 🟡 Yellow (`#FDE047` / `#3B2A0A`)
- `≥ 108°C` — 🔴 Red (`#FCA5A5` / `#4C0D19`) + `car_overheat.mp3` voice alert across ≥ 2 fresh `0105` samples

### Anti-Drift Speedometer Fusion, 3.5 s Watchdog & Tunnel Fallback (v3.2–v3.3)
- **Pure Satellite `GPS_PROVIDER` Stream:** `NETWORK_PROVIDER` subscription is omitted to prevent 300–1500 m cell-tower jumps, and stale `getLastKnownLocation` (`> 4 s`) only pans the initial map preview (`setInitialPreviewCenter`) without setting `hasFix()`.
- **Unified ECU (`010D`) Fusion & Tunnel Fallback (`recomputeUnifiedSpeedAndWatchdog`):**
  - When ECU is fresh (`≤ 3.5 s`) and `010D == 0` → strictly **`0 km/h`** regardless of `1400 RPM` cold fast-idle or roof GNSS multipath.
  - When both GNSS & ECU are fresh and `010D > 0` → uses Doppler GNSS speed (within `8 km/h` agreement) while compensating PID `010D` integer `floor()` truncation (`+0.45 km/h`) and pre-ECU rollout distance for exact dashboard odometer parity.
  - **Inside tunnels (`!gpsFresh && obdFresh`):** seamlessly switches speedometer to live ECU `010D` speed with **`◌ Тоннель • OBD`** status and clears any stale camera banner.
  - When all sources drop (`> 3.5 s`), clears frozen speed values to **`—`** (`◌ Поиск GPS…`).
- **Pre-ECU / Ignition OFF Stationary Deadband:** leaving `0 km/h` requires either `≥ 14 km/h` (`accuracy < 16 m`) or **3 consecutive fixes** `≥ 8 km/h` (`accuracy < 20 m`); returns to `0` below `5 km/h`.

---

## 6. Speed Camera Radar, Multi-Pole Intersection Deduplication & Background Service (v3.3–v4.2)

- **Uninterrupted Background Operation & Autonomous Sleep/Wake (`CockpitForegroundService`):** an `IMPORTANCE_LOW` Foreground Service runs during `ACC ON`; on `ACTION_SCREEN_OFF` it **pauses instead of stopping** (shutting down GPS, OBD, logger, and 1 Hz watchdog at 0% CPU) and **wakes autonomously on `ACTION_SCREEN_ON`** (resetting `tripMaxSpeedKmh = 0`), even if Android destroyed `MainActivity` underneath Yandex Navigator or YouTube.
- **3-Layer "1 Intersection = 1 Announcement" & Adaptive Curve Corridor:**
  1. **Adaptive Road-Corridor Cross-Track Filter (`computeDynamicCorridorHalfWidthM`, `sqrt(distNorm)`):** in addition to strict `±55°` front-hemisphere gating, lateral offset `crossTrackM = dist · sin(offBow)` scales `58 → 125 m` in city traffic (catching sharp `R = 300 m` curves at **`~255 m` / ~15 s at 60 km/h** while rejecting parallel city streets `≥ 166 m` away) and expands to `195 m` at `90 km/h @ 420 m` (catching `R = 500 m` highway curves at full `410–420 m`).
  2. **Intersection Cluster Cooldown (`190 m` + `16 s` gap):** announcing *«Впереди камера на 60»* automatically marks all 4–6 sibling corner poles within `190 m` as announced, unless an upcoming camera has a **stricter** positive limit (e.g., `40 km/h` school zone after `60`).
  3. **Timestamped `# DB_EPOCH` Selection, Honest `SPEED=0` + `≥ 70 km/h` `over_gen.mp3` Alert:** unknown-limit intersection cameras retain `SPEED=0` (announcing generic *«Впереди камера»* normally and urgent `over_gen.mp3` + red banner above `≥ 70 km/h`); `reloadCameras()` compares `# DB_EPOCH` headers so newer APK assets override older `/sdcard` syncs and vice versa; all 78 voice MP3s (66 speedcam + 12 vehicle health) are normalized to POSIX `/` `STORED` 4-byte `zipalign`ed entries.

---

## 7. Adaptive `MT6797 Helio X20` Thermal Governor (`65°C / 56°C`)

- Below **`65°C`**, all **10 cores** (including `2× Cortex-A72 @ 2.31 GHz`) remain online for fast cold launches of Yandex Music, Spotify, and Navigator without background ANR dialogs.
- At **`≥ 65°C`**, Cluster 2 (`cpu8/cpu9`, `2966 mW` cap via `/proc/ppm/policy/thermal_limit`) parks automatically until temperature cools to **`≤ 56°C`**, keeping the fanless head unit in the `55–64°C` range instead of `85–91°C`.

---

## 8. KTE / KC97 Hardware Interfaces

| Signal | System Source | Values |
|---|---|---|
| Headlights / Illumination | `Settings.System` → `"Headlamp"` | `0` off, `1` on (triggers auto-night dimming: window brightness `0.28` + darkened map) |
| Physical Handbrake Wire | `/sys/devices/virtual/kte/kte_hand_brake/hand_brake_status` | `0` released, `1` engaged |
| Reverse Gear | `Settings.System` → `"backcar_satus"` | `0` off, `1` active |
| CPU Thermal Sensor | `/sys/class/thermal/thermal_zone1/temp` | millidegrees °C |
| Bluetooth Audio (`KteBluetooth`) | Broadcasts `com.kte.bluetooth_*` | `playPause`, `next`, `previous`, `playName`, `playStatus`, `btState`, `getName` |
