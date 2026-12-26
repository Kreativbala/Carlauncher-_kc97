package com.kc97.carlauncher;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Environment;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * Uncaught exception black-box logger writing clean crash reports to /sdcard/KC97Logs/crash_*.txt
 * so any rare crash on the head unit can be diagnosed immediately without adb logcat.
 */
public class CrashHandler implements Thread.UncaughtExceptionHandler {
    private static volatile boolean installed = false;
    private final Context appCtx;
    private final Thread.UncaughtExceptionHandler previous;

    private CrashHandler(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
        this.previous = Thread.getDefaultUncaughtExceptionHandler();
    }

    public static synchronized void install(Context ctx) {
        if (installed || ctx == null) return;
        installed = true;
        Thread.setDefaultUncaughtExceptionHandler(new CrashHandler(ctx));
    }

    public static File getLogDir(Context ctx) {
        File ext = new File(Environment.getExternalStorageDirectory(), "KC97Logs");
        if (!ext.exists()) ext.mkdirs();
        if (ext.exists() && ext.canWrite()) return ext;
        File fallback = new File(ctx.getFilesDir(), "KC97Logs");
        if (!fallback.exists()) fallback.mkdirs();
        return fallback;
    }

    public static int getCrashLogCount(Context ctx) {
        File[] list = getLogDir(ctx).listFiles((d, name) -> name.startsWith("crash_") && name.endsWith(".txt"));
        return list != null ? list.length : 0;
    }

    @Override
    public void uncaughtException(Thread t, Throwable e) {
        try {
            File dir = getLogDir(appCtx);
            String stamp = new SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(new Date());
            File out = new File(dir, "crash_" + stamp + ".txt");

            String ver = "unknown";
            try {
                PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
                ver = pi.versionName + " (code " + pi.versionCode + ")";
            } catch (Throwable ignored) {}

            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            pw.println("KC97 Cockpit Crash Report");
            pw.println("Time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            pw.println("Version: " + ver);
            pw.println("Device: " + Build.MANUFACTURER + " " + Build.MODEL + " (API " + Build.VERSION.SDK_INT + ")");
            pw.println("Thread: " + (t != null ? t.getName() : "unknown"));
            pw.println("--- Stack Trace ---");
            if (e != null) e.printStackTrace(pw);
            pw.flush();

            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(sw.toString().getBytes(StandardCharsets.UTF_8));
                fos.getFD().sync();
            }

            // Keep at most 15 newest crash logs
            File[] all = dir.listFiles((d, name) -> name.startsWith("crash_") && name.endsWith(".txt"));
            if (all != null && all.length > 15) {
                Arrays.sort(all, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                for (int i = 15; i < all.length; i++) {
                    all[i].delete();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (previous != null) {
                previous.uncaughtException(t, e);
            }
        }
    }
}
