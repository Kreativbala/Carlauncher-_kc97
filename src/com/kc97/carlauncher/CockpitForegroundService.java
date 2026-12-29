package com.kc97.carlauncher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.io.BufferedReader;
import java.io.FileReader;

/**
 * Core background runtime service for KC97 Cockpit v4.0.
 * Owns GPS LocationManager, SpeedCameraManager ("Алиса"), ObdBridgeManager, RouteManager, TripLogger,
 * VehicleHealthMonitor (overheat >= 108°C, alternator < 12.2V, raised handbrake, Check Engine 0101),
 * unified GPS+OBD tunnel speed watchdog, and MT6797 adaptive 65°C CPU cooling.
 *
 * Even if Android destroys MainActivity while Yandex Navigator / YouTube is fullscreen, every critical
 * safety & telemetry subsystem continues running uninterrupted until ACC OFF (ACTION_SCREEN_OFF).
 */
public class CockpitForegroundService extends Service implements LocationListener {
    private static final String TAG = "KC97_SVC";
    private static final String CHANNEL_ID = "kc97_cockpit_bg";
    private static final int NOTIF_ID = 1097;

    public interface UiObserver {
        void onTelemetryTick();
        void onGpsPosition(double lat, double lon, boolean hasBearing, float bearing, int speedKmh, boolean isRealFix);
        void onObdUpdated(ObdBridgeManager.ObdData d);
        void onCameraAlert(SpeedCameraManager.CameraAlert alert);
        void onRouteChanged(RouteManager.ActiveRoute route);
        void onCpuTempUpdated(int tempC);
    }

    private static volatile CockpitForegroundService instance;
    private static volatile UiObserver uiObserver;

    public static CockpitForegroundService getInstance() {
        return instance;
    }

    public static void setUiObserver(UiObserver observer) {
        uiObserver = observer;
        CockpitForegroundService svc = instance;
        if (svc != null && observer != null) {
            svc.pushSnapshotToObserver(observer);
        }
    }

    public static void startIfNeeded(Context ctx) {
        if (ctx == null) return;
        try {
            Context app = ctx.getApplicationContext();
            Intent i = new Intent(app, CockpitForegroundService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(i);
            } else {
                app.startService(i);
            }
        } catch (Throwable ignored) {}
    }

