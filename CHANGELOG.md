# Changelog / История изменений

## [3.2] — 2026-12-14 (Current Stable / Текущая стабильная)
- **EN:** **100% Offline Neural Russian SpeedCam Voice Packs (`👩 Алиса`, `👩 Светлана`, `👨 Дмитрий`) + Advance & Overspeed Announcements:** bundled 66 studio neural MP3 clips directly inside `assets/voice_ru/` (zero reliance on missing Chinese head-unit Android TTS packs), announcing **«Впереди камера на 60»** calmly upon entering the 420 m zone and **«Снизьте скорость! Камера на 60!»** when overspeeding, with a 1-tap voice switcher & live preview inside `📷 Камеры`.
- **EN:** **Smart Adaptive `65°C` CPU Cooling & Zero-ANR Media Wakeup:** keeps all 10 cores (including `2.31 GHz` Cortex-A72) active while `CPU < 65°C` for 2.5× faster Yandex Music / Spotify cold launches, automatically parking A72 cores only at `≥ 65°C` (releasing at `≤ 56°C`), and removes `FLAG_RECEIVER_FOREGROUND` + sets `anr_show_background=0` to eliminate `"Закрыть / Подождать"` popups while music plays.
- **EN:** **Exact Dashboard Odometer Parity (`385 km`) & Morning Warmup `0 km/h` Lock:** bridges pre-ECU warm-restart rollout distance via GNSS Doppler, compensates PID `010D` integer `floor()` truncation (`float` GNSS / `+0.45 km/h`), and snaps speedometer strictly to `0 km/h` whenever `010D == 0` regardless of cold fast-idle RPM (`1400 RPM`).
- **RU:** **Встроенная живая русская озвучка камер с выбором голоса (`👩 Алиса`, `👩 Светлана`, `👨 Дмитрий`):** 66 студийных нейросетевых фраз вшиты прямо в APK (работают 100% офлайн без системного Android TTS): заранее за ~420 м спокойно предупреждает **«Впереди камера на 60»**, а при превышении — **«Снизьте скорость! Камера на 60!»** с мгновенным выбором и прослушиванием голоса в меню `📷 Камеры`.
- **RU:** **Умное охлаждение CPU по температуре (`65°C`) и устранение окна «Закрыть / Подождать» на музыке:** до `65°C` работают все 10 ядер (Я.Музыка и Spotify стартуют в 2.5 раза быстрее), а при `≥ 65°C` ядра-печки `A72` автоматически отключаются (до остывания `≤ 56°C`); убран `FLAG_RECEIVER_FOREGROUND` из пробуждения плееров.
- **RU:** **Точное совпадение пробега с одометром приборки (`385 км`) и железный `0 км/ч` на утреннем прогреве:** учёт первых метров старта по GPS до инициализации ЭБУ + компенсация целочисленного усечения `010D` + мгновенный сброс спидометра в `0` при `010D == 0` даже на прогревочных `1400 об/мин`.

