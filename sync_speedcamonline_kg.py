#!/usr/bin/env python3
"""
Fetches the complete, live Kyrgyzstan ("Безопасный город" Stage 1 & 2 + highway radars)
speed camera database directly from SpeedCamOnLine.ru's public GeoJSON API (including
exact radar cone azimuths from type=grafics), writes cameras/speedcam_kg.txt and
assets/speedcam_kg.txt, and optionally commits & pushes to GitHub.
"""
import json
import math
import pathlib
import re
import ssl
import subprocess
import sys
import time
import urllib.request

MIN_EXPECTED_CAMERAS = 500

CTX = ssl.create_default_context()
if "--insecure" in sys.argv:
    CTX.check_hostname = False
    CTX.verify_mode = ssl.CERT_NONE

# Verified field overrides on M-41 Bishkek-Kara-Balta corridor:
# Sadovoe (42.85298, 74.19996) only fires eastbound (86 deg toward Bishkek); suppress false westbound twin (266 deg).
EXCLUDED_COORDS_BEARINGS = [
    (74.19905, 42.85304, 266),
]

HEADERS = {
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64)",
    "Referer": "https://speedcamonline.ru/geo/42.87460/74.59980/14/",
}

# Grid tiles covering all populated & highway corridors across Kyrgyzstan at zoom=14
# (zoom>=14 guarantees SpeedCamOnLine returns exact radar cone polygons in type=grafics!)
KG_TILES = [
    # Chuy Valley West & East (Chaldovar - Kara-Balta - Belovodskoe - Sokuluk - Bishkek - Kant - Tokmok - Kemin)
    (73.60, 42.60, 74.45, 43.10),
    (74.45, 42.65, 74.85, 43.05),
    (74.85, 42.65, 75.95, 43.00),
    # Boom Gorge & Issyk-Kul Ring (Balykchy - Cholpon-Ata - Karakol - Bokonbaevo)
    (75.95, 42.05, 77.35, 42.85),
    (77.35, 42.05, 78.65, 42.90),
    # Bishkek - Osh Highway (Too-Ashuu - Suusamyr - Toktogul - Kara-Kul - Tash-Kumyr)
    (72.00, 41.20, 74.20, 42.60),
    # Talas Valley
    (70.80, 42.15, 73.20, 42.85),
    # Jalal-Abad, Uzgen, Osh & Batken
    (71.50, 40.10, 73.80, 41.25),
    (69.40, 39.70, 71.50, 40.50),
    # Naryn - At-Bashy - Torugart
    (74.80, 40.40, 76.80, 42.05),
]


def fetch_json(url: str):
    req = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=25, context=CTX) as resp:
        raw = resp.read().decode("utf-8", errors="replace").strip()
        if not raw:
            return {"features": []}
        return json.loads(raw)


def bearing_deg(lat1: float, lon1: float, lat2: float, lon2: float) -> int:
    dy = lat2 - lat1
    dx = (lon2 - lon1) * math.cos(math.radians(lat1))
    return int(round((math.degrees(math.atan2(dx, dy)) + 360.0) % 360.0)) % 360


def dist_m(lon1: float, lat1: float, lon2: float, lat2: float) -> float:
    dx = (lon1 - lon2) * 111320.0 * math.cos(math.radians(lat1))
    dy = (lat1 - lat2) * 110540.0
    return math.hypot(dx, dy)


