"""Unit tests for paired performance benchmark analysis."""

from __future__ import annotations

import importlib.util
import json
import os
import shutil
import subprocess
import unittest
from pathlib import Path
from types import SimpleNamespace


MODULE_PATH = Path(__file__).resolve().parents[1] / "performance_over_perl.py"
SPEC = importlib.util.spec_from_file_location("performance_over_perl", MODULE_PATH)
assert SPEC is not None and SPEC.loader is not None
benchmark = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(benchmark)


def run(rate: float, checksum: str = "same") -> dict:
    window = {"work_units_per_second": rate, "checksum": checksum}
    return {"stable": True, "measurements": [window, window], "checksum": checksum}


class GeneralCallWorkloadTests(unittest.TestCase):
    def test_detects_current_and_previous_release_fallback_diagnostics(self) -> None:
        stderr = ("Note: Interpreter fallback for main program at x:1 due to VerifyError\n"
                  "Note: Using interpreter fallback (verify error at first call).\n"
                  "Note: Method too large, using interpreter backend.\n"
                  "Note: JVM compilation succeeded.\n")
        notes = benchmark.interpreter_fallback_notes(stderr)
        self.assertEqual(len(notes), 3)

    def test_excludes_interpreter_fallback_from_release_comparison(self) -> None:
        for fallback_engine in ("candidate", "reference"):
            with self.subTest(fallback_engine=fallback_engine):
                engines = {"candidate": run(110.0), "reference": run(100.0)}
                engines[fallback_engine]["fallback_notes"] = [
                    "Note: Using interpreter fallback"
                ]
                pairs = [{"workload": "method_anchor", "pair_number": 1,
                          "engines": engines}]

                result = benchmark.summarize(pairs, ("method_anchor",),
                                             "candidate", "reference")

                self.assertEqual(result["groups"]["method_anchor"]["complete_pairs"], 0)
                self.assertEqual(result["groups"]["method_anchor"]["pair_ratios"], [])

    def test_general_call_workers_match_expected_results_on_system_perl(self) -> None:
        perl = shutil.which("perl")
        timeout = shutil.which("timeout")
        self.assertIsNotNone(perl)
        self.assertIsNotNone(timeout)
        root = MODULE_PATH.parents[2]
        worker = root / "dev/bench/performance_workload.pl"
        expected = {
            "call_lexical_implicit": "2",
            "call_lexical_explicit": "2",
            "call_literal": "18",
            "closure_constant": "18",
            "method_get_implicit": "23",
            "method_get_self": "23",
            "method_add_lexical": "24",
            "method_add_literal": "24",
            "method_add_unused_arg": "24",
            "method_return_self": "PerlOnJava::Bench::General",
            "object_construct_release": "23",
        }
        for workload, result_checksum in expected.items():
            with self.subTest(workload=workload):
                result = subprocess.run(
                    [timeout, "15", perl, str(worker), workload],
                    cwd=root,
                    env={**os.environ, "PERLONJAVA_REPO_ROOT": str(root)},
                    input='{"seconds":0.01}\n',
                    text=True,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.STDOUT,
                    check=True,
                )
                ready, measured = [json.loads(line) for line in result.stdout.splitlines()]
                self.assertTrue(ready["ready"])
                self.assertEqual(measured["workload"], workload)
                self.assertGreater(measured["operations"], 0)
                self.assertEqual(measured["checksum"], result_checksum)
                self.assertEqual(measured["result_checksum"], result_checksum)
                self.assertTrue(measured["checksum_verified"])


if __name__ == "__main__":
    unittest.main()
