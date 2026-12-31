# Pre-FOSDEM 2027 Checklist

Tasks to complete before presenting `slides-java.md` (Free Java devroom) and `slides-perl.md` (Perl and Raku devroom).

## Data refreshes

- [ ] **Rerun four-engine benchmarks on an idle host.**
  The `2026-12-24` run in [`dev/bench/three_engine_comparison.md`](../../bench/three_engine_comparison.md) started at load average `84.5` on 16 logical CPUs. Rerun on an unloaded machine:
  ```bash
  timeout 3600 python3 dev/bench/three_engine/compare.py \
    --java-home "$(/usr/libexec/java_home -v 24)" \
    --output /tmp/fosdem-2027-idle-comparison.json
  ```
  Update `dev/bench/three_engine_comparison.md`, Slide 14 of `slides-java.md`, and the performance slide of `slides-perl.md` with the new paired ratios and date.

- [ ] **Refresh the Perl core test-suite snapshot.**
  The current `575 / 575` (`680,762` planned checks) snapshot in [`docs/reference/testing.md`](../../../docs/reference/testing.md) is dated `2026-10-03`. Run the core runner against current `master`, update `docs/reference/testing.md`, and update the dated figure on Slide 19 of `slides-java.md` and the evidence slide of `slides-perl.md`.

- [ ] **Refresh the CPAN random-sample figure.**
  Check [`dev/cpan-reports/cpan-compatibility.md`](../../cpan-reports/cpan-compatibility.md) just before the talk (currently `73.4%`, `5,606 / 7,634`, dated `2026-12-25`) and update both decks if newer numbers are published.

## Conference-day preparation

- [ ] **Remove CDN network dependency for presentation day.**
  `index.html` loads reveal.js, highlight.js, and fonts from external CDNs (`cdn.jsdelivr.net`, `fonts.googleapis.com`). Either vendor those assets locally or export backup PDFs before arriving at FOSDEM:
  - `http://localhost:8000/index.html?deck=java&print-pdf` (Chrome, landscape)
  - `http://localhost:8000/index.html?deck=perl&print-pdf` (Chrome, landscape)

- [ ] **Verify slide count, overflow, and links after final edits.**
  - Run `make -C dev/presentations/FOSDEM_2027 count` (limit: 21 slides per deck).
  - Open `?deck=java&check` and `?deck=perl&check` at `1280×720` and confirm every slide is `ok` (<= `690px`).
  - Run `nice -n 19 make check-links` from the repository root.

- [ ] **Rehearse timing for the 25-minute slot (20 minutes speaking, 5 minutes Q&A).**
  Keep Slide 15 (`Why PerlOnJava is slower today`) to a ~30-second scan so Slide 16 (bytecode + HotSpot C2) and Slide 20 (Unix `fork()` continuations) have enough time.
