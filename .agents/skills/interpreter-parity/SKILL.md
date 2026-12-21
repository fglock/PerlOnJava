---
name: interpreter-parity
description: Diagnose and fix PerlOnJava JVM/interpreter differences, including closure metadata, context propagation, eval, and failed-JVM-compilation fallback.
---

# Interpreter/JVM parity

Follow [AGENTS.md](../../../AGENTS.md), the
[testing cadence](../debug-perlonjava/references/testing-cadence.md) and the
[general debugging workflow](../debug-perlonjava/SKILL.md). Keep one concise
current checkpoint and link complete test/disassembly evidence.

## Establish which path differs

Run a reduced case on system Perl, JVM and interpreter. Save baseline results
with source/JAR identity once, using separate immutable worktrees as needed.
Use `JPERL_INTERPRETER=1` for a fully interpreted file including require/do/eval;
check current flag propagation rather than assuming a top-level result covers
loaded code.

```bash
timeout 60 ./jperl repro.pl > /tmp/parity-jvm.log 2>&1
JPERL_INTERPRETER=1 timeout 60 ./jperl repro.pl > /tmp/parity-interpreter.log 2>&1
JPERL_INTERPRETER=1 timeout 60 ./jperl --disassemble repro.pl > /tmp/parity-bytecode.log 2>&1
```

`eval STRING` normally uses interpreter compilation; `JPERL_EVAL_NO_INTERPRETER`
disables that policy. Trace with `JPERL_EVAL_TRACE`/`JPERL_EVAL_VERBOSE`.
`JPERL_SHOW_FALLBACK` reports large-sub fallback and does not establish eval's
execution path. Exercise real test files as well as one-liners.

## Diagnose shared-runtime and lowering differences

Read the relevant parts of [diagnostics.md](references/diagnostics.md) for all
retained source maps and troubleshooting tips:

- metadata/prototypes/attributes through InterpretedCode construction and
  `withCapturedVars`, CREATE_CLOSURE and parser disambiguation;
- scalar/list/void conversion and STORE_GLOB value types;
- compile-time BEGIN side effects and backend flag propagation;
- contiguous opcode definitions, handler/emitter/disassembler alignment;
- AST mutation across failed JVM compilation and interpreter fallback, including
  system/splice operands, shared dereference element lists and annotation checks.

Compare JVM disassembly and runtime method calls first, then interpreter
lowering; route both backends through shared runtime operations. System Perl resolves
semantic disagreements. At a crash, decode the marked opcode (`>>>...<<<`) and
nearby operands using Opcodes.java; temporarily print register types if needed.

## Choose where the fix goes

A backend decides how operands are evaluated and where the result is stored.
What an operation means belongs in a runtime routine that both backends call.

When a case fails on one backend only:

- Find the routine the passing backend uses, and route the failing backend
  through it.
- If that logic is inlined in an emitter or opcode handler, extract it into the
  runtime in a separate refactor commit, then make the behavior fix.
- Do not copy the other backend's logic. A comment that says "mirrors the JVM
  path" marks a shared routine that has not been extracted yet.

Backend-local concerns stay in the backend: register allocation, JVM verifier
and local-slot handling, opcode encoding and operand advancement. Confirm the
fix is one of these before keeping it local.

## Complete the fix

Batch the related metadata/context changes, the shared runtime routine and the
emitter/handler calls to it, and focused permanent regression coverage. Validate new Perl tests on system Perl first, retain the
unfixed-parent failure and require both backends. Test loaded modules, BEGIN,
closure copies, eval and fallback when those paths are affected. Do not mutate
the shared AST permanently; prefer local copies or try/finally restoration.

Build with `nice -n 19 make`; `make dev` is disabled. After opcode changes run
`perl dev/tools/check_opcodes.pl` and inspect disassembly operand advancement.
Use `nice -n 19 make test-interpreter` and applicable core/integration gates
without concurrent shared-JAR writers. Keep full output; pre-TAP `0/0` is a
setup/execution failure, not successful coverage. Compare saved parent/master
results to distinguish regressions from existing failures.

For long gates that need host-level timing, process-priority checks, or an
unrestricted test environment, request the command runner's unsandboxed
execution permission on the first invocation. Do not start a sandboxed run and
repeat it only after the environment blocks or distorts the result. Keep the
repository's `nice -n 19` priority and per-process `timeout` limits. If
unsandboxed execution is unavailable, report the limitation and do not treat
the affected measurement as valid evidence.

## Issue coordination and reporting

Use the [triage guide](../../../docs/guides/issue-triage.md) for issue evidence,
agent claims, dependencies and concise checkpoints. Follow
[AGENTS.md](../../../AGENTS.md) for work preservation and validation.
