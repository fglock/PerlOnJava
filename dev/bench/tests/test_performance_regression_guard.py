"""Tests for the previous-release benchmark gate."""

from __future__ import annotations

import importlib.util
import unittest
from pathlib import Path


MODULE_PATH = Path(__file__).resolve().parents[1] / "performance_regression_guard.py"
SPEC = importlib.util.spec_from_file_location("performance_regression_guard", MODULE_PATH)
assert SPEC is not None and SPEC.loader is not None
guard = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(guard)


def report(lower_bound: float = 0.9) -> dict:
    return {
        "metadata": {
            "jar_sha256": "candidate-sha",
            "comparison_reference_jar_sha256": "release-sha",
        },
        "summary": {
            "numerator_engine": "candidate",
            "denominator_engine": "reference",
            "groups": {
                workload: {
                    "complete_pairs": 5,
                    "bootstrap_95_percent_interval": [lower_bound, 1.1],
                }
                for workload in guard.GENERAL_WORKLOADS
            },
        },
    }


class PerformanceRegressionGuardTests(unittest.TestCase):
    def test_accepts_all_general_shapes_above_the_lower_bound(self) -> None:
        self.assertEqual(guard.regression_failures(report()), [])

    def test_rejects_a_slowed_general_shape(self) -> None:
        measured = report()
        measured["summary"]["groups"]["method_get_implicit"][
            "bootstrap_95_percent_interval"
        ] = [0.79, 0.95]

        failures = guard.regression_failures(measured)

        self.assertEqual(len(failures), 1)
        self.assertIn("method_get_implicit", failures[0])
        self.assertIn("below 0.800", failures[0])

    def test_rejects_reports_without_enough_eligible_pairs(self) -> None:
        measured = report()
        measured["summary"]["groups"]["call_lexical_implicit"]["complete_pairs"] = 4

        failures = guard.regression_failures(measured)

        self.assertEqual(len(failures), 1)
        self.assertIn("expected at least 5", failures[0])

    def test_rejects_unpinned_or_wrong_direction_comparisons(self) -> None:
        measured = report()
        measured["summary"]["numerator_engine"] = "reference"
        measured["metadata"]["comparison_reference_jar_sha256"] = None

        failures = guard.regression_failures(measured)

        self.assertIn("report numerator is not the candidate JAR", failures)
        self.assertIn("reference JAR hash is missing", failures)

    def test_rejects_comparing_the_candidate_to_itself(self) -> None:
        measured = report()
        measured["metadata"]["comparison_reference_jar_sha256"] = measured["metadata"]["jar_sha256"]

        failures = guard.regression_failures(measured)

        self.assertIn("candidate and reference JAR hashes are identical", failures)

    def test_rejects_non_finite_interval_bounds(self) -> None:
        measured = report()
        measured["summary"]["groups"]["call_lexical_implicit"][
            "bootstrap_95_percent_interval"
        ] = [float("nan"), 1.1]

        failures = guard.regression_failures(measured)

        self.assertEqual(len(failures), 1)
        self.assertIn("not finite", failures[0])


if __name__ == "__main__":
    unittest.main()
