"""Measured-unit backend evidence for three-engine comparisons."""

import importlib.util
import io
import json
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parents[3]
PATH = ROOT / "dev/bench/three_engine/compare.py"
SPEC = importlib.util.spec_from_file_location("three_engine_units", PATH)
compare = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(compare)
WORKER = ROOT / "dev/bench/three_engine/worker.pl"
TIMEOUT = shutil.which("timeout") or shutil.which("gtimeout")


class ThreeEngineUnitBackendTests(unittest.TestCase):
    def test_missing_and_changing_units_are_ineligible(self):
        windows = [
            {"unit_backends": {"main_program": "jvm", "callee": "jvm"}},
            {"unit_backends": {"main_program": "jvm", "callee": "interpreter"}},
        ]
        self.assertEqual(compare.measured_unit_backends("closure", windows),
                         {"main_program": "jvm", "callee": "mixed"})
        self.assertEqual(compare.measured_unit_backends("method", [{}]),
                         {"main_program": "unavailable", "callee": "unavailable"})
        self.assertEqual(compare.measured_unit_backends("eval-string", windows)["eval_code"],
                         "unavailable")

    def test_parsing_preserves_unit_observations(self):
        response = {"operations": 1000, "checksum": "18000", "elapsed": 1,
                    "unit_backends": {"main_program": "jvm", "callee": "interpreter"}}
        process = SimpleNamespace(stdout=io.StringIO(json.dumps(response) + "\n"))
        with tempfile.TemporaryFile(mode="w+t", encoding="utf-8") as diagnostics:
            parsed = compare.parse_response(process, "closure", diagnostics)
        self.assertEqual(parsed["unit_backends"], response["unit_backends"])

    def test_non_jvm_unit_excludes_only_perlonjava_comparisons(self):
        pairs = [{"engines": {
            "perlonjava": {"median_operations_per_second": 10,
                           "ineligible_reasons": ["measured unit callee has backend interpreter"]},
            "perl": {"median_operations_per_second": 20},
            "jruby": {"median_operations_per_second": 30},
            "groovy": {"median_operations_per_second": 40},
        }}]
        comparisons = compare.summarize_pairs(pairs, 1)["comparisons"]
        self.assertIsNone(comparisons["perlonjava_over_perl"]["geometric_mean"])
        self.assertAlmostEqual(comparisons["jruby_over_perl"]["geometric_mean"], 1.5)

    @unittest.skipUnless(TIMEOUT, "timeout utility is required for child JVM safety")
    def test_worker_reports_measured_units_on_each_engine(self):
        for executable, options in (("perl", []), (str(ROOT / "jperl"), []),
                                    (str(ROOT / "jperl"), ["--interpreter"])):
            for workload in ("numeric", "closure", "method", "eval-string"):
                with self.subTest(executable=executable, options=options, workload=workload):
                    result = subprocess.run(
                        [TIMEOUT, "60", executable, *options, str(WORKER), workload],
                        cwd=ROOT, input='{"seconds":0.001}\n', text=True,
                        stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=70,
                        check=False,
                    )
                    self.assertEqual(result.returncode, 0, result.stderr)
                    units = json.loads(result.stdout)["unit_backends"]
                    self.assertIn("main_program", units)
                    if workload in {"closure", "method"}:
                        self.assertIn("callee", units)
                    if workload == "eval-string":
                        self.assertEqual(units["eval_code"], "unavailable")
                    if options:
                        self.assertEqual(units["main_program"], "interpreter")
                        if "callee" in units:
                            self.assertEqual(units["callee"], "interpreter")
                    elif executable == "perl":
                        self.assertEqual(units["main_program"], "unavailable")


if __name__ == "__main__":
    unittest.main()