## [3.1] — 2026-12-04
- **EN:** **Fixed Yandex Music ANR / Error crash (`Context.startForegroundService() did not then call Service.startForeground()`):** removed 3rd-party `startForegroundService(ACTION_MEDIA_BUTTON)` call on Android 8.0 and added `ru.yandex.music` & `com.spotify.music` to KTE's `/ksys/etc/accwhitelist.conf` + `recentlist.conf` (with clean `pause()` on `ACC OFF`) so `com.kte.service` no longer force-stops Yandex Music on every stop.
- **EN:** **Log-Calibrated K20A `VE(MAP, RPM)` Fuel Curve (`48` trips / `25,150` sec / `172.8` km):** lowered low-MAP VE to `0.46–0.58` (`1.14 L/h` warm P+D idle vs `1.62 L/h`, `-15.1%` overall correction + automatic 1-time migration of accumulated liters), added `0103` open-loop warm-up enrichment, **`🎯 Поправка расхода ±%`**, **`⛽ Калибровка по заправке «до полного»`**, and `analyze_fuel_logs.py`.
- **EN:** **Built-in `MT6797 Helio X20` 8-Core Cool Mode (`91°C` → `~55°C`):** automatically disables the 2 furnace `Cortex-A72` (`2.31 GHz`, `6.44W`) cores via MediaTek kernel `/proc/ppm/` + `/proc/hps/` on boot & `ACC` wake (keeping all 8 cool `Cortex-A53` cores capped at `2.97W`), with a 1-tap toggle in `● OBD`.
- **RU:** **Исправлено падение Яндекс Музыки в ошибку (`ANR: startForegroundService`):** убран опасный для Android 8 вызов `startForegroundService(ACTION_MEDIA_BUTTON)` на чужой `Media3`-сервис, а `ru.yandex.music` и `com.spotify.music` добавлены в белые списки сна KTE (`accwhitelist.conf` + `recentlist.conf`) с мягкой паузой при `ACC OFF` — `com.kte.service` больше не убивает плеер на каждой остановке.
- **RU:** **Калибровка расхода по реальным 48 CSV-логам машины (`172.8 км`, `7.2 часа`):** кривая `VE(MAP, RPM)` для Honda K20A RN3 (`0.46–0.58` на ХХ и малом газу → горячий ХХ `1.14 л/ч` вместо `1.62 л/ч`, общая коррекция `-15.1%` с автоматическим пересчётом уже накопленных литров) + пункты **`🎯 Поправка расхода ±%`** и **`⛽ Калибровка по заправке «до полного»`** в меню `● OBD` + скрипт `analyze_fuel_logs.py`.
- **RU:** **Встроенное охлаждение `MT6797 Helio X20` (в логах грелся до `91°C`!):** при старте и пробуждении отключает через ядро MediaTek `PPM + HPS` два прожорливых ядра-«печки» `Cortex-A72 (2.31 ГГц, 6.44 Вт)`, оставляя все 8 холодных ядер `Cortex-A53 (2.97 Вт)` + переключатель в меню `● OBD`.

## [3.0] — 2026-11-30
- **EN:** Adopted **Right-Hand Drive (RHD) Cockpit Ergonomics** as default for **Honda Stream RN3**: placed the **Car Telemetry & Speedometer Card (33%) on the RIGHT** right next to the steering wheel, the **Native Map (67%) on the LEFT**, and dynamically moved **all interactive map controls** (`Пробки`, `📷 Камеры`, `+ / − / ◎`, `🏁 Маршрут`, `⛶ Я.Навигатор`) to the **right edge of the map** (dead-center of the screen within effortless left-hand reach!), with passive `● GPS OK` moved to top-left. Instant 1-tap RHD ↔ LHD switcher remains available in the `● OBD` menu.
- **RU:** Включена по умолчанию **эргономика под ПРАВЫЙ РУЛЬ (Honda Stream RN3)**: карточка **Машины, Спидометра и Расхода (33%) перенесена НАПРАВО** (прямо к ободу руля), **Карта (67%) — НАЛЕВО**, а **все нажимаемые кнопки карты** (`Пробки`, `📷 Камеры`, зум `+ / − / ◎`, `🏁 Маршрут`, `⛶ Я.Навигатор`) перенесены на **правый край самой карты** (прямо в центр экрана под левую руку водителя без единого наложения!), тогда как пассивный индикатор `● GPS` убран в дальний левый угол. В меню `● OBD` сохранён мгновенный переключатель `Правый ↔ Левый руль`.

