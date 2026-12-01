---
name: write-release-changelog
description: Turn the detailed `Work in progress` section of docs/about/changelog.md into a concise, user-facing release section and the matching GitHub release notes. Use when promoting the changelog for a PerlOnJava release, drafting or rewriting release notes, or condensing accumulated changelog entries; do not use for adding a single entry for an ordinary PR.
---

# Write the release changelog

During development, `## Work in progress` in `docs/about/changelog.md`
accumulates one entry per PR: hundreds of bullets, written for reviewers, with
issue numbers, internal mechanisms, and repeated fixes to the same feature. A
release section is written for users deciding whether to upgrade. This skill
replaces the first with the second. It is editing work only; the release
procedure itself is in the
[create-release skill](../create-release/SKILL.md).

The detailed entries are not lost when they are condensed: they remain in the
git history of the changelog and in the linked PRs.

## Target

Match the most recent release sections in the changelog, not the
work-in-progress entries. A finished section has:

- A heading `## v<version>: <terse title>` naming the two to four themes a
  user would remember, in title case.
- Roughly 10 to 20 bullets, each one or two sentences, wrapped at 80 columns.
- An order from most to least important to a user: compatibility metrics,
  headline features, new and expanded modules, tooling (`jcpan`, launchers,
  packaging), performance, then one or two grouped bullets for bug fixes.

## Procedure

1. **Read the whole section and the previous release.** Read every
   work-in-progress entry, in portions, before writing anything. Read the two
   latest released sections and the latest GitHub release
   (`gh release view <previous-tag>`) as the style reference.
2. **Classify every entry** into one of: new feature, new or expanded module,
   CPAN and tooling, performance, compatibility fix, packaging and security,
   or internal only. Work in a scratch file under `/tmp`, not in the
   changelog.
3. **Drop what a user cannot observe.** Internal-only entries leave the
   release section: refactors, ownership or ledger mechanics, test and CI
   infrastructure, gate bookkeeping, timeouts adjusted for the test harness,
   and entries that fix a regression introduced and fixed within the same
   release cycle.
4. **Merge by theme.** Many entries describe one outcome. Fifty fixes to
   destruction timing become one bullet such as "Fix weak-reference,
   destruction, and closure lifetime behavior". Entries naming CPAN
   distributions that now work become one bullet listing the most widely used
   ones, ending in "and other modules" when the list is cut.
5. **Pick the headlines.** A headline is a capability a user can name and try:
   a new language feature, a newly supported framework, a newly bundled
   module, a measurable speedup. Give each headline its own bullet near the
   top. If nothing in a theme rises to that level, it belongs in a grouped
   bullet.
6. **Write the bullets** using the rules below, then choose the title from the
   headlines.
7. **Check coverage and claims.** Walk the classified list once more and
   confirm that every user-visible entry is represented by some bullet and
   that every bullet is supported by at least one entry. Verify each number
   and each named module against current evidence, following the claim audit
   in the create-release skill. Report anything dropped that a maintainer
   might want back.
8. **Replace the section.** Rename the heading, substitute the condensed
   bullets for the old entries, and add a new, empty `## Work in progress`
   section above it. Do not touch earlier release sections. Run
   `nice -n 19 make check-links`.

## Writing rules

- Start each bullet with an imperative verb: Add, Support, Bundle, Improve,
  Fix, Reduce. Reserve "Add" for something that did not exist before.
- Describe the user-visible result, not the mechanism. "Add Perl taint mode
  with `-T`" rather than a description of how taint flags propagate.
- Name things users type or install in backticks: modules, pragmas, flags,
  commands, functions.
- State numbers exactly and with their denominator, for example "686,288 of
  696,597 assertions (98.5%)". Do not round, estimate, or carry a number over
  from the previous release.
- Omit issue and PR numbers, internal class and method names, design-document
  names, and chronology ("initially", "later", "follow-up").
- Mention the execution backends only when a feature is limited to one, or
  when support on both is itself the news.
- Flag incompatible changes, removed features, and raised requirements (Java
  version, platform) explicitly in their own bullet.
- Keep the tone factual: no emoji, exclamation marks, or marketing adjectives
  such as "massive" or "blazing". Do not include AI attribution.

## GitHub release notes

Write the release notes from the finished changelog section, in a file under
`/tmp`, for use with `gh release create --notes-file`. Match the previous
release:

- Title: `PerlOnJava <version>: <same title as the changelog heading>`.
- One opening sentence stating what the release delivers.
- A `## Highlights` section with three to five `###` groups (for example
  Compatibility and CPAN, a group per headline area, Applications and
  Runtime, Distribution), each with two to four bullets. The notes regroup
  and shorten the changelog bullets; they do not add claims that the
  changelog lacks.
- A closing line linking the changelog at the release tag
  (`https://github.com/fglock/PerlOnJava/blob/v<version>/docs/about/changelog.md`)
  and the documentation.

## Changing this skill

Skills describe the current workflow, not its history. When this file changes,
run `nice -n 19 make check-links`.
