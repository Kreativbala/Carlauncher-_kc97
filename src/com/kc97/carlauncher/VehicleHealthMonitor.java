package com.kc97.carlauncher;

/**
 * Pure, deterministic vehicle health alert monitor for Honda Stream RN3 (and general OBD-II cars).
 * Runs at ~1 Hz inside CockpitForegroundService so critical warnings speak even when Yandex Navigator / YouTube is fullscreen:
 * - Coolant overheat: strictly >= 108°C for >= 3 consecutive seconds (45s repeat cooldown, resets below 104°C).
 * - No alternator charge: engine running (RPM >= 600) & voltage < 12.2V for >= 8 consecutive seconds (90s cooldown).
 * - Handbrake raised while driving: handbrake ON & speed >= 12 km/h for >= 3 consecutive seconds (25s cooldown).
 * - Check Engine (PID 0101 MIL): announces once per engine session when MIL bit turns ON.
 */
public class VehicleHealthMonitor {
    public static final int OVERHEAT_THRESHOLD_C = 108;
    public static final int OVERHEAT_HYSTERESIS_C = 104;
    public static final float LOW_CHARGE_VOLT = 12.2f;
    public static final int HANDBRAKE_SPEED_KMH = 12;

    public static final String CLIP_OVERHEAT = "car_overheat";
    public static final String CLIP_BATTERY = "car_battery";
    public static final String CLIP_HANDBRAKE = "car_handbrake";
    public static final String CLIP_CHECK_ENGINE = "car_check_engine";

    public interface AlertCallback {
        void onVehicleAlert(String clipKey, String fallbackPhrase);
    }

    private int overheatStreak = 0;
    private boolean overheatLatched = false;
    private long lastOverheatAlertMs = 0L;

    private int lowChargeStreak = 0;
    private long lastLowChargeAlertMs = 0L;

    private int handbrakeStreak = 0;
    private long lastHandbrakeAlertMs = 0L;

    private boolean checkEngineAnnouncedThisSession = false;

    public void resetSession() {
        overheatStreak = 0;
        overheatLatched = false;
        lowChargeStreak = 0;
        handbrakeStreak = 0;
        checkEngineAnnouncedThisSession = false;
    }

    /**
     * Evaluates 1-second vehicle telemetry snapshot.
     * @param nowMs monotonic elapsedRealtime ms
     * @param enabled user toggle for voice health alerts
     */
    public void evaluate(long nowMs, boolean enabled,
                         boolean ecuReady, int coolantC, int rpm, float voltage,
                         boolean milOn, int dtcCount,
                         boolean handbrakeOn, int speedKmh,
                         AlertCallback cb) {
        if (!ecuReady) {
            overheatStreak = 0;
            lowChargeStreak = 0;
            if (!milOn) checkEngineAnnouncedThisSession = false;
        }

        // 1. Engine coolant overheat (>= 108°C for 3s)
        if (ecuReady && coolantC >= OVERHEAT_THRESHOLD_C) {
            overheatStreak++;
            if (overheatStreak >= 3) {
                overheatLatched = true;
                if (enabled && (lastOverheatAlertMs == 0L || (nowMs - lastOverheatAlertMs) >= 45_000L)) {
                    lastOverheatAlertMs = nowMs;
                    if (cb != null) cb.onVehicleAlert(CLIP_OVERHEAT, "Внимание! Перегрев двигателя!");
                }
            }
        } else {
            overheatStreak = 0;
            if (coolantC > -100 && coolantC <= OVERHEAT_HYSTERESIS_C) {
                overheatLatched = false;
            }
        }

        // 2. Alternator / charging failure (engine running >= 600 RPM & battery < 12.2V for 8s)
        if (ecuReady && rpm >= 600 && voltage > 5.0f && voltage < LOW_CHARGE_VOLT) {
            lowChargeStreak++;
            if (lowChargeStreak >= 8 && enabled
                    && (lastLowChargeAlertMs == 0L || (nowMs - lastLowChargeAlertMs) >= 90_000L)) {
                lastLowChargeAlertMs = nowMs;
                if (cb != null) cb.onVehicleAlert(CLIP_BATTERY, "Внимание! Нет зарядки аккумулятора!");
            }
        } else {
            lowChargeStreak = 0;
        }

        // 3. Handbrake engaged while moving (>= 12 km/h for 3s)
        if (handbrakeOn && speedKmh >= HANDBRAKE_SPEED_KMH) {
            handbrakeStreak++;
            if (handbrakeStreak >= 3 && enabled
                    && (lastHandbrakeAlertMs == 0L || (nowMs - lastHandbrakeAlertMs) >= 25_000L)) {
                lastHandbrakeAlertMs = nowMs;
                if (cb != null) cb.onVehicleAlert(CLIP_HANDBRAKE, "Внимание! Опустите ручной тормоз!");
            }
        } else {
            handbrakeStreak = 0;
        }

        // 4. Check Engine MIL (PID 0101): announce once per session when MIL turns ON
        if (ecuReady && milOn) {
            if (!checkEngineAnnouncedThisSession) {
                checkEngineAnnouncedThisSession = true;
                if (enabled && cb != null) {
                    String phrase = dtcCount > 0
                            ? ("Внимание! Обнаружена ошибка двигателя, кодов: " + dtcCount)
                            : "Внимание! Обнаружена ошибка двигателя!";
                    cb.onVehicleAlert(CLIP_CHECK_ENGINE, phrase);
                }
            }
        } else if (ecuReady && !milOn) {
            checkEngineAnnouncedThisSession = false;
        }
    }

    public boolean isOverheatLatched() {
        return overheatLatched;
    }
}