## [2.9] — 2026-11-30
- **EN:** Fixed **cold-start `▶ Play` button** when Yandex Music or Spotify is not yet running after starting the car: connects to the player's background `MediaBrowserService` (`MediaBrowser` Android Auto protocol → `play()` + `playFromSearch("", Bundle)`), sends explicit foreground `KEYCODE_MEDIA_PLAY` (`126`), and if cold UI init is ever needed (`yandexmusic://radio/user/onyourwave?play=true` / `INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH`), starts playback automatically and minimizes right back to KC97 Cockpit.
- **EN:** Enlarged fuel consumption & coolant typography by **+2sp** (`Ср:` `20 → 22sp`, `Тек:` `18 → 20sp`, `ОЖ:` `17 → 19sp`, `км / л:` `15 → 17sp`) and added an instant **1-tap RHD/LHD layout swap (`Машина СЛЕВА / СПРАВА`)** in the OBD/Settings menu.
- **RU:** Исправлен **холодный старт кнопки `▶ Play`** после запуска машины, когда Яндекс Музыка или Spotify ещё не запущены в памяти: лаунчер сам будит фоновую службу `MediaBrowserService` (протокол Android Auto → `play()` + `playFromSearch`), а при полном холодном старте сам включает **«Мою волну»** / последний плейлист Spotify и автоматически сворачивает плеер обратно в лаунчер без выбора трека вручную.
- **RU:** Увеличен шрифт блока расхода топлива на **+2 единицы** (`Ср:` `22sp`, `Тек:` `20sp`, `ОЖ:` `19sp`, пробег/литры `17sp`) и добавлено мгновенное переключение **«↔ Расположение: Машина СЛЕВА / Машина СПРАВА»** в меню OBD.

## [2.8] — 2026-11-28
- **EN:** Redesigned the Media Card into a **full-width 2-row oversized button deck** (`60%/40%` vertical split, `51%/49%` bottom split): `Prev / Play-Pause / Next / Like ♥` and the dedicated `− / 🔊 / +` volume rocker now span the entire card width (~3.5× larger touch targets for effortless blind tapping while driving).
- **RU:** Переработана эргономика карточки плеера под вождение вслепую: кнопки вынесены на всю ширину карточки в **2 крупных полноразмерных ряда** (`Назад / Пауза-Старт / Дальше / Лайк ♥` сверху и широкая качелька громкости `− / 🔊 / +` внизу — площадь кнопок увеличена почти в **4 раза**, использовано всё свободное место внизу).

## [2.7] — 2026-11-28
- **EN:** Added dedicated **Volume Controls (`−` / `🔊 N` / `+`)** with hold-to-repeat and 1-tap Mute directly inside the Media Card, and cleanly disabled the obstructive white `KteAutoFloatBar` (`com.kte.floatbar`) circle over the map.
- **EN:** Added native 1-tap **Like / Favorite Heart Button (`♡` / `♥`)** for **Yandex Music** and **Spotify** (`PlaybackState.CustomAction` + `Rating` support with live liked-state detection).
- **EN:** Pinned permanent **Static IP `192.168.0.210`** specifically for home Wi-Fi SSID `"Sofia"` via `WifiManager` (leaving mobile hotspots on `DHCP`).
- **RU:** В карточку музыки выведены удобные **кнопки громкости (`−` / `🔊 N` / `+`)** с автоповтором при удержании и быстрым Mute по нажатию на цифру; белый плавающий кружок `KteAutoFloatBar` убран с карты.
- **RU:** Добавлена кнопка **Лайк (`♡` / `♥`)** для **Яндекс Музыки** и **Spotify** — ставит/снимает «Мне нравится» и «Добавить в коллекцию» прямо с главного экрана и подсвечивается красным сердечком на любимых треках.
- **RU:** Закреплён постоянный **статический IP `192.168.0.210`** для домашней сети `"Sofia"` (при раздаче интернета с телефона в дороге сохраняется обычный `DHCP`).

