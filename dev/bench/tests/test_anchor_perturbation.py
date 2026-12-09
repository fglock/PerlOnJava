"""Contract tests for representative anchor variants."""

from __future__ import annotations

import importlib.util
import json
import os
import shutil
import subprocess
import unittest
from pathlib import Path

PATH = Path(__file__).resolve().parents[1] / "performance_over_perl.py"
SPEC = importlib.util.spec_from_file_location("performance_over_perl", PATH)
assert SPEC is not None and SPEC.loader is not None
benchmark = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(benchmark)


def pair(workload: str, number: int, rate: float, **overrides) -> dict:
    measured = {"stable": True, "priority_verified": True, "checksum": "same",
                "measurements": [{"work_units_per_second": rate, "checksum_verified": True}]}
    measured.update(overrides)
    return {"workload": workload, "pair_number": number, "measurement_eligible": True,
            "engines": {"jperl": measured}}


class AnchorPerturbationTests(unittest.TestCase):
    def test_acceptance_requires_representative_anchors(self) -> None:
        metadata = {"protocol_eligibility": {"acceptance_protocol": True}}
        reports = {name: {"representative": True} for name in benchmark.ANCHOR_VARIANTS}
        summary = {"anchor_perturbations": reports}
        self.assertEqual(benchmark.evidence_class(metadata, summary), "acceptance_candidate")
        reports["method_anchor"]["representative"] = None
        self.assertEqual(benchmark.evidence_class(metadata, summary), "diagnostic_only")
        reports["method_anchor"]["representative"] = False
        self.assertEqual(benchmark.evidence_class(metadata, summary), "diagnostic_only")

    def test_summary_separates_anchor_and_general_groups(self) -> None:
        result = benchmark.summarize([], ("method_anchor", "call_literal"))
        self.assertEqual(set(result["workload_tables"]["anchors"]), {"method_anchor"})
        self.assertEqual(set(result["workload_tables"]["general_calls"]), {"call_literal"})

    def test_variants_match_the_original_anchors_on_standard_perl(self) -> None:
        root = PATH.parents[2]
        for workload, checksum in (("method_anchor_lexical", "400080000"),
                                   ("method_anchor_unused", "400080000"),
                                   ("closure_anchor_implicit", "1440000")):
            with self.subTest(workload=workload):
                process = subprocess.run(
                    [shutil.which("timeout"), "30", shutil.which("perl"),
                     str(root / "dev/bench/performance_workload.pl"), workload],
                    cwd=root, env={**os.environ, "PERLONJAVA_REPO_ROOT": str(root)},
                    input='{"seconds":0.01}\n', text=True,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
                ready, measurement = map(json.loads, process.stdout.splitlines())
                self.assertTrue(ready["ready"])
                self.assertTrue(measurement["checksum_verified"])
                self.assertEqual(measurement["checksum"], checksum)
                self.assertEqual(measurement["operation_units"], 20000)

    def test_worker_accepts_general_json_requests_and_reports_invalid_input(self) -> None:
        root = PATH.parents[2]
        process = subprocess.run(
            [shutil.which("timeout"), "30", shutil.which("perl"),
             str(root / "dev/bench/performance_workload.pl"), "call_literal"],
            cwd=root, env={**os.environ, "PERLONJAVA_REPO_ROOT": str(root)},
            input='{"seconds": 0.001}\n{"extra": true, "seconds": "0.001"}\n{}\n',
            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
        ready, canonical, general, invalid = map(json.loads, process.stdout.splitlines())
        self.assertTrue(ready["ready"])
        self.assertEqual(canonical["checksum"], "18")
        self.assertEqual(general["checksum"], "18")
        self.assertEqual(general["target_seconds"], 0.001)
        self.assertIn("error", invalid)

    def test_compares_matching_pairs_and_rejects_slow_variant(self) -> None:
        pairs = [p for i in range(1, 8) for p in (
            pair("method_anchor", i, 150), pair("method_anchor_lexical", i, 100),
            pair("method_anchor_unused", i, 80))]
        results = benchmark.anchor_perturbations(pairs, "jperl")
        self.assertTrue(results["method_anchor"]["variants"]["method_anchor_lexical"]["within_limit"])
        self.assertFalse(results["method_anchor"]["variants"]["method_anchor_unused"]["within_limit"])
        self.assertFalse(results["method_anchor"]["representative"])

    def test_missing_or_interpreted_runs_cannot_establish_representativeness(self) -> None:
        pairs = [p for i in range(1, 8) for p in (
            pair("closure_anchor", i, 100),
            pair("closure_anchor_implicit", i, 100,
                 fallback_notes=["Interpreter fallback"]))]
        result = benchmark.anchor_perturbations(pairs, "jperl")["closure_anchor"]
        self.assertIsNone(result["representative"])
        self.assertEqual(result["variants"]["closure_anchor_implicit"]["pairs"], 0)

    def test_different_checksums_cannot_establish_equivalence(self) -> None:
        pairs = [p for i in range(1, 8) for p in (
            pair("closure_anchor", i, 100),
            pair("closure_anchor_implicit", i, 100, checksum="different"))]
        result = benchmark.anchor_perturbations(pairs, "jperl")["closure_anchor"]
        self.assertIsNone(result["representative"])
        self.assertEqual(result["variants"]["closure_anchor_implicit"]["pairs"], 0)


if __name__ == "__main__":
    unittest.main()
