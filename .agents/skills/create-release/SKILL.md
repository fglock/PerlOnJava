---
name: create-release
description: Create a PerlOnJava release, including the upstream Perl sync, dependency upgrade, acceptance gates, project-wide version bump, changelog promotion, release PR, exact merged-commit tag, and GitHub release. Use for PerlOnJava version bumps, release preparation, release tags, or GitHub release publication.
---

# Create a PerlOnJava release

Follow `AGENTS.md` throughout, especially its dirty-tree pre-flight, testing,
branch, commit-attribution, and no-direct-push-to-master rules. This skill
adds the release-specific order of work; it does not relax any of those rules.

## Ground rules

- **One immutable commit per gate.** Commit before running a gate, record the
  commit SHA with the result, and do not edit, rebase, or regenerate the
  worktree while a gate runs. A result from a tree that changed is discarded.
- **Gates run sequentially.** `make`, `make test-bundled-modules`, and
  `make test-cpan-release-acceptance` all write or read the development shadow
  JAR. Start the next one only after the previous Make process and all of its
  workers have exited.
- **Low priority, full logs.** Prefix every `make` target with `nice -n 19`
  and redirect complete output to a file under `build/reports/` or `/tmp`:

  ```bash
  nice -n 19 make <target> > /tmp/release-<target>.log 2>&1; echo "EXIT: $?" >> /tmp/release-<target>.log
  ```

- **Confirm before each outward-facing step.** Merging the release PR, pushing
  the tag, and publishing the GitHub release each need the maintainer's
  explicit approval. Approval for one does not extend to the next, and the
  release issue is a progress record, not an authorization.
- **Stop instead of forcing.** Do not overwrite an existing tag or release,
  publish from an unmerged branch, tag an unexpected commit, weaken or skip a
  gate, or continue after a failed required check. Record the blocker in the
  release issue and report it.

## Prepare

1. Open a GitHub issue with the release plan and use it as the durable
   progress record. Keep one current-state summary in it and replace that
   summary after each major step: version, current step, tested commit SHAs,
   gate outcomes, log paths, fixes, and blockers. It must be sufficient to
   resume the release or to abandon it safely.
2. Fetch `origin` and create a clean `release/<version>` branch from the
   current `origin/master` in a separate worktree.
3. Confirm that neither the tag nor the GitHub release exists:

   ```bash
   git ls-remote --tags origin 'v<version>'
   gh release view 'v<version>'
   ```

4. Inspect the previous tag and GitHub release for the title format, notes
   structure, and tag type (`git cat-file -t <previous-tag>`).
5. Record the starting version from
   `src/main/java/org/perlonjava/core/Configuration.java.in`.
6. Update the upstream Perl checkout and synchronize the imported syntax,
   tests, and modules:

   ```bash
   nice -n 19 make perl5-sync-check
   ```

   This fast-forwards `perl5/` to the upstream tip, runs the complete import
   manifest (`dev/import-perl5/sync.pl`), and replays it to fail if a second
   pass changes any imported or generated output. `make perl5-update` alone
   only updates the checkout and imports nothing. `perl5/` is untracked, so a
   new worktree has none; the update script clones it and refuses to update a
   checkout with tracked local changes. Record the exact Perl commit consumed
   (`git -C perl5 rev-parse HEAD`), review the synchronized changes, and
   commit them as their own commit. See `dev/import-perl5/README.md` for
   troubleshooting.
7. Upgrade the Java dependencies:

   ```bash
   perl Configure.pl --upgrade
   ```

   Review the resulting changes, record them in the release issue, and commit
   them separately from the Perl sync. Do not change the PerlOnJava project
   version yet.

## Pre-bump compatibility gates

Run the release acceptance suites on the committed release branch, after the
Perl sync and dependency upgrade and before the version bump:

```bash
nice -n 19 make test-cpan-release-acceptance
nice -n 19 make test-bundled-modules
```

`test-cpan-release-acceptance` runs `jcpan -t` on the representative CPAN
distributions listed in the `modules=` line of that Makefile target, which is
the authoritative list. It uses strict target checking: a selected
distribution that fails, times out, or is not tested fails the target. It
needs network access and a usable CPAN index and may take several hours. The
full transcript is kept in `build/reports/cpan-release-acceptance.log`, with
per-target diagnostics under `/tmp/cpan_random_logs/`.

`make test-bundled-modules` must pass every bundled-module test.