## [2.6] — 2026-11-28
- **EN:** Eliminated **dual-thread `/dev/socket/goc_spp` race (`410C... STOPPED >`)**: caught live on running Honda Stream ECU (`843 RPM`) — when MediaTek's 4G modem registered `mcc|mnc`, `MainActivity` was recreated while `CarMediaListenerService` kept the process alive, spawning a second concurrent `OBD-Poller` thread that interrupted ISO 9141-2 reads with `STOPPED`. Added process-wide `ObdBridgeManager` single-instance lock (`stopAndJoin()`), full `mcc|mnc|density|smallestScreenSize` `configChanges` in `AndroidManifest.xml`, valid-hex-first PID parsing, and clean `ACTION_SCREEN_OFF` (`onAccSleep`) socket close.
- **EN:** Added `/ksys/etc/recentlist.conf` protection, automatic `persist.adb.tcp.port=5555` persistence, race-free `CarMediaListenerService` rebind, and `su 0 dumpsys media_session` fallback.
- **RU:** Устранён конфликт двух потоков `OBD-Poller` (`410C0D2C STOPPED >`), пойманный вживую на заведённой машине (`843 об/мин`): при регистрации 4G SIM (`mcc|mnc`) система пересоздавала `MainActivity` в живом процессе и запускала второй поток поверх первого, сбивая чтение ЭБУ Honda. Добавлена строгая блокировка единственного экземпляра `ObdBridgeManager` (`stopAndJoin()`), защита `mcc|mnc` в `AndroidManifest.xml`, приоритетный парсинг валидных байт PID и чистое закрытие сокета при уходе в сон (`ACTION_SCREEN_OFF`).
- **RU:** Добавлена защита от выгрузки в `/ksys/etc/recentlist.conf`, автосохранение `persist.adb.tcp.port=5555` и резервный парсер `su 0 dumpsys media_session`.

## [2.5] — 2026-11-28
- **EN:** Permanently fixed cold-boot & post-restart **OBD-II (`001DA50821EB`)** auto-connection via binary disassembly of `/ksys/bin/sdsdk968` (`sub_97c0` @ `0x0097e8`): `goc_spp` checks `cmp r1, #0xc` (strictly **12 ASCII bytes without `\r\n`**) before calling `bt_spp_connect()`. Removed all `AT#SP` calls on `/dev/goc_serial` (which triggered Apple iAP and caused `KteBTService` to kill/restart `sdsdk968`) and added automatic `OBDII` MAC + paired phone name discovery from `/data/goc/bt_conf.ini`.
- **EN:** Permanently fixed **Yandex Music & Spotify** permissions & track display across restarts: installs system base APK to `/kuser/app/KC97CarLauncher/KC97CarLauncher.apk` (`FLAG_SYSTEM` on KTE Android 8 without touching dm-verity `/system`), auto-grants & self-heals `enabled_notification_listeners` via `WRITE_SECURE_SETTINGS`, adds passive broadcast receivers + zero-permission `su 0 dumpsys media_session` fallback, and persists the last-played track across reboots.
- **EN:** Added interactive **`☰ Плейлист (N)`** queue dialog in the Media Card for Yandex Music & Spotify (`MediaController.getQueue()` + 1-tap `skipToQueueItem()` + `"Далее: <next track>"` preview), plus `.nomedia` markers in `/sdcard/KC97MapCache` and `/sdcard/KC97Logs` to eliminate boot `MediaScanner` lag.
- **RU:** Окончательно исправлено автоподключение **OBD-II (`001DA50821EB`)** после перезапуска магнитолы (найдено дизассемблированием `/ksys/bin/sdsdk968` `sub_97c0` @ `0x0097e8`): в `/dev/socket/goc_spp` теперь отправляются строго **12 байт MAC без `\r\n`** (`cmp r1, #0xc` → `bt_spp_connect`), полностью убраны вызовы `AT#SP` в `/dev/goc_serial` (ронявшие демон `sdsdk968`), добавлено авточтение MAC `OBDII` и имени телефона из `/data/goc/bt_conf.ini`.
- **RU:** Окончательно исправлено сохранение прав и отображение треков **Яндекс Музыки и Spotify** после перезагрузки: системная регистрация в `/kuser/app/KC97CarLauncher/KC97CarLauncher.apk` (`FLAG_SYSTEM`), авто-включение `enabled_notification_listeners` через `WRITE_SECURE_SETTINGS`, резервный опрос `su 0 dumpsys media_session` и сохранение последнего трека в памяти.
- **RU:** Добавлена кнопка **`☰ Плейлист (N)`** в карточке плеера — живой просмотр очереди треков Яндекс Музыки и Spotify с переключением на любую песню в 1 тап и подсказкой `«Далее: …»`, а также защита `.nomedia` от тормозов `MediaScanner` при старте.

