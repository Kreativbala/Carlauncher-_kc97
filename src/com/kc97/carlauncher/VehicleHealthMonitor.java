package com.kc97.carlauncher;

/**
 * Pure, deterministic vehicle health alert monitor for Honda Stream RN3 (and general OBD-II cars).
 * Runs at ~1 Hz inside CockpitForegroundService so critical warnings speak even when Yandex Navigator / YouTube is fullscreen:
 * - Coolant overheat: strictly >= 108°C across >= 2 consecutive DISTINCT fresh ECU 0105 samples
 *   (eliminates single-frame glitch false alarms; 45s repeat cooldown, resets <= 104°C).
 * - No alternator charge: engine running (RPM >= 600) & voltage < 12.2V across >= 2 distinct fresh ATRV
 *   samples AND >= 8s sustained (90s cooldown).
 * - Handbrake raised while driving: handbrake ON & speed >= 12 km/h for >= 3 consecutive seconds (25s cooldown).
 * - Check Engine (PID 0101 MIL): announces strictly once per ACC session; transient OBD reconnects never
 *   re-trigger it (resets only on ACC sleep or a fresh ECU 0101 response confirming MIL is OFF).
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

    private int lastCoolantSeq = -1;
    private int overheatSampleCount = 0;
    private boolean overheatLatched = false;
    private long lastOverheatAlertMs = 0L;

    private int lastVoltageSeq = -1;
    private int lowChargeSampleCount = 0;
    private long lowChargeFirstMs = 0L;
    private long lastLowChargeAlertMs = 0L;

    private int handbrakeStreak = 0;
    private long lastHandbrakeAlertMs = 0L;

    private int lastMilSeq = -1;
    private boolean checkEngineAnnouncedThisSession = false;

    public void resetSession() {
        lastCoolantSeq = -1;
        overheatSampleCount = 0;
        overheatLatched = false;
        lastVoltageSeq = -1;
        lowChargeSampleCount = 0;
        lowChargeFirstMs = 0L;
        handbrakeStreak = 0;
        lastMilSeq = -1;
        checkEngineAnnouncedThisSession = false;
    }

    /**
     * Evaluates 1-second vehicle telemetry snapshot using explicit monotonic sample sequences from ObdBridgeManager.
     * @param nowMs monotonic elapsedRealtime ms
     * @param enabled user toggle for voice health alerts
     * @param coolantSeq incremented ONLY when a fresh PID 0105 response is parsed from ECU
     * @param voltageSeq incremented ONLY when a fresh ATRV response is parsed from ELM327
     * @param milSeq incremented ONLY when a fresh PID 0101 response is parsed from ECU
     */
    public void evaluate(long nowMs, boolean enabled,
                         boolean ecuReady, int coolantC, int coolantSeq,
                         int rpm, float voltage, int voltageSeq,
                         boolean milOn, int dtcCount, int milSeq,
                         boolean handbrakeOn, int speedKmh,
                         AlertCallback cb) {
        if (!ecuReady) {
            overheatSampleCount = 0;
            lowChargeSampleCount = 0;
            lowChargeFirstMs = 0L;
            // IMPORTANT: Do NOT reset checkEngineAnnouncedThisSession on transient OBD disconnect!
            // It resets only on ACC sleep (resetSession) or a fresh ECU 0101 response with MIL=OFF.
        } else {
            // 1. Engine coolant overheat: strictly >= 108°C on >= 2 distinct consecutive fresh 0105 readings
            if (coolantSeq > 0 && coolantSeq != lastCoolantSeq) {
                lastCoolantSeq = coolantSeq;
                if (coolantC >= OVERHEAT_THRESHOLD_C) {
                    overheatSampleCount++;
                    if (overheatSampleCount >= 2) {
                        overheatLatched = true;
                        if (enabled && (lastOverheatAlertMs == 0L || (nowMs - lastOverheatAlertMs) >= 45_000L)) {
                            lastOverheatAlertMs = nowMs;
                            if (cb != null) cb.onVehicleAlert(CLIP_OVERHEAT, "Внимание! Перегрев двигателя!");
                        }
                    }
                } else {
                    overheatSampleCount = 0;
                    if (coolantC > -100 && coolantC <= OVERHEAT_HYSTERESIS_C) {
                        overheatLatched = false;
                    }
                }
            } else if (overheatLatched && coolantC >= OVERHEAT_THRESHOLD_C && enabled
                    && lastOverheatAlertMs > 0L && (nowMs - lastOverheatAlertMs) >= 45_000L) {
                lastOverheatAlertMs = nowMs;
                if (cb != null) cb.onVehicleAlert(CLIP_OVERHEAT, "Внимание! Перегрев двигателя!");
            }

            // 2. Alternator / charging failure: >= 2 distinct fresh ATRV readings < 12.2V sustained >= 8s at >= 600 RPM
            if (rpm < 600) {
                lowChargeSampleCount = 0;
                lowChargeFirstMs = 0L;
            } else if (voltageSeq > 0 && voltageSeq != lastVoltageSeq) {
                lastVoltageSeq = voltageSeq;
                if (voltage > 5.0f && voltage < LOW_CHARGE_VOLT) {
                    if (lowChargeSampleCount == 0) lowChargeFirstMs = nowMs;
                    lowChargeSampleCount++;
                } else {
                    lowChargeSampleCount = 0;
                    lowChargeFirstMs = 0L;
                }
            }
            if (rpm >= 600 && lowChargeSampleCount >= 2 && lowChargeFirstMs > 0L
                    && (nowMs - lowChargeFirstMs) >= 8_000L && enabled
                    && (lastLowChargeAlertMs == 0L || (nowMs - lastLowChargeAlertMs) >= 90_000L)) {
                lastLowChargeAlertMs = nowMs;
                if (cb != null) cb.onVehicleAlert(CLIP_BATTERY, "Внимание! Нет зарядки аккумулятора!");
            }

            // 4. Check Engine MIL (PID 0101): react strictly to fresh 0101 readings; announce once per session
            if (milSeq > 0 && milSeq != lastMilSeq) {
                lastMilSeq = milSeq;
                if (milOn) {
                    if (!checkEngineAnnouncedThisSession) {
                        checkEngineAnnouncedThisSession = true;
                        if (enabled && cb != null) {
                            String phrase = dtcCount > 0
                                    ? ("Внимание! Обнаружена ошибка двигателя, кодов: " + dtcCount)
                                    : "Внимание! Обнаружена ошибка двигателя!";
                            cb.onVehicleAlert(CLIP_CHECK_ENGINE, phrase);
                        }
                    }
                } else {
                    checkEngineAnnouncedThisSession = false;
                }
            }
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
    }

    public boolean isOverheatLatched() {
        return overheatLatched;
    }
}
