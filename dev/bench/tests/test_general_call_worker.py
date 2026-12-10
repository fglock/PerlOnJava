"""Contract checks for the general-call benchmark worker."""

from __future__ import annotations

import importlib.util
import json
import os
import shutil
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
PATH = ROOT / "dev/bench/performance_over_perl.py"
SPEC = importlib.util.spec_from_file_location("performance_over_perl", PATH)
assert SPEC is not None and SPEC.loader is not None
benchmark = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(benchmark)

EXPECTED = {
    "call_lexical_implicit": "2", "call_lexical_explicit": "2",
    "call_literal": "18", "closure_constant": "18",
    "method_get_implicit": "23", "method_get_self": "23",
    "method_add_lexical": "24", "method_add_literal": "24",
    "method_add_unused_arg": "24",
    "method_return_self": "PerlOnJava::Bench::General",
    "object_construct_release": "23",
    "small_array_construct_push": "4",
}


class GeneralCallWorkerTests(unittest.TestCase):
    def test_general_workloads_have_fixed_checksums_on_standard_perl(self) -> None:
        self.assertEqual(set(EXPECTED), set(benchmark.GENERAL_CALL_WORKLOADS
                                           + benchmark.ALLOCATION_WORKLOADS))
        for workload, checksum in EXPECTED.items():
            with self.subTest(workload=workload):
                process = subprocess.run(
                    [shutil.which("timeout"), "60", shutil.which("perl"),
                     str(ROOT / benchmark.GENERAL_WORKER), workload],
                    cwd=ROOT, env={**os.environ, "PERLONJAVA_REPO_ROOT": str(ROOT)},
                    input='{"seconds":0.001}\n', text=True,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
                ready, measurement = map(json.loads, process.stdout.splitlines())
                self.assertTrue(ready["ready"])
                self.assertEqual(measurement["checksum"], checksum)
                self.assertEqual(measurement["result_checksum"], checksum)
                self.assertTrue(measurement["checksum_verified"])
                self.assertGreater(measurement["work_units"], 0)

    def test_general_worker_uses_jvm_backend(self) -> None:
        for workload in EXPECTED:
            with self.subTest(workload=workload):
                process = subprocess.run(
                    [shutil.which("timeout"), "90", str(ROOT / "jperl"),
                     str(ROOT / benchmark.GENERAL_WORKER), workload],
                    cwd=ROOT, env={**os.environ, "PERLONJAVA_REPO_ROOT": str(ROOT),
                                   "JPERL_SHOW_FALLBACK": "1",
                                   "JPERL_DISABLE_INTERPRETER_FALLBACK": "1"},
                    input='{"seconds":0.001}\n', text=True,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=False)
                self.assertEqual(process.returncode, 0, process.stderr)
                self.assertFalse(benchmark.interpreter_fallback_notes(process.stderr),
                                 process.stderr)
                ready, measurement = map(json.loads, process.stdout.splitlines())
                self.assertTrue(ready["ready"])
                self.assertEqual(measurement["checksum"], EXPECTED[workload])


if __name__ == "__main__":
    unittest.main()