## [2.4] — 2026-11-28
- **EN:** Eliminated SD-968 Bluetooth pairing corruption & BT Music hiccups: removed automatic `AT#SH` teardown spam and rate-limited gentle `AT#SP` wake dials to once per 90s (or explicit ACC wake / manual reconnect), letting passive `/dev/socket/goc_spp` polling run silently.
- **EN:** Launcher-managed DVR («Стражи безопасности») autostart & guaranteed 4s auto-minimize on every cold boot and ACC wake (`ACTION_SCREEN_ON`), with an on/off toggle in the OBD/Settings menu (replaces flaky KTE `self_start_apk_name0`).
- **EN:** Hardened media playback & notification listener: added system `KEYCODE_MEDIA_PLAY_PAUSE` fallback when `NotificationListenerService` is temporarily rebinding, smart permission hint hiding when already granted, and `/ksys/etc/accwhitelist.conf` documentation to stop KTE's ACC-off killer from terminating the service.
- **RU:** Устранён сбой сопряжения `OBDII` и помехи «BT Музыке»: убран автоматический спам `AT#SH`, мягкий вызов `AT#SP` ограничен 1 разом в 90 секунд (или по пробуждению `ACC` / кнопке), остальное время работает тихий `/dev/socket/goc_spp`.
- **RU:** Автозапуск и гарантированное сворачивание регистратора «Стражи безопасности» через 4 с теперь полностью управляются самим лаунчером при каждом включении/пробуждении (с переключателем ВКЛ/ВЫКЛ в меню OBD), вместо нестабильного китайского `self_start_apk_name0`.
- **RU:** Усилена стабильность медиа-виджета (резервное управление через системные медиа-клавиши + добавление `com.kc97.carlauncher` в системный белый список сна `/ksys/etc/accwhitelist.conf`, чтобы служба треков не убивалась при `ACC off`).

## [2.3] — 2026-11-27
- **EN:** Added persistent `ACTION_SCREEN_ON` / ACC wake receiver: automatically minimizes autostart DVR («Стражи безопасности») after **every ACC sleep/wake cycle** (not just cold boots) AND triggers a clean OBD `AT#SP` wake reconnect immediately without waiting for screen taps.
- **RU:** Добавлен обработчик пробуждения из сна (`ACTION_SCREEN_ON` / ACC wake): теперь регистратор «Стражи безопасности» **автоматически сворачивается после каждого сна и запуска машины** (а не только после холодной перезагрузки), а OBD сразу автоматически запускает чистый переподъём `AT#SP` без касания экрана.

## [2.2] — 2026-11-27
- **EN:** Improved SD-968 ELM327 cold-boot & wake reliability (`AT#SP` 4.5s page window, 3x `ATZ/ATI` retry, periodic `AT#SH` stale-handle reset every 3rd failure, and `onResume` wake check).
- **EN:** Wired **BT Music** Play/Pause/Next/Prev buttons directly to SD-968 hardware AVRCP commands via `/dev/goc_serial` (`AT#VB` unmute + `AT#MA` / `AT#MD` / `AT#ME`).
- **EN:** Added automatic **DVR («Стражи безопасности») auto-minimize on cold boot** — brings KC97 Cockpit back to front after autostart DVR begins background recording (never interrupts when opened manually).
- **EN:** Added automatic `NotificationListenerService.requestRebind()` in `onResume()` to keep Yandex Music / Spotify track metadata reliably bound on Android 8.0.
- **RU:** Улучшен автоподъём `OBDII` на SD-968 после сна и холодного старта (увеличенное окно ожидания 4.5 с, 3 попытки `ATZ/ATI`, очистка зависшего SPP через `AT#SH` на каждой 3-й неудаче и проверка при выходе из сна `onResume`).
- **RU:** Кнопки **BT Музыка** (Play/Pause/Next/Prev) переведены напрямую на аппаратные AVRCP-команды чипа SD-968 (`/dev/goc_serial`: `AT#VB`, `AT#MA`, `AT#MD`, `AT#ME`).
- **RU:** Добавлено **авто-сворачивание регистратора «Стражи безопасности»** после автозапуска при включении магнитолы (ручной запуск кнопкой `◉ Стражи` работает как обычно).
- **RU:** Добавлен `NotificationListenerService.requestRebind()` для надёжного отображения треков Яндекс Музыки и Spotify на Android 8.0.

