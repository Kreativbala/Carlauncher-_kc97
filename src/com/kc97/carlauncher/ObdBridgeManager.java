package com.kc97.carlauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Direct SD-968 Bluetooth SPP OBD-II Fuel Computer & Telemetry + TCP Wi-Fi ELM327 bridge (127.0.0.1:35000).
 *
 * v1.5:
 * - Supports Speed-Density fuel consumption via MAP (010B) + RPM (010C) + IAT (010F) + Speed (010D),
 *   exact match for this car's ECU (verified via 0100=BE3EA801).
 * - Calculates instant fuel rate (L/h when idling, L/100km when moving).
 * - Persistently accumulates long-term distance (km) & fuel burned (L) in SharedPreferences across car restarts,
 *   so 100 km / 200 km+ average consumption is always saved until manual reset!
 */
public class ObdBridgeManager {
    private static final String TAG = "KC97_OBD";
    private static final String PREFS = "kc97_obd_stats";
    private static final String KEY_TOTAL_KM = "total_km";
    private static final String KEY_TOTAL_LITERS = "total_liters";
    private static final String KEY_CALIB_KM = "calib_km";
    private static final String KEY_CALIB_LITERS = "calib_liters";
    private static final String KEY_GPS_EST_LITERS = "gps_est_liters";
    private static final String KEY_ENGINE_VOL = "engine_vol_l";

    public static final String DEFAULT_OBD_MAC = "";
    public static final int TCP_BRIDGE_PORT = 35000;
    private static final String KEY_FUEL_TRIM_PCT = "fuel_trim_pct";
    private static final String KEY_V31_MIGRATED = "v31_ve_migrated";
    public static final int FUEL_TRIM_MIN_PCT = -30;
    public static final int FUEL_TRIM_MAX_PCT = 30;

    /**
     * Volumetric-efficiency curve VE(MAP) for Honda K20A 2.0L i-VTEC (Stream RN3) at ~740 m (baro ~92.8 kPa),
     * calibrated against 48 real trip CSV logs (25,150 sec, 172.8 km):
     * At idle & light load (MAP 30-46 kPa in P and D, 12-valve i-VTEC economy cam + VTC internal EGR overlap),
     * high residual exhaust fraction lowers fresh-air VE to ~0.50-0.58 (giving ~0.85 L/h in P and ~1.14 L/h
     * mixed P+D idle instead of 1.62 L/h with flat 0.78), rising smoothly to 0.845 at WOT.
     * Kept in sync with analyze_fuel_logs.py (ve_k20a).
     */
    private static final int[] VE_MAP_KPA = {20, 25, 30, 35, 45, 55, 65, 75, 85, 95};
    private static final double[] VE_MAP_VAL = {0.460, 0.485, 0.505, 0.525, 0.575, 0.650, 0.725, 0.785, 0.825, 0.845};
    /** RPM modifier: idle, 12-valve zone (<~2300), 16-valve torque band (peak torque ~4000), top end. */
    private static final int[] VE_RPM = {600, 1000, 2300, 2600, 4000, 5800, 7000};
    private static final double[] VE_RPM_MUL = {0.970, 0.980, 0.980, 1.000, 1.030, 1.010, 0.960};
    /** Legacy flat VE used before v3.1 (kept for reference / log re-analysis). */
    public static final double LEGACY_VE = 0.78;

    public static class ObdData {
        public boolean connected = false;
        public boolean connecting = true;
        public boolean bridgeBusy = false;
        public boolean ecuReady = false;
        public float voltage = 0f;
        public int coolantTempC = -999;
        public int rpm = 0;
        public int ecuSpeedKmh = 0;
        public float instantLph = 0f;       // L/h
        public float instantL100 = 0f;      // L/100km (valid when ecuSpeedKmh >= 5)
        public double totalKm = 0.0;        // Persistent across restarts!
        public double totalLiters = 0.0;    // Persistent across restarts!
        public double avgL100 = 0.0;        // Persistent average L/100km
        public float engineVolL = 2.0f;
        public int mapKpa = -1;             // 010B intake manifold absolute pressure
        public int iatC = -999;             // 010F intake air temp
        public float ve = 0f;               // VE used for the last fuel sample
        public int fuelSys = -1;            // 0103 A: 1=OL cold, 2=CL, 4=OL driving, 8=OL fault, 16=CL fault
        public int fuelTrimPct = 0;         // manual calibration trim (%)
        public long lastSpeedMs = 0L;       // elapsedRealtime of last valid 010D speed sample
        public double calibKm = 0.0;        // distance since last reset or last pump calibration
        public double calibLiters = 0.0;    // modeled fuel since last reset or last pump calibration
        public double gpsEstimatedLiters = 0.0; // fuel estimated purely from GPS while OBD/ECU was offline
        public boolean usingGpsFuelFallback = false;
        public float gpsFallbackRateL100 = 8.8f;
        public boolean milOn = false;       // PID 0101 bit 7: Check Engine MIL active
        public int dtcCount = 0;            // PID 0101 bits 0..6: number of emission DTCs
        public int coolantSampleSeq = 0;    // monotonic counter incremented ONLY on fresh 0105 parse
        public int voltageSampleSeq = 0;    // monotonic counter incremented ONLY on fresh ATRV parse
        public int milSampleSeq = 0;        // monotonic counter incremented ONLY on fresh 0101 parse
    }

    public interface ObdListener {
        void onObdUpdated(ObdData data);
    }

    private static final Pattern VOLT_PATTERN = Pattern.compile("(\\d{1,2}\\.\\d)");
    private static final Object INSTANCE_LOCK = new Object();
    private static ObdBridgeManager activeInstance;

    private final SharedPreferences prefs;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile String obdMac;
    private volatile String manualMacOverride;
    private volatile ObdListener listener;
    private volatile boolean running = false;
    private volatile boolean sleeping = false;
    private volatile boolean externalClientActive = false;
    private volatile float engineVolL;
    private volatile int fuelTrimPct = 0;
    private Thread tcpThread;
    private Thread pollerThread;
    private long lastWakeMs = 0L;

