package com.kc97.carlauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetFileDescriptor;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.tts.TextToSpeech;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Offline + 1-tap GitHub-updatable "Safe City" Speed Camera manager for Kyrgyzstan (Chuy + Bishkek + Issyk-Kul).
 * Supports standard SpeedCamOnLine / Navitel CSV format:
 *   IDX,X(lon),Y(lat),TYPE,SPEED,DIRTYPE,DIRECTION
 * Features:
 * - Direction-aware 420m lookahead (ignores opposite-lane cameras).
 * - Configurable alert margin (default +9 km/h -> warns at 69 km/h for a 60 km/h zone, before KG 71 km/h fine!).
 * - Russian Android TTS voice warning with automatic crisp ToneGenerator fallback + AudioFocus music ducking.
 * - 1-tap GitHub sync + 1-tap "+ Camera" user additions + custom SpeedCam.txt drop-in support.
 */
public class SpeedCameraManager {
    private static final String TAG = "KC97_CAM";
    private static final String PREFS = "kc97_speedcam";
    private static final String KEY_MARGIN = "overspeed_margin";
    private static final String KEY_AUDIO = "audio_enabled";
    private static final String KEY_VOICE = "voice_enabled";
    private static final String KEY_VOICE_PACK = "voice_pack";

    public static final String VOICE_ALISA = "alisa";
    public static final String VOICE_SOFT = "soft";
    public static final String VOICE_DMITRY = "dmitry";

    public static final String GITHUB_RAW_URL =
            "https://raw.githubusercontent.com/Kreativbala/Carlauncher-_kc97/main/cameras/speedcam_kg.txt";

    public static class SpeedCamera {
        public final int id;
        public final double lat;
        public final double lon;
        public final int type;
        public final int speedLimit;
        public final int dirType;   // 0=all, 1=one-way (direction), 2=two-way (direction & +180)
        public final int direction; // 0..359 deg

        public SpeedCamera(int id, double lat, double lon, int type, int speedLimit, int dirType, int direction) {
            this.id = id;
            this.lat = lat;
            this.lon = lon;
            this.type = type;
            this.speedLimit = speedLimit;
            this.dirType = dirType;
            this.direction = direction;
        }
    }

    public static class CameraAlert {
        public final SpeedCamera camera;
        public final int distanceMeters;
        public final boolean overspeed;

        public CameraAlert(SpeedCamera camera, int distanceMeters, boolean overspeed) {
            this.camera = camera;
            this.distanceMeters = distanceMeters;
            this.overspeed = overspeed;
        }
    }

    public interface UpdateCallback {
        void onComplete(boolean success, String message, int totalCount);
    }

    private final Context ctx;
    private final SharedPreferences prefs;
    private final AudioManager audioManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final File cacheDir;
    private final File mainDbFile;
    private final File userDbFile;
    private final File customDbFile;
    private final File ignoredDbFile;

    // Suppress duplicate poles on multi-camera "Safe City" intersections (4-6 poles within ~160m)
    private static final double INTERSECTION_CLUSTER_RADIUS_M = 190.0;
    private static final long MIN_ADVANCE_GAP_MS = 16_000L;

    public static class IgnoredEntry {
        public final double lat, lon;
        public final int dirType, direction;
        public IgnoredEntry(double lat, double lon, int dirType, int direction) {
            this.lat = lat; this.lon = lon; this.dirType = dirType; this.direction = direction;
        }
    }

    private volatile List<SpeedCamera> cameras = Collections.emptyList();
    private volatile String lastDbSource = "apk";
    private volatile long lastDbEpoch = 0L;
    private volatile int ignoredCount = 0;
    private volatile int userCameraCount = 0;
    private final Map<Integer, Long> lastSpokenMs = new HashMap<>();
    private final Map<Integer, Long> lastAdvanceSpokenMs = new HashMap<>();
    private final Object audioPlayLock = new Object();
    private long lastAnyAdvanceMs = 0L;
    private int lastAnyAdvanceLimit = -1;
    private volatile boolean audioCurrentlyPlaying = false;

    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private volatile int overspeedMargin;
    private volatile boolean audioEnabled;
    private volatile boolean voiceEnabled;
    private volatile String voicePack = VOICE_ALISA;

    public SpeedCameraManager(Context context) {
        this.ctx = context.getApplicationContext();
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.audioManager = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);

