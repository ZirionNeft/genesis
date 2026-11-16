#!/usr/bin/env python3
"""Read a console log from ActiveContactProbe; PASS covers only the headless technical scenario, never Native Ready."""
import argparse
import json
import math
from pathlib import Path
import re

PROFILES = {"fox": "Fox", "wolf_black": "Wolf_Black", "wolf_white": "Wolf_White"}
ANSI = re.compile(r"\x1b\[[0-9;]*m")


def field(line, key):
    match = re.search(r"(?:^| )" + re.escape(key) + r"=([^ ]+)", line)
    return match.group(1) if match else None


def audit(text):
    lines = ANSI.sub("", text).splitlines()
    result = {}
    for profile, source in PROFILES.items():
        own = [line for line in lines if field(line, "profile") == profile]
        status = [line for line in own if "Genesis contact status:" in line]
        motions = [line for line in own if "Genesis contact motion:" in line]
        environment = [line for line in own if "Genesis contact environment:" in line]
        refs = [line for line in own if field(line, "boundary") == "REF_REGISTERED" and "Genesis contact boundary:" in line]
        holders = [line for line in own if field(line, "boundary") == "HOLDER_ADD"]
        focus = [line for line in status if field(line, "role") == "Genesis_ContactProbe_" + source and field(line, "phase") == "2"]
        errors = []
        if len(refs) != 2 or len(holders) != 2:
            errors.append("missing_or_repeated_transition_boundaries")
        for line in refs:
            if any(field(line, key) != value for key, value in {"sameNpc": "true", "active": "true", "alive": "true", "sameStats": "true", "differences": "[]", "storeThread": "true"}.items()):
                errors.append("ref_data_not_preserved")
            try:
                before, after = float(field(line, "hpAtDetach")), float(field(line, "hpNow"))
                if not math.isfinite(before) or not math.isfinite(after) or before <= 0 or before != after:
                    errors.append("health_changed_during_reset")
            except (TypeError, ValueError):
                errors.append("health_evidence_missing")
        if any(field(line, "differences") != "[]" for line in holders):
            errors.append("holder_data_changed")
        if not focus or field(focus[-1], "targetAnchor") != "true" or field(focus[-1], "headChanged") != "true":
            errors.append("focus_not_observed")
        try:
            if len(motions) < 3 or not math.isfinite(float(field(motions[-3], "facingAnchor"))) or float(field(motions[-3], "facingAnchor")) < .99:
                errors.append("target_facing_not_observed")
            if int(field(motions[-3], "nativeCanary")) != 1 or int(field(motions[-3], "deferredTicks")) <= 0:
                errors.append("native_deferred_positive_control_missing")
            if field(motions[-1], "deferredTicks") != field(motions[-2], "deferredTicks") or field(motions[-1], "movedAfterReset") != "true":
                errors.append("deferred_queue_or_normal_movement_not_confirmed")
        except (IndexError, TypeError, ValueError):
            errors.append("incomplete_motion_evidence")
        if not status or any(field(line, "failure") != "null" for line in status):
            errors.append("reported_preservation_failure")
        elif any(field(status[-1], key) != value for key, value in {"role": source, "phase": "2", "removes": "2", "adds": "2", "ownEffects": "0", "suppressed": "1", "nativeDeferredEffects": "0", "alive": "true", "active": "true"}.items()):
            errors.append("final_state_or_effect_cancellation_failed")
        if not environment or any(field(line, "breathable") != "true" for line in environment):
            errors.append("unsafe_or_unknown_environment")
        try:
            oxygen = [float(field(line, "oxygen")) for line in environment]
            if not oxygen or len(set(oxygen)) != 1 or any(not math.isfinite(value) or value <= 0 for value in oxygen):
                errors.append("oxygen_changed_or_unobserved")
        except (TypeError, ValueError):
            errors.append("oxygen_evidence_missing")
        result[profile] = {"status": "PASS" if not errors else "INCONCLUSIVE", "errors": sorted(set(errors))}
    return {"technicalScenarioPass": all(row["status"] == "PASS" for row in result.values()),
            "profiles": result, "nativeReady": False, "realPlayerFocusVerified": False,
            "scope": "new isolated active fixtures; synthetic actor/data witnesses; normal transitions only"}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("log", type=Path)
    args = parser.parse_args()
    try:
        report = audit(args.log.read_text(encoding="utf-8"))
    except (OSError, UnicodeError) as error:
        parser.error(str(error))
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0 if report["technicalScenarioPass"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
