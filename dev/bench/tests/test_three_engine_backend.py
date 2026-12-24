"""Backend eligibility in three-engine benchmark summaries."""

import importlib.util
import io
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

PATH = Path(__file__).resolve().parents[1] / "three_engine" / "compare.py"
SPEC = importlib.util.spec_from_file_location("three_engine_compare", PATH)
assert SPEC is not None and SPEC.loader is not None
compare = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(compare)


class BackendEligibilityTests(unittest.TestCase):
    def test_interpreter_eval_string_is_eligible_when_main_program_is_jvm(self):
        units = {"main_program": "jvm", "eval_code": "interpreter"}
        self.assertEqual(compare.backend_ineligible_reasons("eval-string", units), [])
        self.assertEqual(
            compare.backend_ineligible_reasons("closure", {"main_program": "jvm"}), []
        )
        self.assertEqual(
            compare.backend_ineligible_reasons("eval-string", {"eval_code": "jvm"}),
            ["measured unit eval_code has backend jvm, expected interpreter"],
        )

    def test_worker_failure_reports_captured_diagnostics(self):
        process = SimpleNamespace(stdout=io.StringIO(""))
        with tempfile.TemporaryFile(mode="w+t", encoding="utf-8") as diagnostics:
            diagnostics.write("worker diagnostic\n")
            diagnostics.flush()
            with self.assertRaisesRegex(RuntimeError, "worker diagnostic"):
                compare.parse_response(process, "numeric", diagnostics)

    def test_fallback_excludes_perlonjava_ratios_but_keeps_other_engines(self):
        pairs = [{"engines": {
            "perlonjava": {"median_operations_per_second": 10,
                           "fallback_notes": ["interpreter fallback"]},
            "perl": {"median_operations_per_second": 20},
            "jruby": {"median_operations_per_second": 30},
            "groovy": {"median_operations_per_second": 40},
        }}]
        summary = compare.summarize_pairs(pairs, 1)
        self.assertIsNone(summary["mean_operations_per_second"]["perlonjava"])
        comparisons = summary["comparisons"]
        self.assertIsNone(comparisons["perlonjava_over_perl"]["geometric_mean"])
        self.assertIsNone(comparisons["perlonjava_over_jruby"]["bootstrap_95_percent_interval"])
        self.assertAlmostEqual(comparisons["jruby_over_perl"]["geometric_mean"], 1.5)


if __name__ == "__main__":
    unittest.main()
