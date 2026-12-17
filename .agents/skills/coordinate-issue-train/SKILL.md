---
name: coordinate-issue-train
description: Coordinate one train of 20-30 related issues from selection to merge. One coordinator session groups the issues, assigns parallel workers in separate worktrees, integrates their branches into one stacked candidate, runs the expensive build and verification gates once on that candidate, routes failures back to workers, and merges the stack. Use when the maintainer asks for large-scale parallel issue resolution; not for a single issue or a single PR.
---

# Coordinate an Issue Train

A train is a fixed set of issues that is fixed in parallel, integrated into one
stacked candidate, validated once, and merged together. The purpose is to pay
for each expensive gate once per train instead of once per issue.

The coordinator does not write fixes. It owns selection, assignment,
integration, the gates, publication, and the merge. Workers own diagnosis, the
fix, the regression test, and focused validation.

This skill defines the train. It reuses, and does not replace:

- [AGENTS.md](../../../AGENTS.md) for working-tree, testing, Git, and process
  rules. Every rule there applies to the coordinator and to every worker.
- [File mailbox coordination](../file-mailbox-coordination/SKILL.md) for the
  pool record, assignments, leases, heartbeats, the shared-load launch mutex,
  monitoring, and recovery.
- [The claim protocol](../../../docs/guides/issue-triage.md#agent-work-claims)
  for the public record on each issue.

## Authority

The maintainer decides which issues form the train. Publish the proposed groups
and wait for approval unless the starting prompt already names them.

The coordinator has standing authority, granted by the maintainer through this
skill, for the rest of the train:

- It is the only session that runs gate targets and the only one that pushes.
  Its `make` on the candidate satisfies the "run `make` before pushing" rule
  for every branch in the stack.
- It merges the stack without a further request once the readiness condition
  in Phase 4 holds. That condition is the authorization; nothing weaker is.
  The maintainer can revert a merge.

This authority covers the train's own branches and PRs only. Record the
approved issue list and any change to the default gate list in `STATUS.md`.

## Layout

Run the train from one clone so that every branch is visible without a push or
fetch and `git worktree list` is the registry of work in flight.

```text
<clone>/                          coordinator checkout; integration and gates
<clone>/../perlonjava-trains/<train-id>/
├── mailbox/                      pool record (see the mailbox skill)
├── wt/<group>/                   one worktree per active worker
├── wt/bisect/                    scratch worktree for attribution
└── logs/                         gate logs and the gate ledger
```

Everything the train writes outside the clone is under that one directory, so
that close-out can remove it completely. See [Disk use](#disk-use).

Use a train identifier such as `train-YYYYMMDD-<topic>`. Branch names:

| Branch | Owner | Contents |
|---|---|---|
| `train/<id>/work/<group>` | worker | The group's commits on the train base |
| `train/<id>/stack/NN-<group>` | coordinator | The stack up to and including group `NN` |

Create each worker worktree from the train base. `perl5/` and `perl5_t/` are
untracked in the clone, so link them into each worktree (read-only) and add
both names to the repository's `info/exclude`. Give workers absolute paths for
every log: a relative path that passes through the `perl5_t` link resolves
outside the worktree.

Scope every Git command to its worktree with `git -C`. A branch is checked out
in at most one worktree; do not work around that refusal.

## Phase 1: Select and group

1. Fetch `origin/master` and record its SHA as the **train base**.
2. Read the [planning index](../../../dev/design/issue-queue.md), then the live
   state of each candidate issue: latest comments, marked claims, linked PRs.
   Drop issues with an active claim, an open PR, or an unmet `Blocked by`.
3. Choose 20-30 issues in four to six groups. A group shares code, test
   infrastructure, or a root cause, so that one worker holds the context for
   all of it.
4. For each group, list the files and subsystems it is expected to change.
   Two groups may run in parallel only when those lists do not overlap. When
   they overlap, merge the groups, or order them and start the second from the
   first one's result.
5. Reserve shared files for the coordinator. `docs/about/changelog.md`,
   `docs/reference/feature-matrix.md`, the perl5 acceptance baseline, and any
   other file that most groups would touch are edited only during integration. Workers return the text.
6. Order the stack with the lowest-risk group at the bottom. Removing a group
   invalidates every branch above it, so the group most likely to be removed
   belongs at the top.
7. Record the train in `STATUS.md`: base SHA, groups, issues, owned and
   excluded paths, stack order, gate list, and authorization.
8. Publish one marked claim per issue that links to the pool record.

Refresh each reproducer on the train base before assigning it. An issue that
no longer reproduces leaves the train and is reported for verification.

## Phase 2: Assign parallel workers

Issue one bounded execution envelope per group, as the mailbox skill defines
it. Start workers with the environment's native subagent mechanism when one is
available; otherwise publish the assignments for separately started sessions.

Each assignment states:

- the worktree, branch, and train base SHA;
- the issues, owned paths, and excluded paths, including the reserved files;
- the validation budget below;
- the result format below;
- stop conditions: a required change outside the owned paths, a fix that needs
  another group's result, or an issue that needs a design decision.

A worker that stops on a design question reports its options and a
recommendation. The coordinator decides when the question is about how to fix
the issue and stays within the architecture and the maintainer's scope, then
resumes the worker with the decision and its constraints. A question about
scope, policy, a dependency pin, or an outward-facing action goes to the
maintainer. Verify a worker's stated root cause against its evidence: a worker
may refute the premise of its assignment, as happens when stale data is
suspected and the cause is elsewhere.

### Worker validation budget

Workers validate narrowly. The broad gates run once, on the combined candidate.

| Workers run (each under `nice -n 19`) | Workers do not run |
|---|---|
| Standard `perl` on every new or changed test | `make` or any other gate target |
| The no-test build from AGENTS.md: `./gradlew shadowJar installDist` | `git push`, PR creation |
| Focused tests on both backends, each under `timeout` | Whole-directory test runs |
| The unfixed-parent check for each regression test | Edits to reserved files |

Declare a limit on concurrent worker builds and require the mailbox launch
mutex before each one. A directory lock is enough on one host:
`until mkdir /tmp/<pool>-build.lock 2>/dev/null; do sleep 30; done`, released
with `rmdir` immediately after the build, also on failure, and never held
while tests run. Workers continue with source review while waiting.

In a worktree, `./gradlew shadowJar installDist` can end with
`BUILD FAILED` in `verifyJoniDistribution` after the jar is produced, also on
an unmodified parent. Workers then build with `./gradlew shadowJar` and run
`./jperl`, which uses the jar. The coordinator's `make` in the main clone is
the build that counts.

### Regression tests are mandatory

Every fix carries a permanent, project-owned regression test, as AGENTS.md
requires for any externally observed failure. The coordinator enforces it
before integrating a group:

- the diff adds or strengthens a test under `src/test/resources/unit/` (or the
  owning engine's test location) for each fixed issue;
- the worker reports that the test passes on standard `perl`, fails on the
  unfixed parent, and passes on both backends;
- a one-off `/tmp` reproducer or a passing broad suite does not count.

Workers cannot see gate failures, because they never run the broad gates: the
first failure a worker learns of is the one the coordinator's central build
reports. The central build is deliberate, since it keeps the host from being
overloaded, so the correction loop below is the normal path and not an
exception. A fix with a missing test, or with missing evidence, is returned in
the same batched correction round as the build failures. It does not trigger a
separate round and does not justify an extra build.

### Worker result

A worker reports per issue: the commits, the regression test path, the `perl`
result, the failing result on the unfixed parent, the passing result on each
backend, and the log paths. Per group it reports the changelog bullet text,
any feature-matrix change, files touched, and remaining risks. An issue the
worker could not fix is reported as such and leaves the train; it does not
hold the group.

## Phase 3: Integrate

Integrate each group when it reports, without waiting for the others.

1. Verify the result before accepting it: commits exist on the work branch,
   the changed files are within the owned paths, every fixed issue has a
   regression test, and the reported evidence matches the logs.
2. Build `train/<id>/stack/NN-<group>` from the previous stack branch by
   cherry-picking the group's commits. Add the group's changelog entry and
   other reserved-file edits as a separate commit on the same stack branch.
3. Resolve a conflict only when it is mechanical. Otherwise return it to the
   worker with both sides identified.
4. Do not run a gate per group. When the stack is complete, or when no further
   group is expected soon, run `nice -n 19 make` once on the stack tip.
5. Attribute each `make` failure to a group by the failing test and the files
   it exercises, and send it to that worker as a correction assignment. Collect
   all failures from the run before assigning; one round of fixes, then one
   rerun.

## Phase 4: Freeze and verify

Freeze the train when `make` passes on the stack tip. Record the **candidate**:
its commit SHA and its tree SHA (`git rev-parse <sha>^{tree}`). After the
freeze, only corrections for gate failures enter the train. New issues wait for
the next train.

### Final gates

Run this list on the candidate unless the maintainer recorded a different one.

| Order | Gate | Role |
|---|---|---|
| 1 | `nice -n 19 make` | Build and unit tests; already passed at freeze |
| 2 | Push the stack, open the PRs | Starts GitHub CI on every platform |
| 3 | `nice -n 19 make test-interpreter` | Unit tests on the interpreter backend |
| 4 | `nice -n 19 make test-bundled-modules` | Bundled CPAN module tests |
| 5 | `nice -n 19 make test-perl5-acceptance` | Perl core suite against the committed baseline |
| 6 | `nice -n 19 make test-cpan-release-acceptance` | CPAN acceptance |

Rules for running them:

- **Lowest priority, always.** The coordinator starts every verification
  command, `make` included, under `nice -n 19`, and so does every worker build
  and test. Never launch one without it. The train must not slow the
  maintainer's other work on the host.

- **One gate ledger.** Append one record per gate run to `logs/gates.tsv`:
  candidate SHA, tree SHA, command, start, end, exit status, log path. A result
  recorded for the same tree SHA is reused; a different tree SHA has no
  results.
- **One writer at a time.** `make`, `make test-bundled-modules`, and
  `make test-cpan-release-acceptance` rebuild the development JAR. Start a
  gate that reads the JAR only after the writer and its workers have exited,
  and start the next writer only after the readers have exited.
- **Host capacity.** The train limits only itself: one gate at a time, and
  worker builds under the mailbox launch mutex. It places no lock or
  restriction on other work on the host. Before each launch, compare the load
  average with the core count (`uptime`, `sysctl -n hw.ncpu`); when the host is
  heavily oversubscribed, wait and poll rather than launch, because a gate
  that fails on timeouts costs a rerun. Report a wait longer than an hour.
- **CI overlaps the local gates.** The push in step 2 needs only `make`, so the
  platform matrix runs while steps 3 to 6 run locally.
- **The perl5 baseline is committed.** `make test-perl5-acceptance` compares
  against `dev/import-perl5/perl5-acceptance-baseline.txt`, so no base run is
  needed. It fails on a lost passing test, a missing file, or a new timeout,
  crash, or truncated run. A failure on files outside the train's changes
  means a pre-existing problem; check it on the train base before attributing
  it. After the run passes, if any file gained passing tests, refresh the
  baseline with `make perl5-baseline-update` from that clean, committed
  candidate and commit the result as a separate commit on the top stack
  branch. This changes the tree, so re-run `make` and the unit-level gates on
  the new tip, and carry the perl5 result over only because the commit changes
  no executable file. The baseline is a reserved file; workers never edit it.
  If `perl5/` was re-synced during the train, the baseline header names a
  different upstream commit: refresh it in the same way.
- **Poll gates every 10 minutes or longer.** The final gates run for hours, and
  frequent polling spends context and host time without changing the outcome.
  This replaces the mailbox skill's 1/2/5-minute schedule while a gate is the
  only thing running. Prefer a background command that notifies on exit. Poll
  sooner only on a signal: a worker message, a crash, or a host problem.
- **Never interrupt a running gate** to apply a fix. Let it finish and collect
  every failure.

### Pushing the stack

Only the coordinator pushes. The candidate's `make` result is the pre-push gate
for every branch in the stack, because each stack branch is a prefix of the
candidate. Push the stack branches only after it passes. Open one PR per group with base `master` and the
group's stack branch as head. Fill in the PR template, list `Fixes #N` for each
fully resolved issue, and state that the PR is part of the train and which PRs
precede it. Work branches are not pushed.

### Handling a gate failure

1. Check whether the failure exists on the train base. A failure that also
   occurs there is pre-existing: record it and continue.
2. Attribute it. Run only the failing test at each stack branch tip in
   `wt/bisect`, from the bottom up, using the no-test build. The first stack
   branch that fails names the group.
3. Send the owning worker a correction assignment with the failing command,
   the log, and a correction budget.
4. Batch the corrections. Wait for every correction from the current gate
   round, then append them to the owning stack branches from that group upward
   and form one new candidate.
5. Revalidate in two steps. First rerun `make`, the tests that failed, and the
   gates whose inputs the corrections touch; this is evidence that the round
   worked, not a release result. Then run the complete final gate list once on
   the candidate intended for merge.
6. Remove a group that cannot be corrected within its budget. Rebuild the stack
   without it, return its issues to the queue with the evidence, close its PR
   with an explanation, and form a new candidate.

A train is ready to merge when one candidate has a passing record in the gate
ledger for every final gate against its own tree SHA. GitHub enforces the
remaining condition, green CI on the head of the top PR, at merge time.

## Phase 5: Merge

The repository ruleset on `master` requires the CI status checks and requires
the PR branch to be up to date with `master`. Confirm that it is still active
before relying on it:

```bash
gh api repos/OWNER/REPO/rules/branches/master --jq '.[].type'
```

The output must include `required_status_checks`. If it does not, do not use
`--auto`: wait with `gh pr checks <n> --watch --fail-fast` and merge afterwards.

Merge the top PR only. It contains the whole stack, so one merge lands every
group with a single CI cycle. Merging from the bottom would leave each
remaining PR behind `master`, and the up-to-date requirement would force a
branch update and a new CI run per PR.

1. Confirm `origin/master` still equals the train base. If it moved, merge
   `origin/master` into the stack tip as a new commit, treat the result as a
   new candidate, and return to Phase 4. Skip the local rerun only when the
   incoming change falls under the documentation-only exception in AGENTS.md.
2. When the readiness condition holds, enable auto-merge on the top PR, pinned
   to the candidate and using a merge commit so that the validated commits are
   preserved:
   `gh pr merge <top> --auto --merge --match-head-commit <candidate-sha>`.
3. Monitor until GitHub merges it. If CI fails, auto-merge does not fire:
   handle the failure as a gate failure in Phase 4 and disable auto-merge with
   `gh pr merge <top> --disable-auto` while the candidate changes.
4. After the merge, confirm that `origin/master^{tree}` equals the candidate's
   tree SHA. A difference means `master` received something that was not
   validated: report it immediately.
5. Confirm with `gh pr view <n> --json state` that each lower PR now shows as
   merged, since its head is reachable from `master`. Close any that does not,
   with a comment naming the merge commit.

Do not rebase, squash, or force-push a stack branch after the freeze. Each of
those changes the commits that the gates validated.

## Disk use

Each worktree with build output takes several hundred megabytes, and the host
has limited space. Disk is released as work completes, not only at the end.

- **Before creating worktrees:** run `git worktree prune`, then check free
  space with `df -h`. Require about 1 GB per planned concurrent worktree plus
  5 GB for gate output. Start fewer workers at a time if the space is not
  there.
- **When a group is integrated:** remove its worktree. Its commits are on the
  work branch. A later correction gets a fresh worktree from the stack branch.
- **After each attribution:** remove `wt/bisect`.
- **Logs:** keep the ledger and the logs it references for the current
  candidate. Compress or delete logs of superseded candidates once their
  failures have been assigned.
- **Removal is never forced.** Use `git worktree remove <path>` without
  `--force`. A refusal means uncommitted work: apply the dirty-tree pre-flight
  from AGENTS.md, then decide.
- **On resume:** compare `git worktree list` and the train directory with
  `STATUS.md`, and remove train worktrees that no active assignment owns.

The train removes only what it created. Worktrees and branches from other
sessions are reported to the maintainer, not cleaned up.

## Verify the issues and close them

After the merge, the coordinator confirms that every selected issue is fixed
on `master` before closing anything. A merged PR alone is not evidence.

For each issue:

1. Refresh the issue's reproducer and run it on the merged `master` build, on
   both backends, under `nice -n 19`. Reuse the candidate's build when
   `origin/master` still has the candidate's tree.
2. Confirm that its regression test is on `master` and passes.
3. **Fully fixed:** close the issue with a comment that names the merge commit,
   the PR, and the regression test path.
4. **Not fully fixed:** keep the issue open and add one detailed follow-up
   comment with what is fixed and by which commit, what still fails with the
   exact command and output, the tests that now cover the fixed part, the
   suspected cause or remaining work, and any blocking issue. Release the
   train's claim and say in the claim that work remains. Put the issue back in
   the queue for a later train.

Use closing references only for full resolution, as the triage guide requires.
Do not close a partially fixed issue to make the train look complete, and do
not close an issue the train did not select.

## Close out

- Confirm each fully resolved issue closed, and comment on each partial one
  with what remains.
- Release every claim and mailbox lease, and write the final `STATUS.md`.
- Remove every remaining train worktree, then the local `train/<id>/` branches
  and the pushed stack branches, after confirming their commits are reachable
  from `master`. Copy the gate ledger summary into the top PR, then delete the
  train directory.
- Verify the cleanup: `git worktree list` shows no path under the train
  directory, `git branch --list 'train/<id>/*'` is empty, and the train
  directory no longer exists. State the disk space released in the report.
- Check for leftover processes as AGENTS.md describes, and kill only processes
  this train started.
- Report to the maintainer: issues merged, issues returned to the queue with
  reasons, the candidate SHA, the gate ledger, and pre-existing failures found.

## Keeping state resumable

`STATUS.md` is the coordinator's only memory across context compaction or a
restart. Replace it after each transition. It holds the train identifier, base
SHA, authorization, the group table (issues, worker, branch, state), the
current candidate SHA and tree SHA, the gate table with ledger references,
open corrections, the next action, and the last processed message identifier.
On resume, verify it against `git worktree list`, the stack branches, the gate
ledger, and live PR state before acting.
