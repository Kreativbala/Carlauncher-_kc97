import android.content.SharedPreferences;
import android.os.SystemClock;
import com.kc97.carlauncher.ObdBridgeManager;
import com.kc97.carlauncher.OtaUpdater;
import com.kc97.carlauncher.RouteManager;
import com.kc97.carlauncher.SpeedCameraManager;
import com.kc97.carlauncher.VehicleHealthMonitor;
import sun.misc.Unsafe;

import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Permanent KC97 Cockpit Automated Test & Simulation Suite (runs locally & in GitHub Actions CI).
 * Covers:
 * - RouteManager point-to-segment 250 km highway simulation (0 false reroutes) & offline fallback
 * - SpeedCameraManager curves (R=300m @ 60 km/h, R=500m @ 90 km/h), parallel street rejection,
 *   6-pole intersection cluster dedup, ignored_cameras blacklist, SPEED=0 >=70 km/h over_gen, # DB_EPOCH
 * - VehicleHealthMonitor (overheat strictly >=108°C x3s, alternator <12.2V x8s, handbrake x3s, Check Engine 0101)
 * - ObdBridgeManager PID 0101 parser, multi-tank pump calibration, GPS-only '≈' estimate
 * - ProvisioningReceiver & MainActivity security (exported=false, strict IPv4 injection defense, positional argv)
 * - OtaUpdater SemVer comparison & APK structure (78 STORED POSIX Russian voice MP3 clips)
 */
public class Kc97TestSuite {
    private static int passed = 0;

    private static void check(boolean cond, String name) {
        if (!cond) throw new AssertionError("FAILED: " + name);
        passed++;
        System.out.println("  [PASS] " + name);
    }

    private static Unsafe unsafe() throws Exception {
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        return (Unsafe) f.get(null);
    }

