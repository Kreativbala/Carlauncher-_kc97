<div align="center">

# 🚗 KC97 Cockpit Launcher

**Ultra-lightweight dark automotive launcher for Android head units (KTE / KC97 / MT6797 / Android 8.0+)**  
*Native Canvas Map, Traffic & SpeedCams (0 WebViews) • Auto-Connect Blue ELM327 v1.5 (`goc_spp`) • Full-Width 2-Row Media Deck with Like ♥ • Auto-Night Headlights*

[![Version](https://img.shields.io/badge/version-4.2.1-00D4FF?style=for-the-badge)](CHANGELOG.md)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-34D399?style=for-the-badge)](#requirements--build-from-source)
[![APK Size](https://img.shields.io/badge/APK%20size-~1.8%20MB%20(78%20clips)-F59E0B?style=for-the-badge)](KC97-Cockpit-Launcher.apk)
[![RAM Usage](https://img.shields.io/badge/RAM-~50%20MB%20(0%20WebViews)-8B5CF6?style=for-the-badge)](docs/ARCHITECTURE.en.md)
[![License: MIT](https://img.shields.io/badge/License-MIT-94A3B8?style=for-the-badge)](LICENSE)

**🇬🇧 English** | **[🇷🇺 Русский](README.ru.md)**

<br/>

![KC97 Cockpit Launcher v4.0](docs/screenshot.png)

| 4-Category Settings Hub | Live Subsystem Diagnostics | Trip & Fuel Cost Summary |
| :---: | :---: | :---: |
| ![Settings Hub v4.0](docs/screenshot_settings.png) | ![Live Diagnostics v4.0](docs/screenshot_diagnostics.png) | ![Trip Summary v4.0](docs/screenshot_trips.png) |

</div>

---

## Why KC97 Cockpit?

Many aftermarket Chinese Android head units (e.g., **KC97 / X20G_CJ01_KTE / Helio X20 MT6797** running Android 8.0) ship with heavy stock or WebView-based launchers that burn 50–130% CPU, eat 500 MB–1 GB of RAM, overheat the SoC, fail to auto-connect cheap blue **Bluetooth ELM327 v1.5** adapters over the external **SD-968** Bluetooth chip, and drop `NotificationListenerService` permissions after reboots.

**KC97 Cockpit** solves all of this in a single **~1.8 MB** pure-Java APK (~150 KB bytecode + 78 bundled studio Russian voice MP3 clips for cameras & vehicle health alerts) with **zero external dependencies** and **zero WebViews**:
- **~0% idle CPU**, cool SoC temperatures, instant startup.
- Custom Canvas dark map + live traffic + Point B routing + offline disk cache.
- Binary-verified **SD-968 `/dev/socket/goc_spp` ELM327 driver** (exact 12-byte MAC frame without `\r\n`) + transparent **TCP bridge (`127.0.0.1:35000`)** for Car Scanner ELM OBD2.
- System registration in `/kuser/app/` (`FLAG_SYSTEM` without touching `dm-verity` `/system`) + KTE sleep whitelists so permissions and services survive every reboot and `ACC OFF` cycle.

---

## Key Features (v4.2)

### New in v4.0 – v4.2 — Service-Owned Engine, Vehicle Health Voice Alerts, Diagnostics, Trip Summary, OTA & CI
- **Full Background Engine in `CockpitForegroundService` with Autonomous Sleep/Wake:** GPS, OBD-II, speed camera radar, route tracker, CSV trip logger, vehicle health monitor, and `65°C` adaptive CPU cooling live inside `CockpitForegroundService` — pausing cleanly on `ACTION_SCREEN_OFF` and waking autonomously on `ACTION_SCREEN_ON` even if Android destroyed `MainActivity` under Yandex Navigator.
- **Offline Neural Vehicle Health Voice Alerts (`VehicleHealthMonitor`):** 12 new MP3 clips across all 3 Russian voices alert on engine overheat (**`coolant ≥ 108°C`** across ≥ 2 distinct fresh ECU readings), alternator charge loss (**`< 12.2 V`** ≥ 8 s), raised handbrake while moving (**`≥ 12 km/h`**), and active **Check Engine MIL (`PID 0101`)** (strictly once per ACC session, resilient to OBD reconnects) paired with a tappable red **`⚠ Check`** badge.
- **1-Tap «Камеры здесь нет» Blacklist & Opt-In Speed Auto-Zoom:** tapping the camera alert banner hides false/removed cameras in `/sdcard/KC97MapCache/ignored_cameras.txt` (preserved across GitHub DB syncs); optional speed-based map zoom (`z15` city ↔ `z14` ↔ `z13` highway).
- **4-Category Settings Hub, Live Diagnostics, Trip Summary, Crash Logs, JSON Backup & Signed OTA Updater:** clean 4-section settings menu, live subsystem health screen, Today / 7d / 30d trip summaries (km, L, KGS), `CrashHandler`, `BackupManager` JSON export/import, and 1-tap GitHub Releases `OtaUpdater` with SHA-256 certificate verification and `.bak` rollback.
- **Automated Test Suite & GitHub Actions CI:** [`tests/Kc97TestSuite.java`](tests/Kc97TestSuite.java) and [`.github/workflows/ci.yml`](.github/workflows/ci.yml) compile, sign, verify, and test every commit automatically.

### 0. Right-Hand Drive (RHD) Cockpit Ergonomics + 1-Tap RHD/LHD Switcher (v3.0)
- **OEM-standard Right-Hand Drive layout by default (calibrated for Honda Stream RN3):**
  - **Car Telemetry, Speedometer & Fuel Card (`33%`) on the RIGHT** — right beside the steering wheel for minimal eye travel.
  - **Native Map (`67%`) on the LEFT**, with **all interactive map controls** (`Пробки`, `📷 Камеры`, `+ / − / ◎`, `🏁 Маршрут`, `⛶ Я.Навигатор`) docked along the **right edge of the map** (dead-center of the dashboard, 15 cm from the driver's left hand — zero reaching across the screen!).
  - Includes a **1-tap `Правый ↔ Левый руль` switcher** inside the `● OBD` menu that mirrors both cards and map controls dynamically.

### 1. Oversized 2-Row Media Deck, Cold-Start `▶ Play`, Live Playlist & Native Like `♥` (v2.5 – v3.0)
- **3 Media Tabs:** `Yandex Music` (default) • `Spotify` • `BT Music` (direct SD-968 hardware AVRCP `AT#MA / AT#MD / AT#ME` + paired phone name from `/data/goc/bt_conf.ini`).
- **Zero-Touch Cold-Start `▶ Play` After Ignition ON (v2.9):** even when Yandex Music or Spotify is not yet running in RAM, tapping `▶` connects to the player's background `MediaBrowserService` (Android Auto protocol → `play()` + `playFromSearch`), and if cold UI init is required (`yandexmusic://radio/user/onyourwave?play=true` / `INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH`), launches *"My Wave"* / Spotify autoplay and minimizes straight back to KC97 Cockpit automatically!
- **Full-Width 2-Row Oversized Touch Targets (~4× larger area for blind driving taps):**
  - **Top Row:** **`|◀ Prev`** • giant central **`▶ / ⏸ Play-Pause`** • **`▶| Next`** • **`♡ / ♥ Like`** (triggers native Yandex Music *"Мне нравится"* and Spotify *"Add to Collection"* `PlaybackState.CustomAction` / `Rating` directly from the dashboard and glows crimson `♥` on liked tracks).
  - **Bottom Row:** full-width hardware amplifier volume rocker **`−` / `🔊 N` / `+`** with press-and-hold auto-repeat and 1-tap Mute.
- **Interactive Playlist Queue (`☰ Плейлист (N)`):** browse the active Yandex Music / Spotify queue and jump to any song in 1 tap (`skipToQueueItem()`), with `"Далее: …"` next-track preview and persistent last-played track across restarts.
- **Permanent Media Access:** `/kuser/app/KC97CarLauncher/` (`FLAG_SYSTEM`) + automatic `WRITE_SECURE_SETTINGS` self-heal + passive broadcasts + `su 0 dumpsys media_session` fallback.

### 2. Zero-Touch OBD-II Auto-Connect & Speed-Density Fuel Computer (v1.5 – v3.3)
- **100% Automatic Cold-Boot & Wake OBD-II Connect (`sdsdk968` 12-Byte Fix):**
  - Disassembly of `/ksys/bin/sdsdk968` (`sub_97c0` @ `0x0097e8`: `cmp r1, #0xc`) revealed `/dev/socket/goc_spp` only calls `bt_spp_connect()` when the initial write is **strictly 12 ASCII bytes without `\r\n`**.
  - Enforces a process-wide single `ObdBridgeManager` instance + `sppConnectGate` mutex + guaranteed `finally` state reset and clean `ACTION_SCREEN_OFF` teardown of both poller and Car Scanner TCP bridge (`127.0.0.1:35000`) sockets.
- **Anti-Drift Pure-GNSS + ECU Speedometer with Tunnel OBD Fallback (`010D`, v3.3):**
  - Rock-solid `0 km/h` at red lights and `1400 RPM` fast-idle warmup whenever `010D == 0`.
  - Automatically switches to live ECU wheel speed (**`◌ Тоннель • OBD`**) and clears stale camera banners when satellites drop (`> 3.5s`) inside tunnels, clearing frozen readings to `—` if all speed sources drop.
  - Uses pure `GPS_PROVIDER` fixes (eliminating coarse `NETWORK_PROVIDER` cell-tower jumps and routing stale `getLastKnownLocation` strictly to initial viewport preview), while guarding Home/Work/Camera saving until `hasFix()`.
- **4-Stage Color Coolant Badge (`0105`):** 🔵 `< 50°C` cold • 🟢 `50–98°C` normal • 🟡 `99–107°C` elevated • 🔴 `≥ 108°C` overheat (+ voice alert after 3 s).
- **Speed-Density Fuel Model with Enlarged `22sp` Typography (Works WITHOUT MAF!):** log-calibrated `VE(MAP, RPM) = 0.460..0.845` curve for **Honda Stream RN3 (K20A 2.0L i-VTEC)**, manual `±%` trim, **multi-tank fill-to-full pump calibration** (`calibKm` / `calibLiters`), transparent **`≈`** indicator whenever fuel includes GPS-only fallback estimates without live OBD, selectable `1.5–3.5L`, DFCO coasting cut-off (`RPM > 1200, MAP ≤ 22 kPa, Speed > 15 km/h`), plus on-screen **`🔑 Wi-Fi ADB (5555)`** (OFF by default in APK), **Home Wi-Fi Static IP**, and **OBD MAC** settings in `● OBD`.

### 3. Native Dark Map, Point B Routing, Safe City Cameras & CSV Black Box (v2.0 – v3.4)
- **Self-Healing Dual-Pool Canvas Map (`NativeMapView`, EPSG:3395):** dedicated `diskExecutor` vs. network `executor` with exponential backoff, automatic deletion & re-download of corrupt cached PNGs, atomic `.tmp` + `fsync` + `rename` writes, live Yandex Traffic, 12s auto-recenter, and `KteAutoFloatBar` hidden.
- **True Segment-Projected Point B Routing (`🏁 Маршрут`, v3.4):** exact `pointToSegmentMeters` projection onto polyline segments (zero false reroutes on decimated long highways), active OSRM route preservation when offline, live polyline refresh on real `> 260 m` off-course reroutes, address search, Home/Work presets, and direct `(lat, lon)` handoff to **Yandex Navigator**.
- **Safe City Speed Cameras with 3 Bundled Neural Russian Voices, Background Service & Curve Corridor (`📷 Камеры`, v3.2–v3.5):**
  - 100% offline studio neural voice packs bundled inside the APK (**👩 Alisa**, **👩 Svetlana**, **👨 Dmitry**) backed by `CockpitForegroundService` — warns at **420 m** and on overspeed (`+9 km/h`) even under **Yandex Navigator** or **YouTube**; unknown-limit (`SPEED=0`) intersection cameras announce generic *"Впереди камера"* at normal speed and urgent `over_gen.mp3` (*"Снизьте скорость! Впереди камера!"*) above **`≥ 70 km/h`**.
  - **1-Warning-Per-Intersection + Adaptive Curve Corridor (`sqrt(distNorm)`, v3.5):** groups 4–6 omnidirectional (`dirType=0`) corner poles within `190 m`, detects sharp `R=300 m` urban curves at **`~255 m`** (~15 s at 60 km/h) and `R=500 m` highway curves at **`410–420 m`** (at 90 km/h), while rejecting parallel city streets `≥ 166 m` away.
  - **Timestamped Atomic GitHub Camera Sync (`# DB_EPOCH`):** automatically selects the fresher database between `/sdcard` GitHub syncs and newly installed APKs, validating parsed camera count before atomic `.tmp` replacement.
- **Smart Adaptive `65°C` `MT6797` Thermal Governor (Active in Foreground & Background):** keeps all 10 cores active below `65°C` for fast cold app launches without ANR dialogs, automatically parking the 2 `Cortex-A72` furnace cores at `≥ 65°C` (`≤ 56°C` release).
- **Managed Dashcam (`com.fvision.camera`):** launches on boot/ACC wake and auto-minimizes back to KC97 Cockpit after 4s (automatically disarmed if the driver opens another app).
- **1 Hz CSV Trip Logger (`/sdcard/KC97Logs/`):** continuous background ECU + live GPS coordinate black box with clean `ACC OFF` file close and 1-tap Share export.

---

## 📷 How to Update Speed Cameras via GitHub

The launcher syncs directly against [`cameras/speedcam_kg.txt`](cameras/speedcam_kg.txt) on the `main` branch — **no APK rebuild or PC connection required!**

### Step 1 — Live Kyrgyzstan Camera Maps & 1-Command Auto-Sync to GitHub

- **Live interactive map:** **[SpeedCamOnLine.ru — Kyrgyzstan Map](https://speedcamonline.ru/geo/42.87460/74.59980/13/)** (zoom `13+` to view all active Safe City «Avtouragan» / «Prizma» complexes, highway radars, photos, and radar cones) and **[OpenSpeedcam.net](https://openspeedcam.net/)**.
- **Option A — Zero-Login Automatic Sync from SpeedCamOnLine.ru (`sync_speedcamonline_kg.py`):**
  ```powershell
  python .\sync_speedcamonline_kg.py --push
  ```
  [sync_speedcamonline_kg.py](sync_speedcamonline_kg.py) fetches every active camera across all regions of Kyrgyzstan directly from `SpeedCamOnLine.ru`, computes exact 1-degree travel bearings from radar cone geometry, strips deleted/dummy/border-country points, updates `cameras/speedcam_kg.txt` + `assets/speedcam_kg.txt`, and pushes straight to GitHub!
- **Option B — Import Any Navitel `.txt` File (`update_cameras.ps1` or GitHub Web Upload):**  
  Run `.\update_cameras.ps1` ([update_cameras.ps1](update_cameras.ps1)) on any downloaded `SpeedCam.txt`, or upload `speedcam_kg.txt` via **Add file → Upload files** in [`cameras/` on GitHub](https://github.com/Kreativbala/Carlauncher-_kc97/tree/main/cameras).

### Step 2 — Tap Update on the Head Unit
1. With 4G or Wi-Fi active on the head unit, tap **`📷 Камеры (966)`** at the top-right edge of the map (center of the screen).
2. Tap **«🔄 Обновить базу камер с GitHub»** (*Update camera DB from GitHub*).
   - The new database is saved offline to `/sdcard/KC97MapCache/speedcam_kg.txt` and rendered immediately.
   - Cameras you added on the road via **«+ Камера здесь»** live separately in `/sdcard/KC97MapCache/user_cameras.txt` and are **never overwritten**!

---

## Quick Install (Prebuilt APK)

```powershell
.\install.ps1 -DeviceIp <HEAD_UNIT_IP>
# Optional: keep Wi-Fi ADB (port 5555) enabled for future wireless updates:
.\install.ps1 -DeviceIp <HEAD_UNIT_IP> -EnableWifiAdb
```
[install.ps1](install.ps1) installs [KC97-Cockpit-Launcher.apk](KC97-Cockpit-Launcher.apk), registers `/kuser/app/KC97CarLauncher/` (`FLAG_SYSTEM`), grants all permissions including `WRITE_SECURE_SETTINGS`, updates `/ksys/etc/accwhitelist.conf` & `recentlist.conf`, provisions settings via non-exported `ProvisioningReceiver` (Wi-Fi ADB defaults to **OFF** unless `-EnableWifiAdb` is passed), hides `FloatBar`, and sets KC97 Cockpit as the default Home launcher (supports optional gitignored `local.env.ps1` for local deployment defaults).

---

## Requirements & Build from Source

Compiles in **~3 seconds** using raw Android SDK tools (`aapt2`, `javac`, `d8`, `zipalign`, `apksigner`) — no Gradle needed:
- **JDK 11 / 17+** & **Android SDK** (`platforms/android-34` + `build-tools/34.0.0`)

```powershell
.\build.ps1
```

---

## Documentation & License

- 📘 **Technical Architecture:** [English (`docs/ARCHITECTURE.en.md`)](docs/ARCHITECTURE.en.md) | [Русский (`docs/ARCHITECTURE.md`)](docs/ARCHITECTURE.md)
- 📋 **Changelog:** [CHANGELOG.md](CHANGELOG.md)
- 📄 **License:** [MIT](LICENSE)