    private final ObdData latest = new ObdData();
    private ServerSocket tcpServer;
    private LocalSocket activeSppSocket;
    private LocalSocket activeBridgeSpp;
    private Socket activeBridgeClient;
    private final Object sppLock = new Object();
    private final Object sppConnectGate = new Object();
    private final Object statsLock = new Object();

    private long lastSampleMs = 0L;
    private long lastPersistMs = 0L;
    private int lastIatC = 25;
    private volatile float lastGpsSpeedKmh = -1f;
    private volatile float lastGpsAccM = 99f;
    private volatile long lastGpsFixMs = 0L;

    public ObdBridgeManager(Context ctx, String mac, ObdListener listener) {
        this.prefs = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String cleanMac = sanitizeMac(mac);
        this.manualMacOverride = cleanMac;
        this.obdMac = cleanMac;
        this.listener = listener;

        synchronized (statsLock) {
            latest.totalKm = Double.longBitsToDouble(prefs.getLong(KEY_TOTAL_KM, Double.doubleToRawLongBits(0.0)));
            latest.totalLiters = Double.longBitsToDouble(prefs.getLong(KEY_TOTAL_LITERS, Double.doubleToRawLongBits(0.0)));
            latest.gpsEstimatedLiters = Double.longBitsToDouble(prefs.getLong(KEY_GPS_EST_LITERS, Double.doubleToRawLongBits(0.0)));
            if (!prefs.getBoolean(KEY_V31_MIGRATED, false)) {
                if (latest.totalLiters > 0.05) {
                    // One-time rescale (-15.1%) of pre-v3.1 flat-0.78 liters to match K20A VE(MAP) curve
                    latest.totalLiters *= 0.849;
                    prefs.edit()
                            .putLong(KEY_TOTAL_LITERS, Double.doubleToRawLongBits(latest.totalLiters))
                            .putBoolean(KEY_V31_MIGRATED, true)
                            .apply();
                } else {
                    prefs.edit().putBoolean(KEY_V31_MIGRATED, true).apply();
                }
            }
            engineVolL = prefs.getFloat(KEY_ENGINE_VOL, 2.0f);
            latest.engineVolL = engineVolL;
            fuelTrimPct = clampTrim(prefs.getInt(KEY_FUEL_TRIM_PCT, 0));
            latest.fuelTrimPct = fuelTrimPct;
            if (prefs.contains(KEY_CALIB_LITERS)) {
                latest.calibKm = Double.longBitsToDouble(prefs.getLong(KEY_CALIB_KM, Double.doubleToRawLongBits(0.0)));
                latest.calibLiters = Double.longBitsToDouble(prefs.getLong(KEY_CALIB_LITERS, Double.doubleToRawLongBits(0.0)));
            } else {
                latest.calibKm = latest.totalKm;
                latest.calibLiters = latest.totalLiters;
            }
            recomputeAvgLocked();
        }
        refreshObdMacFromBtConf();
    }

    /** Reloads persistent odometer, liters, calibration window, engine volume & fuel trim after backup restore. */
    public void reloadStatsFromPrefs() {
        synchronized (statsLock) {
            latest.totalKm = Double.longBitsToDouble(prefs.getLong(KEY_TOTAL_KM, Double.doubleToRawLongBits(0.0)));
            latest.totalLiters = Double.longBitsToDouble(prefs.getLong(KEY_TOTAL_LITERS, Double.doubleToRawLongBits(0.0)));
            latest.gpsEstimatedLiters = Double.longBitsToDouble(prefs.getLong(KEY_GPS_EST_LITERS, Double.doubleToRawLongBits(0.0)));
            engineVolL = prefs.getFloat(KEY_ENGINE_VOL, 2.0f);
            latest.engineVolL = engineVolL;
            fuelTrimPct = clampTrim(prefs.getInt(KEY_FUEL_TRIM_PCT, 0));
            latest.fuelTrimPct = fuelTrimPct;
            if (prefs.contains(KEY_CALIB_LITERS)) {
                latest.calibKm = Double.longBitsToDouble(prefs.getLong(KEY_CALIB_KM, Double.doubleToRawLongBits(0.0)));
                latest.calibLiters = Double.longBitsToDouble(prefs.getLong(KEY_CALIB_LITERS, Double.doubleToRawLongBits(0.0)));
            } else {
                latest.calibKm = latest.totalKm;
                latest.calibLiters = latest.totalLiters;
            }
            latest.usingGpsFuelFallback = latest.gpsEstimatedLiters > 0.05 && !latest.ecuReady;
            recomputeAvgLocked();
        }
        notifyListener();
    }

    public static String sanitizeMac(String raw) {
        if (raw == null) return "";
        String hex = raw.replaceAll("[^0-9A-Fa-f]", "").toUpperCase(Locale.US);
        return hex.length() == 12 ? hex : "";
    }

    public String getObdMac() {
        return obdMac != null ? obdMac : "";
    }

    public void setCustomObdMac(String rawMac) {
        String clean = sanitizeMac(rawMac);
        manualMacOverride = clean;
        if (!clean.isEmpty()) {
            obdMac = clean;
        } else {
            obdMac = "";
            refreshObdMacFromBtConf();
        }
        forceReconnect();
    }

    private static int clampTrim(int pct) {
        return Math.max(FUEL_TRIM_MIN_PCT, Math.min(FUEL_TRIM_MAX_PCT, pct));
    }

    public int getFuelTrimPct() {
        return fuelTrimPct;
    }

