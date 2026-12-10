#!/usr/bin/env python3
"""Fail when general-call performance regresses against a reference JAR."""

from __future__ import annotations

import argparse
import json
import math
from pathlib import Path
from typing import Any


GENERAL_WORKLOADS = (
    "call_lexical_implicit",
    "call_lexical_explicit",
    "call_literal",
    "closure_constant",
    "method_get_implicit",
    "method_get_self",
    "method_add_lexical",
    "method_add_literal",
    "method_add_unused_arg",
    "method_return_self",
    "object_construct_release",
)


def regression_failures(
    report: dict[str, Any],
    workloads: tuple[str, ...] = GENERAL_WORKLOADS,
    minimum_pairs: int = 5,
    minimum_lower_bound: float = 0.8,
) -> list[str]:
    """Return acceptance failures from a candidate/reference paired report."""
    failures = []
    metadata = report.get("metadata", {})
    summary = report.get("summary", {})
    if summary.get("numerator_engine") != "candidate":
        failures.append("report numerator is not the candidate JAR")
    if summary.get("denominator_engine") != "reference":
        failures.append("report denominator is not the reference JAR")
    if not metadata.get("jar_sha256"):
        failures.append("candidate JAR hash is missing")
    if not metadata.get("comparison_reference_jar_sha256"):
        failures.append("reference JAR hash is missing")
    if metadata.get("configuration", {}).get("allow_unavailable_candidate_backends"):
        failures.append("candidate backend observations were allowed to be unavailable")
    if (metadata.get("jar_sha256")
            and metadata.get("jar_sha256") == metadata.get("comparison_reference_jar_sha256")):
        failures.append("candidate and reference JAR hashes are identical")

    groups = summary.get("groups", {})
    for workload in workloads:
        group = groups.get(workload)
        if not group:
            failures.append(f"{workload}: no summary")
            continue
        complete_pairs = group.get("complete_pairs", 0)
        if complete_pairs < minimum_pairs:
            failures.append(
                f"{workload}: {complete_pairs} eligible pairs, expected at least {minimum_pairs}"
            )
            continue
        interval = group.get("bootstrap_95_percent_interval")
        if not isinstance(interval, list) or len(interval) != 2:
            failures.append(f"{workload}: paired 95% interval is missing")
            continue
        try:
            lower_bound = float(interval[0])
        except (TypeError, ValueError):
            failures.append(f"{workload}: paired 95% lower bound is invalid")
            continue
        if not math.isfinite(lower_bound):
            failures.append(f"{workload}: paired 95% lower bound is not finite")
            continue
        if lower_bound < minimum_lower_bound:
            failures.append(
                f"{workload}: lower bound {lower_bound:.3f} is below {minimum_lower_bound:.3f}"
            )
    return failures


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("report", type=Path, help="paired report JSON from performance_over_perl.py")
    parser.add_argument("--minimum-pairs", type=int, default=5)
    parser.add_argument("--minimum-lower-bound", type=float, default=0.8)
    args = parser.parse_args()
    if args.minimum_pairs <= 0:
        parser.error("--minimum-pairs must be positive")
    if not 0 < args.minimum_lower_bound:
        parser.error("--minimum-lower-bound must be positive")
    try:
        report = json.loads(args.report.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        parser.error(f"cannot read report: {exc}")
    failures = regression_failures(
        report,
        minimum_pairs=args.minimum_pairs,
        minimum_lower_bound=args.minimum_lower_bound,
    )
    if failures:
        for failure in failures:
            print(f"FAIL: {failure}")
        return 1
    print("PASS: all general-call workloads meet the reference-JAR regression bound")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
