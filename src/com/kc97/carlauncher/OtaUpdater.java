package com.kc97.carlauncher;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Self-contained 1-tap OTA updater from GitHub Releases:
 * 1) Fetches latest release metadata from GitHub API.
 * 2) Downloads KC97-Cockpit-Launcher.apk atomically to /sdcard/KC97Logs/ota_update.apk.
 * 3) Verifies package name AND exact signing certificate SHA-256 against the currently installed APK!
 * 4) Backs up /kuser/app/KC97CarLauncher/KC97CarLauncher.apk -> .bak, runs `su 0 pm install -r`,
 *    and automatically restores .bak if installation fails!
 */
public class OtaUpdater {
    private static final String TAG = "KC97_OTA";
    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/Kreativbala/Carlauncher-_kc97/releases/latest";

    public static class ReleaseInfo {
        public final String tagName;
        public final String currentVersion;
        public final boolean updateAvailable;
        public final String downloadUrl;
        public final String notes;
        public final long sizeBytes;

        public ReleaseInfo(String tagName, String currentVersion, boolean updateAvailable,
                           String downloadUrl, String notes, long sizeBytes) {
            this.tagName = tagName;
            this.currentVersion = currentVersion;
            this.updateAvailable = updateAvailable;
            this.downloadUrl = downloadUrl;
            this.notes = notes;
            this.sizeBytes = sizeBytes;
        }
    }

    public interface CheckCallback {
        void onResult(ReleaseInfo info, String error);
    }

    public interface InstallCallback {
        void onProgress(String status);
        void onDone(boolean success, String message);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public static void checkLatestReleaseAsync(final Context ctx, final CheckCallback cb) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            try {
                String currentVer = getInstalledVersionName(ctx);
                conn = (HttpURLConnection) new URL(LATEST_RELEASE_API).openConnection();
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(10000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "KC97Cockpit/" + currentVer);
                int code = conn.getResponseCode();
                if (code != 200) throw new Exception("GitHub HTTP " + code);

                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }

