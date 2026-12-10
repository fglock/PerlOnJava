"""Measured-unit evidence for the original performance portfolio."""

import importlib.util
import json
import os
import shutil
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
TIMEOUT = shutil.which("timeout") or shutil.which("gtimeout")


def load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


benchmark = load("portfolio_backend_evidence", ROOT / "dev/bench/performance_over_perl.py")
guard = load("portfolio_backend_guard", ROOT / "dev/bench/performance_regression_guard.py")


class PortfolioBackendEvidenceTests(unittest.TestCase):
    def test_missing_window_and_missing_required_unit_are_ineligible(self):
        required = benchmark.required_backend_units("numeric")
        self.assertEqual(required, {"main_program", "run_worker", "perform_one"})
        units = benchmark.measured_unit_backends([
            {"unit_backends": {"main_program": "jvm", "run_worker": "jvm",
                               "perform_one": "jvm"}},
            {"unit_backends": {"main_program": "jvm", "run_worker": "jvm"}},
        ], required)
        self.assertEqual(units["perform_one"], "mixed")
        self.assertIn("perform_one=mixed",
                      benchmark.unit_backend_ineligible_reason("candidate", units))
        self.assertIsNotNone(benchmark.unit_backend_ineligible_reason("candidate", {}))
        malformed = benchmark.measured_unit_backends([
            {"unit_backends": {"main_program": None, "run_worker": "jvm",
                               "perform_one": "jvm"}},
        ], required)
        self.assertEqual(malformed["main_program"], "unknown")
        self.assertIsNotNone(benchmark.unit_backend_ineligible_reason("candidate", malformed))

    def test_unavailable_candidate_requires_explicit_diagnostic_mode(self):
        units = {"main_program": "unavailable"}
        self.assertIsNotNone(benchmark.unit_backend_ineligible_reason("candidate", units))
        self.assertIsNone(benchmark.unit_backend_ineligible_reason("reference", units))
        self.assertIsNone(benchmark.unit_backend_ineligible_reason("candidate", units, True))
        self.assertIsNotNone(benchmark.unit_backend_ineligible_reason(
            "reference", {"main_program": "jvm", "callee": "unavailable"}))
        self.assertIsNotNone(benchmark.unit_backend_ineligible_reason(
            "candidate", {"main_program": "jvm", "callee": "unavailable"}, True))
        self.assertIsNotNone(benchmark.unit_backend_ineligible_reason(
            "reference", units, probe_available=True))
        self.assertIsNotNone(benchmark.unit_backend_ineligible_reason(
            "candidate", {"main_program": "jvm"}, probe_available=False))
        self.assertIsNone(benchmark.measured_probe_availability([
            {"backend_probe_available": True}, {"backend_probe_available": False},
        ]))
        failures = guard.regression_failures({
            "metadata": {"jar_sha256": "candidate", "comparison_reference_jar_sha256": "parent",
                         "configuration": {"allow_unavailable_candidate_backends": True}},
            "summary": {"numerator_engine": "candidate", "denominator_engine": "reference"},
        }, workloads=())
        self.assertTrue(any("backend" in failure for failure in failures))

    @unittest.skipUnless(TIMEOUT, "timeout utility is required for child JVM safety")
    def test_numeric_worker_reports_program_and_hot_units(self):
        for executable, options in (("perl", []), (str(ROOT / "jperl"), ["--interpreter"])):
            with self.subTest(executable=executable):
                env = os.environ.copy()
                env["PERLONJAVA_REPO_ROOT"] = str(ROOT)
                result = subprocess.run(
                    [TIMEOUT, "60", executable, *options,
                     str(ROOT / "dev/bench/performance_workload.pl"), "numeric"],
                    cwd=ROOT, env=env, input='{"seconds":0.001}\n', text=True,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=70, check=False,
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                ready, measurement = map(json.loads, result.stdout.splitlines())
                self.assertTrue(ready["ready"])
                expected = "interpreter" if options else "unavailable"
                self.assertEqual(measurement["backend_probe_available"], bool(options))
                self.assertEqual(measurement["unit_backends"],
                                 {name: expected for name in benchmark.required_backend_units("numeric")})


if __name__ == "__main__":
    unittest.main()