    /** Manual fuel-computer calibration (±%), applied on top of the VE(MAP) curve. */
    public void setFuelTrimPct(int pct) {
        fuelTrimPct = clampTrim(pct);
        synchronized (statsLock) {
            latest.fuelTrimPct = fuelTrimPct;
        }
        prefs.edit().putInt(KEY_FUEL_TRIM_PCT, fuelTrimPct).apply();
        notifyListener();
    }

    public double getTotalLiters() {
        synchronized (statsLock) {
            return latest.totalLiters;
        }
    }

    public double getCalibLiters() {
        synchronized (statsLock) {
            return latest.calibLiters;
        }
    }

    public double getCalibKm() {
        synchronized (statsLock) {
            return latest.calibKm;
        }
    }

    /**
     * Receives 1 Hz floating-point GNSS Doppler speed & step distance from MainActivity:
     * 1) Bridges the first ~10-18s of warm-restart driving before ELM327 + ISO-9141 5-baud BUS INIT completes
     *    (or while external Car Scanner holds the bridge), recovering ~7 km/tank on immediate rollouts.
     * 2) Supplies exact non-truncated speed when ECU is live (compensating PID 010D integer floor() ~6 km/tank).
     */
    public void onGpsSample(float exactSpeedKmh, float accuracyM, double deltaMeters) {
        lastGpsSpeedKmh = exactSpeedKmh;
        lastGpsAccM = accuracyM;
        lastGpsFixMs = SystemClock.elapsedRealtime();

        if ((!latest.ecuReady || !latest.connected || externalClientActive) && !sleeping
                && exactSpeedKmh >= 6.0f && accuracyM < 20f
                && deltaMeters >= 1.8 && deltaMeters <= 120.0) {
            double dKm = deltaMeters / 1000.0;
            synchronized (statsLock) {
                double rateL100 = (latest.totalKm >= 20.0 && latest.avgL100 >= 4.5 && latest.avgL100 <= 25.0)
                        ? latest.avgL100
                        : (8.8 * (1.0 + fuelTrimPct / 100.0));
                double dLit = dKm * (rateL100 / 100.0);
                latest.totalKm += dKm;
                latest.totalLiters += dLit;
                latest.calibKm += dKm;
                latest.calibLiters += dLit;
                latest.gpsEstimatedLiters += dLit;
                latest.usingGpsFuelFallback = true;
                latest.gpsFallbackRateL100 = (float) rateL100;
                recomputeAvgLocked();
            }
            notifyListener();
        }
    }

    /**
     * Fill-to-full calibration using dedicated `calibLiters` (accumulated since last reset OR last calibration),
     * so repeated tank calibrations work accurately even if the user didn't manually reset total statistics!
     * @return new trim % or Integer.MIN_VALUE if the computed fuel since last calibration is too small.
     */
    public int calibrateFromPump(double actualLiters) {
        double computed;
        synchronized (statsLock) {
            computed = latest.calibLiters;
        }
        if (computed < 3.0 || actualLiters < 3.0) return Integer.MIN_VALUE;
        double curMul = 1.0 + fuelTrimPct / 100.0;
        double newMul = curMul * (actualLiters / computed);
        int newPct = clampTrim((int) Math.round((newMul - 1.0) * 100.0));
        synchronized (statsLock) {
            latest.totalLiters = Math.max(0.0, latest.totalLiters + (actualLiters - computed));
            latest.calibKm = 0.0;
            latest.calibLiters = 0.0;
            latest.gpsEstimatedLiters = 0.0;
            latest.usingGpsFuelFallback = false;
            recomputeAvgLocked();
        }
        persistStatsNow();
        setFuelTrimPct(newPct);
        return newPct;
    }

    /** Piecewise-linear interpolation helper. */
    private static double interp(int[] xs, double[] ys, double x) {
        if (x <= xs[0]) return ys[0];
        int last = xs.length - 1;
        if (x >= xs[last]) return ys[last];
        for (int i = 1; i <= last; i++) {
            if (x <= xs[i]) {
                double t = (x - xs[i - 1]) / (double) (xs[i] - xs[i - 1]);
                return ys[i - 1] + t * (ys[i] - ys[i - 1]);
            }
        }
        return ys[last];
    }

    /** VE(MAP, RPM) for Honda K20A RN3 (see VE_MAP_* tables). */
    public static double veK20A(int mapKpa, int rpm) {
        return interp(VE_MAP_KPA, VE_MAP_VAL, mapKpa) * interp(VE_RPM, VE_RPM_MUL, rpm);
    }

    /**
     * Fuel enrichment relative to stoichiometric 14.7 (=1/lambda).
     * Closed loop (fuelSys=2): ECU holds lambda=1 by O2 sensor -> 1.0.
     * Open loop cold (fuelSys=1): warm-up enrichment by coolant temp.
     * Near-WOT (MAP >= 82 kPa at 740 m): power enrichment.
     */
    public static double enrichmentFactor(int fuelSys, int coolantC, int mapKpa) {
        double f = 1.0;
        if (fuelSys == 1 && coolantC > -100) {
            if (coolantC >= 60) f = 1.0;
            else if (coolantC >= 40) f = 1.0 + 0.05 * (60 - coolantC) / 20.0;
            else if (coolantC >= 20) f = 1.05 + 0.04 * (40 - coolantC) / 20.0;
            else if (coolantC >= 0) f = 1.09 + 0.04 * (20 - coolantC) / 20.0;
            else f = Math.min(1.17, 1.13 + 0.04 * (-coolantC) / 15.0);
        }
        if (mapKpa >= 82) f = Math.max(f, 1.10);
        return f;
    }

    public float getEngineVolL() {
        return engineVolL;
    }

    public void setEngineVolL(float liters) {
        engineVolL = Math.max(0.8f, Math.min(6.0f, liters));
        synchronized (statsLock) {
            latest.engineVolL = engineVolL;
        }
        prefs.edit().putFloat(KEY_ENGINE_VOL, engineVolL).apply();
        notifyListener();
    }