        this.overspeedMargin = prefs.getInt(KEY_MARGIN, 9); // KG default: 60 -> warn at 69 km/h (fine at 71)
        this.audioEnabled = prefs.getBoolean(KEY_AUDIO, true);
        this.voiceEnabled = prefs.getBoolean(KEY_VOICE, true);
        this.voicePack = normalizeVoicePack(prefs.getString(KEY_VOICE_PACK, VOICE_ALISA));

        File ext = new File(Environment.getExternalStorageDirectory(), "KC97MapCache");
        if (!ext.exists()) ext.mkdirs();
        cacheDir = (ext.exists() && ext.canRead()) ? ext : ctx.getFilesDir();
        mainDbFile = new File(cacheDir, "speedcam_kg.txt");
        userDbFile = new File(cacheDir, "user_cameras.txt");
        customDbFile = new File(cacheDir, "speedcam_custom.txt");
        ignoredDbFile = new File(cacheDir, "ignored_cameras.txt");

        reloadCameras();
        initTts();
    }

    private void initTts() {
        try {
            tts = new TextToSpeech(ctx, status -> {
                if (status == TextToSpeech.SUCCESS && tts != null) {
                    int res = tts.setLanguage(new Locale("ru", "RU"));
                    ttsReady = (res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED);
                    if (ttsReady) {
                        tts.setSpeechRate(1.08f);
                    }
                    Log.i(TAG, "TTS initialized, Russian ready=" + ttsReady);
                }
            });
        } catch (Throwable e) {
            Log.w(TAG, "TTS unavailable, will use crisp tone fallback");
            ttsReady = false;
        }
    }

    public int getOverspeedMargin() { return overspeedMargin; }
    public boolean isAudioEnabled() { return audioEnabled; }
    public boolean isVoiceEnabled() { return voiceEnabled; }
    public String getVoicePack() { return voicePack != null ? voicePack : VOICE_ALISA; }
    public int getCameraCount() { return cameras.size(); }
    public List<SpeedCamera> getCameras() { return cameras; }
    public String getLastDbSource() { return lastDbSource; }
    public long getLastDbEpoch() { return lastDbEpoch; }
    public int getIgnoredCount() { return ignoredCount; }
    public int getUserCameraCount() { return userCameraCount; }

    private static String normalizeVoicePack(String pack) {
        if (VOICE_SOFT.equals(pack) || VOICE_DMITRY.equals(pack)) return pack;
        return VOICE_ALISA;
    }

    public String getVoicePackLabel() {
        String p = getVoicePack();
        if (VOICE_SOFT.equals(p)) return "👩 Светлана (мягкий)";
        if (VOICE_DMITRY.equals(p)) return "👨 Дмитрий (мужской)";
        return "👩 Алиса (бодрый)";
    }

    public void setVoicePack(String pack) {
        voicePack = normalizeVoicePack(pack);
        prefs.edit().putString(KEY_VOICE_PACK, voicePack).apply();
    }

    public void setOverspeedMargin(int margin) {
        overspeedMargin = Math.max(0, Math.min(20, margin));
        prefs.edit().putInt(KEY_MARGIN, overspeedMargin).apply();
    }

    public void setAudioEnabled(boolean on) {
        audioEnabled = on;
        prefs.edit().putBoolean(KEY_AUDIO, on).apply();
    }

    public void setVoiceEnabled(boolean on) {
        voiceEnabled = on;
        prefs.edit().putBoolean(KEY_VOICE, on).apply();
    }

    public void reloadCameras() {
        List<SpeedCamera> sdList = new ArrayList<>();
        long sdEpoch = 0L;
        if (mainDbFile.exists() && mainDbFile.length() > 40) {
            sdEpoch = parseFileInto(mainDbFile, sdList, 0);
            if (sdEpoch <= 0L) sdEpoch = mainDbFile.lastModified() / 1000L;
        }
        List<SpeedCamera> assetList = new ArrayList<>();
        long assetEpoch = 0L;
        if (ctx != null) {
            try (InputStream is = ctx.getAssets().open("speedcam_kg.txt")) {
                assetEpoch = parseStreamInto(is, assetList, 0);
            } catch (Throwable e) {
                Log.w(TAG, "Asset speedcam_kg.txt missing: " + e.getMessage());
            }
        }
        List<SpeedCamera> loaded = new ArrayList<>();
        // Always select whichever camera database has the fresher # DB_EPOCH timestamp header!
        boolean useSd = !sdList.isEmpty() && (assetList.isEmpty()
                || (sdEpoch > 0L && assetEpoch > 0L ? sdEpoch > assetEpoch : sdList.size() > assetList.size()));
        if (useSd) {
            loaded.addAll(sdList);
            lastDbSource = "sdcard";
            lastDbEpoch = sdEpoch;
        } else {
            loaded.addAll(assetList);
            lastDbSource = "apk";
            lastDbEpoch = assetEpoch;
        }

        // 2. Merge optional custom SpeedCamOnLine export (/sdcard/KC97MapCache/speedcam_custom.txt)
        if (customDbFile.exists() && customDbFile.length() > 20) {
            parseFileInto(customDbFile, loaded, 100000);
        }
        // 3. Merge user-added in-car cameras (/sdcard/KC97MapCache/user_cameras.txt)
        int beforeUser = loaded.size();
        if (userDbFile.exists() && userDbFile.length() > 10) {
            parseFileInto(userDbFile, loaded, 200000);
        }
        userCameraCount = Math.max(0, loaded.size() - beforeUser);

        // 4. Filter out user-marked "Камеры здесь нет" false/removed cameras (/sdcard/KC97MapCache/ignored_cameras.txt)
        List<IgnoredEntry> ignored = loadIgnoredEntries();
        ignoredCount = ignored.size();
        if (!ignored.isEmpty()) {
            List<SpeedCamera> filtered = new ArrayList<>(loaded.size());
            for (int i = 0; i < loaded.size(); i++) {
                SpeedCamera c = loaded.get(i);
                if (!isCameraIgnored(c, ignored)) {
                    filtered.add(c);
                }
            }
            loaded = filtered;
        }

        cameras = Collections.unmodifiableList(loaded);
        Log.i(TAG, "Loaded total speed cameras: " + cameras.size()
                + " (source=" + lastDbSource + ", ignored=" + ignoredCount + ")");
    }

    /** Reloads voice/margin preferences from SharedPreferences + reloads camera & ignored lists after backup restore. */
    public void reloadPreferencesAndCameras() {
        if (prefs != null) {
            overspeedMargin = Math.max(0, Math.min(20, prefs.getInt(KEY_MARGIN, 9)));
            audioEnabled = prefs.getBoolean(KEY_AUDIO, true);
            voiceEnabled = prefs.getBoolean(KEY_VOICE, true);
            voicePack = normalizeVoicePack(prefs.getString(KEY_VOICE_PACK, VOICE_ALISA));
        }
        reloadCameras();
    }

    private List<IgnoredEntry> loadIgnoredEntries() {
        return loadIgnoredEntriesFromFile(ignoredDbFile);
    }

    /** Resilient per-line parser for ignored_cameras.txt: a malformed line is skipped without aborting later lines. */
    public static List<IgnoredEntry> loadIgnoredEntriesFromFile(File file) {
        List<IgnoredEntry> out = new ArrayList<>();
        if (file == null || !file.exists() || file.length() < 8) return out;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split(",");
                if (p.length >= 4) {
                    try {
                        double lon = Double.parseDouble(p[0].trim());
                        double lat = Double.parseDouble(p[1].trim());
                        int dt = Integer.parseInt(p[2].trim());
                        int dr = Integer.parseInt(p[3].trim());
                        if (Math.abs(lat) <= 90.0 && Math.abs(lon) <= 180.0) {
                            out.add(new IgnoredEntry(lat, lon, dt, dr));
                        }
                    } catch (Throwable ignoredLine) {
                        // Skip only the malformed line; preserve all valid entries after it!
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static boolean isCameraIgnored(SpeedCamera c, List<IgnoredEntry> ignored) {
        for (int i = 0; i < ignored.size(); i++) {
            IgnoredEntry ig = ignored.get(i);
            if (Math.abs(c.lat - ig.lat) > 0.0005 || Math.abs(c.lon - ig.lon) > 0.0007) continue;
            if (haversineMeters(c.lat, c.lon, ig.lat, ig.lon) <= 35.0) {
                if (ig.dirType == 0 || c.dirType == 0 || angleDiff(c.direction, ig.direction) <= 45.0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Marks a false or removed camera ("Камеры здесь нет") so it stays hidden even after GitHub DB updates! */
    public boolean ignoreCamera(SpeedCamera cam) {
        if (cam == null || ignoredDbFile == null) return false;
        try {
            if (!cacheDir.exists()) cacheDir.mkdirs();
            String row = String.format(Locale.US, "%.5f,%.5f,%d,%d\n", cam.lon, cam.lat, cam.dirType, cam.direction);
            try (FileWriter fw = new FileWriter(ignoredDbFile, true)) {
                fw.write(row);
            }
            reloadCameras();
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "ignoreCamera failed: " + e.getMessage());
            return false;
        }
    }

    public void clearIgnoredCameras() {
        try {
            if (ignoredDbFile != null && ignoredDbFile.exists()) ignoredDbFile.delete();
        } catch (Throwable ignored) {}
        reloadCameras();
    }

    private long parseFileInto(File file, List<SpeedCamera> out, int idOffset) {
        try (InputStream is = new FileInputStream(file)) {
            return parseStreamInto(is, out, idOffset);
        } catch (Throwable e) {
            Log.w(TAG, "Failed reading " + file.getName() + ": " + e.getMessage());
            return 0L;
        }
    }

    private long parseStreamInto(InputStream is, List<SpeedCamera> out, int idOffset) throws Exception {
        BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
        String line;
        int seq = 1;
        long dbEpoch = 0L;
        while ((line = br.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (line.startsWith("#")) {
                int epIdx = line.indexOf("DB_EPOCH:");
                if (epIdx >= 0) {
                    try {
                        dbEpoch = Long.parseLong(line.substring(epIdx + 9).trim().split("\\s+")[0]);
                    } catch (Throwable ignored) {}
                }
                continue;
            }
            if (line.startsWith("IDX") || line.startsWith("X,")) continue;
            String[] parts = line.split(",");
            try {
                int id, type, speed, dirType, dir;
                double lon, lat;
                if (parts.length >= 7) {
                    // Navitel / SpeedCamOnLine: IDX,X(lon),Y(lat),TYPE,SPEED,DIRTYPE,DIRECTION
                    id = idOffset + (int) Double.parseDouble(parts[0].trim());
                    lon = Double.parseDouble(parts[1].trim());
                    lat = Double.parseDouble(parts[2].trim());
                    type = Integer.parseInt(parts[3].trim());
                    speed = Integer.parseInt(parts[4].trim());
                    dirType = Integer.parseInt(parts[5].trim());
                    dir = Integer.parseInt(parts[6].trim()) % 360;
                } else if (parts.length >= 6) {
                    // iGO format: X(lon),Y(lat),TYPE,SPEED,DIRTYPE,DIRECTION
                    id = idOffset + seq;
                    lon = Double.parseDouble(parts[0].trim());
                    lat = Double.parseDouble(parts[1].trim());
                    type = Integer.parseInt(parts[2].trim());
                    speed = Integer.parseInt(parts[3].trim());
                    dirType = Integer.parseInt(parts[4].trim());
                    dir = Integer.parseInt(parts[5].trim()) % 360;
                } else {
                    continue;
                }
                if (lat < -85 || lat > 85 || lon < -180 || lon > 180) continue;
                // Skip non-camera road hazards (101..115 speed bumps/crosswalks/curves in MapCam Navitel exports)
                if (type >= 100 || (type > 5 && type < 11) || type > 15) continue;
                if (dir < 0) {
                    dir = 0;
                    dirType = 0;
                } else {
                    dir = ((dir % 360) + 360) % 360;
                }
                if (speed == 0 && (type == 2 || type == 3)) {
                    // Intersection / red-light / stop-line camera without explicit posted speed limit
                    speed = 0;
                } else if (speed <= 0 || speed > 150) {
                    speed = 60;
                }
                out.add(new SpeedCamera(id, lat, lon, type, speed, dirType, dir));
                seq++;
            } catch (Throwable ignored) {}
        }
        return dbEpoch;
    }

    public boolean addUserCamera(double lat, double lon, int speedLimit, int dirType, int directionDeg) {
        try {
            if (!cacheDir.exists()) cacheDir.mkdirs();
            int nextId = 1 + (int) (System.currentTimeMillis() % 90000);
            String row = String.format(Locale.US, "%d,%.5f,%.5f,1,%d,%d,%d\n",
                    nextId, lon, lat, speedLimit, dirType, ((directionDeg % 360) + 360) % 360);
            try (FileWriter fw = new FileWriter(userDbFile, true)) {
                fw.write(row);
            }
            reloadCameras();
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "addUserCamera failed: " + e.getMessage());
            return false;
        }
    }

    public void updateFromGitHubAsync(final UpdateCallback cb) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(GITHUB_RAW_URL).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("User-Agent", "KC97Cockpit/2.0");
                int code = conn.getResponseCode();
                if (code != 200) throw new Exception("HTTP " + code);
                InputStream is = conn.getInputStream();
                byte[] buf = new byte[4096];
                StringBuilder sb = new StringBuilder();
                int n;
                while ((n = is.read(buf)) > 0) {
                    sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
                is.close();
                String content = sb.toString();
                byte[] rawBytes = content.getBytes(StandardCharsets.UTF_8);
                List<SpeedCamera> parsedCheck = new ArrayList<>();
                parseStreamInto(new java.io.ByteArrayInputStream(rawBytes), parsedCheck, 0);
                int minAcceptable = Math.max(100, cameras.size() / 2);
                if (parsedCheck.size() < minAcceptable) {
                    throw new Exception("В ответе всего " + parsedCheck.size() + " камер (текущая база сохранена)");
                }
                if (!cacheDir.exists()) cacheDir.mkdirs();
                File tmpFile = new File(cacheDir, "speedcam_kg.txt.tmp");
                try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                    fos.write(rawBytes);
                    fos.getFD().sync();
                }
                if (mainDbFile.exists() && !tmpFile.renameTo(mainDbFile)) {
                    mainDbFile.delete();
                    if (!tmpFile.renameTo(mainDbFile)) {
                        try (FileOutputStream fos2 = new FileOutputStream(mainDbFile)) {
                            fos2.write(rawBytes);
                        }
                        tmpFile.delete();
                    }
                } else if (!mainDbFile.exists()) {
                    tmpFile.renameTo(mainDbFile);
                }
                if (prefs != null) prefs.edit().putBoolean("github_synced_v33", true).apply();
                reloadCameras();
                int count = cameras.size();
                mainHandler.post(() -> cb.onComplete(true, "База обновлена (" + count + " камер)", count));
            } catch (Throwable e) {
                mainHandler.post(() -> cb.onComplete(false, "Ошибка: " + e.getMessage(), cameras.size()));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "SpeedCam-Updater").start();
    }

    /**
     * Checks nearest relevant camera ahead within 420m and fires audio/voice warning if overspeeding.
     */
    public CameraAlert evaluate(double carLat, double carLon, float carBearing, int speedKmh) {
        List<SpeedCamera> list = cameras;
        if (list.isEmpty()) return null;

        SpeedCamera bestCam = null;
        double bestDist = 425.0;
        boolean moving = speedKmh >= 10;

        for (int i = 0; i < list.size(); i++) {
            SpeedCamera c = list.get(i);
            // Fast bounding-box pre-filter (~550m)
            if (Math.abs(c.lat - carLat) > 0.005 || Math.abs(c.lon - carLon) > 0.007) continue;

            double dist = haversineMeters(carLat, carLon, c.lat, c.lon);
            if (dist > 420.0 || dist >= bestDist) continue;

            if (moving) {
                // Camera MUST be ahead of the car's front bumper (within +-55 deg) AND inside our dynamic road corridor:
                // - Narrow in city (<60 km/h: 45-75m) so parallel city streets 180-250m away never trigger;
                // - Expands quadratically with distance & highway speed (d^2 / 2R curve geometry: up to 190m at 90 km/h @ 420m)
                //   so highway cameras on R=500m curves are detected at full 420m instead of 275m!
                double brgToCam = bearingDeg(carLat, carLon, c.lat, c.lon);
                double offBow = angleDiff(carBearing, brgToCam);
                if (offBow > 55.0) continue;
                double crossTrackM = dist * Math.sin(Math.toRadians(offBow));
                double maxCorridorHalfWidthM = computeDynamicCorridorHalfWidthM(c.dirType, dist, speedKmh);
                if (crossTrackM > maxCorridorHalfWidthM) continue;

                // Respect camera direction so opposite-lane & cross-street cameras don't trigger!
                if (c.dirType == 1) {
                    if (angleDiff(carBearing, c.direction) > 55.0) continue;
                } else if (c.dirType == 2) {
                    double opp = (c.direction + 180.0) % 360.0;
                    if (angleDiff(carBearing, c.direction) > 55.0 && angleDiff(carBearing, opp) > 55.0) continue;
                }
            }
            bestDist = dist;
            bestCam = c;
        }

        if (bestCam == null) return null;

        // For cameras with known speed limit: warn at (limit + margin).
        // For unknown-limit urban intersection cameras (speedLimit == 0): warn with over_gen.mp3 above >= 70 km/h
        // (matching default 60 km/h city limit + margin) so speeding at 80-100 km/h still gets an urgent slowdown alert!
        boolean overspeed = bestCam.speedLimit > 0
                ? (speedKmh >= (bestCam.speedLimit + overspeedMargin))
                : (speedKmh >= Math.max(70, 60 + overspeedMargin));
        if (audioEnabled) {
            long now = SystemClock.elapsedRealtime();
            if (overspeed) {
                markIntersectionClusterSpoken(lastAdvanceSpokenMs, list, bestCam, now);
                Long prev = lastSpokenMs != null ? lastSpokenMs.get(bestCam.id) : null;
                if (prev == null || (now - prev) > 13_000L) {
                    markIntersectionClusterSpoken(lastSpokenMs, list, bestCam, now);
                    lastAnyAdvanceMs = now;
                    lastAnyAdvanceLimit = bestCam.speedLimit;
                    triggerAudioAlert(bestCam.speedLimit, true);
                }
            } else if (speedKmh >= 18) {
                // Calm advance voice announcement: 1 warning per intersection complex (suppresses 4-6 dirType=0 corner poles!)
                Long prevAdv = lastAdvanceSpokenMs != null ? lastAdvanceSpokenMs.get(bestCam.id) : null;
                boolean sameOrHigherRecent = lastAnyAdvanceMs > 0L
                        && (now - lastAnyAdvanceMs) < MIN_ADVANCE_GAP_MS
                        && !isStricterLimit(bestCam.speedLimit, lastAnyAdvanceLimit);
                if ((prevAdv == null || (now - prevAdv) > 75_000L) && !sameOrHigherRecent) {
                    markIntersectionClusterSpoken(lastAdvanceSpokenMs, list, bestCam, now);
                    lastAnyAdvanceMs = now;
                    lastAnyAdvanceLimit = bestCam.speedLimit;
                    triggerAudioAlert(bestCam.speedLimit, false);
                }
            }
        }
        return new CameraAlert(bestCam, (int) Math.round(bestDist), overspeed);
    }

    public static double computeDynamicCorridorHalfWidthM(int dirType, double distMeters, int speedKmh) {
        double distNorm = Math.max(0.0, Math.min(1.0, distMeters / 420.0));
        if (dirType == 0) {
            // Urban omnidirectional corner poles: keep corridor strict enough to ignore parallel streets (166-240m away),
            // while allowing urban curves up to ~100m and widening gently at highway speeds.
            double hwyExtra = speedKmh > 70 ? Math.min(45.0, (speedKmh - 70) * 1.5) : 0.0;
            return 55.0 + (45.0 + hwyExtra) * Math.sqrt(distNorm);
        }
        // Directional radar cones: generous near/mid-range (58m -> 125m in city via sqrt(distNorm)) so sharp R=300m
        // urban curves trigger at ~255-260m (~15s at 60 km/h) while rejecting parallel streets >=166m away;
        // widens smoothly with highway speed (90 km/h @ 420m -> 195m) so R=500m highway curves trigger at full 410-420m!
        double hwyFactor = Math.max(0.0, Math.min(1.0, (speedKmh - 60.0) / 30.0));
        return 58.0 + (67.0 + 70.0 * hwyFactor) * Math.sqrt(distNorm);
    }

    private static boolean isStricterLimit(int candidateLimit, int referenceLimit) {
        return candidateLimit > 0 && (referenceLimit <= 0 || candidateLimit < referenceLimit);
    }

    private static void markIntersectionClusterSpoken(Map<Integer, Long> map, List<SpeedCamera> list,
                                                      SpeedCamera source, long now) {
        if (map == null) return;
        map.put(source.id, now);
        for (int i = 0; i < list.size(); i++) {
            SpeedCamera other = list.get(i);
            if (other.id == source.id) continue;
            if (Math.abs(other.lat - source.lat) > 0.0022 || Math.abs(other.lon - source.lon) > 0.0030) continue;
            if (isStricterLimit(other.speedLimit, source.speedLimit)) continue;
            if (haversineMeters(source.lat, source.lon, other.lat, other.lon) <= INTERSECTION_CLUSTER_RADIUS_M) {
                map.put(other.id, now);
            }
        }
    }

    public void testAlertNow() {
        triggerAudioAlert(60, true);
    }

    public void playAdvanceSampleNow() {
        triggerAudioAlert(60, false);
    }

    /**
     * High-priority neural voice alert for critical vehicle health events (overheat >= 108°C,
     * alternator failure < 12.2V, raised handbrake while moving, Check Engine PID 0101).
     */
    public void playCarHealthAlert(final String clipKey, final String fallbackPhrase) {
        new Thread(() -> {
            Object lock = audioPlayLock != null ? audioPlayLock : SpeedCameraManager.class;
            synchronized (lock) {
                audioCurrentlyPlaying = true;
                AudioFocusRequest focusReq = null;
                try {
                    if (audioManager != null) {
                        if (Build.VERSION.SDK_INT >= 26) {
                            focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                                    .setAudioAttributes(new AudioAttributes.Builder()
                                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                            .build())
                                    .build();
                            audioManager.requestAudioFocus(focusReq);
                        } else {
                            audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
                        }
                    }
                    try {
                        ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, 95);
                        tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 300);
                        Thread.sleep(340);
                        tg.release();
                    } catch (Throwable ignored) {}

                    boolean played = playAssetClip("voice_ru/" + getVoicePack() + "/" + clipKey + ".mp3");
                    if (!played && ttsReady && tts != null && fallbackPhrase != null) {
                        tts.speak(fallbackPhrase, TextToSpeech.QUEUE_FLUSH, null, "car_" + clipKey);
                        Thread.sleep(2600);
                    }
                } catch (Throwable ignored) {
                } finally {
                    audioCurrentlyPlaying = false;
                    if (audioManager != null) {
                        if (Build.VERSION.SDK_INT >= 26 && focusReq != null) {
                            audioManager.abandonAudioFocusRequest(focusReq);
                        } else {
                            audioManager.abandonAudioFocus(null);
                        }
                    }
                }
            }
        }, "Vehicle-Health-Audio").start();
    }

    private boolean playAssetClip(String assetPath) {
        if (ctx == null || assetPath == null) return false;
        AssetFileDescriptor afd = null;
        try {
            afd = ctx.getAssets().openFd(assetPath);
        } catch (Throwable ignored) {
            return false;
        }
        MediaPlayer mp = new MediaPlayer();
        try {
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            if (Build.VERSION.SDK_INT >= 21) {
                mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
            } else {
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            }
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            try { afd.close(); } catch (Throwable ignored) {}
            afd = null;
            mp.setVolume(1.0f, 1.0f);
            mp.setOnCompletionListener(player -> latch.countDown());
            mp.setOnErrorListener((player, what, extra) -> {
                latch.countDown();
                return true;
            });
            mp.prepare();
            mp.start();
            latch.await(6000L, java.util.concurrent.TimeUnit.MILLISECONDS);
            return true;
        } catch (Throwable e) {
            return false;
        } finally {
            if (afd != null) {
                try { afd.close(); } catch (Throwable ignored) {}
            }
            try { mp.release(); } catch (Throwable ignored) {}
        }
    }

    private void triggerAudioAlert(final int speedLimit, final boolean overspeed) {
        if (!overspeed && audioCurrentlyPlaying) return;
        new Thread(() -> {
            Object lock = audioPlayLock != null ? audioPlayLock : SpeedCameraManager.class;
            synchronized (lock) {
                audioCurrentlyPlaying = true;
                AudioFocusRequest focusReq = null;
                try {
                    if (audioManager != null) {
                        if (Build.VERSION.SDK_INT >= 26) {
                            focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                                    .setAudioAttributes(new AudioAttributes.Builder()
                                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                            .build())
                                    .build();
                            audioManager.requestAudioFocus(focusReq);
                        } else {
                            audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
                        }
                    }

                    // Short attention chime (double beep for overspeed, soft single tick for advance notice)
                    try {
                        ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_MUSIC, overspeed ? 88 : 60);
                        tg.startTone(overspeed ? ToneGenerator.TONE_PROP_BEEP2 : ToneGenerator.TONE_PROP_ACK, overspeed ? 240 : 110);
                        Thread.sleep(overspeed ? 280 : 140);
                        tg.release();
                    } catch (Throwable ignored) {}

                    // 100% offline bundled neural Russian voice ("Алиса" / "Светлана" / "Дмитрий"), falling back to TTS if ever missing
                    if (voiceEnabled) {
                        boolean played = playBundledVoiceClip(speedLimit, overspeed);
                        if (!played && ttsReady && tts != null) {
                            String phrase = overspeed
                                    ? (speedLimit > 0 ? ("Снизьте скорость! Камера на " + speedLimit) : "Снизьте скорость! Впереди камера")
                                    : (speedLimit > 0 ? ("Впереди камера на " + speedLimit) : "Впереди камера контроля");
                            tts.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "cam_" + speedLimit);
                            Thread.sleep(2300);
                        }
                    } else {
                        Thread.sleep(200);
                    }
                } catch (Throwable ignored) {
                } finally {
                    audioCurrentlyPlaying = false;
                    if (audioManager != null) {
                        if (Build.VERSION.SDK_INT >= 26 && focusReq != null) {
                            audioManager.abandonAudioFocusRequest(focusReq);
                        } else {
                            audioManager.abandonAudioFocus(null);
                        }
                    }
                }
            }
        }, "SpeedCam-Audio").start();
    }

    private boolean playBundledVoiceClip(int speedLimit, boolean overspeed) {
        if (ctx == null) return false;
        String pack = getVoicePack();
        String prefix = overspeed ? "over_" : "ahead_";
        String generic = "voice_ru/" + pack + "/" + prefix + "gen.mp3";
        String specific = speedLimit > 0 ? ("voice_ru/" + pack + "/" + prefix + speedLimit + ".mp3") : generic;

        AssetFileDescriptor afd = null;
        try {
            afd = ctx.getAssets().openFd(specific);
        } catch (Throwable ignored) {
            try {
                afd = ctx.getAssets().openFd(generic);
            } catch (Throwable ignored2) {
                return false;
            }
        }

        MediaPlayer mp = new MediaPlayer();
        try {
            final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            if (Build.VERSION.SDK_INT >= 21) {
                mp.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
            } else {
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC);
            }
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            try { afd.close(); } catch (Throwable ignored) {}
            afd = null;
            mp.setVolume(1.0f, 1.0f);
            mp.setOnCompletionListener(player -> latch.countDown());
            mp.setOnErrorListener((player, what, extra) -> {
                latch.countDown();
                return true;
            });
            mp.prepare();
            mp.start();
            latch.await(5000L, java.util.concurrent.TimeUnit.MILLISECONDS);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "Bundled voice clip playback error: " + e.getMessage());
            return false;
        } finally {
            if (afd != null) {
                try { afd.close(); } catch (Throwable ignored) {}
            }
            try { mp.release(); } catch (Throwable ignored) {}
        }
    }

    public void shutdown() {
        try {
            if (tts != null) {
                tts.stop();
                tts.shutdown();
            }
        } catch (Throwable ignored) {}
    }

    public static double haversineMeters(double lat1, double lon1, double lat2, double lon2) {
        double R = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return R * 2.0 * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
    }

    public static double bearingDeg(double lat1, double lon1, double lat2, double lon2) {
        double y = Math.sin(Math.toRadians(lon2 - lon1)) * Math.cos(Math.toRadians(lat2));
        double x = Math.cos(Math.toRadians(lat1)) * Math.sin(Math.toRadians(lat2))
                - Math.sin(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.cos(Math.toRadians(lon2 - lon1));
        return (Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0;
    }

    public static double angleDiff(double a, double b) {
        double d = Math.abs(a - b) % 360.0;
        return d > 180.0 ? 360.0 - d : d;
    }
}