                JSONObject rel = new JSONObject(sb.toString());
                String tag = rel.optString("tag_name", "").trim();
                String body = rel.optString("body", "").trim();
                String apkUrl = "";
                long apkSize = 0L;
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        String nm = a.optString("name", "");
                        if (nm.endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url", "");
                            apkSize = a.optLong("size", 0L);
                            break;
                        }
                    }
                }
                if (tag.isEmpty() || apkUrl.isEmpty()) {
                    throw new Exception("В последнем релизе не найден APK");
                }
                boolean newer = compareVersions(stripV(tag), stripV(currentVer)) > 0;
                ReleaseInfo info = new ReleaseInfo(tag, currentVer, newer, apkUrl, body, apkSize);
                MAIN.post(() -> cb.onResult(info, null));
            } catch (Throwable e) {
                MAIN.post(() -> cb.onResult(null, "Проверка не удалась: " + e.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "KC97-OtaCheck").start();
    }

    public static void downloadVerifyAndInstallAsync(final Context ctx, final ReleaseInfo info, final InstallCallback cb) {
        new Thread(() -> {
            HttpURLConnection conn = null;
            File tmpApk = new File(CrashHandler.getLogDir(ctx), "ota_update.apk.tmp");
            File readyApk = new File(CrashHandler.getLogDir(ctx), "ota_update.apk");
            try {
                MAIN.post(() -> cb.onProgress("Скачивание " + info.tagName + "…"));
                conn = (HttpURLConnection) new URL(info.downloadUrl).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(25000);
                conn.setRequestProperty("User-Agent", "KC97Cockpit-OTA");
                int code = conn.getResponseCode();
                if (code != 200) throw new Exception("Ошибка загрузки HTTP " + code);

                try (InputStream is = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(tmpApk)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                    }
                    fos.getFD().sync();
                }
                if (tmpApk.length() < 300_000L) {
                    throw new Exception("Скачанный APK повреждён (" + tmpApk.length() + " байт)");
                }
                if (readyApk.exists()) readyApk.delete();
                if (!tmpApk.renameTo(readyApk)) {
                    throw new Exception("Не удалось сохранить APK во временную папку");
                }

                MAIN.post(() -> cb.onProgress("Проверка криптографической подписи APK…"));
                verifySameSignatureAndPackage(ctx, readyApk);

                MAIN.post(() -> cb.onProgress("Резервное копирование и установка " + info.tagName + "…"));
                String apkPath = readyApk.getAbsolutePath();
                File logDir = CrashHandler.getLogDir(ctx);
                String logPath = new File(logDir, "ota_last.log").getAbsolutePath();
                String statusPath = new File(logDir, "ota_status.txt").getAbsolutePath();
                // Move detached root installer OUT of the app's Android 8 cgroup (/acct/cgroup.procs)
                // so `pm install -r` killing our app cgroup NEVER aborts /kuser/app sync, rollback, or relaunch!
                String innerScript =
                        "echo $$ > /acct/cgroup.procs 2>/dev/null || true; "
                        + "echo $$ > /dev/cpuctl/cgroup.procs 2>/dev/null || true; "
                        + "APK=\"$1\"; TAG=\"$2\"; STAT=\"$3\"; "
                        + "SYS=/kuser/app/KC97CarLauncher/KC97CarLauncher.apk; "
                        + "BAK=/kuser/app/KC97CarLauncher/KC97CarLauncher.apk.bak; "
                        + "mkdir -p /kuser/app/KC97CarLauncher; "
                        + "if [ -f \"$SYS\" ]; then cp \"$SYS\" \"$BAK\"; fi; "
                        + "OUT=$(pm install -r \"$APK\" 2>&1); RC=$?; echo \"$OUT\"; "
                        + "if [ \"$RC\" -eq 0 ]; then "
                        + "  if cp \"$APK\" \"$SYS\" && chmod 0644 \"$SYS\"; then "
                        + "    rm -f \"$BAK\" \"$APK\"; "
                        + "    cmd package compile -m speed-profile -f com.kc97.carlauncher >/dev/null 2>&1; "
                        + "    printf 'OK|%s|Установлено и синхронизировано в /kuser/app' \"$TAG\" > \"$STAT\"; "
                        + "  else "
                        + "    printf 'ERR|%s|pm install OK, но не удалось обновить /kuser/app' \"$TAG\" > \"$STAT\"; "
                        + "  fi; "
                        + "else "
                        + "  if [ -f \"$BAK\" ]; then cp \"$BAK\" \"$SYS\" && chmod 0644 \"$SYS\"; fi; "
                        + "  CLEAN=$(printf '%s' \"$OUT\" | tr '\\r\\n|' '   ' | cut -c1-160); "
                        + "  printf 'ERR|%s|pm install код %s: %s (выполнен откат)' \"$TAG\" \"$RC\" \"$CLEAN\" > \"$STAT\"; "
                        + "fi; "
                        + "am start -n com.kc97.carlauncher/.MainActivity >/dev/null 2>&1";
                String launcher = "nohup sh -c \"$1\" -- \"$2\" \"$3\" \"$4\" >\"$5\" 2>&1 </dev/null &";

                Process p = Runtime.getRuntime().exec(new String[]{
                        "su", "0", "sh", "-c", launcher, "--", innerScript, apkPath, info.tagName, statusPath, logPath});
                int exit = p.waitFor();
                if (exit != 0) {
                    throw new Exception("Не удалось запустить фоновый установщик (код " + exit + ")");
                }
                MAIN.post(() -> cb.onDone(true, "Установка " + info.tagName + " запущена! Лаунчер перезапустится и покажет результат."));
            } catch (Throwable e) {
                try { tmpApk.delete(); } catch (Throwable ignored) {}
                Log.w(TAG, "OTA install failed: " + e.getMessage());
                MAIN.post(() -> cb.onDone(false, "Ошибка OTA: " + e.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
            }
        }, "KC97-OtaInstall").start();
    }

    @SuppressWarnings("deprecation")
    private static void verifySameSignatureAndPackage(Context ctx, File apkFile) throws Exception {
        PackageManager pm = ctx.getPackageManager();
        PackageInfo installed = pm.getPackageInfo(ctx.getPackageName(), PackageManager.GET_SIGNATURES);
        PackageInfo candidate = pm.getPackageArchiveInfo(apkFile.getAbsolutePath(), PackageManager.GET_SIGNATURES);
        if (candidate == null) {
            throw new Exception("APK не распознан Android PackageManager");
        }
        if (!ctx.getPackageName().equals(candidate.packageName)) {
            throw new Exception("Чужой packageName: " + candidate.packageName);
        }
        if (candidate.versionCode < installed.versionCode) {
            throw new Exception("Версия в APK (" + candidate.versionCode + ") ниже текущей (" + installed.versionCode + ")");
        }
        String instSig = firstCertSha256(installed.signatures);
        String candSig = firstCertSha256(candidate.signatures);
        if (instSig.isEmpty() || !instSig.equals(candSig)) {
            throw new Exception("Подпись APK не совпадает с установленным приложением!");
        }
    }

    private static String firstCertSha256(Signature[] sigs) throws Exception {
        if (sigs == null || sigs.length == 0 || sigs[0] == null) return "";
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(sigs[0].toByteArray());
        StringBuilder hex = new StringBuilder(digest.length * 2);
        for (byte b : digest) hex.append(String.format(Locale.US, "%02x", b & 0xFF));
        return hex.toString();
    }

    /**
     * Reads and clears the persisted OTA result written by the detached root installer (/sdcard/KC97Logs/ota_status.txt).
     * Returns a formatted user-facing Russian status message or null if no pending OTA result exists.
     */
    public static String consumePendingOtaResult(Context ctx) {
        try {
            File f = new File(CrashHandler.getLogDir(ctx), "ota_status.txt");
            if (!f.exists() || f.length() == 0) return null;
            String raw;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new java.io.FileInputStream(f), StandardCharsets.UTF_8))) {
                raw = br.readLine();
            }
            f.delete();
            if (raw == null || raw.trim().isEmpty()) return null;
            String[] parts = raw.split("\\|", 3);
            String kind = parts.length > 0 ? parts[0].trim() : "";
            String tag = parts.length > 1 ? parts[1].trim() : "";
            String detail = parts.length > 2 ? parts[2].trim() : "";
            if ("OK".equals(kind)) {
                return "✅ OTA-обновление " + tag + " успешно завершено! (" + detail + ")";
            }
            return "⚠️ Ошибка OTA " + tag + ": " + (detail.isEmpty() ? "см. /sdcard/KC97Logs/ota_last.log" : detail);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String getInstalledVersionName(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName != null ? pi.versionName : "0.0";
        } catch (Throwable e) {
            return "0.0";
        }
    }

    private static String stripV(String v) {
        if (v == null) return "0";
        v = v.trim();
        return (v.startsWith("v") || v.startsWith("V")) ? v.substring(1) : v;
    }

    public static int compareVersions(String a, String b) {
        String[] pa = stripV(a).split("\\.");
        String[] pb = stripV(b).split("\\.");
        int max = Math.max(pa.length, pb.length);
        for (int i = 0; i < max; i++) {
            int va = i < pa.length ? parseIntSafe(pa[i]) : 0;
            int vb = i < pb.length ? parseIntSafe(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9]", ""));
        } catch (Throwable e) {
            return 0;
        }
    }
}