    public void resetStatistics() {
        synchronized (statsLock) {
            latest.totalKm = 0.0;
            latest.totalLiters = 0.0;
            latest.calibKm = 0.0;
            latest.calibLiters = 0.0;
            latest.gpsEstimatedLiters = 0.0;
            latest.usingGpsFuelFallback = false;
            latest.avgL100 = 0.0;
        }
        persistStatsNow();
        notifyListener();
    }

    public void persistStatsNow() {
        double km, lit, cKm, cLit, gLit;
        synchronized (statsLock) {
            km = latest.totalKm;
            lit = latest.totalLiters;
            cKm = latest.calibKm;
            cLit = latest.calibLiters;
            gLit = latest.gpsEstimatedLiters;
        }
        prefs.edit()
                .putLong(KEY_TOTAL_KM, Double.doubleToRawLongBits(km))
                .putLong(KEY_TOTAL_LITERS, Double.doubleToRawLongBits(lit))
                .putLong(KEY_CALIB_KM, Double.doubleToRawLongBits(cKm))
                .putLong(KEY_CALIB_LITERS, Double.doubleToRawLongBits(cLit))
                .putLong(KEY_GPS_EST_LITERS, Double.doubleToRawLongBits(gLit))
                .apply();
        lastPersistMs = SystemClock.elapsedRealtime();
    }

    public void start() {
        synchronized (INSTANCE_LOCK) {
            if (activeInstance != null && activeInstance != this) {
                Log.i(TAG, "Stopping previous ObdBridgeManager instance before starting new one");
                activeInstance.stopAndJoin();
            }
            if (running) return;
            activeInstance = this;
            running = true;
            sleeping = false;
            startedElapsedMs = SystemClock.elapsedRealtime();
            notifyListener();
            tcpThread = new Thread(this::tcpServerLoop, "OBD-TcpBridge");
            pollerThread = new Thread(this::pollLoop, "OBD-Poller");
            tcpThread.start();
            pollerThread.start();
        }
    }

    public void stop() {
        running = false;
        persistStatsNow();
        closeActiveSpp();
        try { if (tcpServer != null) tcpServer.close(); } catch (Throwable ignored) {}
        if (pollerThread != null) pollerThread.interrupt();
        if (tcpThread != null) tcpThread.interrupt();
    }

    private void stopAndJoin() {
        stop();
        try {
            if (pollerThread != null && pollerThread != Thread.currentThread()) {
                pollerThread.join(1800);
            }
            if (tcpThread != null && tcpThread != Thread.currentThread()) {
                tcpThread.join(600);
            }
        } catch (Throwable ignored) {}
    }

    private long startedElapsedMs = 0L;

    public void forceReconnect() {
        Log.i(TAG, "Manual/forced OBD reconnect requested");
        sleeping = false;
        refreshObdMacFromBtConf();
        closeActiveSpp();
        if (pollerThread != null) pollerThread.interrupt();
    }

    public void onActivityResumed() {
        sleeping = false;
        refreshObdMacFromBtConf();
    }

    /**
     * Called on ACC sleep (ACTION_SCREEN_OFF): saves stats and cleanly closes SPP so constant-+12V ELM327 never hangs.
     */
    public void onAccSleep() {
        Log.i(TAG, "ACC sleep detected -> saving fuel stats & closing SPP cleanly");
        sleeping = true;
        latest.ecuReady = false;
        latest.connecting = true;
        persistStatsNow();
        closeActiveSpp();
        if (pollerThread != null) pollerThread.interrupt();
    }

    /**
     * Called on ACC wake (ACTION_SCREEN_ON): debounced and preserves already-live ECU link!
     */
    public void onAccWake() {
        long now = SystemClock.elapsedRealtime();
        boolean wasSleeping = sleeping;
        sleeping = false;
        if (lastWakeMs > 0L && (now - lastWakeMs) < 20_000L && !wasSleeping) {
            return;
        }
        lastWakeMs = now;
        if (!externalClientActive && (!latest.ecuReady || wasSleeping)) {
            Log.i(TAG, "ACC wake detected -> refreshing OBD SPP session");
            refreshObdMacFromBtConf();
            latest.ecuReady = false;
            latest.connecting = true;
            notifyListener();
            closeActiveSpp();
            if (pollerThread != null) pollerThread.interrupt();
        }
    }

