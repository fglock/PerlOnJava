"""Tests for per-unit backend observations in benchmark windows."""

from __future__ import annotations

import importlib.util
import unittest
from pathlib import Path

PATH = Path(__file__).resolve().parents[1] / "performance_over_perl.py"
SPEC = importlib.util.spec_from_file_location("performance_over_perl_units", PATH)
assert SPEC is not None and SPEC.loader is not None
benchmark = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(benchmark)


class MeasuredUnitBackendsTests(unittest.TestCase):
    def test_consistent_observations_are_reported_per_unit(self) -> None:
        windows = [
            {"unit_backends": {"main_program": "jvm", "callee": "interpreter"}},
            {"unit_backends": {"main_program": "jvm", "callee": "interpreter"}},
        ]
        units = benchmark.measured_unit_backends(windows)
        self.assertEqual(units, {"main_program": "jvm", "callee": "interpreter"})
        self.assertIn("callee=interpreter",
                      benchmark.unit_backend_ineligible_reason("candidate", units))

    def test_backend_changes_are_ineligible(self) -> None:
        units = benchmark.measured_unit_backends([
            {"unit_backends": {"callee": "jvm"}},
            {"unit_backends": {"callee": "interpreter"}},
        ])
        self.assertEqual(units["callee"], "mixed")
        self.assertIn("callee=mixed",
                      benchmark.unit_backend_ineligible_reason("candidate", units))

    def test_legacy_release_without_probe_remains_reported_as_unavailable(self) -> None:
        units = benchmark.measured_unit_backends([
            {"unit_backends": {"main_program": "unavailable", "callee": "unavailable"}},
        ])
        self.assertEqual(units["callee"], "unavailable")
        self.assertIsNone(benchmark.unit_backend_ineligible_reason("reference", units))


if __name__ == "__main__":
    unittest.main()
