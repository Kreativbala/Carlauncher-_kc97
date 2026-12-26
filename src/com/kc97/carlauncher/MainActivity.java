package com.kc97.carlauncher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.service.notification.NotificationListenerService;
import android.database.ContentObserver;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.GradientDrawable;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.net.Uri;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.StrictMode;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.FileReader;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity implements LocationListener, CarMediaListenerService.MediaUpdateListener {
    private static final String TAG_BT = "KC97_BT";
    private static final String PREFS_NAME = "kc97_cockpit";
    private static final String KEY_MEDIA_TAB = "media_tab_v11";
    private static final String KEY_AUTO_DVR = "auto_start_dvr_v24";
    private static final String KEY_RHD_SWAP = "rhd_car_right_v29";
    private static final String KEY_COOL_CPU = "cool_cpu_8core_v31";
    private static final String KEY_WIFI_ADB = "wifi_adb_enabled_v33";
    private static final String KEY_HOME_WIFI_SSID = "home_wifi_ssid";
    private static final String KEY_HOME_WIFI_IP = "home_wifi_static_ip";
    private static final String KEY_HOME_WIFI_GW = "home_wifi_gateway";
    private static final String KEY_OBD_MAC = "obd_mac";
    private static final String TAB_YANDEX = CarMediaListenerService.PKG_YANDEX;
    private static final String TAB_SPOTIFY = CarMediaListenerService.PKG_SPOTIFY;
    private static final String TAB_BLUETOOTH = "kte_bt_music";
    private static final int REQ_PERMS = 101;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private AudioManager audioManager;

    // Car telemetry views
    private TextView tvVoltage;
    private TextView tvVolume;
    private TextView tvObdBadge;
    private TextView tvTemp;
    private TextView tvSpeed;
    private TextView tvCoolantBadge;
    private TextView tvFuelInstant;
    private TextView tvFuelAvg;
    private TextView tvFuelDist;
    private TextView tvGpsMeta;
    private CarStatusView carStatusView;
    private TextView pillHeadlamp;
    private TextView pillHandbrake;
    private boolean previewHeadlights = false;
    private boolean nightDimActive = false;
    private boolean activityResumed = false;
    private boolean isAccSleeping = false;
    private boolean userManuallyOpenedDvr = false;
    private long wakeAutoMinimizeUntilMs = 0L;
    private volatile Boolean a72ParkedByThermal = null;
    private long lastGpsFixElapsedMs = 0L;
    private long lastObdSpeedElapsedMs = 0L;
    private int lastFilteredGpsSpeedKmh = 0;
    private boolean hadAnySpeedSource = false;
    private long lastWatchdogThermalCheckMs = 0L;
    private boolean locationUpdatesRegistered = false;
    private boolean gnssCallbackRegistered = false;

    private final Runnable backgroundWatchdogUpdater = new Runnable() {
        @Override
        public void run() {
            if (isAccSleeping) return;
            recomputeUnifiedSpeedAndWatchdog();
            long now = SystemClock.elapsedRealtime();
            if (now - lastWatchdogThermalCheckMs >= 5000L) {
                lastWatchdogThermalCheckMs = now;
                int tempC = readCpuTempC();
                if (tempC > 0) {
                    lastCpuTempC = tempC;
                    evaluateAdaptiveCpuCooling(tempC);
                }
            }
            handler.postDelayed(this, 1000L);
        }
    };

    private final BroadcastReceiver screenWakeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String act = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                isAccSleeping = true;
                handler.removeCallbacks(backgroundWatchdogUpdater);
                stopLocationUpdates();
                CockpitForegroundService.stopOnSleep(MainActivity.this);
                CarMediaListenerService.pauseAllActiveOnSleep(MainActivity.this);
                if (obdManager != null) obdManager.onAccSleep();
                if (tripLogger != null) tripLogger.close();
            } else if (Intent.ACTION_SCREEN_ON.equals(act) || Intent.ACTION_USER_PRESENT.equals(act)) {
                isAccSleeping = false;
                userManuallyOpenedDvr = false;
                a72ParkedByThermal = null;
                CockpitForegroundService.startIfNeeded(MainActivity.this);
                startLocationUpdates();
                startBackgroundWatchdog();
                evaluateAdaptiveCpuCooling(readCpuTempC());
                CarMediaListenerService.ensurePermissionAndBind(MainActivity.this);
                triggerManagedDvrAutostart(true);
                if (obdManager != null) {
                    handler.postDelayed(() -> {
                        if (obdManager != null && !isAccSleeping) obdManager.onAccWake();
                    }, 3500L);
                }
            }
        }
    };

    // Live Blue ELM327 v1.5 OBD-II Fuel Computer + TCP bridge (127.0.0.1:35000)
    private ObdBridgeManager obdManager;
    private ObdBridgeManager.ObdData latestObdData;
    private boolean obdEcuReady = false;
    private int obdRpm = 0;
    private int obdEcuSpeedKmh = 0;
    private boolean lastHeadlampOn = false;
    private boolean lastHandbrakeOn = false;
    private int lastCpuTempC = 0;

    // v2.0 Modules: Safe City Speed Cameras, Point B Routing, On-Device Offline Maps, Silent Trip Logger
    private SpeedCameraManager speedCameraManager;
    private RouteManager routeManager;
    private OfflineMapUpdater offlineMapUpdater;
    private TripLogger tripLogger;

    // GPS Trip Computer state
    private double tripDistanceMeters = 0.0;
    private long tripStartElapsedMs = 0L;
    private int tripMaxSpeedKmh = 0;
    private int satUsedCount = 0;
    private int altitudeMeters = -9999;
    private Location lastTripLocation = null;
    private int gpsMoveStreak = 0;

    // Pure native Canvas Map (with offline disk cache + auto-night + cameras + route!)
    private LinearLayout topRowContainer;
    private View carCardView;
    private View mapCardView;
    private LinearLayout mapTopActionsRow;
    private LinearLayout mapBottomNavCol;
    private LinearLayout mapZoomCol;
    private NativeMapView mapView;
    private TextView tvTrafficPill;
    private TextView tvCameraPill;
    private TextView tvCameraBanner;
    private TextView tvRouteBanner;
    private TextView tvGpsPill;
    private LocationManager locationManager;
    private GnssStatus.Callback gnssCallback;
    private int currentSpeedKmh = 0;

    // Dock Bluetooth live badge
    private TextView btBadgeText;

    // 3-tab media widget: 1. Я.Музыка (default), 2. Spotify, 3. BT Музыка
    private String selectedMediaTab = TAB_YANDEX;
    private TextView tabYandex;
    private TextView tabSpotify;
    private TextView tabBluetooth;
    private ImageView ivCover;
    private TextView tvTrackTitle;
    private TextView tvTrackArtist;
    private TextView btnPlaylist;
    private MediaIconButton btnVolDown;
    private TextView tvMediaVol;
    private MediaIconButton btnVolUp;
    private MediaIconButton btnPrev;
    private MediaIconButton btnPlayPause;
    private MediaIconButton btnNext;
    private MediaIconButton btnLike;
    private TextView tvPermHint;
    private int savedVolumeBeforeMute = 7;

    // Bluetooth music live state (from KteBluetooth broadcasts)
    private String btTrackName = "";
    private String btArtistName = "";
    private String btDeviceName = "";
    private boolean btPlaying = false;
    private boolean btConnected = false;

    private final SimpleDateFormat timeFmt = new SimpleDateFormat("HH:mm", Locale.getDefault());

    private final Runnable periodicUpdater = new Runnable() {
        @Override
        public void run() {
            updateClockTempVol();
            updateCarSensors();
            updateTripUi();
            handler.postDelayed(this, 5000);
        }
    };

    private final ContentObserver sysSettingsObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange, Uri uri) {
            updateCarSensors();
        }
    };

    private final BroadcastReceiver volumeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            updateVolumeBadge();
        }
    };

    private final BroadcastReceiver btMusicReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            Bundle ex = intent.getExtras();

            // Log BT extras so we can inspect wife's phone BT metadata in logcat -s KC97_BT
            if (ex != null) {
                StringBuilder sb = new StringBuilder(act).append(" -> ");
                for (String k : ex.keySet()) {
                    sb.append(k).append("=").append(ex.get(k)).append("; ");
                }
                Log.i(TAG_BT, sb.toString());
            } else {
                Log.i(TAG_BT, act + " (no extras)");
            }

            if ("com.kte.bluetooth_playName".equals(act) && ex != null) {
                for (String k : ex.keySet()) {
                    Object v = ex.get(k);
                    if (v instanceof String && !((String) v).trim().isEmpty()) {
                        String kl = k.toLowerCase(Locale.US);
                        String val = ((String) v).trim();
                        if (kl.contains("artist") || kl.contains("singer")) {
                            btArtistName = val;
                        } else {
                            btTrackName = val;
                        }
                    }
                }
            } else if ("com.kte.bluetooth_playStatus".equals(act) || "android.bluetooth.a2dp.profile.action.PLAYING_STATE_CHANGED".equals(act)) {
                if (ex != null) {
                    for (String k : ex.keySet()) {
                        Object v = ex.get(k);
                        if (v instanceof Boolean) {
                            btPlaying = (Boolean) v;
                        } else if (v instanceof Integer) {
                            int iv = (Integer) v;
                            btPlaying = (iv == 1 || iv == 10);
                        }
                    }
                }
            } else if ("com.kte.bluetooth_btState".equals(act) || "android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED".equals(act)) {
                if (ex != null) {
                    for (String k : ex.keySet()) {
                        Object v = ex.get(k);
                        if (v instanceof Boolean) btConnected = (Boolean) v;
                        else if (v instanceof Integer) btConnected = ((Integer) v) > 0;
                        else if (v instanceof String && !((String) v).trim().isEmpty()) btDeviceName = ((String) v).trim();
                    }
                }
            } else if ("com.kte.bluetooth_getName".equals(act) && ex != null) {
                for (String k : ex.keySet()) {
                    Object v = ex.get(k);
                    if (v instanceof String && !((String) v).trim().isEmpty()) {
                        btDeviceName = ((String) v).trim();
                    }
                }
            } else if (act.startsWith("com.spotify.music.") || act.startsWith("com.android.music.") || act.startsWith("ru.yandex.music.")) {
                if (ex != null) {
                    String track = ex.getString("track");
                    String artist = ex.getString("artist");
                    Boolean playing = ex.containsKey("playing") ? ex.getBoolean("playing") : null;
                    String pkg = act.startsWith("com.spotify.music.") ? TAB_SPOTIFY
                            : (act.startsWith("ru.yandex.music.") ? TAB_YANDEX : ex.getString("package"));
                    if (pkg == null || pkg.isEmpty()) {
                        pkg = TAB_SPOTIFY.equals(selectedMediaTab) ? TAB_SPOTIFY : TAB_YANDEX;
                    }
                    CarMediaListenerService.onBroadcastMetadata(MainActivity.this, pkg, track, artist, playing);
                }
                return;
            }
            if (TAB_BLUETOOTH.equals(selectedMediaTab)) {
                refreshMediaUi();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Allow sharing exported CSV trip logs via file:// URI on Android 8 without FileProvider overhead
        StrictMode.setVmPolicy(new StrictMode.VmPolicy.Builder().build());

        prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        selectedMediaTab = prefs.getString(KEY_MEDIA_TAB, TAB_YANDEX);
        tripStartElapsedMs = SystemClock.elapsedRealtime();
        String pairedPhone = ObdBridgeManager.readLastPhoneNameFromBtConf();
        if (!pairedPhone.isEmpty()) {
            btDeviceName = pairedPhone;
        }

        speedCameraManager = new SpeedCameraManager(this);
        routeManager = new RouteManager(this);
        offlineMapUpdater = new OfflineMapUpdater(this);
        tripLogger = new TripLogger(this);

        applyProvisioningExtras(getIntent(), false);

        setContentView(buildRootLayout());
        requestPermissionsIfNeeded();
        CockpitForegroundService.startIfNeeded(this);
        applyBootSwappinessAsync();
        CarMediaListenerService.ensurePermissionAndBind(this);
        startBackgroundWatchdog();

        if (mapView != null) {
            mapView.setCameras(speedCameraManager.getCameras());
            RouteManager.ActiveRoute savedRoute = routeManager.getActiveRoute();
            if (savedRoute != null) {
                mapView.setRoutePoints(savedRoute.points);
            }
            updateRouteBanner();
            mapView.setOnMapLongPressListener(this::showLongPressPointBDialog);
        }
        routeManager.setRouteChangeListener(route -> {
            if (mapView != null) {
                mapView.setRoutePoints(route != null ? route.points : null);
            }
            updateRouteBanner();
        });

        String savedMac = prefs.getString(KEY_OBD_MAC, ObdBridgeManager.DEFAULT_OBD_MAC);
        obdManager = new ObdBridgeManager(this, savedMac, this::onObdUpdated);
        obdManager.start();

        // Register persistent screen sleep/wake receiver to handle BOTH cold boot AND ACC sleep/wake cycles!
        try {
            IntentFilter wakeFilter = new IntentFilter();
            wakeFilter.addAction(Intent.ACTION_SCREEN_OFF);
            wakeFilter.addAction(Intent.ACTION_SCREEN_ON);
            wakeFilter.addAction(Intent.ACTION_USER_PRESENT);
            registerReceiver(screenWakeReceiver, wakeFilter);
        } catch (Throwable ignored) {}

        // Managed DVR ("Стражи безопасности") autostart + guaranteed auto-minimize on boot & ACC wake!
        triggerManagedDvrAutostart(false);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyProvisioningExtras(intent, true);
    }

    /**
     * Allows install.ps1 / ADB provisioning to set Wi-Fi ADB, optional Home Wi-Fi static IP, and optional OBD MAC
     * directly in SharedPreferences without hardcoding personal network/device identifiers in open-source code.
     */
    private void applyProvisioningExtras(Intent intent, boolean applyImmediately) {
        if (intent == null || prefs == null) return;
        SharedPreferences.Editor ed = prefs.edit();
        boolean changed = false;
        Boolean newAdb = null;
        boolean wifiChanged = false;
        String newMac = null;

        if (intent.hasExtra("set_wifi_adb")) {
            newAdb = intent.getBooleanExtra("set_wifi_adb", false);
            ed.putBoolean(KEY_WIFI_ADB, newAdb);
            changed = true;
        }
        if (intent.hasExtra("set_home_ssid")) {
            String ssid = intent.getStringExtra("set_home_ssid");
            ed.putString(KEY_HOME_WIFI_SSID, ssid != null ? ssid.trim() : "");
            changed = true;
            wifiChanged = true;
        }
        if (intent.hasExtra("set_home_ip")) {
            String ip = intent.getStringExtra("set_home_ip");
            ed.putString(KEY_HOME_WIFI_IP, ip != null ? ip.trim() : "");
            changed = true;
            wifiChanged = true;
        }
        if (intent.hasExtra("set_home_gw")) {
            String gw = intent.getStringExtra("set_home_gw");
            ed.putString(KEY_HOME_WIFI_GW, gw != null ? gw.trim() : "");
            changed = true;
            wifiChanged = true;
        }
        if (intent.hasExtra("set_obd_mac")) {
            newMac = ObdBridgeManager.sanitizeMac(intent.getStringExtra("set_obd_mac"));
            ed.putString(KEY_OBD_MAC, newMac);
            changed = true;
        }
        if (changed) {
            ed.apply();
        }
        if (applyImmediately) {
            if (newAdb != null) applyWifiAdbSettingAsync(newAdb);
            if (wifiChanged) new Thread(this::ensureHomeWifiStaticIp, "KC97-WifiCfg").start();
            if (newMac != null && obdManager != null) obdManager.setCustomObdMac(newMac);
        }
    }

    private long lastDvrAutoCycleMs = 0L;
    private long lastUserExternalLaunchMs = 0L;

    /**
     * Launcher-managed DVR autostart: launches com.fvision.camera to guarantee recording starts on every boot/wake,
     * then reliably brings KC97 Cockpit back to the foreground 4s later while DVR continues recording in background.
     */
    private void triggerManagedDvrAutostart(boolean fromWake) {
        if (prefs != null && !prefs.getBoolean(KEY_AUTO_DVR, true)) return;
        long now = SystemClock.elapsedRealtime();
        // Debounce so ACTION_SCREEN_ON + ACTION_USER_PRESENT don't fire twice in a row
        if (lastDvrAutoCycleMs > 0L && (now - lastDvrAutoCycleMs) < 35_000L) return;
        // On fresh app install / hot restart while car is already running long after boot, skip unless fromWake
        if (!fromWake && now > 120_000L) return;
        lastDvrAutoCycleMs = now;

        handler.postDelayed(() -> {
            if (userManuallyOpenedDvr || isAccSleeping) return;
            if (lastUserExternalLaunchMs > 0L && (SystemClock.elapsedRealtime() - lastUserExternalLaunchMs) < 15_000L) {
                return; // User already opened Navigator / Music / AppDrawer right after wake — don't steal focus
            }
            launchPackageInternal("com.fvision.camera", false);
            scheduleWakeDvrAutoMinimize();
        }, fromWake ? 2000L : 2500L);
    }

    private void cancelWakeAutoMinimize() {
        wakeAutoMinimizeUntilMs = 0L;
    }

    private void markUserExternalAppLaunch() {
        lastUserExternalLaunchMs = SystemClock.elapsedRealtime();
        wakeAutoMinimizeUntilMs = 0L;
    }

    private void startBackgroundWatchdog() {
        handler.removeCallbacks(backgroundWatchdogUpdater);
        if (!isAccSleeping) {
            handler.postDelayed(backgroundWatchdogUpdater, 1000L);
        }
    }

    private void scheduleWakeDvrAutoMinimize() {
        wakeAutoMinimizeUntilMs = SystemClock.elapsedRealtime() + 20_000L;
        int[] delaysMs = {4000, 8000, 13000};
        for (int delay : delaysMs) {
            handler.postDelayed(() -> {
                if (!activityResumed && !userManuallyOpenedDvr
                        && SystemClock.elapsedRealtime() <= wakeAutoMinimizeUntilMs) {
                    try {
                        Intent home = new Intent(MainActivity.this, MainActivity.class);
                        home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                        startActivity(home);
                    } catch (Throwable ignored) {}
                }
            }, delay);
        }
    }

    /**
     * Automatically applies vm.swappiness=25 on head unit startup (using built-in root su 0),
     * so smooth app switching persists across every car restart without needing Tasker/init.d.
     */
    private void applyBootSwappinessAsync() {
        new Thread(() -> {
            try {
                // Prevent Android MediaScanner from scanning thousands of cached map PNGs & CSV logs on boot
                new java.io.File("/sdcard/KC97MapCache/.nomedia").createNewFile();
                new java.io.File("/sdcard/KC97Logs/.nomedia").createNewFile();
            } catch (Throwable ignored) {}
            try {
                boolean wifiAdb = prefs != null && prefs.getBoolean(KEY_WIFI_ADB, false);
                String adbCmd = wifiAdb
                        ? "setprop persist.adb.tcp.port 5555 2>/dev/null; "
                        : "setprop persist.adb.tcp.port '' 2>/dev/null; ";
                // Keep KC97 Cockpit, Yandex Music & Spotify in KTE's ACC sleep whitelists so com.kte.service (PID 2155)
                // never force-stops Yandex Music across short stops (eliminating cold-boot ANRs)!
                String bootCmd = "echo 25 > /proc/sys/vm/swappiness; "
                        + adbCmd
                        + "settings put system FloatBar 0 2>/dev/null; "
                        + "settings put secure anr_show_background 0 2>/dev/null; "
                        + "pm disable-user --user 0 com.kte.floatbar >/dev/null 2>&1; "
                        + "for p in com.kc97.carlauncher ru.yandex.music com.spotify.music; do "
                        + "grep -qxF $p /ksys/etc/accwhitelist.conf 2>/dev/null || echo $p >> /ksys/etc/accwhitelist.conf; "
                        + "grep -qxF $p /ksys/etc/recentlist.conf 2>/dev/null || echo $p >> /ksys/etc/recentlist.conf; "
                        + "done";
                Process p = Runtime.getRuntime().exec(new String[]{"su", "0", "sh", "-c", bootCmd});
                p.waitFor();
            } catch (Throwable ignored) {}
            evaluateAdaptiveCpuCooling(readCpuTempC());
            ensureHomeWifiStaticIp();
        }).start();
    }

    private void applyWifiAdbSettingAsync(final boolean enable) {
        new Thread(() -> {
            try {
                String cmd = enable
                        ? "setprop persist.adb.tcp.port 5555; setprop service.adb.tcp.port 5555; stop adbd; start adbd"
                        : "setprop persist.adb.tcp.port ''; setprop service.adb.tcp.port -1; stop adbd; start adbd";
                Process p = Runtime.getRuntime().exec(new String[]{"su", "0", "sh", "-c", cmd});
                p.waitFor();
            } catch (Throwable ignored) {}
        }, "KC97-WifiAdb").start();
    }

    /**
     * Smart Temperature-Adaptive MT6797 Helio X20 Thermal Governor (with 65°C / 56°C hysteresis):
     * - While CPU < 65°C (cold boot / normal driving): ALL 10 cores (including 2x Cortex-A72 @ 2.31 GHz) stay
     *   ENABLED so Yandex Music, Spotify & Navigator launch 2.5x faster (~3s) without "Закрыть / Подождать" ANR!
     * - Once CPU >= 65°C: automatically parks Cluster 2 (2x Cortex-A72) and caps SoC power at 2966 mW so the
     *   fanless dashboard never climbs to 85-91°C, re-enabling A72 once cooled to <= 56°C.
     */
    private void evaluateAdaptiveCpuCooling(int tempC) {
        if (tempC <= 0) return;
        boolean smartCool = prefs == null || prefs.getBoolean(KEY_COOL_CPU, true);
        if (!smartCool) {
            if (a72ParkedByThermal == null || a72ParkedByThermal) {
                a72ParkedByThermal = false;
                Log.i("KC97_CPU", "Smart cooling OFF -> all 10 cores enabled (temp=" + tempC + "C)");
                setA72CoresParkedAsync(false);
            }
            return;
        }
        if (tempC >= 65) {
            if (a72ParkedByThermal == null || !a72ParkedByThermal) {
                a72ParkedByThermal = true;
                Log.i("KC97_CPU", "CPU reached " + tempC + "C (>=65C) -> parking 2x Cortex-A72 cores (2966mW cap)");
                setA72CoresParkedAsync(true);
            }
        } else if (tempC <= 56 || a72ParkedByThermal == null) {
            if (a72ParkedByThermal == null || a72ParkedByThermal) {
                a72ParkedByThermal = false;
                Log.i("KC97_CPU", "CPU cooled to " + tempC + "C (<=56C) -> enabling all 10 cores");
                setA72CoresParkedAsync(false);
            }
        }
    }

    private void setA72CoresParkedAsync(final boolean parkA72) {
        new Thread(() -> {
            try {
                String cmd = parkA72
                        ? ("echo '2 0' > /proc/ppm/policy/userlimit_max_cpu_core 2>/dev/null; "
                        + "echo 2966 > /proc/ppm/policy/thermal_limit 2>/dev/null; "
                        + "echo 0 > /proc/hps/rush_boost_enabled 2>/dev/null; "
                        + "echo 0 > /proc/hps/input_boost_enabled 2>/dev/null; "
                        + "echo 0 > /sys/devices/system/cpu/cpu8/online 2>/dev/null; "
                        + "echo 0 > /sys/devices/system/cpu/cpu9/online 2>/dev/null")
                        : ("echo '2 -1' > /proc/ppm/policy/userlimit_max_cpu_core 2>/dev/null; "
                        + "echo 0 > /proc/ppm/policy/thermal_limit 2>/dev/null; "
                        + "echo 1 > /proc/hps/input_boost_enabled 2>/dev/null; "
                        + "echo 1 > /sys/devices/system/cpu/cpu8/online 2>/dev/null; "
                        + "echo 1 > /sys/devices/system/cpu/cpu9/online 2>/dev/null");
                Process p = Runtime.getRuntime().exec(new String[]{"su", "0", "sh", "-c", cmd});
                p.waitFor();
            } catch (Throwable ignored) {}
        }, "KC97-CpuCool").start();
    }

    /**
     * Optionally pins a user-configured static IPv4 /24 address ONLY on the user's configured Home Wi-Fi SSID
     * (leaving mobile hotspots on DHCP, and skipping if connected to a same-named SSID on a different subnet).
     */
    private void ensureHomeWifiStaticIp() {
        if (prefs == null) return;
        String targetSsid = prefs.getString(KEY_HOME_WIFI_SSID, "").trim();
        String targetIp = prefs.getString(KEY_HOME_WIFI_IP, "").trim();
        String targetGw = prefs.getString(KEY_HOME_WIFI_GW, "").trim();
        if (targetSsid.isEmpty() || targetIp.isEmpty()) return;
        if (targetGw.isEmpty()) {
            int lastDot = targetIp.lastIndexOf('.');
            if (lastDot <= 0) return;
            targetGw = targetIp.substring(0, lastDot) + ".1";
        }

        try {
            byte[] gwBytes = java.net.InetAddress.getByName(targetGw).getAddress();
            if (gwBytes.length != 4) return;
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                android.net.DhcpInfo dhcp = wm.getDhcpInfo();
                android.net.wifi.WifiInfo info = wm.getConnectionInfo();
                if (info != null && info.getSSID() != null
                        && targetSsid.equalsIgnoreCase(info.getSSID().replace("\"", "").trim())
                        && dhcp != null && dhcp.gateway != 0) {
                    int gwA = dhcp.gateway & 0xFF;
                    int gwB = (dhcp.gateway >> 8) & 0xFF;
                    int gwC = (dhcp.gateway >> 16) & 0xFF;
                    if (gwA != (gwBytes[0] & 0xFF) || gwB != (gwBytes[1] & 0xFF) || gwC != (gwBytes[2] & 0xFF)) {
                        return;
                    }
                }
                List<WifiConfiguration> list = wm.getConfiguredNetworks();
                if (list != null) {
                    for (WifiConfiguration cfg : list) {
                        if (cfg != null && cfg.SSID != null && targetSsid.equalsIgnoreCase(cfg.SSID.replace("\"", "").trim())) {
                            Object curIpCfg = cfg.getClass().getMethod("getIpConfiguration").invoke(cfg);
                            if (curIpCfg != null && curIpCfg.toString().contains("STATIC") && curIpCfg.toString().contains(targetIp)) {
                                return; // Already permanently pinned!
                            }
                        }
                    }
                }
            }
            String ssidB64 = android.util.Base64.encodeToString(
                    targetSsid.getBytes(java.nio.charset.StandardCharsets.UTF_8), android.util.Base64.NO_WRAP);
            String apkPath = getApplicationInfo().sourceDir;
            String cmd = "CLASSPATH=" + apkPath + " app_process /system/bin com.kc97.carlauncher.MainActivity --pin-static-wifi "
                    + "'" + ssidB64 + "' '" + targetIp + "' '" + targetGw + "'";
            Process p = Runtime.getRuntime().exec(new String[]{"su", "1000", "sh", "-c", cmd});
            p.waitFor();
        } catch (Throwable e) {
            Log.w("KC97_WIFI", "Static IP setup note: " + e.getMessage());
        }
    }

    /**
     * Invoked via `su 1000 app_process` so Binder.getCallingUid() == 1000 (android.uid.system, owner of system Wi-Fi configs).
     * Args: --pin-static-wifi <ssid_base64> <ipv4> <gateway_ipv4>
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void main(String[] args) {
        if (args == null || args.length < 4 || !"--pin-static-wifi".equals(args[0])) return;
        try {
            String targetSsid = new String(
                    android.util.Base64.decode(args[1], android.util.Base64.DEFAULT),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            String targetIpStr = args[2].trim();
            String targetGwStr = args[3].trim();
            if (targetSsid.isEmpty() || targetIpStr.isEmpty() || targetGwStr.isEmpty()) return;

            android.os.IBinder b = (android.os.IBinder) Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "wifi");
            if (b == null) return;
            Object iwm = Class.forName("android.net.wifi.IWifiManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, b);

            Object slice = null;
            for (java.lang.reflect.Method m : iwm.getClass().getMethods()) {
                if ("getConfiguredNetworks".equals(m.getName())) {
                    slice = (m.getParameterTypes().length == 0) ? m.invoke(iwm) : m.invoke(iwm, "android");
                    break;
                }
            }
            if (slice == null) return;
            List<WifiConfiguration> configs = (slice instanceof List)
                    ? (List<WifiConfiguration>) slice
                    : (List<WifiConfiguration>) slice.getClass().getMethod("getList").invoke(slice);
            if (configs == null) return;

            for (WifiConfiguration cfg : configs) {
                if (cfg == null || cfg.SSID == null) continue;
                if (!targetSsid.equalsIgnoreCase(cfg.SSID.replace("\"", "").trim())) continue;

                java.net.InetAddress ip = java.net.InetAddress.getByName(targetIpStr);
                java.net.InetAddress gw = java.net.InetAddress.getByName(targetGwStr);
                java.net.InetAddress dns1 = java.net.InetAddress.getByName(targetGwStr);
                java.net.InetAddress dns2 = java.net.InetAddress.getByName("8.8.8.8");

                Class<?> linkAddrCls = Class.forName("android.net.LinkAddress");
                Object linkAddr = linkAddrCls.getConstructor(java.net.InetAddress.class, int.class).newInstance(ip, 24);

                Class<?> staticCls = Class.forName("android.net.StaticIpConfiguration");
                Object staticCfg = staticCls.getConstructor().newInstance();
                staticCls.getField("ipAddress").set(staticCfg, linkAddr);
                staticCls.getField("gateway").set(staticCfg, gw);
                java.util.ArrayList<java.net.InetAddress> dnsList =
                        (java.util.ArrayList<java.net.InetAddress>) staticCls.getField("dnsServers").get(staticCfg);
                dnsList.clear();
                dnsList.add(dns1);
                dnsList.add(dns2);

                Class<?> ipCfgCls = Class.forName("android.net.IpConfiguration");
                Object ipCfg = ipCfgCls.getConstructor().newInstance();
                Class<? extends Enum> ipAssignCls = (Class<? extends Enum>) Class.forName("android.net.IpConfiguration$IpAssignment");
                Class<? extends Enum> proxyCls = (Class<? extends Enum>) Class.forName("android.net.IpConfiguration$ProxySettings");
                ipCfgCls.getMethod("setIpAssignment", ipAssignCls).invoke(ipCfg, Enum.valueOf(ipAssignCls, "STATIC"));
                ipCfgCls.getMethod("setProxySettings", proxyCls).invoke(ipCfg, Enum.valueOf(proxyCls, "NONE"));
                ipCfgCls.getMethod("setStaticIpConfiguration", staticCls).invoke(ipCfg, staticCfg);

                cfg.getClass().getMethod("setIpConfiguration", ipCfgCls).invoke(cfg, ipCfg);

                Object res = -1;
                for (java.lang.reflect.Method m : iwm.getClass().getMethods()) {
                    if ("addOrUpdateNetwork".equals(m.getName())) {
                        res = (m.getParameterTypes().length == 1) ? m.invoke(iwm, cfg) : m.invoke(iwm, cfg, "android");
                        break;
                    }
                }
                for (java.lang.reflect.Method m : iwm.getClass().getMethods()) {
                    if ("saveConfiguration".equals(m.getName())) {
                        if (m.getParameterTypes().length == 0) m.invoke(iwm);
                        else m.invoke(iwm, "android");
                        break;
                    }
                }
                Log.i("KC97_WIFI", "UID 1000 pinned static IP " + targetIpStr + " -> netId=" + res);
                return;
            }
        } catch (Throwable e) {
            Log.w("KC97_WIFI", "UID 1000 static IP error: " + e.getMessage());
        }
    }

    private View buildRootLayout() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#090C12"));
        int outerPad = dp(14);
        root.setPadding(outerPad, dp(10), outerPad, outerPad);

        // ===== TOP ROW (60%): Car Telemetry (33%) + Pure Native Map (67%) — swappable for RHD/LHD! =====
        topRowContainer = new LinearLayout(this);
        topRowContainer.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams topRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 60f);
        topRowLp.bottomMargin = dp(12);

        carCardView = buildCarCard();
        mapCardView = buildMapCard();
        applyTopRowOrder();

        root.addView(topRowContainer, topRowLp);

        // ===== BOTTOM ROW (40%): Left Hotkey Dock (51%) + Right 3-Tab Media Widget (49%) =====
        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bottomRowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 40f);

        View dockCard = buildDockCard();
        LinearLayout.LayoutParams dockLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 51f);
        dockLp.rightMargin = dp(12);
        bottomRow.addView(dockCard, dockLp);

        View mediaCard = buildMediaCard();
        LinearLayout.LayoutParams mediaLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 49f);
        bottomRow.addView(mediaCard, mediaLp);

        root.addView(bottomRow, bottomRowLp);
        return root;
    }

    private void applyTopRowOrder() {
        if (topRowContainer == null || carCardView == null || mapCardView == null) return;
        topRowContainer.removeAllViews();
        // Default TRUE for Right-Hand Drive (Honda Stream RN3): Car Card on RIGHT by steering wheel, Map on LEFT!
        boolean carOnRight = prefs == null || prefs.getBoolean(KEY_RHD_SWAP, true);
        LinearLayout.LayoutParams carLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 33f);
        LinearLayout.LayoutParams mapLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 67f);
        if (carOnRight) {
            mapLp.rightMargin = dp(12);
            topRowContainer.addView(mapCardView, mapLp);
            topRowContainer.addView(carCardView, carLp);
        } else {
            carLp.rightMargin = dp(12);
            topRowContainer.addView(carCardView, carLp);
            topRowContainer.addView(mapCardView, mapLp);
        }
        applyMapOverlayErgonomics(carOnRight);
    }

    /**
     * Dynamically positions map interactive controls on the edge closest to the driver's hand:
     * - RHD (carOnRight=true, Map on left): Traffic/Cameras, +/-/Center, and Route/Navigator all sit along the RIGHT
     *   edge of the map (dead-center of the dashboard, 15 cm from the driver's left hand!), while passive GPS status sits top-left.
     * - LHD (carOnRight=false, Map on right): Traffic/Cameras and Route/Navigator sit on the LEFT edge of the map.
     */
    private void applyMapOverlayErgonomics(boolean carOnRight) {
        if (mapTopActionsRow != null) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | (carOnRight ? Gravity.END : Gravity.START));
            lp.topMargin = dp(12);
            lp.leftMargin = dp(12);
            lp.rightMargin = dp(12);
            mapTopActionsRow.setLayoutParams(lp);
        }
        if (tvGpsPill != null) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP | (carOnRight ? Gravity.START : Gravity.END));
            lp.topMargin = dp(12);
            lp.leftMargin = dp(12);
            lp.rightMargin = dp(12);
            tvGpsPill.setLayoutParams(lp);
        }
        if (mapZoomCol != null) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    carOnRight ? (Gravity.CENTER_VERTICAL | Gravity.END) : (Gravity.BOTTOM | Gravity.END));
            lp.rightMargin = dp(12);
            lp.bottomMargin = carOnRight ? 0 : dp(12);
            mapZoomCol.setLayoutParams(lp);
        }
        if (mapBottomNavCol != null) {
            mapBottomNavCol.setGravity(carOnRight ? Gravity.END : Gravity.START);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | (carOnRight ? Gravity.END : Gravity.START));
            lp.leftMargin = dp(12);
            lp.rightMargin = dp(12);
            lp.bottomMargin = dp(12);
            mapBottomNavCol.setLayoutParams(lp);
        }
    }

    private View buildCarCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeCardDrawable("#131924", "#243146", 20));
        int p = dp(13);
        card.setPadding(p, dp(10), p, dp(10));

        // Top strip: AKB Voltage + Volume  <spacer>  OBD status dot + CPU Temp (no duplicate clock!)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        tvVoltage = new TextView(this);
        tvVoltage.setText("⚡ —");
        tvVoltage.setTextColor(Color.parseColor("#64748B"));
        tvVoltage.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvVoltage.getPaint().setFakeBoldText(true);
        tvVoltage.setPadding(dp(8), dp(3), dp(8), dp(3));
        tvVoltage.setBackground(makeCardDrawable("#151D2B", "#26344B", 10));
        tvVoltage.setOnClickListener(v -> launchPackageOrToast("com.ovz.carscanner", "Car Scanner"));
        header.addView(tvVoltage);

        tvVolume = new TextView(this);
        tvVolume.setText("🔊 --");
        tvVolume.setTextColor(Color.parseColor("#93C5FD"));
        tvVolume.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvVolume.getPaint().setFakeBoldText(true);
        tvVolume.setPadding(dp(8), dp(3), dp(8), dp(3));
        tvVolume.setBackground(makeCardDrawable("#101E30", "#1E3A5F", 10));
        tvVolume.setOnClickListener(v -> launchPackageOrToast("com.kte.eqselect", "Эквалайзер"));
        LinearLayout.LayoutParams volLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        volLp.leftMargin = dp(6);
        header.addView(tvVolume, volLp);

        header.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        // Colored OBD status badge: Green = OK, Yellow = Connecting, Red = No contact
        tvObdBadge = new TextView(this);
        tvObdBadge.setText("● OBD");
        tvObdBadge.setTextColor(Color.parseColor("#FBBF24"));
        tvObdBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvObdBadge.getPaint().setFakeBoldText(true);
        tvObdBadge.setPadding(dp(8), dp(3), dp(8), dp(3));
        tvObdBadge.setBackground(makeCardDrawable("#36260B", "#D97706", 10));
        tvObdBadge.setOnClickListener(v -> showFuelSettingsDialog());
        LinearLayout.LayoutParams obdLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        obdLp.rightMargin = dp(6);
        header.addView(tvObdBadge, obdLp);

        tvTemp = new TextView(this);
        tvTemp.setText("CPU --°C");
        tvTemp.setTextColor(Color.parseColor("#34D399"));
        tvTemp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvTemp.getPaint().setFakeBoldText(true);
        tvTemp.setPadding(dp(8), dp(3), dp(8), dp(3));
        tvTemp.setBackground(makeCardDrawable("#0F2420", "#1E4D40", 10));
        tvTemp.setOnClickListener(v -> launchPackageOrToast("com.example.electricfan", "Вентилятор"));
        header.addView(tvTemp);
        card.addView(header);

        // Speedometer readout
        LinearLayout speedBox = new LinearLayout(this);
        speedBox.setOrientation(LinearLayout.HORIZONTAL);
        speedBox.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);

        tvSpeed = new TextView(this);
        tvSpeed.setText("0");
        tvSpeed.setTextColor(Color.parseColor("#F8FAFC"));
        tvSpeed.setTextSize(TypedValue.COMPLEX_UNIT_SP, 40);
        tvSpeed.getPaint().setFakeBoldText(true);
        tvSpeed.setIncludeFontPadding(false);
        speedBox.addView(tvSpeed);

        TextView unit = new TextView(this);
        unit.setText(" км/ч");
        unit.setTextColor(Color.parseColor("#64748B"));
        unit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        unit.setPadding(dp(4), 0, 0, dp(5));
        speedBox.addView(unit);
        card.addView(speedBox);

        // Enlarged OBD Coolant & Fuel Computer panel (+2sp bigger for effortless reading!)
        LinearLayout fuelBox = new LinearLayout(this);
        fuelBox.setOrientation(LinearLayout.VERTICAL);
        fuelBox.setBackground(makeCardDrawable("#0E1521", "#1E2D45", 14));
        fuelBox.setPadding(dp(8), dp(8), dp(8), dp(8));
        fuelBox.setOnClickListener(v -> showFuelSettingsDialog());

        // Row 1: Color-coded Coolant Badge (Blue <50 | Green 50-98 | Yellow 99-106 | Red >=107) + Instant Fuel
        LinearLayout fuelRow1 = new LinearLayout(this);
        fuelRow1.setOrientation(LinearLayout.HORIZONTAL);
        fuelRow1.setGravity(Gravity.CENTER);

        tvCoolantBadge = new TextView(this);
        tvCoolantBadge.setText("ОЖ —°C");
        tvCoolantBadge.setTextColor(Color.parseColor("#94A3B8"));
        tvCoolantBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        tvCoolantBadge.getPaint().setFakeBoldText(true);
        tvCoolantBadge.setSingleLine(true);
        tvCoolantBadge.setPadding(dp(9), dp(3), dp(9), dp(3));
        tvCoolantBadge.setBackground(makeCardDrawable("#151D2B", "#26344B", 9));
        LinearLayout.LayoutParams coolLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        coolLp.rightMargin = dp(8);
        fuelRow1.addView(tvCoolantBadge, coolLp);

        tvFuelInstant = new TextView(this);
        tvFuelInstant.setText("Тек: —");
        tvFuelInstant.setTextColor(Color.parseColor("#E2E8F0"));
        tvFuelInstant.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        tvFuelInstant.getPaint().setFakeBoldText(true);
        tvFuelInstant.setSingleLine(true);
        fuelRow1.addView(tvFuelInstant);
        fuelBox.addView(fuelRow1);

        // Row 2: Large Average Fuel (+2sp -> 22sp!) + Distance/Liters (17sp)
        LinearLayout fuelRow2 = new LinearLayout(this);
        fuelRow2.setOrientation(LinearLayout.HORIZONTAL);
        fuelRow2.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = dp(5);

        tvFuelAvg = new TextView(this);
        tvFuelAvg.setText("Ср: — л/100");
        tvFuelAvg.setTextColor(Color.parseColor("#7DD3FC"));
        tvFuelAvg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        tvFuelAvg.getPaint().setFakeBoldText(true);
        tvFuelAvg.setSingleLine(true);
        LinearLayout.LayoutParams avgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        avgLp.rightMargin = dp(6);
        fuelRow2.addView(tvFuelAvg, avgLp);

        tvFuelDist = new TextView(this);
        tvFuelDist.setText("0.0 км (0.0 л)");
        tvFuelDist.setTextColor(Color.parseColor("#94A3B8"));
        tvFuelDist.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tvFuelDist.getPaint().setFakeBoldText(true);
        tvFuelDist.setSingleLine(true);
        fuelRow2.addView(tvFuelDist);
        fuelBox.addView(fuelRow2, row2Lp);

        LinearLayout.LayoutParams fuelLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fuelLp.topMargin = dp(4);
        fuelLp.bottomMargin = dp(3);
        card.addView(fuelBox, fuelLp);

        // GPS satellites & altitude compact line
        tvGpsMeta = new TextView(this);
        tvGpsMeta.setText("🛰 0 спутн.  •  высота — м");
        tvGpsMeta.setTextColor(Color.parseColor("#64748B"));
        tvGpsMeta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvGpsMeta.setGravity(Gravity.CENTER);
        tvGpsMeta.setSingleLine(true);
        card.addView(tvGpsMeta);

        // Car Graphic Canvas
        carStatusView = new CarStatusView(this);
        carStatusView.setOnLongClickListener(v -> {
            previewHeadlights = !previewHeadlights;
            updateCarSensors();
            Toast.makeText(this, previewHeadlights ? "Ночной режим / Фары: тест ВКЛ" : "Фары: авто-датчик", Toast.LENGTH_SHORT).show();
            return true;
        });
        card.addView(carStatusView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom indicators row: Headlights (also auto-night!) + Real Handbrake / Parking
        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER);
        statusRow.setPadding(0, dp(4), 0, 0);

        pillHeadlamp = makeStatusPill("Фары: ВЫКЛ", "#1A2232", "#94A3B8");
        pillHeadlamp.setOnClickListener(v -> {
            previewHeadlights = !previewHeadlights;
            updateCarSensors();
        });
        LinearLayout.LayoutParams p1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        p1.rightMargin = dp(8);
        statusRow.addView(pillHeadlamp, p1);

        pillHandbrake = makeStatusPill("P Паркинг", "#132033", "#93C5FD");
        LinearLayout.LayoutParams p2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        statusRow.addView(pillHandbrake, p2);

        card.addView(statusRow);
        return card;
    }

    private View buildMapCard() {
        FrameLayout card = new FrameLayout(this);
        card.setBackground(makeCardDrawable("#0D131D", "#243146", 20));
        card.setClipToOutline(true);
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(20));
            }
        });

        mapView = new NativeMapView(this);
        card.addView(mapView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top interactive row: Live Traffic toggle + Safe City Cameras & Offline Maps Hub
        mapTopActionsRow = new LinearLayout(this);
        mapTopActionsRow.setOrientation(LinearLayout.HORIZONTAL);

        tvTrafficPill = makeOverlayPill("● Пробки ВКЛ", "#D60D131D", "#22C55E", "#EAF2FF");
        tvTrafficPill.setOnClickListener(v -> {
            boolean on = mapView.toggleTraffic();
            tvTrafficPill.setText(on ? "● Пробки ВКЛ" : "○ Пробки ВЫКЛ");
            tvTrafficPill.setTextColor(Color.parseColor(on ? "#4ADE80" : "#94A3B8"));
        });
        LinearLayout.LayoutParams trfBtnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        trfBtnLp.rightMargin = dp(8);
        mapTopActionsRow.addView(tvTrafficPill, trfBtnLp);

        int camCnt = speedCameraManager != null ? speedCameraManager.getCameraCount() : 0;
        tvCameraPill = makeOverlayPill("📷 Камеры (" + camCnt + ")", "#D60D131D", "#38BDF8", "#E0F2FE");
        tvCameraPill.setOnClickListener(v -> showCamerasAndMapsDialog());
        mapTopActionsRow.addView(tvCameraPill);

        FrameLayout.LayoutParams topLeftLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
        topLeftLp.leftMargin = dp(12);
        topLeftLp.rightMargin = dp(12);
        topLeftLp.topMargin = dp(12);
        card.addView(mapTopActionsRow, topLeftLp);

        // Top-center HUD Camera Alert Banner (hidden until within 420m of a camera!)
        tvCameraBanner = makeOverlayPill("📷 Камера 60 • 300 м", "#E63B1219", "#EF4444", "#FFFFFF");
        tvCameraBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvCameraBanner.setVisibility(View.GONE);
        FrameLayout.LayoutParams camBanLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        camBanLp.topMargin = dp(56);
        card.addView(tvCameraBanner, camBanLp);

        tvGpsPill = makeOverlayPill("● Поиск GPS…", "#D60D131D", "#F59E0B", "#FDE68A");
        FrameLayout.LayoutParams gpsLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        gpsLp.leftMargin = dp(12);
        gpsLp.rightMargin = dp(12);
        gpsLp.topMargin = dp(12);
        card.addView(tvGpsPill, gpsLp);

        // Bottom stack: Active Route Banner + [🏁 Маршрут] + [⛶ Я.Навигатор]
        mapBottomNavCol = new LinearLayout(this);
        mapBottomNavCol.setOrientation(LinearLayout.VERTICAL);

        tvRouteBanner = makeOverlayPill("", "#E60B2A38", "#38BDF8", "#E0F9FF");
        tvRouteBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvRouteBanner.setVisibility(View.GONE);
        tvRouteBanner.setOnClickListener(v -> showActiveRouteActionsDialog());
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rbLp.bottomMargin = dp(8);
        mapBottomNavCol.addView(tvRouteBanner, rbLp);

        LinearLayout navBtnRow = new LinearLayout(this);
        navBtnRow.setOrientation(LinearLayout.HORIZONTAL);

        TextView btnRoute = makeOverlayPill("🏁 Маршрут", "#DD112842", "#38BDF8", "#E0F9FF");
        btnRoute.setOnClickListener(v -> showRoutePickerDialog());
        LinearLayout.LayoutParams rBtnLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rBtnLp.rightMargin = dp(8);
        navBtnRow.addView(btnRoute, rBtnLp);

        TextView btnNav = makeOverlayPill("⛶ Я.Навигатор", "#CC0B2A38", "#00D4FF", "#E0F9FF");
        btnNav.setOnClickListener(v -> openPreferredNavigator());
        navBtnRow.addView(btnNav);

        mapBottomNavCol.addView(navBtnRow);

        FrameLayout.LayoutParams navLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
        navLp.leftMargin = dp(12);
        navLp.rightMargin = dp(12);
        navLp.bottomMargin = dp(12);
        card.addView(mapBottomNavCol, navLp);

        mapZoomCol = new LinearLayout(this);
        mapZoomCol.setOrientation(LinearLayout.VERTICAL);
        TextView bPlus = makeMapCtrlBtn("+");
        bPlus.setOnClickListener(v -> mapView.zoomBy(1));
        TextView bMinus = makeMapCtrlBtn("−");
        bMinus.setOnClickListener(v -> mapView.zoomBy(-1));
        TextView bLoc = makeMapCtrlBtn("◎");
        bLoc.setOnClickListener(v -> mapView.recenter());

        LinearLayout.LayoutParams clp1 = new LinearLayout.LayoutParams(dp(44), dp(44));
        clp1.bottomMargin = dp(8);
        LinearLayout.LayoutParams clp2 = new LinearLayout.LayoutParams(dp(44), dp(44));
        clp2.bottomMargin = dp(8);
        mapZoomCol.addView(bPlus, clp1);
        mapZoomCol.addView(bMinus, clp2);
        mapZoomCol.addView(bLoc, new LinearLayout.LayoutParams(dp(44), dp(44)));

        FrameLayout.LayoutParams ctrlBoxLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL | Gravity.END);
        ctrlBoxLp.rightMargin = dp(12);
        card.addView(mapZoomCol, ctrlBoxLp);

        View borderOverlay = new View(this);
        GradientDrawable border = new GradientDrawable();
        border.setColor(Color.TRANSPARENT);
        border.setCornerRadius(dp(20));
        border.setStroke(dp(1), Color.parseColor("#243146"));
        borderOverlay.setBackground(border);
        borderOverlay.setClickable(false);
        card.addView(borderOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        return card;
    }

    private View buildDockCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER);
        card.setBackground(makeCardDrawable("#131924", "#243146", 20));
        int p = dp(10);
        card.setPadding(p, p, p, p);

        card.addView(makeDockTile("⊞", "Меню", "#3B1D5E", "#C084FC", v -> {
            markUserExternalAppLaunch();
            new AppDrawerDialog(this).show();
        }, null));
        card.addView(makeDockTile("➤", "Навигатор", "#0F3D3E", "#2DD4BF", v -> openPreferredNavigator(), null));
        card.addView(makeDockTile("◉", "Стражи", "#4A2511", "#FB923C",
                v -> {
                    userManuallyOpenedDvr = true;
                    launchPackageOrToast("com.fvision.camera", "Стражи безопасности");
                },
                v -> {
                    launchPackageOrToast("com.kte.radio", "Радио");
                    return true;
                }));

        LinearLayout btTile = makeDockTile("ᛒ", "Bluetooth", "#103266", "#60A5FA", v -> launchPackageOrToast("com.kte.bluetooth", "Bluetooth"), null);
        btBadgeText = (TextView) btTile.getChildAt(1);
        card.addView(btTile);

        card.addView(makeDockTile("ılı", "Звук / EQ", "#133A3A", "#38BDF8", v -> launchPackageOrToast("com.kte.eqselect", "Эквалайзер"), null));
        card.addView(makeDockTile("▶", "YouTube", "#4A1219", "#FF3B4E",
                v -> launchPackageOrToast("com.google.android.youtube", "YouTube"),
                v -> {
                    launchPackageOrToast("com.zjinnova.zlink", "ZLink");
                    return true;
                }));

        return card;
    }

    private LinearLayout makeDockTile(String glyph, String title, String iconBgHex, String accentHex,
                                      View.OnClickListener onClick, View.OnLongClickListener onLongClick) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setPadding(dp(5), dp(8), dp(5), dp(8));
        tile.setBackground(makeCardDrawable("#182130", "#26344B", 16));
        tile.setOnClickListener(onClick);
        if (onLongClick != null) tile.setOnLongClickListener(onLongClick);

        TextView icon = new TextView(this);
        icon.setText(glyph);
        icon.setTextColor(Color.parseColor(accentHex));
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 25);
        icon.getPaint().setFakeBoldText(true);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(makeCardDrawable(iconBgHex, accentHex, 15));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(54), dp(54));
        ilp.bottomMargin = dp(8);
        tile.addView(icon, ilp);

        TextView label = new TextView(this);
        label.setText(title);
        label.setTextColor(Color.parseColor("#E2E8F0"));
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.getPaint().setFakeBoldText(true);
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        tile.addView(label);

        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        tlp.leftMargin = dp(4);
        tlp.rightMargin = dp(4);
        tile.setLayoutParams(tlp);
        return tile;
    }

    private View buildMediaCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeCardDrawable("#131924", "#243146", 20));
        int p = dp(12);
        card.setPadding(p, dp(10), p, dp(10));

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBackground(makeCardDrawable("#0B1018", "#1E293B", 12));
        tabs.setPadding(dp(4), dp(4), dp(4), dp(4));

        tabYandex = makeMediaTab("● Я.Музыка", v -> selectMediaTab(TAB_YANDEX));
        tabSpotify = makeMediaTab("● Spotify", v -> selectMediaTab(TAB_SPOTIFY));
        tabBluetooth = makeMediaTab("● BT Музыка", v -> selectMediaTab(TAB_BLUETOOTH));

        tabs.addView(tabYandex, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabs.addView(tabSpotify, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        tabs.addView(tabBluetooth, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams tabsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabsLp.bottomMargin = dp(7);
        card.addView(tabs, tabsLp);

        // Compact Track Header Row: Rounded Cover + Title/Artist + Playlist Pill
        LinearLayout trackHeader = new LinearLayout(this);
        trackHeader.setOrientation(LinearLayout.HORIZONTAL);
        trackHeader.setGravity(Gravity.CENTER_VERTICAL);

        ivCover = new ImageView(this);
        ivCover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        ivCover.setBackground(makeCardDrawable("#1A2333", "#2A3A52", 12));
        ivCover.setClipToOutline(true);
        ivCover.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(12));
            }
        });
        ivCover.setOnClickListener(v -> openSelectedMediaApp());
        LinearLayout.LayoutParams coverLp = new LinearLayout.LayoutParams(dp(54), dp(54));
        coverLp.rightMargin = dp(12);
        trackHeader.addView(ivCover, coverLp);

        LinearLayout metaCol = new LinearLayout(this);
        metaCol.setOrientation(LinearLayout.VERTICAL);
        metaCol.setGravity(Gravity.CENTER_VERTICAL);

        tvTrackTitle = new TextView(this);
        tvTrackTitle.setText("Яндекс Музыка");
        tvTrackTitle.setTextColor(Color.parseColor("#F8FAFC"));
        tvTrackTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        tvTrackTitle.getPaint().setFakeBoldText(true);
        tvTrackTitle.setSingleLine(true);
        tvTrackTitle.setEllipsize(TextUtils.TruncateAt.END);
        tvTrackTitle.setOnClickListener(v -> {
            if (!TAB_BLUETOOTH.equals(selectedMediaTab)) showMediaPlaylistDialog();
            else openSelectedMediaApp();
        });
        metaCol.addView(tvTrackTitle);

        tvTrackArtist = new TextView(this);
        tvTrackArtist.setText("Нажмите ▶ для запуска");
        tvTrackArtist.setTextColor(Color.parseColor("#94A3B8"));
        tvTrackArtist.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tvTrackArtist.setSingleLine(true);
        tvTrackArtist.setEllipsize(TextUtils.TruncateAt.END);
        tvTrackArtist.setOnClickListener(v -> {
            if (!TAB_BLUETOOTH.equals(selectedMediaTab)) showMediaPlaylistDialog();
            else openSelectedMediaApp();
        });
        metaCol.addView(tvTrackArtist);

        tvPermHint = new TextView(this);
        tvPermHint.setText("Нажмите, чтобы разрешить чтение треков");
        tvPermHint.setTextColor(Color.parseColor("#F59E0B"));
        tvPermHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        tvPermHint.setVisibility(View.GONE);
        tvPermHint.setOnClickListener(v -> {
            try { startActivity(new Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")); } catch (Throwable ignored) {}
        });
        metaCol.addView(tvPermHint);

        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        metaLp.rightMargin = dp(8);
        trackHeader.addView(metaCol, metaLp);

        btnPlaylist = new TextView(this);
        btnPlaylist.setText("☰ Плейлист");
        btnPlaylist.setTextColor(Color.parseColor("#E2E8F0"));
        btnPlaylist.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        btnPlaylist.getPaint().setFakeBoldText(true);
        btnPlaylist.setSingleLine(true);
        btnPlaylist.setGravity(Gravity.CENTER);
        btnPlaylist.setPadding(dp(12), dp(9), dp(12), dp(9));
        btnPlaylist.setBackground(makeCardDrawable("#1B2536", "#334155", 11));
        btnPlaylist.setOnClickListener(v -> showMediaPlaylistDialog());
        trackHeader.addView(btnPlaylist);

        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headerLp.bottomMargin = dp(8);
        card.addView(trackHeader, headerLp);

        // Full-Width 2-Row Oversized Button Deck (fills all remaining vertical & horizontal space!)
        LinearLayout deck = new LinearLayout(this);
        deck.setOrientation(LinearLayout.VERTICAL);

        // Row 1 (Tall primary transport + Like): [ |◀ ]  [  ▶ / ⏸  ]  [ ▶| ]  [ ♥ ]
        LinearLayout transportRow = new LinearLayout(this);
        transportRow.setOrientation(LinearLayout.HORIZONTAL);
        transportRow.setGravity(Gravity.CENTER_VERTICAL);

        btnPrev = new MediaIconButton(this, MediaIconButton.ICON_PREV, "#1B2536", "#2D3D56", "#E2E8F0");
        btnPrev.setOnClickListener(v -> onMediaPrev());
        LinearLayout.LayoutParams prevLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        prevLp.rightMargin = dp(8);
        transportRow.addView(btnPrev, prevLp);

        btnPlayPause = new MediaIconButton(this, MediaIconButton.ICON_PLAY, "#FFCC00", "#FFCC00", "#090C12");
        btnPlayPause.setOnClickListener(v -> onMediaPlayPause());
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.38f);
        playLp.rightMargin = dp(8);
        transportRow.addView(btnPlayPause, playLp);

        btnNext = new MediaIconButton(this, MediaIconButton.ICON_NEXT, "#1B2536", "#2D3D56", "#E2E8F0");
        btnNext.setOnClickListener(v -> onMediaNext());
        LinearLayout.LayoutParams nextLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f);
        transportRow.addView(btnNext, nextLp);

        btnLike = new MediaIconButton(this, MediaIconButton.ICON_HEART_OUTLINE, "#1B2536", "#334155", "#E2E8F0");
        btnLike.setOnClickListener(v -> onMediaLike());
        LinearLayout.LayoutParams likeLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.85f);
        likeLp.leftMargin = dp(8);
        transportRow.addView(btnLike, likeLp);

        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.18f);
        trLp.bottomMargin = dp(7);
        deck.addView(transportRow, trLp);

        // Row 2 (Full-width Volume Rocker): [    −    ]  [ 🔊 11 ]  [    +    ]
        LinearLayout volRow = new LinearLayout(this);
        volRow.setOrientation(LinearLayout.HORIZONTAL);
        volRow.setGravity(Gravity.CENTER_VERTICAL);

        btnVolDown = new MediaIconButton(this, MediaIconButton.ICON_MINUS, "#151F30", "#2A3B55", "#93C5FD");
        attachVolumeRepeat(btnVolDown, -1);
        LinearLayout.LayoutParams vdLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.18f);
        vdLp.rightMargin = dp(8);
        volRow.addView(btnVolDown, vdLp);

        tvMediaVol = new TextView(this);
        tvMediaVol.setText("🔊 --");
        tvMediaVol.setGravity(Gravity.CENTER);
        tvMediaVol.setTextColor(Color.parseColor("#E2E8F0"));
        tvMediaVol.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvMediaVol.getPaint().setFakeBoldText(true);
        tvMediaVol.setSingleLine(true);
        tvMediaVol.setBackground(makeCardDrawable("#111826", "#26344B", 13));
        tvMediaVol.setOnClickListener(v -> toggleMediaMute());
        LinearLayout.LayoutParams mvLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.82f);
        mvLp.rightMargin = dp(8);
        volRow.addView(tvMediaVol, mvLp);

        btnVolUp = new MediaIconButton(this, MediaIconButton.ICON_PLUS, "#151F30", "#2A3B55", "#93C5FD");
        attachVolumeRepeat(btnVolUp, +1);
        LinearLayout.LayoutParams vuLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.18f);
        volRow.addView(btnVolUp, vuLp);

        LinearLayout.LayoutParams vrLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.88f);
        deck.addView(volRow, vrLp);

        card.addView(deck, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        refreshMediaUi();
        return card;
    }

    private TextView makeMediaTab(String text, View.OnClickListener l) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.getPaint().setFakeBoldText(true);
        tv.setSingleLine(true);
        tv.setPadding(dp(4), dp(6), dp(4), dp(6));
        tv.setOnClickListener(l);
        return tv;
    }

    private void selectMediaTab(String tab) {
        selectedMediaTab = tab;
        prefs.edit().putString(KEY_MEDIA_TAB, tab).apply();
        if (TAB_BLUETOOTH.equals(tab)) queryKteBtState();
        refreshMediaUi();
    }

    private void openSelectedMediaApp() {
        if (TAB_BLUETOOTH.equals(selectedMediaTab)) launchPackageOrToast("com.kte.bluetooth", "Bluetooth");
        else if (TAB_SPOTIFY.equals(selectedMediaTab)) launchPackageOrToast(TAB_SPOTIFY, "Spotify");
        else launchPackageOrToast(TAB_YANDEX, "Яндекс Музыка");
    }

    private void onMediaPlayPause() {
        if (TAB_BLUETOOTH.equals(selectedMediaTab)) {
            // Direct SD-968 hardware AVRCP control via /dev/goc_serial (AT#VB unmute + AT#MA play/pause)
            new Thread(() -> {
                ObdBridgeManager.sendGocSerialCmd("AT#VB");
                ObdBridgeManager.sendGocSerialCmd("AT#MA");
            }, "BT-PlayPause").start();
            sendBroadcast(new Intent("com.kte.bluetooth_playPause"));
            btPlaying = !btPlaying;
            refreshMediaUi();
        } else {
            CarMediaListenerService.togglePlayPause(this, selectedMediaTab);
        }
    }

    private void onMediaNext() {
        if (TAB_BLUETOOTH.equals(selectedMediaTab)) {
            new Thread(() -> ObdBridgeManager.sendGocSerialCmd("AT#MD"), "BT-Next").start();
            sendBroadcast(new Intent("com.kte.bluetooth_next"));
        } else {
            CarMediaListenerService.skipNext(this, selectedMediaTab);
        }
    }

    private void attachVolumeRepeat(View btn, final int dir) {
        final Runnable repeater = new Runnable() {
            @Override
            public void run() {
                if (btn.isPressed()) {
                    adjustMediaVolume(dir);
                    handler.postDelayed(this, 135L);
                }
            }
        };
        btn.setOnTouchListener((v, ev) -> {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                v.setPressed(true);
                adjustMediaVolume(dir);
                handler.removeCallbacks(repeater);
                handler.postDelayed(repeater, 380L);
                return true;
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                v.setPressed(false);
                handler.removeCallbacks(repeater);
                return true;
            }
            return false;
        });
    }

    private void adjustMediaVolume(int dir) {
        if (audioManager == null) return;
        try {
            audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    dir > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER,
                    AudioManager.FLAG_SHOW_UI);
            updateVolumeBadge();
        } catch (Throwable ignored) {}
    }

    private void toggleMediaMute() {
        if (audioManager == null) return;
        try {
            int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (cur > 0) {
                savedVolumeBeforeMute = cur;
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI);
            } else {
                int target = savedVolumeBeforeMute > 0 ? savedVolumeBeforeMute : 7;
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI);
            }
            updateVolumeBadge();
        } catch (Throwable ignored) {}
    }

    private void onMediaLike() {
        if (TAB_BLUETOOTH.equals(selectedMediaTab)) return;
        int res = CarMediaListenerService.toggleLike(this, selectedMediaTab);
        String appName = TAB_SPOTIFY.equals(selectedMediaTab) ? "Spotify" : "Яндекс Музыка";
        if (res == 1) {
            Toast.makeText(this, "❤️ Добавлено в любимые (" + appName + ")", Toast.LENGTH_SHORT).show();
        } else if (res == 0) {
            Toast.makeText(this, "💔 Убрано из любимых (" + appName + ")", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "Запустите трек в " + appName + ", чтобы поставить ♥", Toast.LENGTH_SHORT).show();
        }
        refreshMediaUi();
    }

    private void onMediaPrev() {
        if (TAB_BLUETOOTH.equals(selectedMediaTab)) {
            new Thread(() -> ObdBridgeManager.sendGocSerialCmd("AT#ME"), "BT-Prev").start();
            sendBroadcast(new Intent("com.kte.bluetooth_previous"));
        } else {
            CarMediaListenerService.skipPrevious(this, selectedMediaTab);
        }
    }

    private void queryKteBtState() {
        try {
            sendBroadcast(new Intent("com.kte.bluetooth_getBtState"));
            sendBroadcast(new Intent("com.kte.bluetooth_getName"));
        } catch (Throwable ignored) {}
    }

    private void refreshMediaUi() {
        boolean isYandex = TAB_YANDEX.equals(selectedMediaTab);
        boolean isSpotify = TAB_SPOTIFY.equals(selectedMediaTab);
        boolean isBt = TAB_BLUETOOTH.equals(selectedMediaTab);

        styleTab(tabYandex, isYandex, "#3D310B", "#FFCC00", "#FDE047");
        styleTab(tabSpotify, isSpotify, "#133A24", "#1DB954", "#4ADE80");
        styleTab(tabBluetooth, isBt, "#103266", "#3B82F6", "#60A5FA");

        String accentBg = isYandex ? "#FFCC00" : (isSpotify ? "#1DB954" : "#3B82F6");
        String accentFg = isBt ? "#FFFFFF" : "#090C12";
        btnPlayPause.setColors(accentBg, accentBg, accentFg);

        if (isBt) {
            tvPermHint.setVisibility(View.GONE);
            if (btnPlaylist != null) btnPlaylist.setVisibility(View.GONE);
            if (btnLike != null) btnLike.setVisibility(View.GONE);
            setAppIconCover("com.kte.bluetooth");
            String title = !btTrackName.isEmpty() ? btTrackName : "Bluetooth Музыка";
            String sub = !btArtistName.isEmpty() ? btArtistName
                    : (!btDeviceName.isEmpty() ? ("Телефон: " + btDeviceName)
                    : (btConnected ? "Телефон подключён" : "Нажмите на иконку для подключения"));
            tvTrackTitle.setText(title);
            tvTrackArtist.setText(sub);
            btnPlayPause.setIconType(btPlaying ? MediaIconButton.ICON_PAUSE : MediaIconButton.ICON_PLAY);
            return;
        }

        if (btnPlaylist != null) {
            btnPlaylist.setVisibility(View.VISIBLE);
        }
        if (btnLike != null) {
            btnLike.setVisibility(View.VISIBLE);
        }

        CarMediaListenerService.TrackInfo info = CarMediaListenerService.getTrackInfo(this, selectedMediaTab);
        if (btnLike != null) {
            if (info.isLiked) {
                btnLike.setIconType(MediaIconButton.ICON_HEART_FILLED);
                btnLike.setColors("#4C1124", "#FB7185", "#FF3B6B");
            } else {
                btnLike.setIconType(MediaIconButton.ICON_HEART_OUTLINE);
                btnLike.setColors("#1B2536", "#334155", "#E2E8F0");
            }
        }
        boolean permGrantedInSettings = false;
        try {
            String enabled = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
            permGrantedInSettings = enabled != null && enabled.contains(getPackageName());
        } catch (Throwable ignored) {}
        if (!CarMediaListenerService.isConnected()) {
            CarMediaListenerService.ensurePermissionAndBind(this);
        }
        tvPermHint.setVisibility((CarMediaListenerService.isConnected() || permGrantedInSettings || info.hasSession) ? View.GONE : View.VISIBLE);

        if (btnPlaylist != null) {
            btnPlaylist.setText(info.queueSize > 1 ? ("☰ Плейлист (" + info.queueSize + ")") : "☰ Плейлист");
        }

        if (info.hasSession && info.title != null && !info.title.isEmpty()) {
            tvTrackTitle.setText(info.title);
            String baseArtist = (info.artist != null && !info.artist.isEmpty())
                    ? info.artist : (isSpotify ? "Spotify" : "Яндекс Музыка");
            if (info.nextTrackTitle != null && !info.nextTrackTitle.isEmpty()) {
                tvTrackArtist.setText(baseArtist + "  •  Далее: " + info.nextTrackTitle);
            } else if (info.fromSavedCache) {
                tvTrackArtist.setText(baseArtist + "  •  Нажмите ▶");
            } else {
                tvTrackArtist.setText(baseArtist);
            }
            btnPlayPause.setIconType(info.playing ? MediaIconButton.ICON_PAUSE : MediaIconButton.ICON_PLAY);
            if (info.artwork != null) {
                ivCover.setPadding(0, 0, 0, 0);
                ivCover.setImageBitmap(info.artwork);
            } else {
                setAppIconCover(selectedMediaTab);
            }
        } else {
            tvTrackTitle.setText(isSpotify ? "Spotify" : "Яндекс Музыка");
            tvTrackArtist.setText("Нажмите ▶ или на иконку");
            btnPlayPause.setIconType(MediaIconButton.ICON_PLAY);
            setAppIconCover(selectedMediaTab);
        }
    }

    private void showMediaPlaylistDialog() {
        final boolean isSpotify = TAB_SPOTIFY.equals(selectedMediaTab);
        final String appLabel = isSpotify ? "Spotify" : "Яндекс Музыка";
        final List<CarMediaListenerService.QueueEntry> queue =
                CarMediaListenerService.getPlaylist(this, selectedMediaTab);

        if (queue.isEmpty()) {
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("☰ Плейлист — " + appLabel)
                    .setMessage("Запустите воспроизведение в " + appLabel + ", чтобы увидеть очередь треков и переключать песни прямо отсюда.")
                    .setPositiveButton("Открыть " + appLabel, (d, w) -> openSelectedMediaApp())
                    .setNegativeButton("Закрыть", null)
                    .show();
            return;
        }

        String[] labels = new String[queue.size()];
        for (int i = 0; i < queue.size(); i++) {
            CarMediaListenerService.QueueEntry e = queue.get(i);
            String prefix = e.isCurrent ? "▶ " : ((i + 1) + ". ");
            String sub = (e.artist != null && !e.artist.isEmpty()) ? (" — " + e.artist) : "";
            labels[i] = prefix + e.title + sub;
        }

        CarMediaListenerService.TrackInfo ti = CarMediaListenerService.getTrackInfo(this, selectedMediaTab);
        String header = (ti.queueTitle != null && !ti.queueTitle.isEmpty())
                ? ("☰ " + appLabel + ": " + ti.queueTitle)
                : ("☰ Плейлист — " + appLabel + " (" + queue.size() + ")");

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(header)
                .setItems(labels, (d, which) -> {
                    if (which >= 0 && which < queue.size()) {
                        CarMediaListenerService.QueueEntry chosen = queue.get(which);
                        if (chosen.canSkipTo && CarMediaListenerService.skipToQueueItem(selectedMediaTab, chosen.queueId)) {
                            Toast.makeText(this, "▶ " + chosen.title, Toast.LENGTH_SHORT).show();
                        } else {
                            openSelectedMediaApp();
                        }
                    }
                })
                .setNeutralButton("Открыть " + appLabel, (d, w) -> openSelectedMediaApp())
                .setNegativeButton("Закрыть", null)
                .show();
    }

    private void styleTab(TextView tv, boolean active, String bg, String border, String fg) {
        if (active) {
            tv.setBackground(makeCardDrawable(bg, border, 10));
            tv.setTextColor(Color.parseColor(fg));
        } else {
            tv.setBackground(null);
            tv.setTextColor(Color.parseColor("#64748B"));
        }
    }

    private void setAppIconCover(String pkg) {
        try {
            ivCover.setPadding(dp(12), dp(12), dp(12), dp(12));
            ivCover.setImageDrawable(getPackageManager().getApplicationIcon(pkg));
        } catch (Throwable ignored) {
            ivCover.setImageResource(R.drawable.ic_launcher);
        }
    }

    private void updateVolumeBadge() {
        if (audioManager == null) return;
        try {
            int vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            if (vol > 0) savedVolumeBeforeMute = vol;
            String label = vol == 0 ? "🔇 0" : ("🔊 " + vol);
            if (tvVolume != null) tvVolume.setText(label);
            if (tvMediaVol != null) {
                tvMediaVol.setText(label);
                tvMediaVol.setTextColor(Color.parseColor(vol == 0 ? "#FB7185" : "#E2E8F0"));
            }
        } catch (Throwable ignored) {}
    }

    private void updateClockTempVol() {
        updateVolumeBadge();

        int tempC = readCpuTempC();
        if (tempC > 0) {
            lastCpuTempC = tempC;
            evaluateAdaptiveCpuCooling(tempC);
            tvTemp.setText("CPU " + tempC + "°C");
            if (tempC >= 75) {
                tvTemp.setTextColor(Color.parseColor("#FB7185"));
                tvTemp.setBackground(makeCardDrawable("#3B1219", "#E11D48", 10));
            } else if (tempC >= 65) {
                tvTemp.setTextColor(Color.parseColor("#FBBF24"));
                tvTemp.setBackground(makeCardDrawable("#36260B", "#D97706", 10));
            } else {
                tvTemp.setTextColor(Color.parseColor("#34D399"));
                tvTemp.setBackground(makeCardDrawable("#0F2420", "#1E4D40", 10));
            }
        }
    }

    private void updateTripUi() {
        String altStr = altitudeMeters > -1000 ? (altitudeMeters + " м") : "— м";
        tvGpsMeta.setText(String.format(Locale.US, "🛰 %d спутн.  •  высота %s  •  макс %d",
                satUsedCount, altStr, tripMaxSpeedKmh));
    }

    private int readCpuTempC() {
        try (BufferedReader br = new BufferedReader(new FileReader("/sys/class/thermal/thermal_zone1/temp"))) {
            String line = br.readLine();
            if (line != null) {
                int raw = Integer.parseInt(line.trim());
                return raw > 1000 ? raw / 1000 : raw;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private int readHandbrakeGpio() {
        try (BufferedReader br = new BufferedReader(new FileReader("/sys/devices/virtual/kte/kte_hand_brake/hand_brake_status"))) {
            String line = br.readLine();
            if (line != null) return Integer.parseInt(line.trim());
        } catch (Throwable ignored) {}
        return 0;
    }

    private void applyAutoNightMode(boolean headlightsOn) {
        if (nightDimActive == headlightsOn) return;
        nightDimActive = headlightsOn;
        if (mapView != null) mapView.setNightDimMode(headlightsOn);
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            // Softly dim window when headlights are ON (0.28), restore system brightness when OFF (-1f)
            lp.screenBrightness = headlightsOn ? 0.28f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            getWindow().setAttributes(lp);
        } catch (Throwable ignored) {}
    }

    private void updateCarSensors() {
        int lamp = 0, rev = 0, btStat = 0;
        int brake = readHandbrakeGpio();
        try {
            lamp = Settings.System.getInt(getContentResolver(), "Headlamp", 0);
            rev = Settings.System.getInt(getContentResolver(), "backcar_satus", 0);
            btStat = Settings.System.getInt(getContentResolver(), "kte_bt_status", 0);
        } catch (Throwable ignored) {}

        boolean headlights = (lamp != 0) || previewHeadlights;
        boolean handbrake = (brake != 0);
        boolean reverse = (rev != 0);
        lastHeadlampOn = headlights;
        lastHandbrakeOn = handbrake;
        if (btStat == 1) btConnected = true;

        carStatusView.updateState(headlights, handbrake, reverse, currentSpeedKmh);
        applyAutoNightMode(headlights);

        if (headlights) {
            pillHeadlamp.setText("🌙 Фары: ВКЛ");
            pillHeadlamp.setTextColor(Color.parseColor("#67E8F9"));
            pillHeadlamp.setBackground(makeCardDrawable("#0E3242", "#00D4FF", 12));
        } else {
            pillHeadlamp.setText("Фары: ВЫКЛ");
            pillHeadlamp.setTextColor(Color.parseColor("#94A3B8"));
            pillHeadlamp.setBackground(makeCardDrawable("#1A2232", "#2A364C", 12));
        }

        if (handbrake) {
            pillHandbrake.setText("(P) Ручник");
            pillHandbrake.setTextColor(Color.parseColor("#FDA4AF"));
            pillHandbrake.setBackground(makeCardDrawable("#3B1219", "#E11D48", 12));
        } else if (reverse) {
            pillHandbrake.setText("R Задний ход");
            pillHandbrake.setTextColor(Color.parseColor("#FDE047"));
            pillHandbrake.setBackground(makeCardDrawable("#3B2E0A", "#EAB308", 12));
        } else if (currentSpeedKmh == 0) {
            pillHandbrake.setText("P Паркинг");
            pillHandbrake.setTextColor(Color.parseColor("#93C5FD"));
            pillHandbrake.setBackground(makeCardDrawable("#132033", "#2B4A73", 12));
        } else {
            pillHandbrake.setText("D В движении");
            pillHandbrake.setTextColor(Color.parseColor("#6EE7B7"));
            pillHandbrake.setBackground(makeCardDrawable("#0F2922", "#10B981", 12));
        }

        if (btBadgeText != null) {
            btBadgeText.setText(btStat == 1 ? "Bluetooth ●" : "Bluetooth");
        }
    }

    private void openNavigatorTo(double destLat, double destLon) {
        markUserExternalAppLaunch();
        try {
            Uri uri = Uri.parse(String.format(Locale.US,
                    "yandexnavi://build_route_on_map?lat_to=%.5f&lon_to=%.5f", destLat, destLon));
            Intent i = new Intent(Intent.ACTION_VIEW, uri);
            i.setPackage("ru.yandex.yandexnavi");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            return;
        } catch (Throwable ignored) {}
        try {
            Uri gUri = Uri.parse(String.format(Locale.US, "google.navigation:q=%.5f,%.5f", destLat, destLon));
            Intent gi = new Intent(Intent.ACTION_VIEW, gUri);
            gi.setPackage("com.google.android.apps.maps");
            gi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(gi);
            return;
        } catch (Throwable ignored) {}
        if (!launchPackageSilent("ru.yandex.yandexnavi")) {
            launchPackageOrToast("com.google.android.apps.maps", "Навигатор");
        }
    }

    private void openPreferredNavigator() {
        markUserExternalAppLaunch();
        RouteManager.ActiveRoute r = routeManager != null ? routeManager.getActiveRoute() : null;
        if (r != null) {
            openNavigatorTo(r.destLat, r.destLon);
            return;
        }
        if (!launchPackageSilent("ru.yandex.yandexnavi")) {
            launchPackageOrToast("com.google.android.apps.maps", "Навигатор");
        }
    }

    private boolean launchPackageInternal(String pkg, boolean userInitiated) {
        if (userInitiated) {
            markUserExternalAppLaunch();
        }
        try {
            Intent i = getPackageManager().getLaunchIntentForPackage(pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean launchPackageSilent(String pkg) {
        return launchPackageInternal(pkg, true);
    }

    private void launchPackageOrToast(String pkg, String name) {
        if (!launchPackageInternal(pkg, true)) {
            Toast.makeText(this, name + " не установлен", Toast.LENGTH_SHORT).show();
        }
    }

    private void requestPermissionsIfNeeded() {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            startLocationUpdates();
        }
    }

    @SuppressLint("MissingPermission")
    private void startLocationUpdates() {
        if (isAccSleeping) return;
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
        if (locationManager == null) locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (locationManager == null) return;
        try {
            if (!locationUpdatesRegistered) {
                // Subscribe unconditionally (even if GPS is currently disabled in Settings) so fixes & onProviderEnabled
                // arrive immediately as soon as the user turns Location ON!
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this);
                locationUpdatesRegistered = true;
            }
            if (!gnssCallbackRegistered) {
                try {
                    if (gnssCallback == null) {
                        gnssCallback = new GnssStatus.Callback() {
                            @Override
                            public void onSatelliteStatusChanged(GnssStatus status) {
                                int used = 0;
                                int total = status.getSatelliteCount();
                                for (int i = 0; i < total; i++) {
                                    if (status.usedInFix(i)) used++;
                                }
                                satUsedCount = used > 0 ? used : total;
                                if (activityResumed) {
                                    handler.post(() -> updateTripUi());
                                }
                            }
                        };
                    }
                    locationManager.registerGnssStatusCallback(gnssCallback);
                    gnssCallbackRegistered = true;
                } catch (Throwable ignored) {}
            }

            if (mapView != null && !mapView.hasFix()) {
                Location loc = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (loc == null) loc = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                if (loc != null) {
                    long ageMs = loc.getElapsedRealtimeNanos() > 0L
                            ? (SystemClock.elapsedRealtimeNanos() - loc.getElapsedRealtimeNanos()) / 1_000_000L
                            : Long.MAX_VALUE;
                    if (LocationManager.GPS_PROVIDER.equals(loc.getProvider()) && ageMs >= 0L && ageMs <= 4000L) {
                        onLocationChanged(loc);
                    } else {
                        // Stale or coarse cached location: pan initial map viewport ONLY without faking a live GPS fix!
                        mapView.setInitialPreviewCenter(loc.getLatitude(), loc.getLongitude());
                    }
                }
            }
        } catch (Throwable ignored) {
            locationUpdatesRegistered = false;
        }
    }

    private void stopLocationUpdates() {
        if (locationManager != null) {
            if (locationUpdatesRegistered) {
                try { locationManager.removeUpdates(this); } catch (Throwable ignored) {}
            }
            if (gnssCallbackRegistered && gnssCallback != null) {
                try { locationManager.unregisterGnssStatusCallback(gnssCallback); } catch (Throwable ignored) {}
            }
        }
        locationUpdatesRegistered = false;
        gnssCallbackRegistered = false;
        lastGpsFixElapsedMs = 0L;
        lastFilteredGpsSpeedKmh = 0;
        gpsMoveStreak = 0;
    }

    /**
     * Unified GPS + OBD 010D speed fusion & 3.5s signal freshness watchdog:
     * - While GPS & ECU are both live: uses precise GPS speed with 010D==0 stationary lock.
     * - Inside tunnels / underpasses (GPS stale >3.5s, ECU live): seamlessly switches speedometer to live OBD 010D
     *   and marks GPS pill "◌ Тоннель • OBD", clearing any stale camera banner.
     * - When all speed sources drop (>3.5s): clears frozen speed to "—" and shows "◌ Поиск GPS…".
     */
    private void recomputeUnifiedSpeedAndWatchdog() {
        long now = SystemClock.elapsedRealtime();
        boolean gpsFresh = lastGpsFixElapsedMs > 0L && (now - lastGpsFixElapsedMs) <= 3500L;
        boolean obdFresh = obdEcuReady && lastObdSpeedElapsedMs > 0L && (now - lastObdSpeedElapsedMs) <= 3500L;

        int spd;
        boolean hasLiveSpeed = true;
        if (obdFresh) {
            hadAnySpeedSource = true;
            if (obdEcuSpeedKmh == 0) {
                spd = 0;
                gpsMoveStreak = 0;
                lastFilteredGpsSpeedKmh = 0;
            } else if (gpsFresh && lastFilteredGpsSpeedKmh >= 3
                    && Math.abs(lastFilteredGpsSpeedKmh - obdEcuSpeedKmh) <= 8) {
                spd = lastFilteredGpsSpeedKmh;
            } else {
                spd = obdEcuSpeedKmh;
            }
        } else if (gpsFresh) {
            hadAnySpeedSource = true;
            spd = lastFilteredGpsSpeedKmh;
        } else {
            spd = 0;
            gpsMoveStreak = 0;
            lastFilteredGpsSpeedKmh = 0;
            hasLiveSpeed = !hadAnySpeedSource;
        }

        boolean speedChanged = (spd != currentSpeedKmh);
        currentSpeedKmh = spd;
        if (spd > tripMaxSpeedKmh) tripMaxSpeedKmh = spd;

        if (tvSpeed != null) {
            String wanted = hasLiveSpeed ? String.valueOf(spd) : "—";
            if (!wanted.equals(tvSpeed.getText().toString())) {
                tvSpeed.setText(wanted);
            }
        }
        if (speedChanged && activityResumed) {
            updateCarSensors();
        }

        if (!gpsFresh) {
            if (tvGpsPill != null) {
                String lostTxt = obdFresh ? "◌ Тоннель • OBD" : "◌ Поиск GPS…";
                if (!lostTxt.equals(tvGpsPill.getText().toString())) {
                    tvGpsPill.setText(lostTxt);
                    tvGpsPill.setTextColor(Color.parseColor("#FBBF24"));
                }
            }
            if (tvCameraBanner != null && tvCameraBanner.getVisibility() == View.VISIBLE) {
                updateCameraBanner(null);
            }
        } else if (tvGpsPill != null && !"● GPS OK".equals(tvGpsPill.getText().toString())) {
            tvGpsPill.setText("● GPS OK");
            tvGpsPill.setTextColor(Color.parseColor("#4ADE80"));
        }
    }

    @Override
    public void onLocationChanged(Location location) {
        if (location == null || isAccSleeping) return;
        boolean isGps = LocationManager.GPS_PROVIDER.equals(location.getProvider());
        long ageMs = location.getElapsedRealtimeNanos() > 0L
                ? (SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos()) / 1_000_000L
                : 0L;
        if (!isGps || ageMs > 4500L) {
            if (mapView != null && !mapView.hasFix()) {
                mapView.setInitialPreviewCenter(location.getLatitude(), location.getLongitude());
            }
            return;
        }

        lastGpsFixElapsedMs = SystemClock.elapsedRealtime();
        hadAnySpeedSource = true;

        float rawExactGpsKmh = location.hasSpeed() ? (location.getSpeed() * 3.6f) : 0f;
        int rawGpsSpd = Math.round(rawExactGpsKmh);
        float acc = location.hasAccuracy() ? location.getAccuracy() : 99f;

        if (obdEcuReady && obdEcuSpeedKmh == 0) {
            gpsMoveStreak = 0;
            lastFilteredGpsSpeedKmh = 0;
        } else if (obdEcuReady) {
            gpsMoveStreak = 3;
            lastFilteredGpsSpeedKmh = (acc < 25f) ? rawGpsSpd : obdEcuSpeedKmh;
        } else {
            // Pre-ECU morning warmup / ignition OFF: strict 3-fix GPS stationary deadband so roof multipath never shows 5 km/h
            if (lastFilteredGpsSpeedKmh == 0) {
                if (rawGpsSpd >= 14 && acc < 16f) {
                    gpsMoveStreak = 3;
                    lastFilteredGpsSpeedKmh = rawGpsSpd;
                } else if (rawGpsSpd >= 8 && acc < 20f) {
                    gpsMoveStreak++;
                    lastFilteredGpsSpeedKmh = (gpsMoveStreak >= 3) ? rawGpsSpd : 0;
                } else {
                    gpsMoveStreak = 0;
                    lastFilteredGpsSpeedKmh = 0;
                }
            } else {
                if (rawGpsSpd < 5) {
                    gpsMoveStreak = 0;
                    lastFilteredGpsSpeedKmh = 0;
                } else {
                    lastFilteredGpsSpeedKmh = rawGpsSpd;
                }
            }
        }

        recomputeUnifiedSpeedAndWatchdog();
        int spd = currentSpeedKmh;

        if (location.hasAltitude()) {
            altitudeMeters = (int) Math.round(location.getAltitude());
        }

        // Accumulate trip distance accurately (ignore GPS jitter when parked) & feed ObdBridgeManager for exact odometer!
        float stepMeters = 0f;
        if (lastTripLocation != null && acc < 35f) {
            float d = lastTripLocation.distanceTo(location);
            if (spd >= 5 && d > 1.8f && d < 500f) {
                tripDistanceMeters += d;
                stepMeters = d;
            }
        }
        if (acc < 40f) {
            lastTripLocation = location;
        }
        if (obdManager != null) {
            obdManager.onGpsSample(rawExactGpsKmh, acc, stepMeters);
        }

        if (activityResumed) {
            updateTripUi();
            updateCarSensors();
        }

        if (mapView != null) {
            mapView.updateGps(location.getLatitude(), location.getLongitude(),
                    location.hasBearing(), location.getBearing(), spd);
        }
        if (routeManager != null) {
            routeManager.updateProgress(location.getLatitude(), location.getLongitude());
            updateRouteBanner();
        }
        if (speedCameraManager != null) {
            float brg = location.hasBearing() ? location.getBearing() : (mapView != null ? mapView.getCarBearing() : 0f);
            SpeedCameraManager.CameraAlert alert = speedCameraManager.evaluate(
                    location.getLatitude(), location.getLongitude(), brg, spd);
            updateCameraBanner(alert);
        }
        if (tripLogger != null) {
            tripLogger.recordSample(location.getLatitude(), location.getLongitude(), spd,
                    latestObdData, lastHeadlampOn, lastHandbrakeOn, lastCpuTempC);
        }
    }

    @Override public void onStatusChanged(String provider, int status, Bundle extras) {}

    @Override
    public void onProviderEnabled(String provider) {
        if (LocationManager.GPS_PROVIDER.equals(provider)) {
            locationUpdatesRegistered = false;
            startLocationUpdates();
            recomputeUnifiedSpeedAndWatchdog();
        }
    }

    @Override
    public void onProviderDisabled(String provider) {
        if (LocationManager.GPS_PROVIDER.equals(provider)) {
            lastGpsFixElapsedMs = 0L;
            recomputeUnifiedSpeedAndWatchdog();
        }
    }
    @Override public void onMediaUpdated() { refreshMediaUi(); }

    @Override
    protected void onResume() {
        super.onResume();
        isAccSleeping = false;
        activityResumed = true;
        cancelWakeAutoMinimize();
        CockpitForegroundService.startIfNeeded(this);
        if (obdManager != null) obdManager.onActivityResumed();
        CarMediaListenerService.setUiListener(this);
        CarMediaListenerService.ensurePermissionAndBind(this);

        IntentFilter btFilter = new IntentFilter();
        btFilter.addAction("com.kte.bluetooth_playName");
        btFilter.addAction("com.kte.bluetooth_playStatus");
        btFilter.addAction("com.kte.bluetooth_btState");
        btFilter.addAction("com.kte.bluetooth_getName");
        btFilter.addAction("com.kte.bluetooth_connectAddress");
        btFilter.addAction("android.bluetooth.a2dp.profile.action.PLAYING_STATE_CHANGED");
        btFilter.addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED");
        btFilter.addAction("com.spotify.music.metadatachanged");
        btFilter.addAction("com.spotify.music.playbackstatechanged");
        btFilter.addAction("com.android.music.metachanged");
        btFilter.addAction("com.android.music.playstatechanged");
        btFilter.addAction("ru.yandex.music.metachanged");
        registerReceiver(btMusicReceiver, btFilter);

        registerReceiver(volumeReceiver, new IntentFilter("android.media.VOLUME_CHANGED_ACTION"));
        queryKteBtState();

        refreshMediaUi();
        updateClockTempVol();
        updateTripUi();
        updateCarSensors();
        recomputeUnifiedSpeedAndWatchdog();
        handler.removeCallbacks(periodicUpdater);
        handler.postDelayed(periodicUpdater, 5000);
        startBackgroundWatchdog();
        try {
            getContentResolver().registerContentObserver(Settings.System.getUriFor("Headlamp"), false, sysSettingsObserver);
            getContentResolver().registerContentObserver(Settings.System.getUriFor("backcar_satus"), false, sysSettingsObserver);
        } catch (Throwable ignored) {}
        startLocationUpdates();
        if (mapView != null) mapView.setPaused(false);
    }

    @Override
    protected void onPause() {
        super.onPause();
        activityResumed = false;
        if (obdManager != null) obdManager.persistStatsNow();
        if (tripLogger != null) tripLogger.flush();
        CarMediaListenerService.setUiListener(null);
        try { unregisterReceiver(btMusicReceiver); } catch (Throwable ignored) {}
        try { unregisterReceiver(volumeReceiver); } catch (Throwable ignored) {}
        handler.removeCallbacks(periodicUpdater);
        try { getContentResolver().unregisterContentObserver(sysSettingsObserver); } catch (Throwable ignored) {}
        // NOTE (v3.3): Keep LocationManager & backgroundWatchdogUpdater active while ACC is ON so SpeedCam
        // Russian voice alerts ("Алиса"), GPS+OBD odometer fusion, CSV coordinates, and 65°C adaptive CPU
        // thermal protection continue working smoothly underneath Yandex Navigator / YouTube!
        if (mapView != null) mapView.setPaused(true);
    }

    private void showFuelSettingsDialog() {
        if (obdManager == null) return;
        int logCount = tripLogger != null ? tripLogger.getLogFileCount() : 0;
        boolean autoDvr = prefs == null || prefs.getBoolean(KEY_AUTO_DVR, true);
        boolean carOnRight = prefs == null || prefs.getBoolean(KEY_RHD_SWAP, true);
        boolean coolCpu = prefs == null || prefs.getBoolean(KEY_COOL_CPU, true);
        boolean wifiAdb = prefs != null && prefs.getBoolean(KEY_WIFI_ADB, false);
        String homeSsid = prefs != null ? prefs.getString(KEY_HOME_WIFI_SSID, "").trim() : "";
        String homeIp = prefs != null ? prefs.getString(KEY_HOME_WIFI_IP, "").trim() : "";
        String savedMac = prefs != null ? prefs.getString(KEY_OBD_MAC, "").trim() : "";
        String liveMac = obdManager.getObdMac();
        String macLabel = !savedMac.isEmpty() ? savedMac : (!liveMac.isEmpty() ? ("Авто (" + liveMac + ")") : "Авто (из Bluetooth)");
        String wifiLabel = (!homeSsid.isEmpty() && !homeIp.isEmpty()) ? (homeSsid + " → " + homeIp) : "DHCP (авто)";
        final int trimPct = obdManager.getFuelTrimPct();
        final String[] items = {
                "↔ Руль: " + (carOnRight ? "ПРАВЫЙ (Машина справа, Карта слева)" : "ЛЕВЫЙ (Машина слева, Карта справа)"),
                "❄️ Умное охлаждение CPU (авто от 65°C): " + (coolCpu ? "ВКЛ" : "ВЫКЛ"),
                "📤 Экспорт логов поездки (CSV, файлов: " + logCount + ")",
                "🔌 Переподключить OBD (ELM327)",
                "🎥 Автозапуск «Стражей» + свернуть: " + (autoDvr ? "ВКЛ" : "ВЫКЛ"),
                "🔄 Сбросить статистику расхода (км и литры)",
                "🎯 Поправка расхода: " + formatTrim(trimPct) + " (кривая VE K20A)",
                "⛽ Калибровка по заправке «до полного»",
                "🔧 Открыть Car Scanner (127.0.0.1:35000)",
                "🔑 Wi-Fi ADB (порт 5555): " + (wifiAdb ? "ВКЛ" : "ВЫКЛ"),
                "📶 Домашний Wi-Fi IP: " + wifiLabel,
                "🔵 OBD адаптер MAC: " + macLabel,
                "Объём двигателя: 1.5 л",
                "Объём двигателя: 1.6 л",
                "Объём двигателя: 1.8 л",
                "Объём двигателя: 2.0 л (Honda K20A)",
                "Объём двигателя: 2.4 л",
                "Объём двигателя: 2.5 л",
                "Объём двигателя: 3.0 л",
                "Объём двигателя: 3.5 л"
        };
        final float[] vols = {1.5f, 1.6f, 1.8f, 2.0f, 2.4f, 2.5f, 3.0f, 3.5f};
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(String.format(Locale.US, "OBD и Настройки (объём %.1f л, поправка %s)",
                        obdManager.getEngineVolL(), formatTrim(trimPct)))
                .setItems(items, (dialog, which) -> {
                    if (which == 0) {
                        boolean nextSide = !carOnRight;
                        prefs.edit().putBoolean(KEY_RHD_SWAP, nextSide).apply();
                        applyTopRowOrder();
                        Toast.makeText(this, nextSide
                                ? "Машина справа (у правого руля), Карта слева"
                                : "Машина слева, Карта справа", Toast.LENGTH_SHORT).show();
                    } else if (which == 1) {
                        boolean nextCool = !coolCpu;
                        prefs.edit().putBoolean(KEY_COOL_CPU, nextCool).apply();
                        a72ParkedByThermal = null;
                        evaluateAdaptiveCpuCooling(readCpuTempC());
                        Toast.makeText(this, nextCool
                                ? "❄️ Умное охлаждение ВКЛ: 10 ядер до 65°C, авто-отключение A72 выше 65°C"
                                : "Все 10 ядер включены постоянно", Toast.LENGTH_LONG).show();
                    } else if (which == 2) {
                        if (tripLogger != null) {
                            String res = tripLogger.exportAndShareLatest(this);
                            Toast.makeText(this, res, Toast.LENGTH_LONG).show();
                        }
                    } else if (which == 3) {
                        obdManager.forceReconnect();
                        Toast.makeText(this, "Переподключение к ELM327…", Toast.LENGTH_SHORT).show();
                    } else if (which == 4) {
                        boolean next = !autoDvr;
                        prefs.edit().putBoolean(KEY_AUTO_DVR, next).apply();
                        Toast.makeText(this, next ? "Автозапуск «Стражей» ВКЛ" : "Автозапуск «Стражей» ВЫКЛ", Toast.LENGTH_SHORT).show();
                    } else if (which == 5) {
                        obdManager.resetStatistics();
                        Toast.makeText(this, "Статистика расхода и пробега сброшена", Toast.LENGTH_SHORT).show();
                    } else if (which == 6) {
                        showFuelTrimDialog();
                    } else if (which == 7) {
                        showPumpCalibrationDialog();
                    } else if (which == 8) {
                        launchPackageOrToast("com.ovz.carscanner", "Car Scanner");
                    } else if (which == 9) {
                        boolean nextAdb = !wifiAdb;
                        prefs.edit().putBoolean(KEY_WIFI_ADB, nextAdb).apply();
                        applyWifiAdbSettingAsync(nextAdb);
                        Toast.makeText(this, nextAdb
                                ? "🔑 Wi-Fi ADB (порт 5555) ВКЛ"
                                : "🔒 Wi-Fi ADB отключён", Toast.LENGTH_SHORT).show();
                    } else if (which == 10) {
                        showHomeWifiStaticIpDialog();
                    } else if (which == 11) {
                        showObdMacConfigDialog();
                    } else {
                        int vIdx = which - 12;
                        if (vIdx >= 0 && vIdx < vols.length) {
                            obdManager.setEngineVolL(vols[vIdx]);
                            Toast.makeText(this, String.format(Locale.US, "Установлен объём %.1f л", vols[vIdx]), Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("Закрыть", null)
                .show();
    }

    private void showHomeWifiStaticIpDialog() {
        if (prefs == null) return;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(18), dp(12), dp(18), dp(6));

        final EditText etSsid = new EditText(this);
        etSsid.setHint("Имя домашнего Wi-Fi (SSID)");
        etSsid.setSingleLine(true);
        etSsid.setTextColor(Color.WHITE);
        etSsid.setHintTextColor(Color.parseColor("#94A3B8"));
        etSsid.setText(prefs.getString(KEY_HOME_WIFI_SSID, ""));
        box.addView(etSsid);

        final EditText etIp = new EditText(this);
        etIp.setHint("Статический IPv4 (например 192.168.1.50)");
        etIp.setSingleLine(true);
        etIp.setTextColor(Color.WHITE);
        etIp.setHintTextColor(Color.parseColor("#94A3B8"));
        etIp.setText(prefs.getString(KEY_HOME_WIFI_IP, ""));
        box.addView(etIp);

        final EditText etGw = new EditText(this);
        etGw.setHint("Шлюз роутера (пусто = .1 автоматически)");
        etGw.setSingleLine(true);
        etGw.setTextColor(Color.WHITE);
        etGw.setHintTextColor(Color.parseColor("#94A3B8"));
        etGw.setText(prefs.getString(KEY_HOME_WIFI_GW, ""));
        box.addView(etGw);

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("📶 Статический IP домашнего Wi-Fi")
                .setMessage("Привязывает постоянный IP только к указанной домашней сети (раздача с телефона остаётся на DHCP).")
                .setView(box)
                .setPositiveButton("Сохранить", (d, w) -> {
                    String ssid = etSsid.getText().toString().trim();
                    String ip = etIp.getText().toString().trim();
                    String gw = etGw.getText().toString().trim();
                    prefs.edit()
                            .putString(KEY_HOME_WIFI_SSID, ssid)
                            .putString(KEY_HOME_WIFI_IP, ip)
                            .putString(KEY_HOME_WIFI_GW, gw)
                            .apply();
                    if (!ssid.isEmpty() && !ip.isEmpty()) {
                        new Thread(this::ensureHomeWifiStaticIp, "KC97-WifiCfg").start();
                        Toast.makeText(this, "Сохранено: " + ssid + " → " + ip, Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(this, "Автопривязка статического IP отключена", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("Очистить", (d, w) -> {
                    prefs.edit()
                            .remove(KEY_HOME_WIFI_SSID)
                            .remove(KEY_HOME_WIFI_IP)
                            .remove(KEY_HOME_WIFI_GW)
                            .apply();
                    Toast.makeText(this, "Настройки статического IP очищены", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void showObdMacConfigDialog() {
        if (prefs == null || obdManager == null) return;
        final EditText input = new EditText(this);
        input.setHint("12 HEX-символов (пусто = авто из Bluetooth)");
        input.setSingleLine(true);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(Color.parseColor("#94A3B8"));
        input.setPadding(dp(16), dp(12), dp(16), dp(12));
        input.setText(prefs.getString(KEY_OBD_MAC, ""));

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("🔵 MAC-адрес адаптера OBD-II")
                .setMessage("Оставьте пустым для автоматического поиска сопряжённого адаптера OBDII/ELM327 в /data/goc/bt_conf.ini, либо укажите MAC вручную.")
                .setView(input)
                .setPositiveButton("Сохранить", (d, w) -> {
                    String raw = input.getText().toString().trim();
                    String clean = ObdBridgeManager.sanitizeMac(raw);
                    if (!raw.isEmpty() && clean.isEmpty()) {
                        Toast.makeText(this, "Введите 12 HEX-символов (например AABBCCDDEEFF)", Toast.LENGTH_LONG).show();
                        return;
                    }
                    prefs.edit().putString(KEY_OBD_MAC, clean).apply();
                    obdManager.setCustomObdMac(clean);
                    Toast.makeText(this, clean.isEmpty()
                            ? "Включён автопоиск OBD-II из Bluetooth"
                            : ("Установлен MAC: " + clean), Toast.LENGTH_SHORT).show();
                })
                .setNeutralButton("Автопоиск", (d, w) -> {
                    prefs.edit().remove(KEY_OBD_MAC).apply();
                    obdManager.setCustomObdMac("");
                    Toast.makeText(this, "Включён автопоиск OBD-II из Bluetooth", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private static String formatTrim(int pct) {
        return pct == 0 ? "0%" : String.format(Locale.US, "%+d%%", pct);
    }

    /** Manual ±% fine-tuning of the Speed-Density fuel computer on top of the K20A VE(MAP) curve. */
    private void showFuelTrimDialog() {
        if (obdManager == null) return;
        final int[] steps = {-25, -20, -15, -12, -10, -8, -6, -4, -2, 0, 2, 4, 6, 8, 10, 12, 15, 20, 25};
        final int cur = obdManager.getFuelTrimPct();
        final String[] labels = new String[steps.length];
        int checked = -1;
        for (int i = 0; i < steps.length; i++) {
            String hint = steps[i] == 0 ? "  (базовая кривая VE K20A RN3)"
                    : (steps[i] < 0 ? "  (показывает меньше)" : "  (показывает больше)");
            labels[i] = formatTrim(steps[i]) + hint;
            if (steps[i] == cur) checked = i;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("🎯 Поправка расхода (сейчас " + formatTrim(cur) + ")")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    obdManager.setFuelTrimPct(steps[which]);
                    Toast.makeText(this, "Поправка расхода: " + formatTrim(steps[which])
                            + " (действует на новые литры)", Toast.LENGTH_SHORT).show();
                    d.dismiss();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    /**
     * Fill-to-full calibration: reset stats on a full tank, drive 150+ km, fill to full again
     * and enter pump liters -> trim = trim * actual / computed (most accurate method without MAF).
     */
    private void showPumpCalibrationDialog() {
        if (obdManager == null) return;
        final double computed = obdManager.getCalibLiters();
        final double km = obdManager.getCalibKm();
        final EditText input = new EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER | android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setHint("Залито на АЗС, л (например 32.4)");
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(Color.parseColor("#94A3B8"));
        input.setPadding(dp(16), dp(12), dp(16), dp(12));
        String msg = String.format(Locale.US,
                "1) Заправьтесь ДО ПОЛНОГО (до первого щелчка пистолета).\n"
                        + "2) Проездите 150+ км, заправьтесь снова ДО ПОЛНОГО на той же АЗС.\n"
                        + "3) Введите литры с чека (окно калибровки сбрасывается под следующий бак автоматически, общий пробег сохраняется).\n\n"
                        + "Текущее окно калибровки: %.1f км, лаунчер насчитал %.2f л.\nТекущая поправка: %s",
                km, computed, formatTrim(obdManager.getFuelTrimPct()));
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("⛽ Калибровка по заправке")
                .setMessage(msg)
                .setView(input)
                .setPositiveButton("Применить", (d, w) -> {
                    double actual;
                    try {
                        actual = Double.parseDouble(input.getText().toString().trim().replace(',', '.'));
                    } catch (Throwable e) {
                        Toast.makeText(this, "Введите число литров", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    int res = obdManager.calibrateFromPump(actual);
                    if (res == Integer.MIN_VALUE) {
                        Toast.makeText(this, "Мало данных: нужно минимум 3 л насчитанных и залитых",
                                Toast.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(this, String.format(Locale.US,
                                "Готово: насчитано %.2f л, факт %.2f л → поправка %s (окно сброшено на новый бак)",
                                computed, actual, formatTrim(res)), Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void updateCoolantBadge(int tempC, boolean valid) {
        if (tvCoolantBadge == null) return;
        if (!valid || tempC <= -100) {
            tvCoolantBadge.setText("ОЖ —°C");
            tvCoolantBadge.setTextColor(Color.parseColor("#94A3B8"));
            tvCoolantBadge.setBackground(makeCardDrawable("#151D2B", "#26344B", 9));
            return;
        }
        tvCoolantBadge.setText("ОЖ " + tempC + "°C");
        if (tempC >= 107) {
            // Critical overheating (>= 107°C) -> RED
            tvCoolantBadge.setTextColor(Color.parseColor("#FCA5A5"));
            tvCoolantBadge.setBackground(makeCardDrawable("#4C0D19", "#EF4444", 9));
        } else if (tempC >= 99) {
            // High but not critical (99..106°C) -> YELLOW
            tvCoolantBadge.setTextColor(Color.parseColor("#FDE047"));
            tvCoolantBadge.setBackground(makeCardDrawable("#3B2A0A", "#EAB308", 9));
        } else if (tempC >= 50) {
            // Warmed up, good to drive (50..98°C) -> GREEN
            tvCoolantBadge.setTextColor(Color.parseColor("#4ADE80"));
            tvCoolantBadge.setBackground(makeCardDrawable("#0F2920", "#22C55E", 9));
        } else {
            // Cold engine (< 50°C), wait / drive gently -> BLUE
            tvCoolantBadge.setTextColor(Color.parseColor("#38BDF8"));
            tvCoolantBadge.setBackground(makeCardDrawable("#0D2842", "#0284C7", 9));
        }
    }

    private void onObdUpdated(ObdBridgeManager.ObdData d) {
        if (tvVoltage == null || tvObdBadge == null || tvCoolantBadge == null
                || tvFuelInstant == null || tvFuelAvg == null || tvFuelDist == null) return;

        latestObdData = d;
        obdEcuReady = d.connected && d.ecuReady && !d.bridgeBusy;
        obdRpm = d.rpm;
        obdEcuSpeedKmh = d.ecuSpeedKmh;
        lastObdSpeedElapsedMs = (obdEcuReady && d.lastSpeedMs > 0L) ? d.lastSpeedMs : 0L;
        recomputeUnifiedSpeedAndWatchdog();

        if (tripLogger != null) {
            double logLat = (mapView != null && mapView.hasFix()) ? mapView.getCarLat() : 0.0;
            double logLon = (mapView != null && mapView.hasFix()) ? mapView.getCarLon() : 0.0;
            tripLogger.recordSample(logLat, logLon, currentSpeedKmh,
                    d, lastHeadlampOn, lastHandbrakeOn, lastCpuTempC);
        }

        // Always display persistent saved average consumption & distance; mark GPS-only unverified fuel estimate with "≈"!
        boolean hasUnverifiedGpsFuel = d.usingGpsFuelFallback
                || (d.gpsEstimatedLiters > 0.05 && (d.totalLiters <= 0.0 || (d.gpsEstimatedLiters / d.totalLiters) >= 0.02));
        String approx = hasUnverifiedGpsFuel ? "≈" : "";
        String avgStr = d.avgL100 > 0.05 ? (approx + String.format(Locale.US, "%.1f", d.avgL100)) : "—";
        tvFuelAvg.setText("Ср: " + avgStr + " л/100");
        tvFuelDist.setText(String.format(Locale.US, "%.1f км (%s%.1f л)", d.totalKm, approx, d.totalLiters));

        if (d.bridgeBusy) {
            tvObdBadge.setText("● OBD");
            tvObdBadge.setTextColor(Color.parseColor("#38BDF8"));
            tvObdBadge.setBackground(makeCardDrawable("#0E3242", "#00D4FF", 10));
            tvVoltage.setText("⚡ CarScan");
            tvVoltage.setTextColor(Color.parseColor("#38BDF8"));
            tvVoltage.setBackground(makeCardDrawable("#0E3242", "#00D4FF", 10));
            updateCoolantBadge(-999, false);
            tvFuelInstant.setText("Car Scanner");
            tvFuelInstant.setTextColor(Color.parseColor("#38BDF8"));
            return;
        }

        // Update colored OBD indicator next to CPU: Green = ECU connected, Yellow = Connecting, Red = No contact
        if (d.connected && d.ecuReady) {
            tvObdBadge.setText("● OBD");
            tvObdBadge.setTextColor(Color.parseColor("#4ADE80"));
            tvObdBadge.setBackground(makeCardDrawable("#0F2920", "#22C55E", 10));
        } else if (d.connecting || d.connected) {
            tvObdBadge.setText("● OBD");
            tvObdBadge.setTextColor(Color.parseColor("#FBBF24"));
            tvObdBadge.setBackground(makeCardDrawable("#36260B", "#EAB308", 10));
        } else {
            tvObdBadge.setText("● OBD");
            tvObdBadge.setTextColor(Color.parseColor("#FB7185"));
            tvObdBadge.setBackground(makeCardDrawable("#3B1219", "#E11D48", 10));
        }

        if (d.connected && d.voltage > 5.0f) {
            tvVoltage.setText(String.format(Locale.US, "⚡ %.1fV", d.voltage));
            if (d.voltage < 11.8f) {
                tvVoltage.setTextColor(Color.parseColor("#FB7185"));
                tvVoltage.setBackground(makeCardDrawable("#3B1219", "#E11D48", 10));
            } else if (d.voltage > 14.8f) {
                tvVoltage.setTextColor(Color.parseColor("#FBBF24"));
                tvVoltage.setBackground(makeCardDrawable("#36260B", "#D97706", 10));
            } else {
                tvVoltage.setTextColor(Color.parseColor("#38BDF8"));
                tvVoltage.setBackground(makeCardDrawable("#0F1D2E", "#00D4FF", 10));
            }

            if (d.ecuReady) {
                updateCoolantBadge(d.coolantTempC, true);
                String instStr;
                if (d.rpm < 150) {
                    instStr = "0.0 л/ч";
                } else if (d.ecuSpeedKmh >= 5) {
                    instStr = String.format(Locale.US, "%.1f л/100", d.instantL100);
                } else {
                    instStr = String.format(Locale.US, "%.1f л/ч", d.instantLph);
                }
                tvFuelInstant.setText("Тек: " + instStr);
                tvFuelInstant.setTextColor(Color.parseColor("#F8FAFC"));
            } else {
                updateCoolantBadge(-999, false);
                if (d.usingGpsFuelFallback && currentSpeedKmh >= 6) {
                    tvFuelInstant.setText(String.format(Locale.US, "Тек: ≈%.1f л/100", d.gpsFallbackRateL100));
                } else {
                    tvFuelInstant.setText("Тек: —");
                }
                tvFuelInstant.setTextColor(Color.parseColor("#94A3B8"));
            }
        } else {
            tvVoltage.setText("⚡ —");
            tvVoltage.setTextColor(Color.parseColor("#64748B"));
            tvVoltage.setBackground(makeCardDrawable("#151D2B", "#26344B", 10));
            updateCoolantBadge(-999, false);
            if (d.usingGpsFuelFallback && currentSpeedKmh >= 6) {
                tvFuelInstant.setText(String.format(Locale.US, "Тек: ≈%.1f л/100", d.gpsFallbackRateL100));
                tvFuelInstant.setTextColor(Color.parseColor("#94A3B8"));
            } else {
                tvFuelInstant.setText("Тек: —");
                tvFuelInstant.setTextColor(Color.parseColor("#64748B"));
            }
        }
    }

    // ==================== v2.0: Point B Routing, Safe City Cameras & Offline Map Sync ====================

    private boolean hasValidGpsFix() {
        return mapView != null && mapView.hasFix();
    }

    private boolean requireGpsFixOrToast() {
        if (hasValidGpsFix()) return true;
        Toast.makeText(this, "Дождитесь сигнала спутников GPS…", Toast.LENGTH_SHORT).show();
        return false;
    }

    private void showRoutePickerDialog() {
        if (routeManager == null || mapView == null) return;
        RouteManager.Place home = routeManager.getFavorite("home", "🏠 Дом");
        RouteManager.Place work = routeManager.getFavorite("work", "💼 Работа");

        java.util.ArrayList<String> labels = new java.util.ArrayList<>();
        labels.add("🔎 Поиск адреса (Чуй / Бишкек / Иссык-Куль)");
        labels.add(home != null ? "🏠 Поехать Домой" : "🏠 Сохранить текущее место как «Дом»");
        labels.add(work != null ? "💼 Поехать на Работу" : "💼 Сохранить текущее место как «Работа»");
        if (routeManager.getActiveRoute() != null) {
            labels.add("❌ Сбросить текущий маршрут");
        }
        for (RouteManager.Place p : RouteManager.BUILTIN_PLACES) {
            labels.add("📍 " + p.name + " (офлайн)");
        }
        labels.add("📌 Совет: удерживайте палец на карте для точки Б");

        final boolean hasActive = routeManager.getActiveRoute() != null;
        final int builtinOffset = hasActive ? 4 : 3;

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("🏁 Выбрать точку Б (Маршрут)")
                .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                    if (which == 0) {
                        showAddressSearchDialog();
                    } else if (which == 1) {
                        if (home != null) {
                            startRouteTo(home.lat, home.lon, "Дом");
                        } else if (requireGpsFixOrToast()) {
                            routeManager.saveFavorite("home", mapView.getCarLat(), mapView.getCarLon());
                            Toast.makeText(this, "Текущая точка сохранена как «Дом»", Toast.LENGTH_SHORT).show();
                        }
                    } else if (which == 2) {
                        if (work != null) {
                            startRouteTo(work.lat, work.lon, "Работа");
                        } else if (requireGpsFixOrToast()) {
                            routeManager.saveFavorite("work", mapView.getCarLat(), mapView.getCarLon());
                            Toast.makeText(this, "Текущая точка сохранена как «Работа»", Toast.LENGTH_SHORT).show();
                        }
                    } else if (hasActive && which == 3) {
                        routeManager.clearRoute();
                        mapView.setRoutePoints(null);
                        updateRouteBanner();
                        Toast.makeText(this, "Маршрут сброшен", Toast.LENGTH_SHORT).show();
                    } else {
                        int idx = which - builtinOffset;
                        if (idx >= 0 && idx < RouteManager.BUILTIN_PLACES.length) {
                            RouteManager.Place p = RouteManager.BUILTIN_PLACES[idx];
                            startRouteTo(p.lat, p.lon, p.name);
                        }
                    }
                })
                .setNeutralButton("Обновить Дом/Работу", (d, w) -> showSaveFavoritesDialog())
                .setNegativeButton("Закрыть", null)
                .show();
    }

    private void showSaveFavoritesDialog() {
        if (routeManager == null || mapView == null) return;
        if (!requireGpsFixOrToast()) return;
        String[] opts = {"🏠 Сохранить текущую позицию как «Дом»", "💼 Сохранить текущую позицию как «Работа»"};
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Сохранить избранное")
                .setItems(opts, (d, w) -> {
                    if (!requireGpsFixOrToast()) return;
                    routeManager.saveFavorite(w == 0 ? "home" : "work", mapView.getCarLat(), mapView.getCarLon());
                    Toast.makeText(this, w == 0 ? "Точка «Дом» обновлена" : "Точка «Работа» обновлена", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void showAddressSearchDialog() {
        final EditText input = new EditText(this);
        input.setHint("Например: ЦУМ Бишкек, Ошский рынок, Тамчы…");
        input.setSingleLine(true);
        input.setTextColor(Color.WHITE);
        input.setHintTextColor(Color.parseColor("#94A3B8"));
        input.setPadding(dp(16), dp(12), dp(16), dp(12));

        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("🔎 Поиск точки Б")
                .setView(input)
                .setPositiveButton("Найти", (d, w) -> {
                    String q = input.getText().toString().trim();
                    if (q.isEmpty()) return;
                    Toast.makeText(this, "Поиск «" + q + "»…", Toast.LENGTH_SHORT).show();
                    routeManager.searchAddressAsync(q, (results, err) -> {
                        if (results == null || results.isEmpty()) {
                            Toast.makeText(this, err != null ? err : "Адрес не найден", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        String[] names = new String[results.size()];
                        for (int i = 0; i < results.size(); i++) names[i] = results.get(i).name;
                        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                                .setTitle("Выберите адрес")
                                .setItems(names, (d2, which) -> {
                                    RouteManager.Place p = results.get(which);
                                    startRouteTo(p.lat, p.lon, p.name);
                                })
                                .setNegativeButton("Отмена", null)
                                .show();
                    });
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void showLongPressPointBDialog(double lat, double lon) {
        String coords = String.format(Locale.US, "%.4f, %.4f", lat, lon);
        String[] actions = {
                "🏁 Проложить маршрут сюда (на мини-карте)",
                "🧭 Поехать сюда в Яндекс Навигаторе",
                "📷 Добавить камеру 60 км/ч в эту точку"
        };
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Точка на карте (" + coords + ")")
                .setItems(actions, (d, which) -> {
                    if (which == 0) {
                        startRouteTo(lat, lon, "Точка Б");
                    } else if (which == 1) {
                        if (hasValidGpsFix()) {
                            startRouteTo(lat, lon, "Точка Б");
                        }
                        openNavigatorTo(lat, lon);
                    } else {
                        if (speedCameraManager.addUserCamera(lat, lon, 60, 0, 0)) {
                            refreshCamerasOnMap();
                            Toast.makeText(this, "Камера 60 км/ч добавлена!", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void startRouteTo(double toLat, double toLon, String destName) {
        if (routeManager == null || mapView == null) return;
        if (!requireGpsFixOrToast()) return;
        Toast.makeText(this, "Строим маршрут → " + destName + "…", Toast.LENGTH_SHORT).show();
        routeManager.buildRouteAsync(mapView.getCarLat(), mapView.getCarLon(), toLat, toLon, destName, (route, msg) -> {
            if (route != null) {
                mapView.setRoutePoints(route.points);
                updateRouteBanner();
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void updateRouteBanner() {
        if (tvRouteBanner == null || routeManager == null) return;
        RouteManager.ActiveRoute r = routeManager.getActiveRoute();
        if (r == null) {
            tvRouteBanner.setVisibility(View.GONE);
            if (mapView != null) mapView.setRoutePoints(null);
        } else {
            String tag = r.offlineFallback ? " (офлайн)" : "";
            tvRouteBanner.setText(String.format(Locale.US, "🏁 %s • %.1f км • ~%d мин%s  ✕",
                    r.destName, r.totalKm, r.etaMinutes, tag));
            tvRouteBanner.setVisibility(View.VISIBLE);
        }
    }

    private void showActiveRouteActionsDialog() {
        RouteManager.ActiveRoute r = routeManager != null ? routeManager.getActiveRoute() : null;
        if (r == null) return;
        String[] opts = {"🧭 Передать маршрут в Яндекс Навигатор", "❌ Завершить / сбросить маршрут"};
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Маршрут: " + r.destName)
                .setItems(opts, (d, w) -> {
                    if (w == 0) {
                        openPreferredNavigator();
                    } else {
                        routeManager.clearRoute();
                        mapView.setRoutePoints(null);
                        updateRouteBanner();
                    }
                })
                .setNegativeButton("Закрыть", null)
                .show();
    }

    private void showCamerasAndMapsDialog() {
        if (speedCameraManager == null || offlineMapUpdater == null) return;
        int margin = speedCameraManager.getOverspeedMargin();
        String audioStr = speedCameraManager.isAudioEnabled()
                ? (speedCameraManager.isVoiceEnabled() ? "Голос + сигнал ВКЛ" : "Только сигнал ВКЛ")
                : "Звук ВЫКЛ";
        String[] items = {
                "🗣 Голос камер: " + speedCameraManager.getVoicePackLabel(),
                "🔔 Проверить голос предупреждения («Алиса» / «Дмитрий»)",
                "⚡ Порог превышения: +" + margin + " км/ч (60 → " + (60 + margin) + ")",
                "🔊 Режим звука: " + audioStr,
                "🔄 Обновить базу камер с GitHub (сейчас: " + speedCameraManager.getCameraCount() + ")",
                "📷 + Добавить камеру здесь (текущий GPS)",
                "🗺 Докачать офлайн-карту (Чуй + Боом + Иссык-Куль)"
        };
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("📷 Камеры и Голосовая озвучка")
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        showVoicePackPickerDialog();
                    } else if (which == 1) {
                        speedCameraManager.testAlertNow();
                    } else if (which == 2) {
                        showMarginPickerDialog();
                    } else if (which == 3) {
                        if (!speedCameraManager.isAudioEnabled()) {
                            speedCameraManager.setAudioEnabled(true);
                            speedCameraManager.setVoiceEnabled(true);
                            Toast.makeText(this, "Включено: голос + сигнал", Toast.LENGTH_SHORT).show();
                        } else if (speedCameraManager.isVoiceEnabled()) {
                            speedCameraManager.setVoiceEnabled(false);
                            Toast.makeText(this, "Включено: только короткий сигнал", Toast.LENGTH_SHORT).show();
                        } else {
                            speedCameraManager.setAudioEnabled(false);
                            Toast.makeText(this, "Звук камер выключен (только экран)", Toast.LENGTH_SHORT).show();
                        }
                    } else if (which == 4) {
                        Toast.makeText(this, "Загрузка базы камер с GitHub…", Toast.LENGTH_SHORT).show();
                        speedCameraManager.updateFromGitHubAsync((ok, msg, total) -> {
                            refreshCamerasOnMap();
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                        });
                    } else if (which == 5) {
                        showAddCameraHereDialog();
                    } else if (which == 6) {
                        startOfflineMapSyncDialog();
                    }
                })
                .setNegativeButton("Закрыть", null)
                .show();
    }

    private void showVoicePackPickerDialog() {
        if (speedCameraManager == null) return;
        final String[] codes = {
                SpeedCameraManager.VOICE_ALISA,
                SpeedCameraManager.VOICE_SOFT,
                SpeedCameraManager.VOICE_DMITRY
        };
        final String[] labels = {
                "👩 Алиса — бодрый женский (как в Навигаторе)",
                "👩 Светлана — мягкий спокойный женский",
                "👨 Дмитрий — чёткий мужской диктор"
        };
        String cur = speedCameraManager.getVoicePack();
        int checked = 0;
        for (int i = 0; i < codes.length; i++) {
            if (codes[i].equals(cur)) checked = i;
        }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("🗣 Выберите голос озвучки камер")
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    speedCameraManager.setVoicePack(codes[which]);
                    speedCameraManager.setAudioEnabled(true);
                    speedCameraManager.setVoiceEnabled(true);
                    Toast.makeText(this, "Выбран голос: " + speedCameraManager.getVoicePackLabel(), Toast.LENGTH_SHORT).show();
                    speedCameraManager.playAdvanceSampleNow();
                    d.dismiss();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void showAddCameraHereDialog() {
        if (mapView == null || speedCameraManager == null) return;
        if (!requireGpsFixOrToast()) return;
        final double lat = mapView.getCarLat();
        final double lon = mapView.getCarLon();
        final int brg = Math.round(mapView.getCarBearing());
        String[] opts = {
                "Камера 40 км/ч (в обе стороны)",
                "Камера 60 км/ч (по моему ходу, " + brg + "°)",
                "Камера 60 км/ч (в обе стороны)",
                "Камера 90 км/ч (по моему ходу, " + brg + "°)",
                "Камера 90 км/ч (в обе стороны)"
        };
        int[][] cfg = {{40, 0}, {60, 1}, {60, 0}, {90, 1}, {90, 0}};
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Добавить камеру в текущую точку")
                .setItems(opts, (d, w) -> {
                    if (speedCameraManager.addUserCamera(lat, lon, cfg[w][0], cfg[w][1], brg)) {
                        refreshCamerasOnMap();
                        Toast.makeText(this, "Камера " + cfg[w][0] + " км/ч сохранена!", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void showMarginPickerDialog() {
        final int[] margins = {0, 5, 8, 9, 10};
        String[] labels = {
                "+0 км/ч (строго по знаку: 60 → 60)",
                "+5 км/ч (60 → 65 км/ч)",
                "+8 км/ч (60 → 68 км/ч)",
                "+9 км/ч (рекомендуется для КР: 60 → 69, штраф с 71)",
                "+10 км/ч (60 → 70 км/ч)"
        };
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Порог звукового предупреждения")
                .setItems(labels, (d, w) -> {
                    speedCameraManager.setOverspeedMargin(margins[w]);
                    Toast.makeText(this, "Порог установлен: +" + margins[w] + " км/ч", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void startOfflineMapSyncDialog() {
        if (offlineMapUpdater == null) return;
        if (offlineMapUpdater.isRunning()) {
            Toast.makeText(this, "Загрузка офлайн-карт уже идёт…", Toast.LENGTH_SHORT).show();
            return;
        }
        int cachedNow = offlineMapUpdater.countCachedTiles();
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("🗺 Офлайн-карта: Чуй + Боом + Иссык-Куль")
                .setMessage("Сейчас в памяти: " + cachedNow + " тайлов.\n\nДокачать недостающие участки (включая детальное Боомское ущелье z=14) по Wi-Fi/4G?")
                .setPositiveButton("Докачать", (d, w) -> {
                    Toast.makeText(this, "Проверяю и докачиваю тайлы Чуй + Боом + Иссык-Куль…", Toast.LENGTH_SHORT).show();
                    offlineMapUpdater.startSyncChuyBoomIssykKul(new OfflineMapUpdater.ProgressListener() {
                        @Override
                        public void onProgress(int done, int total, int downloadedNew) {
                            if (tvCameraPill != null) {
                                tvCameraPill.setText("🗺 " + done + "/" + total);
                            }
                        }

                        @Override
                        public void onFinished(boolean cancelled, int downloadedNew, int totalCached) {
                            refreshCamerasOnMap();
                            String msg = downloadedNew == 0
                                    ? ("Офлайн-карта уже полная (" + totalCached + " тайлов)!")
                                    : ("Докачано +" + downloadedNew + " тайлов! Всего: " + totalCached);
                            Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                        }
                    });
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void refreshCamerasOnMap() {
        if (speedCameraManager == null) return;
        if (mapView != null) mapView.setCameras(speedCameraManager.getCameras());
        if (tvCameraPill != null) {
            tvCameraPill.setText("📷 Камеры (" + speedCameraManager.getCameraCount() + ")");
        }
    }

    private void updateCameraBanner(SpeedCameraManager.CameraAlert alert) {
        if (tvCameraBanner == null) return;
        if (alert == null) {
            tvCameraBanner.setVisibility(View.GONE);
            return;
        }
        boolean hasLimit = alert.camera.speedLimit > 0;
        if (alert.overspeed && hasLimit) {
            tvCameraBanner.setText(String.format(Locale.US, "⚠ СНИЗЬТЕ СКОРОСТЬ! Камера %d • %d м",
                    alert.camera.speedLimit, alert.distanceMeters));
            tvCameraBanner.setTextColor(Color.WHITE);
            tvCameraBanner.setBackground(makeCardDrawable("#EBDC2626", "#FCA5A5", 14));
        } else {
            String title = hasLimit
                    ? String.format(Locale.US, "📷 Камера %d • %d м", alert.camera.speedLimit, alert.distanceMeters)
                    : String.format(Locale.US, "📷 Контроль перекрёстка • %d м", alert.distanceMeters);
            tvCameraBanner.setText(title);
            tvCameraBanner.setTextColor(Color.parseColor("#FDE68A"));
            tvCameraBanner.setBackground(makeCardDrawable("#E01E293B", "#F59E0B", 14));
        }
        tvCameraBanner.setVisibility(View.VISIBLE);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(backgroundWatchdogUpdater);
        handler.removeCallbacks(periodicUpdater);
        stopLocationUpdates();
        CockpitForegroundService.stopOnSleep(this);
        try { unregisterReceiver(screenWakeReceiver); } catch (Throwable ignored) {}
        if (obdManager != null) obdManager.stop();
        if (tripLogger != null) tripLogger.close();
        if (speedCameraManager != null) speedCameraManager.shutdown();
        if (offlineMapUpdater != null) offlineMapUpdater.cancel();
        if (mapView != null) mapView.shutdown();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {}

    private TextView makeOverlayPill(String text, String bgHex, String borderHex, String textHex) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(textHex));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.getPaint().setFakeBoldText(true);
        tv.setPadding(dp(12), dp(7), dp(12), dp(7));
        tv.setBackground(makeCardDrawable(bgHex, borderHex, 12));
        return tv;
    }

    private TextView makeMapCtrlBtn(String glyph) {
        TextView tv = new TextView(this);
        tv.setText(glyph);
        tv.setTextColor(Color.parseColor("#F1F5F9"));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        tv.getPaint().setFakeBoldText(true);
        tv.setGravity(Gravity.CENTER);
        tv.setBackground(makeCardDrawable("#DC0D131D", "#334155", 12));
        return tv;
    }

    private TextView makeStatusPill(String text, String bgHex, String textHex) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.parseColor(textHex));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.getPaint().setFakeBoldText(true);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(8), dp(7), dp(8), dp(7));
        tv.setBackground(makeCardDrawable(bgHex, "#2A364C", 12));
        return tv;
    }

    private GradientDrawable makeCardDrawable(String fillHex, String strokeHex, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.parseColor(fillHex));
        gd.setCornerRadius(dp(radiusDp));
        gd.setStroke(dp(1), Color.parseColor(strokeHex));
        return gd;
    }

    private int dp(int val) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, val, getResources().getDisplayMetrics()));
    }
}
