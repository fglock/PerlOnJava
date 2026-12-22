"""Contract tests for the Life warmup probe."""

from __future__ import annotations

import os
import shutil
import subprocess
import unittest
from pathlib import Path


ROOT = Path(__file__).resolve().parents[3]
SCRIPT = ROOT / "dev/bench/life_warmup.pl"


class LifeWarmupTests(unittest.TestCase):
    def test_reports_chunk_rates_and_warmup_summary_on_system_perl(self) -> None:
        perl = shutil.which("perl")
        timeout = shutil.which("timeout")
        self.assertIsNotNone(perl)
        self.assertIsNotNone(timeout)
        result = subprocess.run(
            [timeout, "30", perl, str(SCRIPT), "2", "1"],
            cwd=ROOT,
            env={**os.environ, "PERLONJAVA_LIFE_BENCH_LOAD": ""},
            text=True,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            check=True,
        )
        rows = result.stdout.splitlines()
        chunks = [line.split("\t") for line in rows if line.startswith("chunk\t")]
        summary = [line for line in rows if line.startswith("summary\t")]
        self.assertEqual(len(chunks), 2)
        self.assertEqual([row[2] for row in chunks], ["1", "2"])
        self.assertTrue(all(float(row[4]) > 0 for row in chunks))
        self.assertEqual(len(summary), 1)
        self.assertIn("warmup_generations=", summary[0])
        self.assertIn("total_mcells_per_second=", summary[0])


if __name__ == "__main__":
    unittest.main()