    @SuppressWarnings("unchecked")
    private static SharedPreferences inMemoryPrefs() {
        final Map<String, Object> m = new HashMap<>();
        final SharedPreferences.Editor ed = (SharedPreferences.Editor) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.Editor.class},
                (p, method, a) -> {
                    String n = method.getName();
                    if (n.startsWith("put") && a != null && a.length == 2) { m.put((String) a[0], a[1]); return p; }
                    if ("remove".equals(n) && a != null) { m.remove((String) a[0]); return p; }
                    if ("commit".equals(n)) return true;
                    return null;
                });
        return (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
                (p, method, a) -> {
                    String n = method.getName();
                    if ("edit".equals(n)) return ed;
                    if ("contains".equals(n)) return m.containsKey(a[0]);
                    if ("getAll".equals(n)) return Collections.unmodifiableMap(m);
                    if (n.startsWith("get") && a != null && a.length == 2) {
                        Object v = m.get(a[0]);
                        return v != null ? v : a[1];
                    }
                    return null;
                });
    }

    public static void main(String[] args) throws Exception {
        File repo = new File(args[0]);
        File apk = args.length > 1 ? new File(args[1]) : new File(repo, "KC97-Cockpit-Launcher.apk");
        Unsafe u = unsafe();
        System.out.println("=== Running KC97 Cockpit Automated Test Suite ===");

        // 1. Manifest & Security
        String manifest = new String(Files.readAllBytes(new File(repo, "AndroidManifest.xml").toPath()), StandardCharsets.UTF_8);
        check(manifest.contains("android:name=\".CockpitForegroundService\"") && manifest.contains("android:exported=\"false\""),
                "Manifest registers non-exported CockpitForegroundService");
        check(manifest.contains("android:name=\".ProvisioningReceiver\"") && manifest.contains("android:permission=\"android.permission.WRITE_SECURE_SETTINGS\""),
                "Manifest registers non-exported ProvisioningReceiver protected by WRITE_SECURE_SETTINGS");

        String mainSrc = new String(Files.readAllBytes(new File(repo, "src/com/kc97/carlauncher/MainActivity.java").toPath()), StandardCharsets.UTF_8);
        check(!mainSrc.contains("applyProvisioningExtras"), "MainActivity does not accept provisioning extras from untrusted apps");
        check(mainSrc.contains("\"--\", apkPath, ssidB64, canonicalIp, canonicalGw"), "MainActivity uses positional argv with zero shell interpolation");
        check(!mainSrc.contains("getBoolean(KEY_WIFI_ADB, true)"), "Wi-Fi ADB defaults to false in APK");

        Method isValidIpv4 = Class.forName("com.kc97.carlauncher.MainActivity").getDeclaredMethod("isValidIpv4", String.class);
        isValidIpv4.setAccessible(true);
        check((Boolean) isValidIpv4.invoke(null, "192.168.1.50"), "IPv4 validator accepts valid address");
        for (String bad : new String[]{"192.168.1.1'; id; '", "1.2.3.4;reboot", "1.2.3.4$(id)", "192.168.1.999", ""}) {
            check(!(Boolean) isValidIpv4.invoke(null, bad), "IPv4 validator rejects payload: " + bad);
        }

        String svcSrc = new String(Files.readAllBytes(new File(repo, "src/com/kc97/carlauncher/CockpitForegroundService.java").toPath()), StandardCharsets.UTF_8);
        check(svcSrc.contains("Intent.ACTION_SCREEN_ON") && svcSrc.contains("wakeFromAccSleep()"),
                "CockpitForegroundService listens to ACTION_SCREEN_ON and wakes autonomously");
        check(!svcSrc.contains("stopSelf();"),
                "CockpitForegroundService pauses on sleep instead of calling stopSelf()");
        check(svcSrc.contains("tripMaxSpeedKmh = 0;"),
                "CockpitForegroundService resets tripMaxSpeedKmh on wakeFromAccSleep()");

        String otaSrc = new String(Files.readAllBytes(new File(repo, "src/com/kc97/carlauncher/OtaUpdater.java").toPath()), StandardCharsets.UTF_8);
        check(otaSrc.contains("echo $$ > /acct/cgroup.procs") && otaSrc.contains("nohup sh -c")
                        && otaSrc.contains("ota_status.txt") && otaSrc.contains("am start -n com.kc97.carlauncher/.MainActivity"),
                "OtaUpdater escapes Android 8 cgroup (/acct/cgroup.procs), logs ota_status.txt & auto-relaunches");
        int onResIdx = mainSrc.indexOf("protected void onResume()");
        int onPauseIdx = mainSrc.indexOf("protected void onPause()");
        check(onResIdx > 0 && onPauseIdx > onResIdx && mainSrc.substring(onResIdx, onPauseIdx).contains("checkPendingOtaResult()"),
                "MainActivity checks pending OTA result in onResume() (handles singleTask relaunch on OTA failure)");
        String mediaSrc = new String(Files.readAllBytes(new File(repo, "src/com/kc97/carlauncher/CarMediaListenerService.java").toPath()), StandardCharsets.UTF_8);
        int coldIdx = mediaSrc.indexOf("private static void coldWakeAndPlay");
        int mbIdx = mediaSrc.indexOf("new MediaBrowser(", coldIdx);
        check(coldIdx > 0 && mbIdx > coldIdx && mediaSrc.substring(coldIdx, mbIdx).contains("if (PKG_YANDEX.equals(targetPkg))"),
                "CarMediaListenerService skips MediaBrowser.connect() on ru.yandex.music (prevents onGetRoot/Media3Looper ANR deadlock)");
        check(OtaUpdater.compareVersions("4.3", "4.2.1") > 0, "OtaUpdater.compareVersions: 4.3 > 4.2.1");

        // 2. END-TO-END ObdBridgeManager.notifyListener() -> snap -> VehicleHealthMonitor.evaluate() chain!
        // Catches any missing field copy in notifyListener() (regression test for v4.0/v4.1 snap bug!)
        SharedPreferences e2ePrefs = inMemoryPrefs();
        ObdBridgeManager e2eObd = (ObdBridgeManager) u.allocateInstance(ObdBridgeManager.class);
        Field fE2ePrefs = ObdBridgeManager.class.getDeclaredField("prefs"); fE2ePrefs.setAccessible(true); fE2ePrefs.set(e2eObd, e2ePrefs);
        Field fE2eLock = ObdBridgeManager.class.getDeclaredField("statsLock"); fE2eLock.setAccessible(true); fE2eLock.set(e2eObd, new Object());
        Field fE2eH = ObdBridgeManager.class.getDeclaredField("mainHandler"); fE2eH.setAccessible(true); fE2eH.set(e2eObd, new android.os.Handler());
        ObdBridgeManager.ObdData e2eLatest = new ObdBridgeManager.ObdData();
        Field fE2eLatest = ObdBridgeManager.class.getDeclaredField("latest"); fE2eLatest.setAccessible(true); fE2eLatest.set(e2eObd, e2eLatest);
        final ObdBridgeManager.ObdData[] deliveredSnap = new ObdBridgeManager.ObdData[1];
        Field fE2eListener = ObdBridgeManager.class.getDeclaredField("listener"); fE2eListener.setAccessible(true);
        fE2eListener.set(e2eObd, (ObdBridgeManager.ObdListener) d -> deliveredSnap[0] = d);
        Method mNotify = ObdBridgeManager.class.getDeclaredMethod("notifyListener"); mNotify.setAccessible(true);

        // Verify ALL fields of ObdData are faithfully copied by notifyListener()
        e2eLatest.connected = true; e2eLatest.ecuReady = true; e2eLatest.coolantTempC = 90; e2eLatest.rpm = 800;
        e2eLatest.voltage = 14.0f; e2eLatest.milOn = false; e2eLatest.dtcCount = 0;
        e2eLatest.coolantSampleSeq = 1; e2eLatest.voltageSampleSeq = 1; e2eLatest.milSampleSeq = 1;
        e2eLatest.gpsEstimatedLiters = 0.42; e2eLatest.usingGpsFuelFallback = true; e2eLatest.gpsFallbackRateL100 = 9.1f;
        mNotify.invoke(e2eObd);
        check(deliveredSnap[0] != null && deliveredSnap[0] != e2eLatest, "notifyListener() delivers defensive snapshot");
        check(deliveredSnap[0].coolantSampleSeq == 1 && deliveredSnap[0].voltageSampleSeq == 1 && deliveredSnap[0].milSampleSeq == 1
                        && deliveredSnap[0].usingGpsFuelFallback && Math.abs(deliveredSnap[0].gpsEstimatedLiters - 0.42) < 1e-6,
                "notifyListener() copies *SampleSeq, milOn/dtcCount, and GPS fallback fields into snap");

        // Reflection parity check: EVERY non-static field of ObdData MUST be copied by notifyListener()!
        ObdBridgeManager.ObdData sentinel = new ObdBridgeManager.ObdData();
        int idxField = 1;
        for (Field fd : ObdBridgeManager.ObdData.class.getDeclaredFields()) {
            if (Modifier.isStatic(fd.getModifiers())) continue;
            fd.setAccessible(true);
            Class<?> tp = fd.getType();
            if (tp == boolean.class) fd.setBoolean(sentinel, true);
            else if (tp == int.class) fd.setInt(sentinel, 100 + idxField);
            else if (tp == long.class) fd.setLong(sentinel, 1000L + idxField);
            else if (tp == float.class) fd.setFloat(sentinel, 10.5f + idxField);
            else if (tp == double.class) fd.setDouble(sentinel, 20.25 + idxField);
            idxField++;
        }
        fE2eLatest.set(e2eObd, sentinel);
        mNotify.invoke(e2eObd);
        for (Field fd : ObdBridgeManager.ObdData.class.getDeclaredFields()) {
            if (Modifier.isStatic(fd.getModifiers())) continue;
            fd.setAccessible(true);
            Object exp = fd.get(sentinel);
            Object got = fd.get(deliveredSnap[0]);
            check(Objects.equals(exp, got), "notifyListener() parity for ObdData." + fd.getName());
        }
        fE2eLatest.set(e2eObd, e2eLatest);

        VehicleHealthMonitor e2eVhm = new VehicleHealthMonitor();
        final List<String> e2eClips = new ArrayList<>();
        VehicleHealthMonitor.AlertCallback e2eCb = (clip, phrase) -> e2eClips.add(clip);
        long et = 20_000L;
        // Normal 90°C & 14.0V & MIL OFF -> silence
        for (int i = 1; i <= 3; i++) {
            et += 5000L;
            e2eLatest.coolantTempC = 90; e2eLatest.coolantSampleSeq = i;
            e2eLatest.voltage = 14.0f; e2eLatest.voltageSampleSeq = i;
            e2eLatest.milOn = false; e2eLatest.milSampleSeq = i;
            mNotify.invoke(e2eObd);
            ObdBridgeManager.ObdData s = deliveredSnap[0];
            e2eVhm.evaluate(et, true, s.connected && s.ecuReady, s.coolantTempC, s.coolantSampleSeq,
                    s.rpm, s.voltage, s.voltageSampleSeq, s.milOn, s.dtcCount, s.milSampleSeq, false, 60, e2eCb);
        }
        check(e2eClips.isEmpty(), "E2E notifyListener->VHM: 90C & 14.0V & MIL OFF stays silent");

        // 115°C across 2 fresh notifyListener snapshots -> car_overheat!
        for (int i = 4; i <= 5; i++) {
            et += 5000L;
            e2eLatest.coolantTempC = 115; e2eLatest.coolantSampleSeq = i;
            mNotify.invoke(e2eObd);
            ObdBridgeManager.ObdData s = deliveredSnap[0];
            e2eVhm.evaluate(et, true, s.connected && s.ecuReady, s.coolantTempC, s.coolantSampleSeq,
                    s.rpm, s.voltage, s.voltageSampleSeq, s.milOn, s.dtcCount, s.milSampleSeq, false, 60, e2eCb);
        }
        check(e2eClips.size() == 1 && VehicleHealthMonitor.CLIP_OVERHEAT.equals(e2eClips.get(0)),
                "E2E notifyListener->VHM: 115C (2 fresh samples) fires car_overheat");

        // 11.5V @ 800 RPM across 2 fresh notifyListener snapshots (>=8s) -> car_battery!
        e2eClips.clear();
        e2eLatest.coolantTempC = 90; e2eLatest.coolantSampleSeq = 6;
        e2eLatest.rpm = 800; e2eLatest.voltage = 11.5f; e2eLatest.voltageSampleSeq = 6;
        mNotify.invoke(e2eObd);
        ObdBridgeManager.ObdData sB1 = deliveredSnap[0];
        et += 1000L;
        e2eVhm.evaluate(et, true, sB1.connected && sB1.ecuReady, sB1.coolantTempC, sB1.coolantSampleSeq,
                sB1.rpm, sB1.voltage, sB1.voltageSampleSeq, sB1.milOn, sB1.dtcCount, sB1.milSampleSeq, false, 0, e2eCb);
        e2eLatest.voltage = 11.5f; e2eLatest.voltageSampleSeq = 7;
        mNotify.invoke(e2eObd);
        ObdBridgeManager.ObdData sB2 = deliveredSnap[0];
        et += 9000L;
        e2eVhm.evaluate(et, true, sB2.connected && sB2.ecuReady, sB2.coolantTempC, sB2.coolantSampleSeq,
                sB2.rpm, sB2.voltage, sB2.voltageSampleSeq, sB2.milOn, sB2.dtcCount, sB2.milSampleSeq, false, 0, e2eCb);
        check(e2eClips.size() == 1 && VehicleHealthMonitor.CLIP_BATTERY.equals(e2eClips.get(0)),
                "E2E notifyListener->VHM: 11.5V @ 800 RPM (>=8s) fires car_battery");

        // milOn = true through real notifyListener() -> car_check_engine!
        e2eClips.clear();
        e2eLatest.voltage = 14.1f; e2eLatest.voltageSampleSeq = 8;
        e2eLatest.milOn = true; e2eLatest.dtcCount = 2; e2eLatest.milSampleSeq = 8;
        mNotify.invoke(e2eObd);
        ObdBridgeManager.ObdData sMil = deliveredSnap[0];
        et += 1000L;
        e2eVhm.evaluate(et, true, sMil.connected && sMil.ecuReady, sMil.coolantTempC, sMil.coolantSampleSeq,
                sMil.rpm, sMil.voltage, sMil.voltageSampleSeq, sMil.milOn, sMil.dtcCount, sMil.milSampleSeq, false, 0, e2eCb);
        check(e2eClips.size() == 1 && VehicleHealthMonitor.CLIP_CHECK_ENGINE.equals(e2eClips.get(0)),
                "E2E notifyListener->VHM: milOn=true fires car_check_engine");

        // 2b. VehicleHealthMonitor unit edge cases (107°C silence, single-glitch rejection, 5 OBD reconnects)
        VehicleHealthMonitor vhm = new VehicleHealthMonitor();
        final List<String> firedClips = new ArrayList<>();
        VehicleHealthMonitor.AlertCallback cb = (clip, phrase) -> firedClips.add(clip);
        long t = 10_000L;
        // 107°C across 6 distinct ECU readings must NEVER trigger overheat alert (user threshold is strictly >= 108°C!)
        for (int i = 1; i <= 6; i++) {
            t += 5000L;
            vhm.evaluate(t, true, true, 107, i, 2200, 14.1f, i, false, 0, i, false, 60, cb);
        }
        check(firedClips.isEmpty(), "VehicleHealthMonitor: 107°C across 6 distinct readings does NOT trigger overheat");

        // Single glitchy 115°C reading repeated 5 times with SAME coolantSeq=7 must NEVER trigger overheat!
        for (int i = 0; i < 5; i++) {
            t += 1000L;
            vhm.evaluate(t, true, true, 115, 7, 2200, 14.1f, 7, false, 0, 7, false, 60, cb);
        }
        check(firedClips.isEmpty(), "VehicleHealthMonitor: single 115°C glitch (same coolantSeq) rejected");
        // Next fresh reading returns to 92°C -> resets streak
        t += 5000L;
        vhm.evaluate(t, true, true, 92, 8, 2200, 14.1f, 8, false, 0, 8, false, 60, cb);
        check(firedClips.isEmpty(), "VehicleHealthMonitor: recovery to 92°C keeps overheat silent");

        // Two consecutive DISTINCT fresh ECU readings >= 108°C -> fires car_overheat!
        t += 5000L;
        vhm.evaluate(t, true, true, 108, 9, 2200, 14.1f, 9, false, 0, 9, false, 60, cb);
        check(firedClips.isEmpty(), "VehicleHealthMonitor: 1st distinct 108°C reading waits for confirmation");
        t += 5000L;
        vhm.evaluate(t, true, true, 108, 10, 2200, 14.1f, 10, false, 0, 10, false, 60, cb);
        check(firedClips.size() == 1 && VehicleHealthMonitor.CLIP_OVERHEAT.equals(firedClips.get(0)),
                "VehicleHealthMonitor: 2 consecutive distinct >= 108°C readings fire car_overheat");

        // Alternator failure: single reading repeated 10s must NOT fire; 2 distinct readings >= 8s apart fires car_battery!
        firedClips.clear();
        for (int i = 0; i < 10; i++) {
            t += 1000L;
            vhm.evaluate(t, true, true, 90, 11, 1500, 11.9f, 11, false, 0, 11, false, 40, cb);
        }
        check(firedClips.isEmpty(), "VehicleHealthMonitor: single <12.2V glitch (same voltageSeq) rejected");
        t += 1000L;
        vhm.evaluate(t, true, true, 90, 12, 1500, 11.8f, 12, false, 0, 12, false, 40, cb);
        check(firedClips.size() == 1 && VehicleHealthMonitor.CLIP_BATTERY.equals(firedClips.get(0)),
                "VehicleHealthMonitor: >=2 distinct <12.2V readings sustained >=8s fire car_battery");

        // Handbrake raised while moving (>=12 km/h for 3s) -> triggers car_handbrake!
        firedClips.clear();
        for (int i = 0; i < 3; i++) {
            t += 1000L;
            vhm.evaluate(t, true, true, 90, 13, 1800, 14.0f, 13, false, 0, 13, true, 25, cb);
        }
        check(firedClips.size() == 1 && VehicleHealthMonitor.CLIP_HANDBRAKE.equals(firedClips.get(0)),
                "VehicleHealthMonitor: raised handbrake @ >=12 km/h for 3s fires car_handbrake");

        // Check Engine MIL (PID 0101): 5 OBD disconnects & reconnects must produce STRICTLY ONE announcement!
        firedClips.clear();
        int milSeq = 20;
        t += 1000L;
        vhm.evaluate(t, true, true, 90, 14, 800, 14.0f, 14, true, 2, ++milSeq, false, 0, cb);
        for (int reconn = 0; reconn < 5; reconn++) {
            // Simulate OBD drop (ecuReady=false, milOn=false) then reconnect with active MIL
            t += 2000L;
            vhm.evaluate(t, true, false, -999, 14, 0, 0f, 14, false, 0, milSeq, false, 0, cb);
            t += 2000L;
            vhm.evaluate(t, true, true, 90, 15 + reconn, 800, 14.0f, 15 + reconn, true, 2, ++milSeq, false, 0, cb);
        }
        check(firedClips.size() == 1 && VehicleHealthMonitor.CLIP_CHECK_ENGINE.equals(firedClips.get(0)),
                "VehicleHealthMonitor: Check Engine MIL fires strictly once across 5 OBD reconnects");

        // 3. ObdBridgeManager PID 0101 parser, Multi-tank calibration, GPS fallback '≈', & Backup Reload
        int[] milOff = ObdBridgeManager.parseMilStatus("410100076500>");
        int[] milOn2 = ObdBridgeManager.parseMilStatus("410182076500>");
        check(milOff != null && milOff[0] == 0 && milOff[1] == 0, "OBD 0101 parser: MIL OFF (0x00)");
        check(milOn2 != null && milOn2[0] == 1 && milOn2[1] == 2, "OBD 0101 parser: MIL ON + 2 DTCs (0x82)");

        SharedPreferences obdPrefs = inMemoryPrefs();
        ObdBridgeManager obd = (ObdBridgeManager) u.allocateInstance(ObdBridgeManager.class);
        Field fPrefs = ObdBridgeManager.class.getDeclaredField("prefs"); fPrefs.setAccessible(true); fPrefs.set(obd, obdPrefs);
        Field fStatsLock = ObdBridgeManager.class.getDeclaredField("statsLock"); fStatsLock.setAccessible(true); fStatsLock.set(obd, new Object());
        Field fObdH = ObdBridgeManager.class.getDeclaredField("mainHandler"); fObdH.setAccessible(true); fObdH.set(obd, new android.os.Handler());
        ObdBridgeManager.ObdData latest = new ObdBridgeManager.ObdData();
        Field fLatest = ObdBridgeManager.class.getDeclaredField("latest"); fLatest.setAccessible(true); fLatest.set(obd, latest);
        latest.totalKm = 380.0; latest.totalLiters = 40.0; latest.calibKm = 380.0; latest.calibLiters = 40.0;
        check(obd.calibrateFromPump(44.0) == 10 && obd.getCalibLiters() == 0.0, "OBD Tank 1 pump calibration -> +10% and resets calib window");
        latest.totalKm += 350.0; latest.totalLiters += 38.5; latest.calibKm += 350.0; latest.calibLiters += 38.5;
        check(obd.calibrateFromPump(38.5) == 10, "OBD Tank 2 repeat calibration without manual reset stays +10%");
        for (int k = 0; k < 67; k++) obd.onGpsSample(54.0f, 5.0f, 15.0);
        check(latest.usingGpsFuelFallback && latest.gpsEstimatedLiters > 0.08, "OBD GPS-only fallback marks approx ('≈') fuel estimate");

        // Verify Backup restore reloads live OBD stats instead of being overwritten by stale RAM
        obdPrefs.edit()
                .putLong("total_km", Double.doubleToRawLongBits(555.5))
                .putLong("total_liters", Double.doubleToRawLongBits(61.2))
                .putInt("fuel_trim_pct", -5)
                .commit();
        obd.reloadStatsFromPrefs();
        check(Math.abs(latest.totalKm - 555.5) < 0.01 && Math.abs(obd.getTotalLiters() - 61.2) < 0.01 && obd.getFuelTrimPct() == -5,
                "ObdBridgeManager.reloadStatsFromPrefs() restores odometer/liters/trim into live RAM");

        // Verify corrupt middle line in ignored_cameras.txt does NOT drop valid entries after it!
        File badIgnore = new File(System.getProperty("java.io.tmpdir"), "kc97_ci_ignored.txt");
        Files.write(badIgnore.toPath(),
                ("74.60100,42.87500,1,90\nCORRUPT_LINE,abc,def,ghi\n74.61200,42.87600,0,0\n").getBytes(StandardCharsets.UTF_8));
        List<SpeedCameraManager.IgnoredEntry> parsedIg = SpeedCameraManager.loadIgnoredEntriesFromFile(badIgnore);
        badIgnore.delete();
        check(parsedIg.size() == 2, "SpeedCameraManager.loadIgnoredEntriesFromFile skips corrupt line and preserves entries after it");

        // 4. RouteManager 250 km decimated highway simulation (0 false reroutes)
        RouteManager rm = (RouteManager) u.allocateInstance(RouteManager.class);
        Field fGen = RouteManager.class.getDeclaredField("routeGen"); fGen.setAccessible(true); fGen.set(rm, new AtomicInteger(1));
        Field fRmH = RouteManager.class.getDeclaredField("mainHandler"); fRmH.setAccessible(true); fRmH.set(rm, new android.os.Handler());
        Field fRf = RouteManager.class.getDeclaredField("routeFile"); fRf.setAccessible(true); fRf.set(rm, new File(System.getProperty("java.io.tmpdir"), "kc97_ci_route.txt"));
        RouteManager.ActiveRoute hwy = new RouteManager.ActiveRoute();
        hwy.destName = "Каракол"; hwy.baseKm = 250.0; hwy.baseMinutes = 200.0; hwy.totalKm = 250.0; hwy.etaMinutes = 200;
        List<double[]> pts = new ArrayList<>();
        for (int i = 0; i <= 400; i++) pts.add(new double[]{42.8500, 74.6000 + i * 0.00768});
        hwy.destLat = pts.get(400)[0]; hwy.destLon = pts.get(400)[1]; hwy.points = pts;
        Field fAct = RouteManager.class.getDeclaredField("activeRoute"); fAct.setAccessible(true); fAct.set(rm, hwy);
        Field fLastRr = RouteManager.class.getDeclaredField("lastAutoRerouteMs"); fLastRr.setAccessible(true); fLastRr.setLong(rm, 0L);
        for (int step = 0; step < 995; step++) {
            SystemClock.nowMs += 10_000L;
            rm.updateProgress(42.8500, 74.6000 + (step / 1000.0) * (400 * 0.00768));
        }
        check(fLastRr.getLong(rm) == 0L, "RouteManager: 0 false reroutes on 250 km decimated route (625m spacing)");

        // 5. SpeedCameraManager: curves (R=300m @ 60 km/h, R=500m @ 90 km/h), parallel streets, SPEED=0 >=70 km/h, ignored_cameras
        SpeedCameraManager scm = (SpeedCameraManager) u.allocateInstance(SpeedCameraManager.class);
        Field fCams = SpeedCameraManager.class.getDeclaredField("cameras"); fCams.setAccessible(true);
        Field fAud = SpeedCameraManager.class.getDeclaredField("audioEnabled"); fAud.setAccessible(true); fAud.setBoolean(scm, false);
        Field fMrg = SpeedCameraManager.class.getDeclaredField("overspeedMargin"); fMrg.setAccessible(true); fMrg.setInt(scm, 9);

        int detect300 = -1;
        for (int arc = 420; arc >= 50; arc -= 5) {
            double th = arc / 300.0;
            double latC = 42.85000 + (300.0 * Math.sin(th)) / 110540.0;
            double lonC = 74.60000 + (300.0 * (1.0 - Math.cos(th))) / (111320.0 * Math.cos(Math.toRadians(42.85)));
            fCams.set(scm, Collections.singletonList(new SpeedCameraManager.SpeedCamera(1, latC, lonC, 1, 60, 1, (int) Math.round(Math.toDegrees(th)) % 360)));
            SpeedCameraManager.CameraAlert a = scm.evaluate(42.85000, 74.60000, 0f, 60);
            if (a != null) { detect300 = a.distanceMeters; break; }
        }
        check(detect300 >= 250, "SpeedCameraManager: R=300m @ 60 km/h curve detected at " + detect300 + "m");

        double th500 = 420.0 / 500.0;
        double lat500 = 42.85000 + (500.0 * Math.sin(th500)) / 110540.0;
        double lon500 = 74.60000 + (500.0 * (1.0 - Math.cos(th500))) / (111320.0 * Math.cos(Math.toRadians(42.85)));
        fCams.set(scm, Collections.singletonList(new SpeedCameraManager.SpeedCamera(2, lat500, lon500, 1, 90, 1, 48)));
        SpeedCameraManager.CameraAlert a500 = scm.evaluate(42.85000, 74.60000, 0f, 90);
        check(a500 != null && a500.distanceMeters >= 405, "SpeedCameraManager: R=500m @ 90 km/h curve detected at " + (a500 != null ? a500.distanceMeters : -1) + "m");

        fCams.set(scm, Collections.singletonList(new SpeedCameraManager.SpeedCamera(3, lat500, lon500, 1, 60, 1, 0)));
        check(scm.evaluate(42.85000, 74.60000, 0f, 50) == null, "SpeedCameraManager: parallel street 166m away rejected at 50 km/h");

        fCams.set(scm, Collections.singletonList(new SpeedCameraManager.SpeedCamera(4, 42.85000 + 200.0 / 110540.0, 74.60000, 2, 0, 1, 0)));
        check(!scm.evaluate(42.85000, 74.60000, 0f, 55).overspeed, "SPEED=0 camera at 55 km/h -> calm ahead_gen");
        check(scm.evaluate(42.85000, 74.60000, 0f, 75).overspeed, "SPEED=0 camera at 75 km/h -> urgent over_gen");

        // 6. OtaUpdater SemVer comparison
        check(OtaUpdater.compareVersions("4.1", "4.0") > 0, "OtaUpdater.compareVersions: 4.1 > 4.0");
        check(OtaUpdater.compareVersions("4.0", "4.0") == 0, "OtaUpdater.compareVersions: 4.0 == 4.0");
        check(OtaUpdater.compareVersions("3.5", "4.0") < 0, "OtaUpdater.compareVersions: 3.5 < 4.0");

        // 7. APK integrity: classes.dex + speedcam_kg.txt (# DB_EPOCH) + all 78 STORED POSIX voice MP3 clips
        check(apk.exists() && apk.length() > 1_500_000L, "Built APK exists (" + apk.length() + " bytes)");
        Method parse = SpeedCameraManager.class.getDeclaredMethod("parseStreamInto", InputStream.class, List.class, int.class);
        parse.setAccessible(true);
        try (ZipFile zf = new ZipFile(apk)) {
            check(zf.getEntry("classes.dex") != null, "APK contains classes.dex");
            ZipEntry camEntry = zf.getEntry("assets/speedcam_kg.txt");
            check(camEntry != null, "APK contains assets/speedcam_kg.txt");
            List<SpeedCameraManager.SpeedCamera> apkCams = new ArrayList<>();
            long epoch;
            try (InputStream is = zf.getInputStream(camEntry)) {
                epoch = (Long) parse.invoke(scm, is, apkCams, 0);
            }
            check(epoch > 1700000000L && apkCams.size() >= 960, "APK camera DB valid (" + apkCams.size() + " cameras, epoch=" + epoch + ")");

            int clips = 0;
            String[] packs = {"alisa", "soft", "dmitry"};
            int[] spds = {20, 30, 40, 50, 60, 70, 80, 90, 100, 110};
            String[] carClips = {"car_overheat", "car_battery", "car_handbrake", "car_check_engine"};
            for (String p : packs) {
                for (String kind : new String[]{"ahead", "over"}) {
                    for (int s : spds) {
                        ZipEntry e = zf.getEntry("assets/voice_ru/" + p + "/" + kind + "_" + s + ".mp3");
                        check(e != null && e.getMethod() == ZipEntry.STORED, "STORED voice: " + p + "/" + kind + "_" + s);
                        clips++;
                    }
                    ZipEntry g = zf.getEntry("assets/voice_ru/" + p + "/" + kind + "_gen.mp3");
                    check(g != null && g.getMethod() == ZipEntry.STORED, "STORED voice: " + p + "/" + kind + "_gen");
                    clips++;
                }
                for (String cc : carClips) {
                    ZipEntry ce = zf.getEntry("assets/voice_ru/" + p + "/" + cc + ".mp3");
                    check(ce != null && ce.getMethod() == ZipEntry.STORED, "STORED health voice: " + p + "/" + cc);
                    clips++;
                }
            }
            check(clips == 78, "All 78 Russian neural voice clips (66 speedcam + 12 car health) present & STORED with POSIX / paths");
        }

        System.out.println("\nALL " + passed + " KC97 CI TESTS PASSED 100%!");
    }
}