## [2.1] — 2026-11-27
- **EN:** Added **true zero-touch cold-boot ELM327 auto-connect**: sends `AT#SP<MAC>\r\n` to SD-968's non-blocking `/dev/goc_serial` PTY before opening `/dev/socket/goc_spp`, so OBD-II connects automatically after every cold start even while a phone is simultaneously streaming Bluetooth audio!
- **RU:** Добавлен **полный автоподъём `OBDII` после холодного запуска магнитолы**: перед подключением к `/dev/socket/goc_spp` лаунчер автоматически отправляет `AT#SP<MAC>\r\n` в `/dev/goc_serial`, поэтому ELM327 цепляется сам без захода в приложение Bluetooth — даже если одновременно играет музыка с телефона по Bluetooth!

## [2.0] — 2026-11-26
- **EN:** Added **Point B Routing** right on the native map (`🏁 Маршрут`: address search, Home/Work favorites, offline Chuy & Issyk-Kul cities, map long-press, OSRM polyline + offline Boom Gorge highway corridor fallback + persistent route across restarts + 1-tap Yandex Navigator handoff).
- **EN:** Added **Safe City Speed Cameras** (`📷 Камеры`: 135 bundled KG cameras including M-41 Belovodskoe→Bishkek 60 km/h, direction-aware 420m lookahead, configurable `+9 km/h` warning margin, Russian TTS + chime with AudioFocus music ducking, 1-tap GitHub DB sync, 1-tap `+ Camera here`, custom `speedcam_custom.txt` support).
- **EN:** Added **On-Device Offline Map Sync** (`OfflineMapUpdater`) to top up Chuy + high-detail Boom Gorge (`z=14`) + Issyk-Kul tiles directly over Wi-Fi without a PC.
- **EN:** Added **Silent Background Trip Telemetry Logger** (`/sdcard/KC97Logs/*.csv`, 30-day retention) with 1-tap CSV export & Android Share in the OBD menu.
- **RU:** Добавлен **выбор точки «Б» и прокладка маршрута** прямо на главной карте (`🏁 Маршрут`: поиск адреса, Дом/Работа, офлайн-города Чуя и Иссык-Куля, долгое нажатие на карту, сохранение маршрута и офлайн-коридор в Боомском ущелье + передача точки в Я.Навигатор).
- **RU:** Интегрированы **камеры «Безопасного города»** (`📷 Камеры`: 135 камер по КР + новая камера `42.84782, 74.16440` 60 км/ч в сторону Бишкека, учёт направления за 420 м, порог `+9 км/ч` → предупреждает с 69 км/ч, русский голос + сигнал с приглушением музыки, обновление с GitHub в 1 тап, кнопка «+ Камера здесь»).
- **RU:** Добавлена **автономная докачка офлайн-карт Чуй + Боом + Иссык-Куль** прямо на магнитоле по Wi-Fi без ПК.
- **RU:** Добавлен **фоновый «чёрный ящик» логов поездки** (`/sdcard/KC97Logs/*.csv`) с экспортом по кнопке в меню OBD.

## [1.9] — 2026-11-26
- **EN:** Enlarged coolant & fuel consumption typography (+2sp: coolant `17sp`, instant `18sp`, average `20sp`, trip distance/liters `15sp`) for effortless glance readability while driving.
- **EN:** Replaced the unused Radio dock button with direct **Dashcam / «Стражи» (`com.fvision.camera`)** launch (long-press still opens Radio `com.kte.radio`).
- **RU:** Увеличен шрифт блока ОЖ и расхода топлива на +2 пункта (`ОЖ` 17sp, `Тек` 18sp, `Ср` 20sp, пробег/литры 15sp) для удобного чтения на ходу.
- **RU:** Кнопка «Радио» в доке заменена на быстрый запуск регистратора **«Стражи» (`com.fvision.camera`)**; долгое нажатие открывает Радио.

