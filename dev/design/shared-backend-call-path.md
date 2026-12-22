# Shared subroutine call path for the JVM and interpreter backends

Status: Proposal, 2026-12-19

## Problem

Behavior that is written once in the runtime and called from both backends
cannot diverge. Behavior written once per backend does, and then needs a parity
fix. Subroutine call entry and exit is written per backend:

- `RuntimeCode.apply` (JVM-compiled subs) and `InterpretedCode.apply` (two
  overloads, `InterpretedCode.java:431` and `:547` on master) each push and pop
  arguments, call context and the active code, handle warning bits, and clean up
  on every exit path.
- On master, `pushArgs`, `pushCallContext`, `pushActiveCode`, `popActiveCode`
  and `popArgs` appear in both files (`pushArgs` 10 times in `RuntimeCode`, 2
  in `InterpretedCode`), so any per-call rule has to be added to both lists in
  the same order.
- `backend/bytecode/` carries comments such as "matches what RuntimeCode.apply()
  does" and "mirrors the JVM backend". Each marks logic that was retyped.

Evidence from the unified CPAN candidate (PR #2405, commits
`origin/master..4c7fed79a`, counted 2026-12-19): 16 of the 33 non-merge commits
touching `backend/bytecode/` touch nothing in `runtime/` or `backend/jvm/`, and
13 of the 31 touching `backend/jvm/` touch nothing in `runtime/` or
`backend/bytecode/`. Not every one is a defect: register allocation, verifier
and local-slot fixes, and opcode encoding are backend-local.

The readline-context save and restore on that branch exists in both `apply`
paths and the copies differ. The JVM copy skips the restore for eval blocks and
when a close epoch changed. The interpreter copy restores unconditionally. This
is on the PR branch only; master has the JVM copy alone.

## Rule

A backend decides how operands are evaluated and where the result is stored.
What an operation means lives in a runtime routine that both backends call. The
working procedure is in the
[interpreter-parity skill](../../.agents/skills/interpreter-parity/SKILL.md).

## Proposed work

1. Inventory what each `apply` path does on entry and on each exit path
   (normal return, `die`, `goto`/loop-control markers, async and tail-call
   paths), and record the differences that are intended.
2. Extract one prologue and one epilogue routine into the runtime. They take the
   frame state both backends already compute (code, args, context, runtime
   state) and own the ordering of pushes and pops.
3. Call them from `RuntimeCode.apply` and both `InterpretedCode.apply`
   overloads, one backend at a time, with no behavior change in each step.
4. Add a project-owned test that fails when a per-call rule is applied by one
   backend only, covering at minimum `@_` and `wantarray`, `caller`, the active
   code stack, warning bits, `local` restore order and diagnostic handle state.
5. Review the 16 interpreter-only commits above for logic that can now move into
   shared routines.

## Constraints

- No behavior change in the extraction commits; behavior fixes follow in
  separate commits (AGENTS.md: one logical change per commit).
- Performance: `RuntimeCode.apply` is a hot path. Measure with the benchmark
  workers before and after, against the same base.
- Verify each step on both backends and on JVM fallback of large subs.
- Not in scope for the unified CPAN candidate PR; it is a refactor.

## Acceptance

- One routine owns the per-call push/pop order; neither `apply` path repeats it.
- The parity test in step 4 passes on both backends and fails when either
  backend skips a rule.
- Benchmarks show no regression against the same base.

## Current state

Not started. No claim or issue is open for this work at the time of writing.
