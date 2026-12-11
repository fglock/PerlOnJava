"""Check which interpreter-fallback diagnostics disqualify a measured run."""

import importlib.util
import unittest
from pathlib import Path


MODULE_PATH = Path(__file__).resolve().parents[1] / "performance_over_perl.py"
SPEC = importlib.util.spec_from_file_location("performance_over_perl", MODULE_PATH)
benchmark = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(benchmark)

NOTE = ["Note: Method too large, using interpreter backend."]


class FallbackNoteClassificationTests(unittest.TestCase):
    def test_released_reference_fallback_is_recorded_not_disqualifying(self) -> None:
        for probe in (None, False, True):
            with self.subTest(probe=probe):
                self.assertEqual(
                    benchmark.classify_fallback_notes("reference", NOTE, probe),
                    ([], NOTE))

    def test_probed_candidate_relies_on_unit_reports(self) -> None:
        for engine in ("candidate", "jperl"):
            self.assertEqual(
                benchmark.classify_fallback_notes(engine, NOTE, True), ([], NOTE))

    def test_unprobed_candidate_fallback_still_disqualifies(self) -> None:
        for probe in (None, False):
            self.assertEqual(
                benchmark.classify_fallback_notes("candidate", NOTE, probe),
                (NOTE, []))

    def test_no_notes(self) -> None:
        self.assertEqual(
            benchmark.classify_fallback_notes("candidate", [], True), ([], []))

    def test_reference_main_program_may_be_interpreted(self) -> None:
        units = {"main_program": "interpreter", "run_worker": "jvm",
                 "perform_one": "jvm"}
        self.assertIsNone(benchmark.unit_backend_ineligible_reason(
            "reference", units, probe_available=True))
        self.assertIsNotNone(benchmark.unit_backend_ineligible_reason(
            "candidate", units, probe_available=True))

    def test_reference_kernel_unit_must_still_be_compiled(self) -> None:
        units = {"main_program": "interpreter", "run_worker": "jvm",
                 "perform_one": "interpreter"}
        reason = benchmark.unit_backend_ineligible_reason(
            "reference", units, probe_available=True)
        self.assertIn("perform_one=interpreter", reason)
        self.assertNotIn("main_program", reason)


if __name__ == "__main__":
    unittest.main()
