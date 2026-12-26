#!/usr/bin/env python3
"""
KC97 Cockpit - fuel log analyzer for Honda Stream RN3 (K20A, speed-density without MAF).

Splits fuel burned into:
  * warm-up idling at 0 km/h (cold engine, coolant < WARM_C),
  * hot idling / parking / traffic stops at 0 km/h,
  * driving (ECU speed > 0),
and re-computes the same logs with the v3.1 VE(MAP,RPM) curve so you can see how far
the old flat VE=0.78 over-estimated.

Usage:
  python analyze_fuel_logs.py --pull --ip <HEAD_UNIT_IP>:5555   # adb pull /sdcard/KC97Logs from head unit
  python analyze_fuel_logs.py --dir .\\KC97Logs            # analyze an already-downloaded folder
  python analyze_fuel_logs.py --dir .\\KC97Logs --pump-liters 8.9 --since "2026-11-01"
        # compares computed liters with real pump liters -> suggested trim % for the OBD menu

Logs before v3.1 have no map_kpa/iat_c columns: MAP is reconstructed from inst_lph
(lph was computed with VE=0.78), assuming IAT = --assume-iat (default 15 C).
"""
import argparse
import csv
import glob
import os
import shutil
import subprocess
import sys
from datetime import datetime

LEGACY_VE = 0.78
K_MAF = 0.02904          # 28.97 / 8.314 / 120
K_LPH = 0.3287           # 3600 / (14.7 * 745)
WARM_C = 60              # coolant threshold for "warm-up"
GAP_SEC = 120            # gap that starts a new engine session

# --- must match ObdBridgeManager.java -------------------------------------------------
VE_MAP_KPA = [20, 25, 30, 35, 45, 55, 65, 75, 85, 95]
VE_MAP_VAL = [0.460, 0.485, 0.505, 0.525, 0.575, 0.650, 0.725, 0.785, 0.825, 0.845]
VE_RPM = [600, 1000, 2300, 2600, 4000, 5800, 7000]
VE_RPM_MUL = [0.970, 0.980, 0.980, 1.000, 1.030, 1.010, 0.960]


def interp(xs, ys, x):
    if x <= xs[0]:
        return ys[0]
    if x >= xs[-1]:
        return ys[-1]
    for i in range(1, len(xs)):
        if x <= xs[i]:
            t = (x - xs[i - 1]) / float(xs[i] - xs[i - 1])
            return ys[i - 1] + t * (ys[i] - ys[i - 1])
    return ys[-1]


def ve_k20a(map_kpa, rpm):
    return interp(VE_MAP_KPA, VE_MAP_VAL, map_kpa) * interp(VE_RPM, VE_RPM_MUL, rpm)


def enrichment(fuel_sys, coolant, map_kpa):
    f = 1.0
    if fuel_sys == 1 and coolant > -100:
        if coolant >= 60:
            f = 1.0
        elif coolant >= 40:
            f = 1.0 + 0.05 * (60 - coolant) / 20.0
        elif coolant >= 20:
            f = 1.05 + 0.04 * (40 - coolant) / 20.0
        elif coolant >= 0:
            f = 1.09 + 0.04 * (20 - coolant) / 20.0
        else:
            f = min(1.17, 1.13 + 0.04 * (-coolant) / 15.0)
    if map_kpa >= 82:
        f = max(f, 1.10)
    return f


def new_lph(rpm, map_kpa, iat_c, spd, vol, fuel_sys, coolant, trim_pct=0):
    if rpm <= 150 or map_kpa <= 0:
        return 0.0
    if rpm > 1200 and map_kpa <= 22 and spd > 15:
        return 0.0
    iat_k = max(230.0, iat_c + 273.15)
    maf = (rpm * map_kpa / iat_k) * vol * ve_k20a(map_kpa, rpm) * K_MAF
    return maf * K_LPH * enrichment(fuel_sys, coolant, map_kpa) * (1.0 + trim_pct / 100.0)
# ---------------------------------------------------------------------------------------


def find_adb():
    a = shutil.which("adb")
    if a:
        return a
    for base in (os.environ.get("ANDROID_HOME"), os.path.join(os.environ.get("LOCALAPPDATA", ""), "Android", "Sdk")):
        if base:
            p = os.path.join(base, "platform-tools", "adb.exe" if os.name == "nt" else "adb")
            if os.path.exists(p):
                return p
    sys.exit("adb not found (PATH / ANDROID_HOME / %LOCALAPPDATA%\\Android\\Sdk)")


def pull_logs(ip, dest):
    adb = find_adb()
    target = ip if ":" in ip else ip + ":5555"
    subprocess.run([adb, "connect", target], check=False)
    os.makedirs(dest, exist_ok=True)
    r = subprocess.run([adb, "-s", target, "pull", "/sdcard/KC97Logs/.", dest])
    if r.returncode != 0:
        sys.exit("adb pull failed - is the head unit on home Wi-Fi (ACC ON)?")


