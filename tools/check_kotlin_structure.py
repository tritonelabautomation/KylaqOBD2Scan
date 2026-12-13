#!/usr/bin/env python3
"""
check_kotlin_structure.py

Validates that the KylaqOBD2Scan UI & Ledger fixes are present in source:

  Task 1  TripDetailScreen.kt
            - 5 unified sections: Hero Route & Odo, Fuel & Cost, Powertrain,
              Electrical/Start-Stop, Driving Score
            - duplicate metric cards removed (no leftover "Trip summary" /
              "Fuel usage" / "Driver events" blocks)
            - standard Odometer headers use CyberCyan (no WarningRed)

  Task 2  TripsScreen.kt & TripRepository.kt
            - child legs hidden when merged (mergedIntoId == null) -> only the
              master "Merged Run" is shown
            - ODO line on every trip card:
              "ODO: Start X,XXX.X km -> End X,XXX.X km (Δ +XX.X km)"

  Task 3  FillMissingTripDialog.kt
            - "🛠️ Service / Bay Run" tab with Pollen filter tagging, invoice
              cost field and PDF bill picker
            - "Sport (S)" button text wrapping fixed (maxLines = 1, softWrap off)

  Task 4  Release version bump to >= 1.0.885

Exit code 0 when all required checks pass, 1 otherwise.
"""

import os
import re
import sys

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# ---- file locations (relative to repo root) ----
TRIP_DETAIL = "app/src/main/java/com/example/ui/screens/TripDetailScreen.kt"
TRIPS_SCREEN = "app/src/main/java/com/example/ui/screens/TripsScreen.kt"
TRIP_REPO = "app/src/main/java/com/example/data/db/TripRepository.kt"
FILL_DIALOG = "app/src/main/java/com/example/ui/screens/FillMissingTripDialog.kt"
TRIP_ENTITY = "app/src/main/java/com/example/data/db/entities/TripEntities.kt"
MIGRATIONS = "app/src/main/java/com/example/data/db/Migrations.kt"
APP_DB = "app/src/main/java/com/example/data/db/AppDatabase.kt"
TRIP_DAOS = "app/src/main/java/com/example/data/db/dao/TripDaos.kt"
APP_BUILD = "app/build.gradle.kts"

REQUIRED_SECTIONS = [
    "Hero Route & Odo",
    "Fuel & Cost",
    "Powertrain",
    "Electrical/Start-Stop",
    "Driving Score",
]

DUPLICATE_LEFTOVERS = [
    "Trip summary",
    "Fuel usage",
    "Driver events",
]


def read(rel):
    path = os.path.join(REPO_ROOT, rel)
    if not os.path.exists(path):
        return None
    with open(path, "r", encoding="utf-8") as f:
        return f.read()


def check(name, ok, detail=""):
    mark = "PASS" if ok else "FAIL"
    line = f"[{mark}] {name}"
    if detail:
        line += f" -- {detail}"
    print(line)
    return ok


def brace_balance(src):
    """Naive brace balance (informational only)."""
    opens = src.count("{")
    closes = src.count("}")
    return opens, closes


