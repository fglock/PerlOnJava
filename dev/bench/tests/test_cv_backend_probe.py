"""Per-code backend introspection used by benchmark reports."""

from __future__ import annotations

import os
import json
import shutil
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
TIMEOUT = shutil.which("timeout") or shutil.which("gtimeout")


class CodeBackendProbeTests(unittest.TestCase):
    @unittest.skipUnless(TIMEOUT, "timeout utility is required for child JVM safety")
    def test_named_and_closure_backends(self) -> None:
        source = (
            "sub named { $_[0] + 1 }; my $x = 1; "
            "my $closure = sub { $x + 1 }; named(1); $closure->(); "
            "print Internals::jperl_cv_backend(\\&named), qq{,}, "
            "Internals::jperl_cv_backend($closure), qq{,}, "
            "Internals::jperl_main_backend(), qq{\\n};"
        )
        for options, expected in (([], "jvm,jvm,jvm"),
                                  (["--interpreter"], "interpreter,interpreter,interpreter")):
            with self.subTest(options=options):
                result = subprocess.run(
                    [TIMEOUT, "60", str(ROOT / "jperl"), *options, "-e", source],
                    cwd=ROOT, text=True, stdout=subprocess.PIPE,
                    stderr=subprocess.STDOUT, env=os.environ.copy(), timeout=70,
                    check=False,
                )
                self.assertEqual(result.returncode, 0, result.stdout)
                self.assertEqual(result.stdout.strip(), expected)

    @unittest.skipUnless(TIMEOUT, "timeout utility is required for child JVM safety")
    def test_non_code_value_is_unknown(self) -> None:
        result = subprocess.run(
            [TIMEOUT, "60", str(ROOT / "jperl"), "-e",
             'print Internals::jperl_cv_backend(123), qq{\\n};'],
            cwd=ROOT, text=True, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, timeout=70, check=False,
        )
        self.assertEqual(result.returncode, 0, result.stdout)
        self.assertEqual(result.stdout.strip(), "unknown")

    @unittest.skipUnless(TIMEOUT, "timeout utility is required for child JVM safety")
    def test_worker_reports_each_measured_unit(self) -> None:
        worker = ROOT / "dev/bench/general_call_workload.pl"
        for options, expected in (([], "jvm"), (["--interpreter"], "interpreter")):
            with self.subTest(options=options):
                result = subprocess.run(
                    [TIMEOUT, "60", str(ROOT / "jperl"), *options,
                     str(worker), "method_get_self"],
                    cwd=ROOT, input='{"seconds":0.01}\n', text=True,
                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                    timeout=70, check=False,
                )
                self.assertEqual(result.returncode, 0, result.stdout)
                _, measurement = map(json.loads, result.stdout.splitlines())
                self.assertEqual(measurement["unit_backends"], {
                    "main_program": expected, "serve": expected,
                    "measure": expected, "batch": expected, "callee": expected,
                })


if __name__ == "__main__":
    unittest.main()