    /**
     * Auto-discovers paired OBD-II adapter MAC from world-readable /data/goc/bt_conf.ini
     * (written by sdsdk968 when any OBDII / ELM327 / Vgate / V-LINK adapter is paired),
     * so even re-pairing or swapping OBD adapters works automatically without manual config!
     */
    private void refreshObdMacFromBtConf() {
        if (manualMacOverride != null && manualMacOverride.length() == 12) {
            obdMac = manualMacOverride;
            return;
        }
        java.io.BufferedReader br = null;
        try {
            java.io.File f = new java.io.File("/data/goc/bt_conf.ini");
            if (!f.canRead()) return;
            br = new java.io.BufferedReader(new java.io.FileReader(f));
            java.util.Map<String, String> addrs = new java.util.HashMap<>();
            java.util.Map<String, String> names = new java.util.HashMap<>();
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if (k.startsWith("addr") && v.length() == 12) {
                    addrs.put(k.substring(4), v.toUpperCase(Locale.US));
                } else if (k.startsWith("name") && !v.isEmpty()) {
                    names.put(k.substring(4), v);
                }
            }
            for (java.util.Map.Entry<String, String> e : names.entrySet()) {
                String nm = e.getValue().toUpperCase(Locale.US);
                if (nm.contains("OBD") || nm.contains("ELM") || nm.contains("V-LINK")
                        || nm.contains("VLINK") || nm.contains("VGATE") || nm.contains("KONNWEI")) {
                    String foundMac = addrs.get(e.getKey());
                    if (foundMac != null && foundMac.length() == 12 && !foundMac.equals(obdMac)) {
                        Log.i(TAG, "Auto-detected paired OBDII MAC from bt_conf.ini: " + foundMac + " (" + e.getValue() + ")");
                        obdMac = foundMac;
                    }
                    return;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Reads the paired phone display name from /data/goc/bt_conf.ini ([LASTDEV] -> nameN)
     * so BT Music tab shows the paired phone name immediately after reboot.
     */
    public static String readLastPhoneNameFromBtConf() {
        java.io.BufferedReader br = null;
        try {
            java.io.File f = new java.io.File("/data/goc/bt_conf.ini");
            if (!f.canRead()) return "";
            br = new java.io.BufferedReader(new java.io.FileReader(f));
            java.util.Map<String, String> addrs = new java.util.HashMap<>();
            java.util.Map<String, String> names = new java.util.HashMap<>();
            String lastAddr = "";
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if ("addr".equals(k) && v.length() == 12) {
                    lastAddr = v.toUpperCase(Locale.US);
                } else if (k.startsWith("addr") && v.length() == 12) {
                    addrs.put(k.substring(4), v.toUpperCase(Locale.US));
                } else if (k.startsWith("name") && !v.isEmpty()) {
                    names.put(k.substring(4), v);
                }
            }
            for (java.util.Map.Entry<String, String> e : addrs.entrySet()) {
                String mac = e.getValue();
                String nm = names.get(e.getKey());
                if (nm == null || nm.isEmpty()) continue;
                if (!lastAddr.isEmpty() && lastAddr.equals(mac) && !nm.toUpperCase(Locale.US).contains("OBD")) {
                    return nm;
                }
            }
            for (java.util.Map.Entry<String, String> e : names.entrySet()) {
                String nm = e.getValue();
                if (!nm.toUpperCase(Locale.US).contains("OBD") && !nm.toUpperCase(Locale.US).contains("ELM")) {
                    return nm;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) {}
            }
        }
        return "";
    }

    /**
     * Writes a raw Goodocom/SD-968 AT# command to /dev/goc_serial (used ONLY for explicit AVRCP music keys).
     */
    public static boolean sendGocSerialCmd(String atCmd) {
        java.io.FileOutputStream fos = null;
        try {
            fos = new java.io.FileOutputStream("/dev/goc_serial");
            fos.write((atCmd + "\r\n").getBytes(StandardCharsets.US_ASCII));
            fos.flush();
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "goc_serial cmd failed (" + atCmd + "): " + e.getMessage());
            return false;
        } finally {
            if (fos != null) {
                try { fos.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Exact reverse-engineered sdsdk968 /dev/socket/goc_spp protocol (sub_97c0 @ 0x0097e8):
     * - sdsdk968 checks `cmp r1, #0xc` (exact 12-byte MAC length, WITHOUT \r\n!).
     * - Sending 14 bytes (MAC + \r\n) failed `r1 == 12`, skipping `bt_spp_connect` (0x18b9c) after reboot!
     * - Sending AT#SP on /dev/goc_serial triggered Apple iAP and reset HFP / killed sdsdk968!
     * - Sending EXACT 12 ASCII bytes of MAC triggers native RFCOMM SPP connect cleanly with zero HFP impact!
     */
    private LocalSocket openSppLink() throws Exception {
        synchronized (sppConnectGate) {
            refreshObdMacFromBtConf();
            String targetMac = obdMac;
            if (targetMac == null || targetMac.length() != 12) {
                throw new Exception("OBDII MAC not paired in bt_conf.ini or configured in settings");
            }
            LocalSocket sock = new LocalSocket();
            sock.connect(new LocalSocketAddress("/dev/socket/goc_spp", LocalSocketAddress.Namespace.FILESYSTEM));
            sock.setSoTimeout(1800);
            OutputStream out = sock.getOutputStream();
            // MUST be exact 12 ASCII bytes (no \r, no \n) so sdsdk968 sub_97c0 matches `cmp r1, #0xc`!
            out.write(targetMac.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            Log.i(TAG, "Sent exact 12-byte OBD SPP connect to /dev/socket/goc_spp: " + targetMac);
            // Wait 4.5s so sdsdk968 completes RFCOMM SPP paging (`spp_handle > 0`) before first ELM327 AT command
            Thread.sleep(4500);
            return sock;
        }
    }

    private void closeActiveSpp() {
        synchronized (sppLock) {
            if (activeSppSocket != null) {
                try { activeSppSocket.close(); } catch (Throwable ignored) {}
                activeSppSocket = null;
            }
            if (activeBridgeSpp != null) {
                try { activeBridgeSpp.close(); } catch (Throwable ignored) {}
                activeBridgeSpp = null;
            }
            if (activeBridgeClient != null) {
                try { activeBridgeClient.close(); } catch (Throwable ignored) {}
                activeBridgeClient = null;
            }
        }
    }

    private void tcpServerLoop() {
        try {
            tcpServer = new ServerSocket(TCP_BRIDGE_PORT, 2, InetAddress.getByName("127.0.0.1"));
            Log.i(TAG, "TCP OBD Bridge listening on 127.0.0.1:" + TCP_BRIDGE_PORT);
            while (running) {
                Socket client = tcpServer.accept();
                Log.i(TAG, "External OBD client connected (Car Scanner)");
                externalClientActive = true;
                latest.bridgeBusy = true;
                persistStatsNow();
                notifyListener();

                closeActiveSpp();
                Thread.sleep(300);

                LocalSocket spp = null;
                try {
                    synchronized (sppLock) {
                        activeBridgeClient = client;
                    }
                    spp = openSppLink();
                    synchronized (sppLock) {
                        if (!running || sleeping) {
                            spp.close();
                            client.close();
                            continue;
                        }
                        activeBridgeSpp = spp;
                    }
                    spp.setSoTimeout(0);
                    client.setTcpNoDelay(true);

                    final InputStream sppIn = spp.getInputStream();
                    final OutputStream sppOut = spp.getOutputStream();
                    final InputStream cliIn = client.getInputStream();
                    final OutputStream cliOut = client.getOutputStream();

                    Thread t1 = new Thread(() -> pipeStream(sppIn, cliOut), "OBD-SppToTcp");
                    t1.start();
                    pipeStream(cliIn, sppOut);
                    try { spp.close(); } catch (Throwable ignored) {}
                    t1.join(1000);
                } catch (Throwable e) {
                    Log.w(TAG, "Bridge session error: " + e.getMessage());
                } finally {
                    synchronized (sppLock) {
                        activeBridgeSpp = null;
                        activeBridgeClient = null;
                    }
                    try { if (spp != null) spp.close(); } catch (Throwable ignored) {}
                    try { client.close(); } catch (Throwable ignored) {}
                    externalClientActive = false;
                    latest.bridgeBusy = false;
                    lastSampleMs = 0L;
                    notifyListener();
                    Log.i(TAG, "External OBD client disconnected; resuming fuel computer");
                }
            }
        } catch (Throwable e) {
            if (running) Log.w(TAG, "TCP bridge stopped: " + e.getMessage());
        }
    }

    private static void pipeStream(InputStream in, OutputStream out) {
        byte[] buf = new byte[512];
        try {
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (Throwable ignored) {}
    }

    private void pollLoop() {
        while (running) {
            if (externalClientActive || sleeping) {
                sleepQuiet(1500);
                continue;
            }
            LocalSocket spp = null;
            try {
                latest.connecting = true;
                notifyListener();
                spp = openSppLink();
                synchronized (sppLock) {
                    if (!running || externalClientActive || sleeping) {
                        spp.close();
                        continue;
                    }
                    activeSppSocket = spp;
                }
                InputStream in = spp.getInputStream();
                OutputStream out = spp.getOutputStream();

                String id = "";
                for (int tries = 0; tries < 4 && running && !externalClientActive && !sleeping; tries++) {
                    id = sendCmd(in, out, tries == 1 ? "ATZ" : "ATI", 3200);
                    if (id.toUpperCase(Locale.US).contains("ELM") || id.contains(">")) break;
                    sleepQuiet(1800);
                }
                if (!id.toUpperCase(Locale.US).contains("ELM") && !id.contains(">")) {
                    throw new Exception("No ELM327 response: " + id);
                }

                sendCmd(in, out, "ATE0", 1500);
                sendCmd(in, out, "ATL0", 1500);
                sendCmd(in, out, "ATS0", 1500);
                sendCmd(in, out, "ATSP0", 1500);

                latest.connected = true;
                latest.connecting = true; // waiting for ECU lock -> yellow
                readVoltage(in, out);
                notifyListener();

                // Initial ECU handshake (Honda ISO 9141-2 5-baud BUS INIT takes ~4-6s)
                boolean locked = handshakeEcu(in, out);
                latest.ecuReady = locked;
                latest.connecting = !locked;
                if (locked) {
                    readSlowPids(in, out);
                }
                lastSampleMs = SystemClock.elapsedRealtime();
                notifyListener();

                int cycle = 0;
                int ecuRetryFailCount = 0;
                int consecutiveRpmMisses = 0;
                while (running && !externalClientActive && !sleeping) {
                    // 1. Battery voltage every 6 cycles (~6 sec)
                    if (cycle % 6 == 0) {
                        if (!readVoltage(in, out)) throw new Exception("Lost ELM327 link");
                    }

                    // 2. If ECU is not locked yet (ignition was OFF, then turned ON), re-handshake cleanly!
                    if (!latest.ecuReady) {
                        if (cycle % 4 == 0) {
                            boolean ok = handshakeEcu(in, out);
                            if (ok) {
                                ecuRetryFailCount = 0;
                                consecutiveRpmMisses = 0;
                                latest.ecuReady = true;
                                latest.connecting = false;
                                readSlowPids(in, out);
                                lastSampleMs = SystemClock.elapsedRealtime();
                            } else {
                                ecuRetryFailCount++;
                                latest.connecting = true;
                                // Periodically reset ELM327 if stuck after many failed ignition-off polls
                                if (ecuRetryFailCount >= 12) {
                                    throw new Exception("Refresh ELM327 session");
                                }
                            }
                        }
                        notifyListener();
                        cycle++;
                        sleepQuiet(700);
                        continue;
                    }

                    // 3. Coolant Temp (0105) & Intake Air Temp (010F) every 5 cycles (~5 sec)
                    if (cycle % 5 == 0) {
                        readSlowPids(in, out);
                    }

                    // 4. Fast fuel & speed loop (~1 Hz): RPM (010C) + MAP (010B) + Speed (010D)
                    if (latest.ecuReady && !externalClientActive && !sleeping) {
                        String rpmResp = sendCmd(in, out, "010C", 2200);
                        int rpm = parseRpm(rpmResp);
                        if (rpm < 0) {
                            consecutiveRpmMisses++;
                            if (isEcuLost(rpmResp) && consecutiveRpmMisses >= 3) {
                                Log.i(TAG, "ECU connection lost after 3 misses on 010C: " + rpmResp);
                                latest.ecuReady = false;
                                latest.connecting = true;
                                latest.rpm = 0;
                                latest.instantLph = 0f;
                                latest.instantL100 = 0f;
                                persistStatsNow();
                                notifyListener();
                                cycle++;
                                sleepQuiet(700);
                                continue;
                            }
                            cycle++;
                            sleepQuiet(400);
                            continue;
                        }
                        consecutiveRpmMisses = 0;
                        int mapKpa = parseSingleByte(sendCmd(in, out, "010B", 2000), "410B");
                        int spdKmh = parseSingleByte(sendCmd(in, out, "010D", 2000), "410D");

                        long nowMs = SystemClock.elapsedRealtime();
                        double dtSec = lastSampleMs > 0 ? (nowMs - lastSampleMs) / 1000.0 : 0.0;
                        lastSampleMs = nowMs;
                        if (dtSec < 0.05 || dtSec > 6.0) dtSec = 0.0;

                        if (rpm >= 0) latest.rpm = rpm;
                        if (spdKmh >= 0) {
                            latest.ecuSpeedKmh = spdKmh;
                            latest.lastSpeedMs = nowMs;
                        }

                        // Speed-Density Fuel Rate calculation (g/s -> L/h) with VE(MAP,RPM) curve for K20A RN3
                        double lph = 0.0;
                        double ve = 0.0;
                        if (rpm > 150 && mapKpa > 0) {
                            // Deceleration fuel cut-off (closed throttle in gear): at >1200 rpm Honda PGM-FI
                            // cuts injection; MAP falls to <=22 kPa (idle air spread over higher rpm).
                            if (rpm > 1200 && mapKpa <= 22 && spdKmh > 15) {
                                lph = 0.0;
                            } else {
                                double iatK = Math.max(230.0, lastIatC + 273.15);
                                ve = veK20A(mapKpa, rpm);
                                double mafEstGs = ((double) rpm * (double) mapKpa / iatK) * engineVolL * ve * 0.02904;
                                double enrich = enrichmentFactor(latest.fuelSys, latest.coolantTempC, mapKpa);
                                double trimMul = 1.0 + fuelTrimPct / 100.0;
                                lph = mafEstGs * 0.3287 * enrich * trimMul; // 3600 / (14.7 * 745)
                            }
                        }
                        if (mapKpa >= 0) latest.mapKpa = mapKpa;
                        latest.iatC = lastIatC;
                        latest.ve = (float) ve;
                        latest.instantLph = (float) lph;
                        latest.instantL100 = (spdKmh >= 5 && lph > 0.0)
                                ? (float) Math.min(99.9, (lph / spdKmh) * 100.0)
                                : 0f;

                        // Accumulate persistent long-term stats whenever engine is running
                        if (dtSec > 0.0 && rpm > 150) {
                            double dLiters = lph * (dtSec / 3600.0);
                            double effSpdKmh = 0.0;
                            if (spdKmh > 0) {
                                boolean freshGps = (nowMs - lastGpsFixMs) <= 2500L
                                        && lastGpsAccM < 20f
                                        && lastGpsSpeedKmh >= 2.0f
                                        && Math.abs(lastGpsSpeedKmh - spdKmh) <= 5.5f;
                                // Prefer exact float GNSS Doppler speed; otherwise add +0.45 km/h to compensate PID 010D byte floor()
                                effSpdKmh = freshGps ? lastGpsSpeedKmh : (spdKmh + 0.45);
                            }
                            double dKm = effSpdKmh * (dtSec / 3600.0);
                            synchronized (statsLock) {
                                latest.totalLiters += dLiters;
                                latest.totalKm += dKm;
                                latest.calibLiters += dLiters;
                                latest.calibKm += dKm;
                                latest.usingGpsFuelFallback = false;
                                recomputeAvgLocked();
                            }
                            if (nowMs - lastPersistMs >= 15_000L) {
                                persistStatsNow();
                            }
                        }
                    }

                    notifyListener();
                    cycle++;
                    sleepQuiet(500);
                }
            } catch (Throwable e) {
                Log.d(TAG, "OBD poll retry: " + e.getMessage());
            } finally {
                closeActiveSpp();
                latest.connected = false;
                latest.connecting = false;
                latest.ecuReady = false;
                latest.rpm = 0;
                latest.ecuSpeedKmh = 0;
                latest.lastSpeedMs = 0L;
                latest.instantLph = 0f;
                latest.instantL100 = 0f;
                latest.milOn = false;
                latest.dtcCount = 0;
                lastSampleMs = 0L;
                persistStatsNow();
                notifyListener();
            }
            sleepQuiet(10_000);
        }
    }

    private void recomputeAvgLocked() {
        if (latest.totalKm >= 0.2) {
            latest.avgL100 = Math.min(99.9, (latest.totalLiters / latest.totalKm) * 100.0);
        } else {
            latest.avgL100 = 0.0;
        }
    }

    private boolean readVoltage(InputStream in, OutputStream out) {
        try {
            String vResp = sendCmd(in, out, "ATRV", 2500);
            Matcher m = VOLT_PATTERN.matcher(vResp);
            if (m.find()) {
                latest.voltage = Float.parseFloat(m.group(1));
                latest.voltageSampleSeq++;
                return true;
            }
            return vResp.contains(">");
        } catch (Throwable e) {
            return false;
        }
    }

    /**
     * Cleanly closes stale ISO-9141 session (ATPC), resets auto-protocol (ATSP0),
     * and waits full deadline (up to 12s) for Honda 5-baud BUS INIT + 4100 response.
     */
    private boolean handshakeEcu(InputStream in, OutputStream out) throws Exception {
        sendCmd(in, out, "ATPC", 1500);
        sendCmd(in, out, "ATSP0", 1500);
        String r0100 = sendCmd(in, out, "0100", 12000);
        String clean = r0100.replaceAll("[^0-9A-Fa-f]", "").toUpperCase(Locale.US);
        boolean ok = clean.contains("4100");
        Log.i(TAG, "ECU handshake 0100 -> " + r0100 + " (ok=" + ok + ")");
        return ok;
    }

    private boolean readSlowPids(InputStream in, OutputStream out) throws Exception {
        String coolResp = sendCmd(in, out, "0105", 2500);
        int cool = parseSingleByte(coolResp, "4105");
        if (cool >= 0) {
            latest.coolantTempC = cool - 40;
            latest.coolantSampleSeq++;
            int iat = parseSingleByte(sendCmd(in, out, "010F", 2000), "410F");
            if (iat >= 0) lastIatC = iat - 40;
            // Fuel system status (open/closed loop) for warm-up enrichment (0100=BE.. -> 0103 supported)
            int fs = parseSingleByte(sendCmd(in, out, "0103", 2000), "4103");
            if (fs >= 0) latest.fuelSys = fs;
            // Check Engine MIL status & DTC count (PID 0101 byte A: bit7=MIL, bits0..6=DTC count)
            int[] mil = parseMilStatus(sendCmd(in, out, "0101", 2000));
            if (mil != null) {
                latest.milOn = mil[0] != 0;
                latest.dtcCount = mil[1];
                latest.milSampleSeq++;
            }
            return true;
        }
        if (isEcuLost(coolResp)) {
            Log.i(TAG, "ECU lost on 0105: " + coolResp);
            return false;
        }
        return true;
    }

    /** Parses PID 0101 response (`4101 AA ...`): returns {milOn (0/1), dtcCount (0..127)} or null if invalid. */
    public static int[] parseMilStatus(String resp) {
        int a = parseSingleByte(resp, "4101");
        if (a < 0) return null;
        return new int[]{(a & 0x80) != 0 ? 1 : 0, a & 0x7F};
    }

    private static boolean isEcuLost(String resp) {
        if (resp == null || resp.isEmpty()) return true;
        String u = resp.toUpperCase(Locale.US);
        return u.contains("UNABLE") || u.contains("NO DATA") || u.contains("ERROR") || u.contains("STOPPED");
    }

    private String sendCmd(InputStream in, OutputStream out, String cmd, int timeoutMs) throws Exception {
        // Drain any stale leftover bytes from previous timeout so stream never desyncs
        try {
            int avail = in.available();
            if (avail > 0) {
                byte[] trash = new byte[Math.min(avail, 512)];
                in.read(trash);
            }
        } catch (Throwable ignored) {}

        out.write((cmd + "\r").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        StringBuilder sb = new StringBuilder();
        byte[] buf = new byte[256];
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline && running && !externalClientActive) {
            try {
                int n = in.read(buf);
                if (n < 0) throw new Exception("SPP EOF");
                if (n == 0) continue;
                sb.append(new String(buf, 0, n, StandardCharsets.US_ASCII));
                if (sb.indexOf(">") >= 0) break;
            } catch (java.io.IOException e) {
                String msg = e.getMessage() != null ? e.getMessage().toLowerCase(Locale.US) : "";
                boolean isTimeout = (e instanceof java.net.SocketTimeoutException)
                        || (e instanceof java.io.InterruptedIOException)
                        || msg.contains("try again")
                        || msg.contains("timed out")
                        || msg.contains("timeout")
                        || msg.contains("eagain");
                if (!isTimeout) throw e;
                // Keep waiting until full deadline! Crucial for Honda ISO-9141 "BUS INIT: ..." (~5s)
                if (sb.indexOf(">") >= 0) break;
            }
        }
        return sb.toString().replace("\r", " ").replace("\n", " ").trim();
    }

    private static int parseSingleByte(String resp, String prefixHex) {
        String clean = resp.replaceAll("[^0-9A-Fa-f]", "").toUpperCase(Locale.US);
        int idx = clean.indexOf(prefixHex);
        if (idx >= 0 && clean.length() >= idx + prefixHex.length() + 2) {
            try {
                return Integer.parseInt(clean.substring(idx + prefixHex.length(), idx + prefixHex.length() + 2), 16);
            } catch (Throwable ignored) {}
        }
        return -1;
    }

    private static int parseRpm(String resp) {
        String clean = resp.replaceAll("[^0-9A-Fa-f]", "").toUpperCase(Locale.US);
        int idx = clean.indexOf("410C");
        if (idx >= 0 && clean.length() >= idx + 8) {
            try {
                int a = Integer.parseInt(clean.substring(idx + 4, idx + 6), 16);
                int b = Integer.parseInt(clean.substring(idx + 6, idx + 8), 16);
                return ((a * 256) + b) / 4;
            } catch (Throwable ignored) {}
        }
        return -1;
    }

    private void notifyListener() {
        ObdListener l = listener;
        if (l == null) return;
        final ObdData snap = new ObdData();
        synchronized (statsLock) {
            snap.connected = latest.connected;
            snap.connecting = latest.connecting;
            snap.bridgeBusy = latest.bridgeBusy;
            snap.ecuReady = latest.ecuReady;
            snap.voltage = latest.voltage;
            snap.coolantTempC = latest.coolantTempC;
            snap.rpm = latest.rpm;
            snap.ecuSpeedKmh = latest.ecuSpeedKmh;
            snap.instantLph = latest.instantLph;
            snap.instantL100 = latest.instantL100;
            snap.totalKm = latest.totalKm;
            snap.totalLiters = latest.totalLiters;
            snap.avgL100 = latest.avgL100;
            snap.engineVolL = latest.engineVolL;
            snap.mapKpa = latest.mapKpa;
            snap.iatC = latest.iatC;
            snap.ve = latest.ve;
            snap.fuelSys = latest.fuelSys;
            snap.fuelTrimPct = latest.fuelTrimPct;
            snap.lastSpeedMs = latest.lastSpeedMs;
            snap.calibKm = latest.calibKm;
            snap.calibLiters = latest.calibLiters;
            snap.milOn = latest.milOn;
            snap.dtcCount = latest.dtcCount;
            snap.coolantSampleSeq = latest.coolantSampleSeq;
            snap.voltageSampleSeq = latest.voltageSampleSeq;
            snap.milSampleSeq = latest.milSampleSeq;
            snap.gpsEstimatedLiters = latest.gpsEstimatedLiters;
            snap.usingGpsFuelFallback = latest.usingGpsFuelFallback;
            snap.gpsFallbackRateL100 = latest.gpsFallbackRateL100;
        }
        mainHandler.post(() -> l.onObdUpdated(snap));
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) {}
    }
}