def main():
    repo_dir = pathlib.Path(__file__).resolve().parent
    cams_by_uuid = {}
    cones_by_uuid = {}

    print("Скачивание живой базы камер Кыргызстана со SpeedCamOnLine.ru (zoom=14 с углами обзора)...")
    for idx, (left, bottom, right, top) in enumerate(KG_TILES, 1):
        cam_url = f"https://speedcamonline.ru/datajson.php?type=cam&left={left}&top={top}&right={right}&bottom={bottom}&zoom=14"
        graf_url = f"https://speedcamonline.ru/datajson.php?type=grafics&left={left}&top={top}&right={right}&bottom={bottom}&zoom=14"

        cd = fetch_json(cam_url)
        gd = fetch_json(graf_url)

        for f in cd.get("features", []):
            fid = f.get("id")
            if fid:
                cams_by_uuid[fid] = f

        for gf in gd.get("features", []):
            gid = gf.get("id", "")
            if gid.endswith("-conus"):
                cones_by_uuid[gid[:-6]] = gf

        print(f"  Сектор {idx}/{len(KG_TILES)} ({left}..{right}, {bottom}..{top}): накоплено объектов {len(cams_by_uuid)}, секторов луча {len(cones_by_uuid)}")

    parsed = []
    # Keep verified user M-41 cameras first (Belovodskoe eastbound, Sadovoe eastbound-only, Sokuluk westbound)
    seed_cameras = [
        (74.16440, 42.84782, 1, 60, 1, 85),
        (74.19996, 42.85298, 1, 60, 1, 86),
        (74.36683, 42.86806, 1, 60, 1, 265),
    ]
    for sc in seed_cameras:
        parsed.append(sc)

    skipped_foreign = 0
    skipped_deleted = 0

    for uid, feat in cams_by_uuid.items():
        props = feat.get("properties", {})
        caption = props.get("iconCaption", "")
        if caption != "Контроль ПДД":
            skipped_deleted += 1
            continue

        body = props.get("balloonContentBody", "")
        hint = props.get("hintContent", "")
        combined = body + " " + hint

        # Exclude foreign neighboring countries (Kazakhstan KZ-, Uzbekistan UZ-, Tajikistan TJ-)
        if re.search(r"Старый номер:\s*(KZ|UZ|TJ|RU|CN)-", combined):
            skipped_foreign += 1
            continue
        if "Муляж" in combined or "муляж" in combined or "KG-00-93515" in combined:
            skipped_deleted += 1
            continue

        # Must be inside Kyrgyzstan (either tagged KG- or inside strict interior KG coordinates)
        coords = feat.get("geometry", {}).get("coordinates", [])
        if len(coords) < 2:
            continue
        lat, lon = float(coords[0]), float(coords[1])

        is_kg_tag = ("KG-" in combined) or ("Кыргыз" in combined) or ("Бишкек" in combined) or ("Ош" in combined)
        if not is_kg_tag:
            # Strict interior check if country prefix is omitted on a fresh point
            if lat > 42.92 or (lon < 71.0 and lat > 40.4):
                skipped_foreign += 1
                continue

        # Speed limit extraction
        m_spd = re.search(r"Ограничение скорости:\s*(\d+)", body)
        spd = int(m_spd.group(1)) if m_spd else 0
        cam_type = 1
        if spd == 0:
            # Red-light / stop-line / intersection Safe City complex without posted speed limit:
            # keep spd = 0 so launcher announces generic "Впереди камера" instead of inventing "60"!
            spd = 0
            cam_type = 2
        elif spd < 20 or spd > 130:
            spd = 60

        # Exact car heading from radar cone polygon
        dir_type = 0
        direction = 0
        cone = cones_by_uuid.get(uid)
        if cone:
            try:
                ring = cone["geometry"]["coordinates"][0]
                if len(ring) >= 3:
                    p0 = ring[0]
                    mid_lat = (float(ring[1][0]) + float(ring[2][0])) / 2.0
                    mid_lon = (float(ring[1][1]) + float(ring[2][1])) / 2.0
                    direction = bearing_deg(mid_lat, mid_lon, float(p0[0]), float(p0[1]))
                    dir_type = 1
            except Exception:
                dir_type = 0
                direction = 0

        # Skip field-verified false directional duplicates (e.g. Sadovoe westbound 266 deg)
        excluded_manual = False
        for ex_lon, ex_lat, ex_brg in EXCLUDED_COORDS_BEARINGS:
            if dist_m(lon, lat, ex_lon, ex_lat) < 35.0:
                diff_b = abs(((direction - ex_brg + 540) % 360) - 180)
                if dir_type == 1 and diff_b <= 35:
                    excluded_manual = True
                    break
        if excluded_manual:
            skipped_deleted += 1
            continue

        # Deduplicate exact same pole+direction within 12 meters & 25 degrees
        dup = False
        for ex_lon, ex_lat, _, _, ex_dt, ex_dir in parsed:
            if dist_m(lon, lat, ex_lon, ex_lat) < 12.0:
                diff_b = abs(((direction - ex_dir + 540) % 360) - 180)
                if ex_dt == dir_type and (dir_type == 0 or diff_b <= 25):
                    dup = True
                    break
        if dup:
            continue

        parsed.append((lon, lat, cam_type, spd, dir_type, direction))

    if len(parsed) < MIN_EXPECTED_CAMERAS:
        raise RuntimeError(
            f"АВАРИЙНАЯ ОСТАНОВКА: получено всего {len(parsed)} камер (< {MIN_EXPECTED_CAMERAS}). "
            "Существующая база cameras/speedcam_kg.txt НЕ перезаписана!"
        )

    now_epoch = int(time.time())
    now_iso = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now_epoch))
    lines = [
        "# KC97 Cockpit Complete Kyrgyzstan SpeedCam Database (SpeedCamOnLine.ru KG Live Sync)",
        f"# DB_EPOCH: {now_epoch} ({now_iso})",
        "# Covers Bishkek, Chuy (Chaldovar-Kara-Balta-Belovodskoe-Sokuluk-Kant-Tokmok-Kemin), Boom, Issyk-Kul, Bishkek-Osh, Osh, Jalal-Abad, Talas, Naryn",
        "# Format (SpeedCamOnLine / Navitel): IDX,X(lon),Y(lat),TYPE,SPEED,DIRTYPE,DIRECTION",
        "IDX,X,Y,TYPE,SPEED,DIRTYPE,DIRECTION",
    ]
    for i, (lon, lat, tp, sp, dt, dr) in enumerate(parsed, 1):
        lines.append(f"{i},{lon:.5f},{lat:.5f},{tp},{sp},{dt},{dr}")

    content = "\n".join(lines) + "\n"
    for rel_target in [("cameras", "speedcam_kg.txt"), ("assets", "speedcam_kg.txt")]:
        dst = repo_dir.joinpath(*rel_target)
        tmp = dst.with_suffix(".txt.tmp")
        tmp.write_text(content, encoding="utf-8")
        tmp.replace(dst)

    with_dir = sum(1 for c in parsed if c[4] == 1)
    print(f"\nГОТОВО! Сохранено активных камер по Кыргызстану: {len(parsed)} (из них с точным лучом направления: {with_dir}).")
    print(f"Отфильтровано удалённых/муляжей: {skipped_deleted}, приграничных KZ/UZ/TJ: {skipped_foreign}.")

    if "--push" in sys.argv:
        subprocess.run(["git", "add", "cameras/speedcam_kg.txt", "assets/speedcam_kg.txt"], cwd=repo_dir, check=True)
        st = subprocess.run(["git", "status", "--porcelain", "cameras/speedcam_kg.txt", "assets/speedcam_kg.txt"],
                            cwd=repo_dir, capture_output=True, text=True, check=True)
        if st.stdout.strip():
            subprocess.run(["git", "commit", "-m", f"Sync full Kyrgyzstan SpeedCamOnLine database ({len(parsed)} active cameras with exact azimuths)"], cwd=repo_dir, check=True)
            subprocess.run(["git", "push", "origin", "main"], cwd=repo_dir, check=True)
            print("База автоматически отправлена в GitHub (main)!")


if __name__ == "__main__":
    main()