def fnum(row, key, default):
    v = row.get(key)
    if v is None or v == "":
        return default
    try:
        return float(v)
    except ValueError:
        return default


class Bucket:
    def __init__(self, name):
        self.name = name
        self.sec = 0.0
        self.km = 0.0
        self.l_old = 0.0
        self.l_new = 0.0

    def add(self, dt, km, lo, ln):
        self.sec += dt
        self.km += km
        self.l_old += lo
        self.l_new += ln


def load_rows(files, since):
    rows = []
    for f in files:
        with open(f, newline="", encoding="utf-8", errors="replace") as fh:
            for r in csv.DictReader(fh):
                try:
                    ts = datetime.strptime(r["timestamp"], "%Y-%m-%d %H:%M:%S")
                except (KeyError, ValueError):
                    continue
                if since and ts < since:
                    continue
                r["_ts"] = ts
                rows.append(r)
    rows.sort(key=lambda r: r["_ts"])
    return rows


def main():
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--dir", default="KC97Logs", help="folder with trip_*.csv")
    ap.add_argument("--pull", action="store_true", help="adb pull /sdcard/KC97Logs first")
    ap.add_argument("--ip", default=os.environ.get("KC97_ADB_TARGET", ""), help="head unit ADB host:port for --pull")
    ap.add_argument("--vol", type=float, default=2.0, help="engine displacement, L")
    ap.add_argument("--assume-iat", type=float, default=15.0, help="IAT for old logs without iat_c, C")
    ap.add_argument("--since", help="only rows after YYYY-MM-DD[ HH:MM]")
    ap.add_argument("--pump-liters", type=float, help="real liters from fill-to-full for the same period")
    a = ap.parse_args()

    if a.pull:
        if not a.ip:
            sys.exit("Pass --ip <HEAD_UNIT_IP>:5555 (or set KC97_ADB_TARGET) when using --pull")
        pull_logs(a.ip, a.dir)

    since = None
    if a.since:
        for fmt in ("%Y-%m-%d %H:%M", "%Y-%m-%d"):
            try:
                since = datetime.strptime(a.since, fmt)
                break
            except ValueError:
                pass

    files = sorted(glob.glob(os.path.join(a.dir, "trip_*.csv")))
    if not files:
        sys.exit("No trip_*.csv in %s" % os.path.abspath(a.dir))
    rows = load_rows(files, since)
    if not rows:
        sys.exit("No valid rows")

    warm = Bucket("Прогрев на месте (0 км/ч, ОЖ < %d°C)" % WARM_C)
    hot = Bucket("ХХ горячим / стоянка / светофоры (0 км/ч)")
    drive = Bucket("Движение (скорость ЭБУ > 0)")
    sessions = []          # (start_ts, first_coolant, warmup_sec_at_0kmh)
    map_hist = {}          # MAP bin -> seconds (engine running)
    has_map_rows = 0
    prev = None
    sess = None

    for r in rows:
        ts = r["_ts"]
        rpm = fnum(r, "rpm", 0)
        spd = fnum(r, "ecu_kmh", 0)
        cool = fnum(r, "coolant_c", -999)
        lph_old = fnum(r, "inst_lph", 0.0)
        map_kpa = fnum(r, "map_kpa", -1)
        iat = fnum(r, "iat_c", -999)
        fsys = int(fnum(r, "fuel_sys", -1))
        trim = fnum(r, "trim_pct", 0)

        gap = (ts - prev).total_seconds() if prev else None
        prev = ts
        if gap is None or gap > GAP_SEC:
            sess = {"start": ts, "cool0": cool, "warm_sec": 0.0, "l_old": 0.0, "l_new": 0.0, "km": 0.0}
            sessions.append(sess)
            continue
        dt = min(gap, 5.0)
        if rpm <= 150:
            continue

        if iat <= -100:
            iat = a.assume_iat
        if map_kpa > 0:
            has_map_rows += 1
            # v3.1+ logs: inst_lph already new model; rebuild the legacy value for comparison
            lph_new = new_lph(rpm, map_kpa, iat, spd, a.vol, fsys, cool, trim)
            iat_k = max(230.0, iat + 273.15)
            cut_old = rpm > 1500 and map_kpa <= 20 and spd > 20
            lph_old = 0.0 if cut_old else (rpm * map_kpa / iat_k) * a.vol * LEGACY_VE * K_MAF * K_LPH
        else:
            # old logs: MAP reconstructed from lph (VE 0.78); lph==0 at rpm>1500 & spd>20 was fuel cut
            if lph_old <= 0.0:
                map_kpa = 18 if (rpm > 1200 and spd > 15) else 0
                lph_new = 0.0
            else:
                iat_k = max(230.0, iat + 273.15)
                map_kpa = lph_old / (rpm * a.vol * LEGACY_VE * K_MAF * K_LPH) * iat_k
                lph_new = new_lph(rpm, map_kpa, iat, spd, a.vol, fsys, cool, 0)

        lo = lph_old * dt / 3600.0
        ln = lph_new * dt / 3600.0
        km = max(spd, 0) * dt / 3600.0
        if spd > 0:
            drive.add(dt, km, lo, ln)
        elif -100 < cool < WARM_C:
            warm.add(dt, 0, lo, ln)
            sess["warm_sec"] += dt
        else:
            hot.add(dt, 0, lo, ln)
        sess["l_old"] += lo
        sess["l_new"] += ln
        sess["km"] += km
        if map_kpa > 0:
            b = int(map_kpa // 5) * 5
            map_hist[b] = map_hist.get(b, 0.0) + dt

    total = [warm, hot, drive]
    tot_km = sum(b.km for b in total)
    tot_lo = sum(b.l_old for b in total)
    tot_ln = sum(b.l_new for b in total)

    print("=" * 78)
    print("KC97 fuel analysis: %d files, %d rows, %s .. %s" % (
        len(files), len(rows), rows[0]["_ts"], rows[-1]["_ts"]))
    print("Model columns: %s" % ("MAP/IAT logged (v3.1+)" if has_map_rows else
                                 "MAP reconstructed from inst_lph, IAT=%.0f°C assumed" % a.assume_iat))
    first_tot = fnum(rows[0], "total_l", 0)
    last_tot = fnum(rows[-1], "total_l", 0)
    print("Launcher counters in logs: total_km %.1f -> %.1f, total_l %.2f -> %.2f" % (
        fnum(rows[0], "total_km", 0), fnum(rows[-1], "total_km", 0), first_tot, last_tot))
    print("-" * 78)
    print("%-44s %7s %7s %8s %8s" % ("Режим", "часы", "км", "л(0.78)", "л(v3.1)"))
    for b in total:
        print("%-44s %7.2f %7.1f %8.2f %8.2f" % (b.name, b.sec / 3600.0, b.km, b.l_old, b.l_new))
    print("%-44s %7.2f %7.1f %8.2f %8.2f" % ("ИТОГО", sum(b.sec for b in total) / 3600.0, tot_km, tot_lo, tot_ln))
    print("-" * 78)

    def per100(l, km):
        return (l / km * 100.0) if km > 0.2 else float("nan")

    idle_lo = warm.l_old + hot.l_old
    idle_ln = warm.l_new + hot.l_new
    print("Доля топлива на 0 км/ч: %.0f%% (старая модель), %.0f%% (v3.1)" % (
        100 * idle_lo / tot_lo if tot_lo else 0, 100 * idle_ln / tot_ln if tot_ln else 0))
    print("Средний ХХ: прогрев %.2f / %.2f л/ч, горячий %.2f / %.2f л/ч (0.78 / v3.1)" % (
        warm.l_old / (warm.sec / 3600) if warm.sec else 0, warm.l_new / (warm.sec / 3600) if warm.sec else 0,
        hot.l_old / (hot.sec / 3600) if hot.sec else 0, hot.l_new / (hot.sec / 3600) if hot.sec else 0))
    print()
    print("Расход, л/100 км                 старая(0.78)   v3.1 VE(MAP)")
    print("  Всего (как на экране)           %6.1f        %6.1f" % (per100(tot_lo, tot_km), per100(tot_ln, tot_km)))
    print("  Без прогревов на месте          %6.1f        %6.1f" % (
        per100(tot_lo - warm.l_old, tot_km), per100(tot_ln - warm.l_new, tot_km)))
    print("  Чистое движение (только >0)     %6.1f        %6.1f" % (
        per100(drive.l_old, drive.km), per100(drive.l_new, drive.km)))
    if tot_lo > 0:
        print("  Коррекция v3.1 vs 0.78: %+.1f%%" % (100.0 * (tot_ln / tot_lo - 1.0)))

    print("-" * 78)
    print("Сессии (запуски двигателя):")
    for s in sessions:
        if s["l_old"] <= 0.001:
            continue
        print("  %s  ОЖ старт %4s°C  прогрев на месте %5.1f мин  %5.1f км  %.2f л -> %.2f л" % (
            s["start"].strftime("%Y-%m-%d %H:%M"), int(s["cool0"]) if s["cool0"] > -100 else "—",
            s["warm_sec"] / 60.0, s["km"], s["l_old"], s["l_new"]))

    if map_hist:
        print("-" * 78)
        print("Распределение MAP (двигатель работает):")
        tot_s = sum(map_hist.values())
        for b in sorted(map_hist):
            share = map_hist[b] / tot_s
            print("  %3d-%3d кПа  %5.1f%%  %s" % (b, b + 4, 100 * share, "#" * int(share * 60)))

    if a.pump_liters:
        print("-" * 78)
        sug = (a.pump_liters / tot_ln - 1.0) * 100.0 if tot_ln > 0 else 0.0
        print("Заправка: факт %.2f л, v3.1 насчитал %.2f л -> поправка в меню ● OBD: %+.0f%%" % (
            a.pump_liters, tot_ln, sug))
    print("=" * 78)


if __name__ == "__main__":
    main()
