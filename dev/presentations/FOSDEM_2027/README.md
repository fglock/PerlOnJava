# PerlOnJava at FOSDEM 2027

Two talks, one per devroom. Each slot is 25 minutes including questions, so
each deck is limited to 20 slides and is written for 20 minutes of speaking.

| Devroom | Abstract | Slides | Audience |
|---|---|---|---|
| Free Java | [FreeJava_PerlOnJava.md](FreeJava_PerlOnJava.md) | [slides-java.md](slides-java.md) | Knows the JVM, not Perl. The deck explains why each implementation choice was made and why PerlOnJava is slower than JRuby. |
| Perl and Raku | [PerlAndRaku_PerlOnJava.md](PerlAndRaku_PerlOnJava.md) | [slides-perl.md](slides-perl.md) | Knows Perl, not the JVM. The deck shows what works, the measured progress since the [German Perl/Raku Workshop 2026](../German_Perl_Raku_Workshop_2026/), and how to try it. |

The date and room of each slot come from the published FOSDEM schedule.

## Presenting

Both decks use one reveal.js formatter, `index.html`, selected by a URL
parameter. The Markdown must be served over HTTP.

```bash
make java     # http://localhost:8000/index.html?deck=java
make perl     # http://localhost:8000/index.html?deck=perl
make count    # slide count per deck
```

Keys: arrows navigate, `S` opens speaker notes, `F` is fullscreen, `O` is the
overview.

reveal.js, the fonts, and the highlighter load from a CDN. Do not depend on
the conference network: load the deck once beforehand and keep the tab open,
or print it to PDF by appending `&print-pdf` to the URL and printing from
Chrome in landscape.

## Editing

- `---` on its own line separates slides. Text after `Note:` is speaker notes.
- Each content slide has one title, one idea, and one `takeaway` line: the
  sentence the audience should leave the slide with.
- A term the audience may have heard but not understood is defined in a
  `define` line before it is used.
- Appending `&check` to the deck URL lists the height of every slide and marks
  the ones taller than the slide area. Run it after editing.

## Sources for the figures

Refresh these before the talk; each is a dated measurement.

| Figure | Source |
|---|---|
| Throughput against Perl and JRuby | [dev/bench/three_engine_comparison.md](../../bench/three_engine_comparison.md) |
| Core test files and planned checks | [docs/reference/testing.md](../../../docs/reference/testing.md) |
| CPAN sample pass rate | [dev/cpan-reports/cpan-compatibility.md](../../cpan-reports/cpan-compatibility.md), and the dated figures in [docs/about/roadmap.md](../../../docs/about/roadmap.md) |
| Thread module tests | [docs/reference/threads.md](../../../docs/reference/threads.md) |
| State at the workshop | [German_Perl_Raku_Workshop_2026/slides.md](../German_Perl_Raku_Workshop_2026/slides.md) |

The Perl code on the slides was run under `perl`, `jperl`, and
`jperl --interpreter` with identical output, except the DBI example, which
uses the bundled SQLite driver and was run under both `jperl` engines.