Every failure in either gate blocks the release. Fix the implementation, not
the test or the gate; add the regression coverage `AGENTS.md` requires;
commit; and rerun the failing gate. Because a fix changes the tested commit,
finish with both gates passing on the same final commit. Record the outcomes,
fixes, that commit SHA, and the log paths in the release issue. Do not bump
the version or promote the changelog while a regression is unresolved.

## Update the version

From the repository root:

```bash
perl Configure.pl -D version=<version>
```

Review every changed file. Search the tracked tree for both the old and the
new version, including regex-escaped forms such as `5\.44\.0`:

```bash
git grep -n -F '<old-version>'
git grep -n -F '<old-version-with-escaped-dots>'
```

Update current product-version references: generated artifact names,
launchers, packaging checks, examples, tests, and active documentation.
Preserve references that are explicitly historical, such as earlier changelog
entries, upstream Perl history and delta documents, and design discussions of
older releases.

Do not commit the generated, ignored `Configuration.java`.

## Promote the changelog

The `Work in progress` section holds one detailed entry per PR and is not
suitable as a release description. Follow the
[write-release-changelog skill](../write-release-changelog/SKILL.md) to
condense it. In `docs/about/changelog.md`, the result is:

1. The current `## Work in progress` content replaced by a
   `## v<version>: <terse title>` section of short user-facing bullets,
   matching the style of earlier release sections.
2. A new, empty `## Work in progress` section above it.

The promoted section is the source for the GitHub release notes, whose format
is described in the same skill.

## Validate and integrate

1. Commit the version bump and changelog promotion with the required AI
   attribution.
2. Fetch `origin` and rebase the release branch onto the latest
   `origin/master` so concurrent fixes are included. Verify afterwards that
   every release commit is still present
   (`git log --oneline origin/master..HEAD`); see the rebase rules in
   `AGENTS.md`.
3. Run `nice -n 19 make` on the rebased commit and stop if it fails.
4. Run `nice -n 19 make test-bundled-modules` and require every test to pass.
5. Run `nice -n 19 make check-links`, since the changelog and other Markdown
   changed.
6. Audit the claims in the promoted changelog and the draft release notes.
   Map every headline feature and every compatibility metric (for example
   Perl test-suite and CPAN pass counts) to current evidence or a focused
   test, and rerun representative tests for the primary advertised features.
   Stop when a claim is stale, unverified, or failing.
7. Confirm `git status` is clean, then push the release branch and open a PR
   with `--body-file`. Fill in the PR template with the commands run, the
   tested commit, and the outcomes, and link the release issue.
8. Monitor every required CI check. If `master` advances before the merge in
   a way that affects the release, repeat steps 2 to 5 on the new base rather
   than merging a stale candidate.
9. When local validation and CI both pass, report the evidence and ask the
   maintainer to merge or to approve the merge.

## Tag and publish

1. After the release PR merges, fetch `origin` and identify the exact merged
   commit on `origin/master`. Verify that it contains the release changes and
   reports the new version.
2. Create `v<version>` at that commit, using the same tag type as the
   preceding release. Verify the local tag target before pushing:

   ```bash
   git tag 'v<version>' <merged-sha>
   git rev-parse 'v<version>^{commit}'
   ```

3. With approval, push only the tag (`git push origin 'v<version>'`) and
   verify that the remote tag resolves to the intended commit
   (`git ls-remote --tags origin 'v<version>'`).
4. Write the release notes to a file as described in the
   write-release-changelog skill, matching the previous release's title
   format and concise Markdown style. Release notes are plain documentation
   and must not include AI attribution.
5. With approval, create the GitHub release from that file, pinned to the
   existing tag. Mark it latest unless it is explicitly a prerelease:

   ```bash
   gh release create 'v<version>' --verify-tag --title '<title>' --notes-file /tmp/release-notes.md
   ```

6. Verify the published release: URL, title, tag, prerelease and draft
   status, and target commit (`gh release view 'v<version>'`).

## Finish

- Replace the release issue summary with the final state: merged commit, tag,
  release URL, and the evidence for each gate. Close the issue once the
  release is verified.
- Remove the release worktree (`git worktree remove`) and the local release
  branch, and confirm that no `jperl`, `jcpan`, or test JVM you started is
  still running.

## Changing this skill

Skills describe the current workflow, not its history. When this file changes,
check the frontmatter with a skill validator if one is available, using the
repository `.venv` for its Python dependencies, and run
`nice -n 19 make check-links`.
