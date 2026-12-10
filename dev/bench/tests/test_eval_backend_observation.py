"""Actual eval execution backends used by the three-engine benchmark."""

import json
import os
import shutil
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
TIMEOUT = shutil.which("timeout") or shutil.which("gtimeout")
WORKER = ROOT / "dev/bench/three_engine/worker.pl"


@unittest.skipUnless(TIMEOUT, "timeout utility is required for child JVM safety")
class EvalBackendObservationTests(unittest.TestCase):
    def test_observes_executed_eval_and_resets(self):
        program = (
            "Internals::jperl_eval_backend_start(); "
            "my $answer = eval '21 * 2'; "
            "print $answer, ':', Internals::jperl_eval_backend_stop(), ':'; "
            "Internals::jperl_eval_backend_start(); "
            "print Internals::jperl_eval_backend_stop(), qq{\\n};"
        )
        cases = (([], {}, "42:interpreter:unknown"),
                 ([], {"JPERL_EVAL_NO_INTERPRETER": "1"}, "42:jvm:unknown"),
                 (["--interpreter"], {"JPERL_EVAL_NO_INTERPRETER": "1"},
                  "42:interpreter:unknown"))
        for options, extra_env, expected in cases:
            with self.subTest(options=options, extra_env=extra_env):
                env = os.environ.copy()
                env.pop("JPERL_EVAL_NO_INTERPRETER", None)
                env.update(extra_env)
                result = subprocess.run(
                    [TIMEOUT, "60", str(ROOT / "jperl"), *options, "-e", program],
                    cwd=ROOT, env=env, text=True, stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE, timeout=70, check=False,
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.strip(), expected)

    def test_three_engine_worker_observes_eval_outside_timing(self):
        env = os.environ.copy()
        env["JPERL_REPORT_EVAL_BACKEND"] = "1"
        env.pop("JPERL_EVAL_NO_INTERPRETER", None)
        for options in ([], ["--interpreter"]):
            with self.subTest(options=options):
                result = subprocess.run(
                    [TIMEOUT, "60", str(ROOT / "jperl"), *options,
                     str(WORKER), "eval-string"],
                    cwd=ROOT, env=env, input='{"seconds":0.001}\n', text=True,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                    timeout=70, check=False,
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                result_json = json.loads(result.stdout)
                self.assertEqual(result_json["checksum"], str(result_json["operations"]))
                self.assertEqual(result_json["unit_backends"]["eval_code"], "interpreter")


if __name__ == "__main__":
    unittest.main()
