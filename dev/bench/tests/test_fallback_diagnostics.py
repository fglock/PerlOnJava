"""Check that fallback reports identify the affected compilation unit."""

import os
from pathlib import Path
import shutil
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[3]
TIMEOUT = shutil.which("timeout") or shutil.which("gtimeout")


class FallbackDiagnosticTest(unittest.TestCase):
    @unittest.skipUnless(TIMEOUT, "timeout is required for child JVM safety")
    def test_named_subroutine_reports_actual_exception_and_location(self):
        source = 'sub f { my $label = "DONE"; goto $label; DONE: 42 } print f(), qq{\\n}'
        env = dict(os.environ, JPERL_SHOW_FALLBACK="1")
        result = subprocess.run(
            [TIMEOUT, "60", str(ROOT / "jperl"), "-e", source],
            cwd=ROOT, env=env, text=True, capture_output=True, timeout=70,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout, "42\n")
        note = next((line for line in result.stderr.splitlines()
                     if "interpreter fallback for" in line.lower()), "")
        self.assertIn("subroutine main::f", note)
        self.assertIn("-e:1", note)
        self.assertIn("PerlCompilerException: Dynamic goto EXPR", note)


if __name__ == "__main__":
    unittest.main()
