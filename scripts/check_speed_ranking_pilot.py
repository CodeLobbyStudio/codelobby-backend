#!/usr/bin/env python3
"""Summarize held-out lobby sessions against preregistered speed controls."""

import argparse
import json
import math
from pathlib import Path


def load_sessions(path):
    sessions = json.loads(path.read_text(encoding="utf-8"))["sessions"]
    identifiers = [session["id"] for session in sessions]
    if not identifiers or not all(identifiers) or len(set(identifiers)) != len(identifiers):
        raise ValueError("Provide unique identifiers for independent sessions")
    return sessions


def verify_table(table):
    result = table["result"]
    controls = table["controls"]
    entries = {entry["userId"]: entry for entry in result["entries"]}
    ready = result["status"] == "READY" and result["rounds"] == 24
    expected_order = sum(control["expected"] == "FASTER" for control in controls)
    if not controls or any(row["expected"] not in ("SAME", "FASTER") or row["first"] == row["second"]
                           for row in controls):
        raise ValueError("Each table needs distinct, explicitly labeled control pairs")
    if not ready:
        return 0, expected_order, 0

    margin = result["minimumRatio"]
    if not math.isfinite(margin) or not 1 <= margin <= 1.22:
        raise ValueError("Invalid comparison margin")
    errors = 0
    resolved = 0
    for pair in controls:
        first = entries[pair["first"]]
        second = entries[pair["second"]]
        forward = first["upper"] * margin < second["lower"]
        reverse = second["upper"] * margin < first["lower"]
        if pair["expected"] == "SAME":
            errors += int(forward or reverse)
        else:
            errors += int(reverse)
            resolved += int(forward)
    return errors, expected_order, resolved


def qualification(sessions):
    failed_sessions = 0
    expected_pairs = 0
    resolved_pairs = 0
    for session in sessions:
        tables = session["tables"]
        if not tables:
            raise ValueError("Every session needs at least one table")
        if {pair["expected"] for table in tables for pair in table["controls"]} != {"SAME", "FASTER"}:
            raise ValueError("Every session needs both equal and substantial-speed controls")
        checks = [verify_table(table) for table in tables]
        failed_sessions += int(any(errors for errors, _, _ in checks))
        expected_pairs += sum(expected for _, expected, _ in checks)
        resolved_pairs += sum(resolved for _, _, resolved in checks)

    upper = 1 - 0.05 ** (1 / len(sessions)) if failed_sessions == 0 else None
    resolution = resolved_pairs / expected_pairs
    return {
        "state": "QUALIFIED" if upper is not None and upper < 0.02 and resolution >= 0.90 else "PILOT",
        "independentSessions": len(sessions), "sessionsWithFalseOrder": failed_sessions,
        "upperFailureRate95": upper, "resolvedSubstantialDifferences": resolved_pairs,
        "substantialDifferences": expected_pairs, "resolution": resolution,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("corpus", type=Path)
    parser.add_argument("--require-qualified", action="store_true")
    args = parser.parse_args()
    result = qualification(load_sessions(args.corpus))
    print(json.dumps(result, indent=2))
    if args.require_qualified and result["state"] != "QUALIFIED":
        raise SystemExit(1)


if __name__ == "__main__":
    main()
