package com.kc97.carlauncher;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Environment;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;

/**
 * 1-tap JSON backup & restore of all KC97 Cockpit settings, Home/Work favorites, fuel calibration,
 * user-added cameras, and ignored-camera blacklist to /sdcard/KC97Logs/kc97_backup.json.
 */
public class BackupManager {
    private static final String[] PREF_NAMES = {
            "kc97_cockpit",
            "kc97_obd_stats",
            "kc97_routes",
            "kc97_speedcam"
    };

    public static File getBackupFile(Context ctx) {
        File dir = CrashHandler.getLogDir(ctx);
        return new File(dir, "kc97_backup.json");
    }

    public static String exportBackup(Context ctx) {
        try {
            JSONObject root = new JSONObject();
            root.put("format_version", 1);
            root.put("created_at", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));

            JSONObject prefsRoot = new JSONObject();
            for (String name : PREF_NAMES) {
                SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(name, Context.MODE_PRIVATE);
                JSONObject bag = new JSONObject();
                for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
                    Object v = e.getValue();
                    if (v == null) continue;
                    JSONObject item = new JSONObject();
                    if (v instanceof Boolean) {
                        item.put("t", "b");
                        item.put("v", v);
                    } else if (v instanceof Integer) {
                        item.put("t", "i");
                        item.put("v", v);
                    } else if (v instanceof Long) {
                        item.put("t", "l");
                        item.put("v", v);
                    } else if (v instanceof Float) {
                        item.put("t", "f");
                        item.put("v", ((Float) v).doubleValue());
                    } else if (v instanceof String) {
                        item.put("t", "s");
                        item.put("v", v);
                    } else {
                        continue;
                    }
                    bag.put(e.getKey(), item);
                }
                prefsRoot.put(name, bag);
            }
            root.put("prefs", prefsRoot);

            File mapCache = new File(Environment.getExternalStorageDirectory(), "KC97MapCache");
            root.put("user_cameras_txt", readSmallFile(new File(mapCache, "user_cameras.txt")));
            root.put("ignored_cameras_txt", readSmallFile(new File(mapCache, "ignored_cameras.txt")));

            File dst = getBackupFile(ctx);
            NativeMapView.writeFileAtomically(dst, root.toString(2).getBytes(StandardCharsets.UTF_8));
            return "Бэкап сохранён: " + dst.getAbsolutePath();
        } catch (Throwable e) {
            return "Ошибка бэкапа: " + e.getMessage();
        }
    }

    public static String importBackup(Context ctx) {
        try {
            File src = getBackupFile(ctx);
            if (!src.exists() || src.length() < 20) {
                return "Файл бэкапа не найден (" + src.getAbsolutePath() + ")";
            }
            String raw = readSmallFile(src);
            JSONObject root = new JSONObject(raw);
            JSONObject prefsRoot = root.optJSONObject("prefs");
            int keysRestored = 0;
            if (prefsRoot != null) {
                for (String name : PREF_NAMES) {
                    JSONObject bag = prefsRoot.optJSONObject(name);
                    if (bag == null) continue;
                    SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(name, Context.MODE_PRIVATE);
                    SharedPreferences.Editor ed = sp.edit();
                    Iterator<String> it = bag.keys();
                    while (it.hasNext()) {
                        String k = it.next();
                        JSONObject item = bag.optJSONObject(k);
                        if (item == null) continue;
                        String t = item.optString("t", "");
                        if ("b".equals(t)) ed.putBoolean(k, item.optBoolean("v", false));
                        else if ("i".equals(t)) ed.putInt(k, item.optInt("v", 0));
                        else if ("l".equals(t)) ed.putLong(k, item.optLong("v", 0L));
                        else if ("f".equals(t)) ed.putFloat(k, (float) item.optDouble("v", 0.0));
                        else if ("s".equals(t)) ed.putString(k, item.optString("v", ""));
                        keysRestored++;
                    }
                    ed.apply();
                }
            }

            File mapCache = new File(Environment.getExternalStorageDirectory(), "KC97MapCache");
            if (!mapCache.exists()) mapCache.mkdirs();
            String uCams = root.optString("user_cameras_txt", "");
            if (!uCams.isEmpty()) {
                NativeMapView.writeFileAtomically(new File(mapCache, "user_cameras.txt"), uCams.getBytes(StandardCharsets.UTF_8));
            }
            String iCams = root.optString("ignored_cameras_txt", "");
            if (!iCams.isEmpty()) {
                NativeMapView.writeFileAtomically(new File(mapCache, "ignored_cameras.txt"), iCams.getBytes(StandardCharsets.UTF_8));
            }
            return "Восстановлено параметров: " + keysRestored + " (перезапустите экран или переподключите OBD)";
        } catch (Throwable e) {
            return "Ошибка восстановления: " + e.getMessage();
        }
    }

    private static String readSmallFile(File f) {
        if (f == null || !f.exists() || f.length() <= 0 || f.length() > 2_000_000L) return "";
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            return new String(buf, 0, off, StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            return "";
        }
    }
}