def main():
    failures = []

    # ---------------- Task 1 : TripDetailScreen ----------------
    td = read(TRIP_DETAIL)
    if td is None:
        failures.append(check("TripDetailScreen.kt exists", False))
    else:
        ok = True
        for sec in REQUIRED_SECTIONS:
            present = sec in td
            ok = ok and present
            if not present:
                print(f"   missing section: {sec!r}")
        failures.append(check("TripDetailScreen has 5 unified sections", ok,
                              f"{sum(s in td for s in REQUIRED_SECTIONS)}/5 found"))

        # duplicate leftover blocks must be gone
        dup = [d for d in DUPLICATE_LEFTOVERS if d in td]
        failures.append(check("TripDetailScreen duplicate cards removed", not dup,
                              f"leftovers: {dup}" if dup else "none"))

        # standard Odometer headers must use CyberCyan, not WarningRed
        uses_warning_red = "WarningRed" in td
        uses_cyber_cyan = "CyberCyan" in td
        failures.append(check("TripDetailScreen odometer uses CyberCyan (no WarningRed)",
                              (not uses_warning_red) and uses_cyber_cyan,
                              "WarningRed present" if uses_warning_red else "CyberCyan present"))

    # ---------------- Task 2 : TripsScreen + TripRepository ----------------
    ts = read(TRIPS_SCREEN)
    if ts is None:
        failures.append(check("TripsScreen.kt exists", False))
    else:
        has_merged = "Merged Run" in ts
        has_odo = "ODO: Start" in ts
        has_merged_into = "mergedIntoId" in ts
        has_delta = "Δ" in ts
        failures.append(check("TripsScreen shows 'Merged Run' master", has_merged))
        failures.append(check("TripsScreen ODO line on every card", has_odo and has_delta,
                              "ODO: Start + Δ present" if (has_odo and has_delta) else "missing"))
        failures.append(check("TripsScreen hides merged child legs (mergedIntoId)", has_merged_into))

    tr = read(TRIP_REPO)
    if tr is None:
        failures.append(check("TripRepository.kt exists", False))
    else:
        has_master_flow = "masterTripsFlow" in tr
        has_merged_id = "mergedIntoId" in tr
        failures.append(check("TripRepository exposes masterTripsFlow (merged legs hidden)",
                              has_master_flow and has_merged_id))

    # data layer supporting the merge / odometer model
    ent = read(TRIP_ENTITY)
    ent_ok = ent is not None and "mergedIntoId" in ent and "startOdometerKm" in ent and "endOdometerKm" in ent
    failures.append(check("TripEntity has mergedIntoId + odometer fields", ent_ok))

    mig = read(MIGRATIONS)
    mig_ok = mig is not None and "MIGRATION_8_9" in mig
    failures.append(check("Migrations define MIGRATION_8_9", mig_ok))

    db = read(APP_DB)
    db_ok = db is not None and re.search(r"version\s*=\s*9\b", db) is not None and "MIGRATION_8_9" in db
    failures.append(check("AppDatabase version 9 + MIGRATION_8_9", db_ok))

    daos = read(TRIP_DAOS)
    if daos is None:
        failures.append(check("TripDao exists", False))
    else:
        # master query filters mergedIntoId IS NULL
        has_master_query = "getMasterTripsFlow" in daos and "mergedIntoId IS NULL" in daos
        failures.append(check("TripDao.getMasterTripsFlow filters mergedIntoId IS NULL", has_master_query))

    # ---------------- Task 3 : FillMissingTripDialog ----------------
    fd = read(FILL_DIALOG)
    if fd is None:
        failures.append(check("FillMissingTripDialog.kt exists", False))
    else:
        checks = {
            "Service / Bay Run tab": "🛠️ Service / Bay Run" in fd,
            "Pollen filter tagging": "Pollen" in fd,
            "Invoice cost field": "Invoice Cost" in fd,
            "PDF bill picker (application/pdf)": "application/pdf" in fd,
            "Sport (S) button": "Sport (S)" in fd,
            "Sport (S) wrap fix (maxLines = 1)": "maxLines = 1" in fd,
            "Sport (S) wrap fix (softWrap = false)": "softWrap = false" in fd,
        }
        for label, ok in checks.items():
            failures.append(check(f"FillMissingTripDialog: {label}", ok))

    # ---------------- Task 4 : version bump ----------------
    ab = read(APP_BUILD)
    version_ok = False
    version_str = "?"
    if ab:
        m = re.search(r'versionName\s*=\s*"([0-9]+(?:\.[0-9]+)*)"', ab)
        if m:
            version_str = m.group(1)
            parts = [int(p) for p in version_str.split(".")]
            target = [1, 0, 885]
            while len(parts) < len(target):
                parts.append(0)
            version_ok = parts >= target
    failures.append(check("Release versionName >= 1.0.885", version_ok, f"versionName={version_str}"))

    # ---------------- informational: brace balance ----------------
    print("\n-- informational: brace balance --")
    for rel in [TRIP_DETAIL, TRIPS_SCREEN, TRIP_REPO, FILL_DIALOG, TRIP_DAOS, APP_DB, MIGRATIONS, TRIP_ENTITY]:
        src = read(rel)
        if src is not None:
            o, c = brace_balance(src)
            flag = "" if o == c else "  <-- imbalanced (informational)"
            print(f"   {rel}: {{={o} }}={c}{flag}")

    print("\n========================================")
    passed = sum(1 for f in failures if f)
    total = len(failures)
    if all(failures):
        print(f"RESULT: PASS ({passed}/{total} checks passed)")
        return 0
    else:
        print(f"RESULT: FAIL ({passed}/{total} checks passed)")
        return 1


if __name__ == "__main__":
    sys.exit(main())