    public static void stopOnSleep(Context ctx) {
        CockpitForegroundService svc = instance;
        if (svc != null) {
            svc.pauseForAccSleep();
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;

    // Owned core runtime subsystems
    private SpeedCameraManager speedCameraManager;
    private RouteManager routeManager;
    private TripLogger tripLogger;
    private ObdBridgeManager obdManager;
    private final VehicleHealthMonitor healthMonitor = new VehicleHealthMonitor();

    private LocationManager locationManager;
    private GnssStatus.Callback gnssCallback;
    private boolean locationUpdatesRegistered = false;
    private boolean gnssCallbackRegistered = false;

    // Live runtime telemetry state
    private volatile boolean sleeping = false;
    private long serviceStartedElapsedMs = 0L;
    private long lastGpsFixElapsedMs = 0L;
    private long lastObdSpeedElapsedMs = 0L;
    private long lastWatchdogThermalCheckMs = 0L;
    private int lastFilteredGpsSpeedKmh = 0;
    private int currentSpeedKmh = 0;
    private boolean hasLiveSpeed = true;
    private boolean hadAnySpeedSource = false;
    private boolean gpsFresh = false;
    private boolean obdFresh = false;
    private boolean obdEcuReady = false;
    private int obdEcuSpeedKmh = 0;
    private int tripMaxSpeedKmh = 0;
    private int satUsedCount = 0;
    private int altitudeMeters = -9999;
    private float lastAccuracyM = 99f;
    private double lastLat = 42.8746;
    private double lastLon = 74.5698;
    private float lastBearing = 0f;
    private boolean hasRealGpsFix = false;
    private Location lastTripLocation = null;
    private int gpsMoveStreak = 0;
    private int lastCpuTempC = 0;
    private volatile Boolean a72ParkedByThermal = null;
    private ObdBridgeManager.ObdData latestObdData;
    private SpeedCameraManager.CameraAlert latestCameraAlert;

    private final Runnable watchdogTask = new Runnable() {
        @Override
        public void run() {
            if (sleeping) return;
            recomputeUnifiedSpeedAndWatchdog();

            // 1 Hz Vehicle Health Monitor (overheat >= 108°C, alternator < 12.2V, raised handbrake, Check Engine 0101)
            boolean healthVoiceOn = prefs == null || prefs.getBoolean(MainActivity.KEY_HEALTH_VOICE, true);
            boolean handbrake = readHandbrakeGpio() != 0;
            ObdBridgeManager.ObdData od = latestObdData;
            healthMonitor.evaluate(
                    SystemClock.elapsedRealtime(),
                    healthVoiceOn,
                    obdEcuReady && od != null,
                    od != null ? od.coolantTempC : -999,
                    od != null ? od.coolantSampleSeq : 0,
                    od != null ? od.rpm : 0,
                    od != null ? od.voltage : 0f,
                    od != null ? od.voltageSampleSeq : 0,
                    od != null && od.milOn,
                    od != null ? od.dtcCount : 0,
                    od != null ? od.milSampleSeq : 0,
                    handbrake,
                    currentSpeedKmh,
                    (clipKey, phrase) -> {
                        if (speedCameraManager != null) {
                            speedCameraManager.playCarHealthAlert(clipKey, phrase);
                        }
                    });

            long now = SystemClock.elapsedRealtime();
            if (now - lastWatchdogThermalCheckMs >= 5000L) {
                lastWatchdogThermalCheckMs = now;
                int tempC = readCpuTempC();
                if (tempC > 0) {
                    lastCpuTempC = tempC;
                    evaluateAdaptiveCpuCooling(tempC);
                    UiObserver obs = uiObserver;
                    if (obs != null) obs.onCpuTempUpdated(tempC);
                }
            }
            UiObserver obs = uiObserver;
            if (obs != null) obs.onTelemetryTick();
            handler.postDelayed(this, 1000L);
        }
    };

    private final BroadcastReceiver sleepReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String act = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(act)) {
                pauseForAccSleep();
            } else if (Intent.ACTION_SCREEN_ON.equals(act)) {
                wakeFromAccSleep();
            }
        }
    };

    private void pauseForAccSleep() {
        if (sleeping) return;
        Log.i(TAG, "ACC sleep (ACTION_SCREEN_OFF) -> pausing background engine (service stays alive for ACTION_SCREEN_ON)");
        sleeping = true;
        handler.removeCallbacks(watchdogTask);
        stopLocationUpdates();
        CarMediaListenerService.pauseAllActiveOnSleep(this);
        if (obdManager != null) obdManager.onAccSleep();
        if (tripLogger != null) tripLogger.close();
        healthMonitor.resetSession();
        promoteToForeground(true);
    }

    private void wakeFromAccSleep() {
        if (!sleeping) return;
        Log.i(TAG, "ACC wake (ACTION_SCREEN_ON) -> autonomously resuming GPS, radar, OBD & thermal engine");
        sleeping = false;
        tripMaxSpeedKmh = 0;
        a72ParkedByThermal = null;
        promoteToForeground(false);
        startLocationUpdates();
        handler.removeCallbacks(watchdogTask);
        handler.postDelayed(watchdogTask, 1000L);
        evaluateAdaptiveCpuCooling(readCpuTempC());
        if (obdManager != null) {
            handler.postDelayed(() -> {
                if (obdManager != null && !sleeping) obdManager.onAccWake();
            }, 3500L);
        }
    }

    /** Reloads all runtime subsystems immediately after BackupManager.importBackup() so running OBD never overwrites restored stats! */
    public void reloadAfterBackupRestore() {
        if (obdManager != null) {
            obdManager.reloadStatsFromPrefs();
            String mac = prefs != null ? prefs.getString(MainActivity.KEY_OBD_MAC, ObdBridgeManager.DEFAULT_OBD_MAC) : "";
            obdManager.setCustomObdMac(mac);
        }
        if (speedCameraManager != null) {
            speedCameraManager.reloadPreferencesAndCameras();
        }
        onCoolingPreferenceChanged();
        UiObserver obs = uiObserver;
        if (obs != null) pushSnapshotToObserver(obs);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        CrashHandler.install(this);
        instance = this;
        serviceStartedElapsedMs = SystemClock.elapsedRealtime();
        prefs = getSharedPreferences("kc97_cockpit", MODE_PRIVATE);

        promoteToForeground(false);

        speedCameraManager = new SpeedCameraManager(this);
        routeManager = new RouteManager(this);
        tripLogger = new TripLogger(this);
        routeManager.setRouteChangeListener(route -> {
            UiObserver obs = uiObserver;
            if (obs != null) obs.onRouteChanged(route);
        });

        String savedMac = prefs.getString(MainActivity.KEY_OBD_MAC, ObdBridgeManager.DEFAULT_OBD_MAC);
        obdManager = new ObdBridgeManager(this, savedMac, this::handleObdUpdate);
        obdManager.start();

        try {
            IntentFilter powerFilter = new IntentFilter();
            powerFilter.addAction(Intent.ACTION_SCREEN_OFF);
            powerFilter.addAction(Intent.ACTION_SCREEN_ON);
            registerReceiver(sleepReceiver, powerFilter);
        } catch (Throwable ignored) {}

        startLocationUpdates();
        evaluateAdaptiveCpuCooling(readCpuTempC());
        handler.postDelayed(watchdogTask, 1000L);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        sleeping = false;
        promoteToForeground(false);
        startLocationUpdates();
        handler.removeCallbacks(watchdogTask);
        handler.postDelayed(watchdogTask, 1000L);
        if (obdManager != null) obdManager.onActivityResumed();
        return START_STICKY;
    }

    private void pushSnapshotToObserver(UiObserver obs) {
        handler.post(() -> {
            if (obs == null) return;
            if (hasRealGpsFix) {
                obs.onGpsPosition(lastLat, lastLon, true, lastBearing, currentSpeedKmh, true);
            }
            if (latestObdData != null) obs.onObdUpdated(latestObdData);
            obs.onCameraAlert(latestCameraAlert);
            if (routeManager != null) obs.onRouteChanged(routeManager.getActiveRoute());
            if (lastCpuTempC > 0) obs.onCpuTempUpdated(lastCpuTempC);
            obs.onTelemetryTick();
        });
    }

    // ---- Public accessors for MainActivity UI & Diagnostics ----

    public SpeedCameraManager getSpeedCameraManager() { return speedCameraManager; }
    public RouteManager getRouteManager() { return routeManager; }
    public TripLogger getTripLogger() { return tripLogger; }
    public ObdBridgeManager getObdManager() { return obdManager; }
    public ObdBridgeManager.ObdData getLatestObdData() { return latestObdData; }
    public SpeedCameraManager.CameraAlert getLatestCameraAlert() { return latestCameraAlert; }
    public int getCurrentSpeedKmh() { return currentSpeedKmh; }
    public boolean isHasLiveSpeed() { return hasLiveSpeed; }
    public boolean isGpsFresh() { return gpsFresh; }
    public boolean isObdFresh() { return obdFresh; }
    public boolean hasRealGpsFix() { return hasRealGpsFix; }
    public int getSatUsedCount() { return satUsedCount; }
    public int getAltitudeMeters() { return altitudeMeters; }
    public int getTripMaxSpeedKmh() { return tripMaxSpeedKmh; }
    public float getLastAccuracyM() { return lastAccuracyM; }
    public long getLastGpsFixElapsedMs() { return lastGpsFixElapsedMs; }
    public long getLastObdSpeedElapsedMs() { return lastObdSpeedElapsedMs; }
    public long getServiceStartedElapsedMs() { return serviceStartedElapsedMs; }
    public int getLastCpuTempC() { return lastCpuTempC; }
    public Boolean getA72ParkedByThermal() { return a72ParkedByThermal; }

    public void onCoolingPreferenceChanged() {
        a72ParkedByThermal = null;
        int t = readCpuTempC();
        if (t > 0) {
            lastCpuTempC = t;
            evaluateAdaptiveCpuCooling(t);
        }
    }

    public void onAccWakeFromActivity() {
        if (sleeping) {
            wakeFromAccSleep();
            return;
        }
        a72ParkedByThermal = null;
        startLocationUpdates();
        handler.removeCallbacks(watchdogTask);
        handler.postDelayed(watchdogTask, 1000L);
        evaluateAdaptiveCpuCooling(readCpuTempC());
        if (obdManager != null) {
            handler.postDelayed(() -> {
                if (obdManager != null && !sleeping) obdManager.onAccWake();
            }, 3500L);
        }
    }

    public void persistOnActivityPause() {
        if (obdManager != null) obdManager.persistStatsNow();
        if (tripLogger != null) tripLogger.flush();
    }

    public void ensureLocationStartedAfterPermission() {
        startLocationUpdates();
    }

    // ---- GPS & Unified Speed / Tunnel Watchdog ----

    @SuppressLint("MissingPermission")
    private void startLocationUpdates() {
        if (sleeping) return;
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return;
        if (locationManager == null) locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (locationManager == null) return;
        try {
            if (!locationUpdatesRegistered) {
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
                            }
                        };
                    }
                    locationManager.registerGnssStatusCallback(gnssCallback);
                    gnssCallbackRegistered = true;
                } catch (Throwable ignored) {}
            }
            if (!hasRealGpsFix) {
                Location loc = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (loc == null) loc = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                if (loc != null) {
                    long ageMs = loc.getElapsedRealtimeNanos() > 0L
                            ? (SystemClock.elapsedRealtimeNanos() - loc.getElapsedRealtimeNanos()) / 1_000_000L
                            : Long.MAX_VALUE;
                    if (LocationManager.GPS_PROVIDER.equals(loc.getProvider()) && ageMs >= 0L && ageMs <= 4000L) {
                        onLocationChanged(loc);
                    } else {
                        UiObserver obs = uiObserver;
                        if (obs != null) {
                            obs.onGpsPosition(loc.getLatitude(), loc.getLongitude(), false, 0f, 0, false);
                        }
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

    private void recomputeUnifiedSpeedAndWatchdog() {
        long now = SystemClock.elapsedRealtime();
        gpsFresh = lastGpsFixElapsedMs > 0L && (now - lastGpsFixElapsedMs) <= 3500L;
        obdFresh = obdEcuReady && lastObdSpeedElapsedMs > 0L && (now - lastObdSpeedElapsedMs) <= 3500L;

        int spd;
        boolean live = true;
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
            live = !hadAnySpeedSource;
        }

        currentSpeedKmh = spd;
        hasLiveSpeed = live;
        if (spd > tripMaxSpeedKmh) tripMaxSpeedKmh = spd;

        if (!gpsFresh && latestCameraAlert != null) {
            latestCameraAlert = null;
            UiObserver obs = uiObserver;
            if (obs != null) obs.onCameraAlert(null);
        }
    }

    private void handleObdUpdate(ObdBridgeManager.ObdData d) {
        latestObdData = d;
        obdEcuReady = d.connected && d.ecuReady && !d.bridgeBusy;
        obdEcuSpeedKmh = d.ecuSpeedKmh;
        lastObdSpeedElapsedMs = (obdEcuReady && d.lastSpeedMs > 0L) ? d.lastSpeedMs : 0L;
        recomputeUnifiedSpeedAndWatchdog();

        if (tripLogger != null) {
            boolean headlamp = false;
            try { headlamp = Settings.System.getInt(getContentResolver(), "Headlamp", 0) != 0; } catch (Throwable ignored) {}
            boolean handbrake = readHandbrakeGpio() != 0;
            tripLogger.recordSample(hasRealGpsFix ? lastLat : 0.0, hasRealGpsFix ? lastLon : 0.0,
                    currentSpeedKmh, d, headlamp, handbrake, lastCpuTempC);
        }
        UiObserver obs = uiObserver;
        if (obs != null) obs.onObdUpdated(d);
    }

    @Override
    public void onLocationChanged(Location location) {
        if (location == null || sleeping) return;
        boolean isGps = LocationManager.GPS_PROVIDER.equals(location.getProvider());
        long ageMs = location.getElapsedRealtimeNanos() > 0L
                ? (SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos()) / 1_000_000L
                : 0L;
        if (!isGps || ageMs > 4500L) {
            if (!hasRealGpsFix) {
                UiObserver obs = uiObserver;
                if (obs != null) obs.onGpsPosition(location.getLatitude(), location.getLongitude(), false, 0f, 0, false);
            }
            return;
        }

        lastGpsFixElapsedMs = SystemClock.elapsedRealtime();
        hadAnySpeedSource = true;
        hasRealGpsFix = true;

        float rawExactGpsKmh = location.hasSpeed() ? (location.getSpeed() * 3.6f) : 0f;
        int rawGpsSpd = Math.round(rawExactGpsKmh);
        float acc = location.hasAccuracy() ? location.getAccuracy() : 99f;
        lastAccuracyM = acc;

        if (obdEcuReady && obdEcuSpeedKmh == 0) {
            gpsMoveStreak = 0;
            lastFilteredGpsSpeedKmh = 0;
        } else if (obdEcuReady) {
            gpsMoveStreak = 3;
            lastFilteredGpsSpeedKmh = (acc < 25f) ? rawGpsSpd : obdEcuSpeedKmh;
        } else {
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
        if (location.hasAltitude()) altitudeMeters = (int) Math.round(location.getAltitude());

        lastLat = location.getLatitude();
        lastLon = location.getLongitude();
        if (location.hasBearing() && spd >= 3) lastBearing = location.getBearing();

        float stepMeters = 0f;
        if (lastTripLocation != null && acc < 35f) {
            float d = lastTripLocation.distanceTo(location);
            if (spd >= 5 && d > 1.8f && d < 500f) {
                stepMeters = d;
            }
        }
        if (acc < 40f) lastTripLocation = location;
        if (obdManager != null) {
            obdManager.onGpsSample(rawExactGpsKmh, acc, stepMeters);
        }

        if (routeManager != null) {
            routeManager.updateProgress(lastLat, lastLon);
        }
        if (speedCameraManager != null) {
            float brg = location.hasBearing() ? location.getBearing() : lastBearing;
            latestCameraAlert = speedCameraManager.evaluate(lastLat, lastLon, brg, spd);
        }
        if (tripLogger != null) {
            boolean headlamp = false;
            try { headlamp = Settings.System.getInt(getContentResolver(), "Headlamp", 0) != 0; } catch (Throwable ignored) {}
            boolean handbrake = readHandbrakeGpio() != 0;
            tripLogger.recordSample(lastLat, lastLon, spd, latestObdData, headlamp, handbrake, lastCpuTempC);
        }

        UiObserver obs = uiObserver;
        if (obs != null) {
            obs.onGpsPosition(lastLat, lastLon, location.hasBearing(), location.getBearing(), spd, true);
            obs.onCameraAlert(latestCameraAlert);
            obs.onTelemetryTick();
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
            UiObserver obs = uiObserver;
            if (obs != null) obs.onTelemetryTick();
        }
    }

    // ---- MT6797 Adaptive 65°C / 56°C CPU Thermal Governor & Hardware Readers ----

    public static int readCpuTempC() {
        try (BufferedReader br = new BufferedReader(new FileReader("/sys/class/thermal/thermal_zone1/temp"))) {
            String line = br.readLine();
            if (line != null) {
                int raw = Integer.parseInt(line.trim());
                return raw > 1000 ? raw / 1000 : raw;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    public static int readHandbrakeGpio() {
        try (BufferedReader br = new BufferedReader(new FileReader("/sys/devices/virtual/kte/kte_hand_brake/hand_brake_status"))) {
            String line = br.readLine();
            if (line != null) return Integer.parseInt(line.trim());
        } catch (Throwable ignored) {}
        return 0;
    }

    private void evaluateAdaptiveCpuCooling(int tempC) {
        if (tempC <= 0) return;
        boolean smartCool = prefs == null || prefs.getBoolean(MainActivity.KEY_COOL_CPU, true);
        if (!smartCool) {
            if (a72ParkedByThermal == null || a72ParkedByThermal) {
                a72ParkedByThermal = false;
                setA72CoresParkedAsync(false);
            }
            return;
        }
        if (tempC >= 65) {
            if (a72ParkedByThermal == null || !a72ParkedByThermal) {
                a72ParkedByThermal = true;
                Log.i("KC97_CPU", "CPU reached " + tempC + "C (>=65C) -> parking 2x Cortex-A72 cores");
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

    private void promoteToForeground(boolean pausedSleep) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder nb;
            if (Build.VERSION.SDK_INT >= 26) {
                if (nm != null) {
                    NotificationChannel ch = new NotificationChannel(
                            CHANNEL_ID, "KC97 Фоновый радар и телеметрия", NotificationManager.IMPORTANCE_LOW);
                    ch.setShowBadge(false);
                    ch.enableLights(false);
                    ch.enableVibration(false);
                    ch.setSound(null, null);
                    nm.createNotificationChannel(ch);
                }
                nb = new Notification.Builder(this, CHANNEL_ID);
            } else {
                nb = new Notification.Builder(this).setPriority(Notification.PRIORITY_LOW);
            }
            Intent open = new Intent(this, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = nb
                    .setSmallIcon(android.R.drawable.ic_dialog_map)
                    .setContentTitle(pausedSleep ? "KC97 Cockpit v4.2.1 — режим сна" : "KC97 Cockpit v4.2.1 активен")
                    .setContentText(pausedSleep
                            ? "Ожидание включения зажигания (ACC ON)"
                            : "Радар камер, контроль двигателя (≥108°C), OBD и охлаждение CPU")
                    .setContentIntent(pi)
                    .setOngoing(true)
                    .build();
            startForeground(NOTIF_ID, n);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onDestroy() {
        instance = null;
        handler.removeCallbacks(watchdogTask);
        stopLocationUpdates();
        try { unregisterReceiver(sleepReceiver); } catch (Throwable ignored) {}
        if (obdManager != null) obdManager.stop();
        if (tripLogger != null) tripLogger.close();
        if (speedCameraManager != null) speedCameraManager.shutdown();
        try { stopForeground(true); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