## [1.8] — 2026-11-26
- **EN:** Eliminated parked GPS speed jitter (3–5 km/h) and `P Паркинг` ↔ `D В движении` flickering via ECU wheel speed (`010D`) + RPM (`010C`) fusion and stationary GPS hysteresis (6–10 km/h when ignition is OFF).
- **RU:** Устранён дрейф спидометра на стоянке (3–5 км/ч) и переключения `P Паркинг` ↔ `D В движении` за счёт слияния с датчиком скорости ЭБУ (`010D`) и оборотами (`010C`), а также гистерезиса GPS при выключенном зажигании.

## [1.7] — 2026-11-26
- **EN:** Fixed yellow OBD stall after ignition OFF→ON cycle with clean protocol reset (`ATPC` → `ATSP0` → `0100`), full 12s wait for Honda ISO 9141-2 `BUS INIT`, and proper Android `LocalSocket` timeout handling.
- **EN:** Added dedicated 4-color Coolant (`ОЖ`) badge: Blue `<50°C`, Green `50–98°C`, Yellow `99–106°C`, Red `≥107°C`, plus enlarged fuel text and manual OBD reconnect option.
- **RU:** Исправлено зависание OBD в жёлтом статусе после перезапуска зажигания (чистый сброс `ATPC` → `ATSP0` → `0100`, полное ожидание `BUS INIT` Honda ISO 9141-2).
- **RU:** Выделена цветная плашка ОЖ (синий `<50°C`, зелёный `50–98°C`, жёлтый `99–106°C`, красный `≥107°C`), укрупнён шрифт расхода, добавлена кнопка переподключения OBD.

## [1.6] — 2026-11-26
- **EN:** Calibrated Speed-Density fuel model for **Honda Stream RN3 (K20A 2.0L i-VTEC, `VE = 0.78`)**; removed duplicate clock; added color-coded `● OBD` badge next to CPU temp.
- **RU:** Калибровка модели расхода под **Honda Stream RN3 (K20A 2.0 л, `VE = 0.78`)**; убраны дублирующие часы; добавлен цветной значок `● OBD` рядом с `CPU °C`.

## [1.5] — 2026-11-26
- **EN:** Built-in non-root blue ELM327 v1.5 bridge via `/dev/socket/goc_spp` (SD-968 chip), local TCP bridge (`127.0.0.1:35000`) for Car Scanner, and persistent Speed-Density fuel computer (`MAP + RPM + IAT + Speed`).
- **RU:** Встроенный мост ELM327 v1.5 без root через `/dev/socket/goc_spp` (SD-968), TCP-мост `127.0.0.1:35000` для Car Scanner и накопительный бортовой компьютер расхода топлива.

## [1.3] — 2026-11-26
- **EN:** Replaced WebView with pure native Canvas map renderer (`NativeMapView`, ~30 MB total RAM), persistent offline tile cache (`/sdcard/KC97MapCache`), regional preloader (`fetch_offline_maps.py`), and headlight auto-night mode.
- **RU:** Полный отказ от WebView — переход на нативный Canvas-движок карт (~30 МБ ОЗУ), офлайн-кеш `/sdcard/KC97MapCache`, загрузчик регионов и авто-ночной режим по фарам.

## [1.0 – 1.2] — 2026-11-26
- **EN:** Initial dark automotive launcher for KTE/KC97 Android 8.0 head units, live Yandex Traffic, 3-tab media player (`Yandex Music` / `Spotify` / `BT Music`), vector media controls, and hardware GPIO handbrake reading.
- **RU:** Первые версии тёмного автолаунчера для KTE/KC97 (Android 8.0), живые пробки Яндекс.Карт, 3-вкладочный плеер, векторные кнопки и чтение ручника из GPIO.
