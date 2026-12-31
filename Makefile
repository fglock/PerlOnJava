.PHONY: all help clean test test-unit test-bench test-perl-optional test-cpan-tester test-import-perl5 test-interpreter check-thread-test-sources check-thread-core-test-sources check-thread-ecosystem-test-sources check-thread-regex-test-sources test-thread-tooling test-threads test-threads-core test-threads-core-platform test-threads-regex test-threads-release test-threads-ecosystem test-bundled-modules test-cpan-distroprefs test-cpan-release-acceptance test-exiftool test-all perl5-acceptance-run test-perl5-acceptance perl5-baseline-update perl5-acceptance-check-baseline test-gradle test-gradle-unit test-gradle-all test-gradle-parallel test-maven-parallel build run wrapper check-java-gradle dev ci sbom sbom-java sbom-perl sbom-clean check-links perl5-update perl5-sync perl5-sync-check check-bundled-modules update-bundled-modules

PERL ?= perl
GRADLE_ARGS ?=
# A persistent daemon keeps the priority from the invocation that first
# started it. Use a single-use Gradle process so workers inherit the
# launcher's niceness (for example, `nice -n 19 make`).
GRADLE_LAUNCH_ARGS = --no-daemon $(GRADLE_ARGS)

THREAD_TOOLING_TESTS := \
	dev/tools/tests/check_thread_core_parity.t \
	dev/tools/tests/java_gradle_compatibility.t \
	dev/tools/tests/ci_workflow_contract.t \
	dev/tools/tests/ci_windows_unit_gate_budget.t \
	dev/regex/tools/tests/collect_direct_thread.t \
	dev/tools/tests/perl_test_runner_ansi_tap.t \
	dev/tools/tests/interpreter_gate_contract.t \
	dev/tools/tests/perl_test_runner_anyof_parallel_schedule.t \
	dev/tools/tests/perl_test_runner_japh_isolation.t \
	dev/tools/tests/perl_test_runner_pat_capacity.t \
	dev/tools/tests/perl_test_runner_resource_lanes.t \
	dev/tools/tests/perl_test_runner_shared_resource_schedule.t \
	dev/tools/tests/perl_test_runner_scheduler.t \
	dev/tools/tests/gradle_niceness_contract.t \
	dev/tools/tests/perl_test_runner_timeout_cleanup.t \
	dev/tools/tests/perl_test_runner_timeout_floor.t \
	dev/tools/tests/perl_test_runner_watchdog_factor.t \
	dev/tools/tests/perl_test_runner_win32_exclusion.t \
	dev/tools/tests/perl_test_runner_weighted_integration.t

CPAN_TESTER_TESTS := \
	dev/tools/tests/cpan_import_sync.t \
	dev/tools/tests/cpan_release_acceptance_contract.t \
	dev/tools/tests/cpan_random_tester_build_failure.t \
	dev/tools/tests/cpan_random_tester_parser.t \
	dev/tools/tests/cpan_random_tester_perl_prerequisite_failure.t \
	dev/tools/tests/cpan_random_tester_repeat_failure.t \
	dev/tools/tests/cpan_random_tester_startup_timeout.t \
	dev/tools/tests/cpan_random_tester_perl_oracle.t \
	dev/tools/tests/cpan_random_tester_timeout.t

THREAD_DIST_DIRS := perl5/dist/threads/t perl5/dist/threads-shared/t perl5/dist/Thread-Queue/t perl5/dist/Thread-Semaphore/t
THREAD_PLATFORM_TESTS := \
	perl5/dist/threads/t/end.t \
	perl5/dist/threads/t/exit.t \
	perl5/dist/threads/t/free.t \
	perl5/dist/threads/t/free2.t \
	perl5/dist/threads/t/join.t \
	perl5/dist/threads/t/kill.t \
	perl5/dist/threads/t/kill2.t \
	perl5/dist/threads/t/kill3.t \
	perl5/dist/threads/t/stack.t \
	perl5/dist/threads/t/stack_env.t \
	perl5/dist/threads/t/state.t \
	perl5/dist/threads/t/zz_deadlock.t \
	perl5/dist/threads-shared/t/cond.t \
	perl5/dist/threads-shared/t/wait.t \
	perl5/dist/threads-shared/t/waithires.t \
	perl5/dist/Thread-Queue/t/09_ended.t \
	perl5/dist/Thread-Queue/t/10_timed.t \
	perl5/dist/Thread-Semaphore/t/04_nonblocking.t \
	perl5/dist/Thread-Semaphore/t/06_timed.t
THREAD_REGEX_ANCHOR_TESTS := \
	perl5_t/t/re/pat_psycho_thr.t \
	perl5_t/t/re/pat_special_cc_thr.t \
	perl5_t/t/re/reg_email_thr.t \
	perl5_t/t/re/stclass_threads.t \
	perl5_t/t/re/user_prop_race_thr.t

# Complete Perl-core ithread compatibility matrix. Direct companions are run
# first so a language/regex failure cannot be misclassified as a snapshot bug.
# The four resource-sensitive regex families run serially because the upstream
# fixtures use shared temporary paths.
THREAD_CORE_DIRECT_PARALLEL := \
	perl5_t/t/op/index.t \
	perl5_t/t/op/substr.t \
	perl5_t/t/re/pat_re_eval.t \
	perl5_t/t/re/pat_rt_report.t \
	perl5_t/t/re/pat_special_cc.t \
	perl5_t/t/re/reg_email.t \
	perl5_t/t/re/regexp_unicode_prop.t \
	perl5_t/t/re/speed.t
THREAD_CORE_DIRECT_SERIAL := \
	perl5_t/t/re/pat.t \
	perl5_t/t/re/pat_advanced.t \
	perl5_t/t/re/pat_psycho.t \
	perl5_t/t/re/regexp_qr_embed.t
THREAD_CORE_NONREGEX_WRAPPERS := \
	perl5_t/t/class/threads.t \
	perl5_t/t/op/index_thr.t \
	perl5_t/t/op/substr_thr.t \
	perl5_t/t/op/threads-dirh.t \
	perl5_t/t/op/threads.t
THREAD_CORE_REGEX_WRAPPER_PARALLEL := \
	perl5_t/t/re/pat_re_eval_thr.t \
	perl5_t/t/re/pat_rt_report_thr.t \
	perl5_t/t/re/pat_special_cc_thr.t \
	perl5_t/t/re/reg_email_thr.t \
	perl5_t/t/re/regexp_unicode_prop_thr.t \
	perl5_t/t/re/speed_thr.t \
	perl5_t/t/re/stclass_threads.t \
	perl5_t/t/re/user_prop_race_thr.t
THREAD_CORE_WRAPPER_SERIAL := \
	perl5_t/t/re/pat_thr.t \
	perl5_t/t/re/pat_advanced_thr.t \
	perl5_t/t/re/pat_psycho_thr.t \
	perl5_t/t/re/regexp_qr_embed_thr.t
THREAD_CORE_TESTS := $(THREAD_CORE_DIRECT_PARALLEL) $(THREAD_CORE_DIRECT_SERIAL) $(THREAD_CORE_NONREGEX_WRAPPERS) $(THREAD_CORE_REGEX_WRAPPER_PARALLEL) $(THREAD_CORE_WRAPPER_SERIAL)
THREAD_ECOSYSTEM_UPSTREAM_TESTS := \
	perl5/dist/Storable/t/threads.t \
	perl5/cpan/Test-Simple/t/Legacy/Regression/683_thread_todo.t \
	perl5/cpan/Test-Simple/t/Legacy/is_deeply_with_threads.t \
	perl5/cpan/Test-Simple/t/Legacy/overload_threads.t \
	perl5/cpan/Test-Simple/t/Legacy/subtest/threads.t \
	perl5/cpan/Test-Simple/t/Legacy/thread_taint.t \
	perl5/cpan/Test-Simple/t/Legacy/threads.t \
	perl5/cpan/Test-Simple/t/Legacy_And_Test2/thread_init_warning.t \
	perl5/cpan/Test-Simple/t/Test2/acceptance/try_it_threads.t \
	perl5/cpan/Test-Simple/t/modules/Require/Threads.t \
	dev/test-corpora/Moose-2.4000/t/todo_tests/moose_and_threads.t

all: build

# List the targets most contributors need. Keep this in sync when adding a
# top-level gate; specialised targets are documented beside their rules.
help:
	@echo "PerlOnJava make targets"
	@echo ""
	@echo "Build and everyday gates"
	@echo "  make                        Build and run all unit tests (default)"
	@echo "  make clean                  Remove build output"
	@echo "  make ci                     Build and test as GitHub CI does"
	@echo ""
	@echo "Additional test gates"
	@echo "  make test-bundled-modules   Bundled CPAN module tests"
	@echo "  make check-bundled-modules  Check bundled CPAN provider versions offline"
	@echo "  make update-bundled-modules Stage current CPAN releases for review"
	@echo "  make test-interpreter       Unit tests on the bytecode interpreter backend"
	@echo "  make test-threads           ithreads compatibility gate"
	@echo "  make test-cpan-distroprefs  Bundled CPAN distroprefs checks"
	@echo "  make test-all               Imported Perl core and module suites"
	@echo "  make test-perl5-acceptance  Perl core suite compared with the committed baseline"
	@echo "  make perl5-baseline-update  Record the last acceptance run as the new baseline"
	@echo "  make test-bench             Benchmark-runner contract tests"
	@echo ""
	@echo "Documentation and release"
	@echo "  make check-links            Offline Markdown link check (requires lychee)"
	@echo "  make sbom                   Generate the software bill of materials"
	@echo "  make deb                    Build the Debian package"
	@echo ""
	@echo "Upstream Perl sources"
	@echo "  make perl5-update           Fast-forward the local perl5 checkout (imports nothing)"
	@echo "  make perl5-sync             Update perl5, then import files listed in dev/import-perl5/config.yaml"
	@echo "  make perl5-sync-check       Same as perl5-sync, and fail if a second import pass changes output"
	@echo ""
	@echo "Run builds with low priority on shared hosts: nice -n 19 make"

perl5-update:
	$(PERL) dev/import-perl5/update_perl5.pl

perl5-sync:
	$(PERL) dev/import-perl5/update_perl5.pl --sync $(if $(FILTER),--filter "$(FILTER)",)

perl5-sync-check:
	$(PERL) dev/import-perl5/update_perl5.pl --sync --verify-idempotent $(if $(FILTER),--filter "$(FILTER)",)

# CI build - optimized for CI/CD environments
ci: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) build -x test testUnitParallel --parallel --stacktrace
else
	./gradlew $(GRADLE_LAUNCH_ARGS) build -x test testUnitParallel --parallel --stacktrace
endif

# Check Java/Gradle compatibility and fix if needed
# Gradle 9.1, 9.4, and 9.8 are the minimum tested versions for Java 25, 26, and 27.
# Note: On Windows CI, Make uses Git Bash, so we use bash-compatible syntax throughout
# Note: We modify gradle-wrapper.properties directly because older Gradle cannot run on newer Java.
check-java-gradle:
	@JAVA_MAJOR=$$(java -version 2>&1 | head -1 | sed -E 's/.*version "([0-9]+).*/\1/'); \
	case "$$JAVA_MAJOR" in ''|*[!0-9]*) \
		echo "ERROR: PerlOnJava requires Java 24 or later (found: $${JAVA_MAJOR:-unavailable})."; \
		exit 1; \
	esac; \
	if [ "$$JAVA_MAJOR" -lt 24 ]; then \
		echo "ERROR: PerlOnJava requires Java 24 or later (found: $${JAVA_MAJOR:-unavailable})."; \
		exit 1; \
	fi; \
	if [ "$$JAVA_MAJOR" -ge 25 ] 2>/dev/null; then \
		MIN_GRADLE_MINOR=1; MIN_GRADLE_VERSION=9.1.0; \
		if [ "$$JAVA_MAJOR" -ge 26 ] 2>/dev/null; then MIN_GRADLE_MINOR=4; MIN_GRADLE_VERSION=9.4.0; fi; \
		if [ "$$JAVA_MAJOR" -ge 27 ] 2>/dev/null; then MIN_GRADLE_MINOR=8; MIN_GRADLE_VERSION=9.8.0; fi; \
		echo "Java $$JAVA_MAJOR detected - ensuring Gradle $$MIN_GRADLE_VERSION+ compatibility..."; \
		rm -rf ~/.gradle/wrapper/dists/gradle-8.* ~/.gradle/wrapper/dists/gradle-9.0* 2>/dev/null || true; \
		GRADLE_MAJOR=$$(grep distributionUrl gradle/wrapper/gradle-wrapper.properties 2>/dev/null | sed -E 's/.*gradle-([0-9]+)\..*/\1/'); \
		GRADLE_MINOR=$$(grep distributionUrl gradle/wrapper/gradle-wrapper.properties 2>/dev/null | sed -E 's/.*gradle-[0-9]+\.([0-9]+).*/\1/'); \
		if [ "$$GRADLE_MAJOR" -lt 9 ] 2>/dev/null || ([ "$$GRADLE_MAJOR" -eq 9 ] 2>/dev/null && [ "$$GRADLE_MINOR" -lt "$$MIN_GRADLE_MINOR" ] 2>/dev/null); then \
			echo "Updating gradle-wrapper.properties to use Gradle $$MIN_GRADLE_VERSION (current: $$GRADLE_MAJOR.$$GRADLE_MINOR)..."; \
			sed -i.bak "s|gradle-[0-9][0-9]*\\.[0-9][0-9]*[^/]*-bin\\.zip|gradle-$$MIN_GRADLE_VERSION-bin.zip|" gradle/wrapper/gradle-wrapper.properties && rm -f gradle/wrapper/gradle-wrapper.properties.bak; \
		fi; \
	elif [ ! -f ./gradlew ]; then \
		gradle wrapper || true; \
	fi

wrapper: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) wrapper
else
	./gradlew $(GRADLE_LAUNCH_ARGS) wrapper
endif

# Standard build - incremental compilation with parallel tests (5 JVMs; last shard isolates heavy tests)
build: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) classes testUnitParallel --parallel shadowJar
else
	./gradlew $(GRADLE_LAUNCH_ARGS) classes testUnitParallel --parallel shadowJar
endif

# Focused vendored-Joni unit gate for parser/matcher iteration. A full `make`
# remains required before pushing or updating a PR.
test-joni: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) testJoni
else
	./gradlew $(GRADLE_LAUNCH_ARGS) testJoni
endif

# `make dev` is disabled on purpose.
#
# It used to be a "build without running tests" shortcut, but that is
# precisely what makes it dangerous: it lets changes land on a branch
# without having ever been exercised by the unit test suite.  Agents
# (and humans in a hurry) reach for `make dev` to iterate faster and
# then forget to run `make` before pushing, so regressions sneak in.
#
# Use `make` (the default target) instead: it builds *and* runs the
# fast unit tests.  If you really need a no-test build for a very
# specific reason, invoke Gradle directly (`./gradlew shadowJar`) and
# own the consequences.
dev:
	@echo "ERROR: 'make dev' is disabled on purpose."
	@echo ""
	@echo "  It skipped the unit tests, which caused regressions to slip"
	@echo "  into commits.  Please use 'make' (which builds + tests) for"
	@echo "  everyday iteration."
	@echo ""
	@echo "  If you truly need a no-test build, invoke Gradle directly:"
	@echo "      ./gradlew shadowJar installDist"
	@exit 1

# Default test target - fast unit tests using perl_test_runner.pl
test: test-unit test-cpan-tester test-import-perl5

# Fast unit tests only (from src/test/resources/unit/ directory)
# Uses Gradle's testUnitParallel (same as default make build)
test-unit: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) testUnitParallel --parallel
else
	./gradlew $(GRADLE_LAUNCH_ARGS) testUnitParallel --parallel
endif

# Benchmark-runner contract tests are part of the normal unit gate.
test-bench:
	PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s dev/bench/tests -v

# Optional oracle and generator checks; these require system Perl.
test-perl-optional: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) testPerlUnicodeGenerators testPerlSystemOracle
else
	./gradlew $(GRADLE_LAUNCH_ARGS) testPerlUnicodeGenerators testPerlSystemOracle
endif

# Offline parser and result-classification regression coverage for the CPAN tester.
test-cpan-tester:
	timeout 120 prove $(CPAN_TESTER_TESTS)

# Perl source importer contract tests.
test-import-perl5:
	timeout 120 prove dev/import-perl5/sync_unicode_sources.t

# Shared registry for offline provider consistency and staged upstream updates.
check-bundled-modules:
	perl dev/tools/cpan_import_sync.pl --check

update-bundled-modules:
	@set -e; \
	if [ "$(CHECK)" = "1" ] && [ "$(UPDATE)" = "1" ]; then \
		echo "CHECK=1 and UPDATE=1 are mutually exclusive" >&2; exit 2; \
	fi; \
	selection=; \
	if [ -n "$(MODULES)" ]; then selection="--only=$(MODULES)"; fi; \
	if [ "$(CHECK)" = "1" ]; then \
		perl dev/tools/cpan_import_sync.pl --check $$selection; \
	elif [ "$(UPDATE)" = "1" ]; then \
		perl dev/tools/cpan_import_sync.pl --apply $$selection; \
	else \
		perl dev/tools/cpan_import_sync.pl --update $$selection; \
	fi

# Unit tests using bytecode interpreter backend (feature parity check)
test-interpreter:
	@echo "Running unit tests with bytecode interpreter..."
	JPERL_INTERPRETER=1 perl dev/tools/perl_test_runner.pl --strict-exit --jobs 8 --timeout 60 --output test_interpreter_results.json src/test/resources/unit

# Verify the unchanged upstream test distributions are available. GitHub CI
# sparse-checks out the latest upstream default branch; local developers
# normally use their adjacent/gitignored perl5 source tree.
check-thread-test-sources:
	@for dir in $(THREAD_DIST_DIRS); do \
		if [ ! -d "$$dir" ]; then \
			echo "Error: $$dir is missing."; \
			echo "Run 'make perl5-update' to populate or update ./perl5 before running the thread gates."; \
			exit 1; \
		fi; \
	done

check-thread-regex-test-sources:
	@for file in $(THREAD_REGEX_ANCHOR_TESTS); do \
		if [ ! -f "$$file" ]; then \
			echo "Error: $$file is missing."; \
			echo "Run 'make perl5-sync' to import the latest Perl core tests before running the regex-thread gate."; \
			exit 1; \
		fi; \
	done

check-thread-core-test-sources:
	@for file in $(THREAD_CORE_TESTS); do \
		if [ ! -f "$$file" ]; then \
			echo "Error: $$file is missing."; \
			echo "Run 'make perl5-sync' to import the latest Perl core tests before running the complete thread gate."; \
			exit 1; \
		fi; \
	done
	@perl dev/tools/check_test_manifest.pl dev/test-corpora/threads-core.sha256

check-thread-ecosystem-test-sources:
	@for file in $(THREAD_ECOSYSTEM_UPSTREAM_TESTS); do \
		if [ ! -f "$$file" ]; then \
			echo "Error: $$file is missing from the current Perl compatibility corpus."; \
			exit 1; \
		fi; \
	done
	@printf '%s  %s\n' \
		4c7b58942d4c95f274be4bcc631981071688b5a11cae3bf132eb80e16c856a0e \
		dev/test-corpora/Moose-2.4000/t/todo_tests/moose_and_threads.t \
		| shasum -a 256 -c -

# Permanent Perl ithread compatibility gate used by Ubuntu pull-request CI.
# Full upstream distributions run on both backends with the default virtual
# carrier; lifecycle, stack, signal, wait, timeout, and deadlock coverage also
# runs on the platform carrier. Reports are retained under build/reports/threads.
test-thread-tooling:
	# Keep the permanent thread gate scoped to its runner, parity, evidence, and
	# workflow contracts. Phase-specific release tooling has separate focused
	# gates and must not silently expand or consume this thread-suite budget.
	timeout 120 prove $(THREAD_TOOLING_TESTS)

test-threads: check-java-gradle check-thread-test-sources test-thread-tooling
	@mkdir -p build/reports/threads
	JPERL_THREAD_MODE=virtual perl dev/tools/perl_test_runner.pl --strict-exit --jobs 8 --timeout 300 --output build/reports/threads/jvm-virtual.json $(THREAD_DIST_DIRS)
	JPERL_INTERPRETER=1 JPERL_THREAD_MODE=virtual perl dev/tools/perl_test_runner.pl --strict-exit --jobs 8 --timeout 300 --output build/reports/threads/interpreter-virtual.json $(THREAD_DIST_DIRS)
	JPERL_THREAD_MODE=platform perl dev/tools/perl_test_runner.pl --strict-exit --jobs 8 --timeout 300 --output build/reports/threads/platform-focused.json $(THREAD_PLATFORM_TESTS)

# Full same-commit direct/thread Perl-core matrix. Non-regex thread files and
# supported regex anchors remain strict. Partial direct regex files are owned by
# The regex implementation; unchanged wrappers must emit at least the same TAP and may not
# add failures, incompleteness, timeouts, or errors.
test-threads-core: check-java-gradle check-thread-core-test-sources
	@status=0; \
	JPERL_THREAD_MODE=virtual $(MAKE) test-threads-core-mode THREAD_CORE_REPORT_PREFIX=core-jvm-virtual || status=1; \
	JPERL_INTERPRETER=1 JPERL_THREAD_MODE=virtual $(MAKE) test-threads-core-mode THREAD_CORE_REPORT_PREFIX=core-interpreter-virtual || status=1; \
	exit $$status

test-threads-core-platform: check-java-gradle check-thread-core-test-sources
	@status=0; \
	JPERL_THREAD_MODE=platform $(MAKE) test-threads-core-mode THREAD_CORE_REPORT_PREFIX=core-jvm-platform || status=1; \
	JPERL_INTERPRETER=1 JPERL_THREAD_MODE=platform $(MAKE) test-threads-core-mode THREAD_CORE_REPORT_PREFIX=core-interpreter-platform || status=1; \
	exit $$status

test-threads-core-mode:
	@mkdir -p build/reports/threads/core; \
	status=0; \
	perl dev/tools/perl_test_runner.pl --jobs 4 --timeout 600 --output build/reports/threads/core/$(THREAD_CORE_REPORT_PREFIX)-direct.json $(THREAD_CORE_DIRECT_PARALLEL) || status=1; \
	for file in $(THREAD_CORE_DIRECT_SERIAL); do \
		name=$$(basename "$$file" .t); \
		perl dev/tools/perl_test_runner.pl --jobs 1 --timeout 900 --output "build/reports/threads/core/$(THREAD_CORE_REPORT_PREFIX)-direct-$$name.json" "$$file" || status=1; \
	done; \
	perl dev/tools/perl_test_runner.pl --strict-exit --jobs 4 --timeout 600 --output build/reports/threads/core/$(THREAD_CORE_REPORT_PREFIX)-nonregex.json $(THREAD_CORE_NONREGEX_WRAPPERS) || status=1; \
	perl dev/tools/perl_test_runner.pl --jobs 4 --timeout 600 --output build/reports/threads/core/$(THREAD_CORE_REPORT_PREFIX)-wrappers.json $(THREAD_CORE_REGEX_WRAPPER_PARALLEL) || status=1; \
	for file in $(THREAD_CORE_WRAPPER_SERIAL); do \
		name=$$(basename "$$file" .t); \
		perl dev/tools/perl_test_runner.pl --jobs 1 --timeout 900 --output "build/reports/threads/core/$(THREAD_CORE_REPORT_PREFIX)-wrapper-$$name.json" "$$file" || status=1; \
	done; \
	perl dev/tools/check_thread_core_parity.pl build/reports/threads/core $(THREAD_CORE_REPORT_PREFIX) || status=1; \
	exit $$status

# Shell-independent focused gate for windows-latest. It exercises the runtime
# and shared-storage thread suites directly through JUnit, without requiring a
# system Perl installation or fork-capable TAP harness.
test-threads-windows: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) testThreadsWindows --rerun-tasks
else
	./gradlew $(GRADLE_LAUNCH_ARGS) testThreadsWindows --rerun-tasks
endif

# Post-Joni preservation anchors. These are unchanged Perl core tests whose
# direct regex semantics are complete and whose threaded variants prove lexical
# debug state, user-property coordination, recursive definitions, character
# classes, callbacks, and snapshot ownership on both execution backends.
test-threads-regex: check-java-gradle check-thread-regex-test-sources
	@mkdir -p build/reports/threads
	JPERL_THREAD_MODE=virtual perl dev/tools/perl_test_runner.pl --strict-exit --jobs 5 --timeout 600 --output build/reports/threads/regex-jvm-virtual.json $(THREAD_REGEX_ANCHOR_TESTS)
	JPERL_INTERPRETER=1 JPERL_THREAD_MODE=virtual perl dev/tools/perl_test_runner.pl --strict-exit --jobs 5 --timeout 600 --output build/reports/threads/regex-interpreter-virtual.json $(THREAD_REGEX_ANCHOR_TESTS)

# Thread release gate: extend the PR gate to the complete platform-carrier
# distribution matrix. Together with test-threads this covers both backends on
# both carrier policies without making every pull request repeat all four runs.
test-threads-release: test-threads test-threads-core test-threads-core-platform test-threads-regex
	JPERL_THREAD_MODE=platform perl dev/tools/perl_test_runner.pl --strict-exit --jobs 8 --timeout 300 --output build/reports/threads/jvm-platform.json $(THREAD_DIST_DIRS)
	JPERL_INTERPRETER=1 JPERL_THREAD_MODE=platform perl dev/tools/perl_test_runner.pl --strict-exit --jobs 8 --timeout 300 --output build/reports/threads/interpreter-platform.json $(THREAD_DIST_DIRS)

# Slow ecosystem release gate. Net::SSLeay exercises native callbacks and
# concurrent SSL context ownership; DBIx::Class exercises DBI handle rejection,
# cloned package graphs, closures, and a large real-world ORM suite. This target
# is intentionally separate from pull-request CI because jcpan needs network
# access and the complete DBIx::Class run can take about 40 minutes.
test-threads-ecosystem: check-java-gradle check-thread-ecosystem-test-sources
	@mkdir -p build/reports/threads; \
	status=0; \
	JPERL_THREAD_MODE=virtual perl dev/tools/perl_test_runner.pl --strict-exit --jobs 4 --timeout 300 --output build/reports/threads/ecosystem-upstream-jvm.json $(THREAD_ECOSYSTEM_UPSTREAM_TESTS) || status=1; \
	JPERL_INTERPRETER=1 JPERL_THREAD_MODE=virtual perl dev/tools/perl_test_runner.pl --strict-exit --jobs 4 --timeout 300 --output build/reports/threads/ecosystem-upstream-interpreter.json $(THREAD_ECOSYSTEM_UPSTREAM_TESTS) || status=1; \
	exit $$status
	timeout 120 prove src/test/resources/unit/dbi_threads_runtime_ownership.t
	timeout 180 ./jperl src/test/resources/unit/dbi_threads_runtime_ownership.t
	timeout 180 ./jperl --interpreter src/test/resources/unit/dbi_threads_runtime_ownership.t
	JPERL_THREAD_MODE=platform timeout 180 ./jperl src/test/resources/unit/dbi_threads_runtime_ownership.t
	JPERL_INTERPRETER=1 JPERL_THREAD_MODE=platform timeout 180 ./jperl --interpreter src/test/resources/unit/dbi_threads_runtime_ownership.t
	JPERL_TEST_FILTER=61_threads-cb-crash $(MAKE) test-bundled-modules
	JPERL_TEST_FILTER=62_threads-ctx_new-deadlock $(MAKE) test-bundled-modules
	timeout 3600 ./jcpan --jobs 8 -t DBIx::Class

# Bundled CPAN module tests (XML::Parser, etc.)
# Tests live under src/test/resources/module/{ModuleName}/t/
test-bundled-modules: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) testModule --rerun-tasks
else
	./gradlew $(GRADLE_LAUNCH_ARGS) testModule --rerun-tasks
endif

# Bundled CPAN distroprefs: run jcpan -t for each distribution that ships a
# pref under PerlOnJava/CpanDistroprefs/ (DBI, Moo, Moose, IO::Async, ...).
# Slow (network + upstream test suites); logs under build/reports/.
# XML::LibXML is skipped unless INCLUDE_XML_LIBXML_IN_DISTROPREF_SMOKE=1 (see design doc).
# See dev/design/patch-and-cpan-prefs-layout.md and dev/tools/test-cpan-distroprefs.sh.
test-cpan-distroprefs: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) shadowJar -q
	bash dev/tools/test-cpan-distroprefs.sh

else
	./gradlew $(GRADLE_LAUNCH_ARGS) shadowJar -q
	bash dev/tools/test-cpan-distroprefs.sh
endif

# Release acceptance gate. Build the development shadow JAR before invoking
# jcpan, then keep the CPAN run sequential so no test process shares a JAR
# while it is being written. Run one CPAN test worker at a time: Mojolicious
# includes a fork assertion, and parallel test workers can exhaust the shared
# host's process slots. Capture host process counts before, during, and after
# each target so capacity pressure is visible in the retained gate transcript.
# The tester writes per-target diagnostics under /tmp/cpan_random_logs.
test-cpan-release-acceptance: build
	@mkdir -p build/reports
	@log="build/reports/cpan-release-acceptance.log"; \
	modules='PPR,Catalyst,Dancer2,Mojolicious,Image::ExifTool,DateTime,Template,DBIx::Class,Excel::Writer::XLSX'; \
	echo "CPAN release acceptance log: $$log"; \
	echo "Selected modules: $$modules" > "$$log"; \
	echo "Commit: $$(git rev-parse --short HEAD)" >> "$$log"; \
	echo "Shell process limit (ulimit -u): $$(ulimit -u)" >> "$$log"; \
	if command -v sysctl >/dev/null 2>&1; then \
		sysctl kern.maxproc kern.maxprocperuid 2>/dev/null >> "$$log" || true; \
	fi; \
	if [ -r /sys/fs/cgroup/pids.current ] && [ -r /sys/fs/cgroup/pids.max ]; then \
		echo "cgroup pids.current: $$(cat /sys/fs/cgroup/pids.current)" >> "$$log"; \
		echo "cgroup pids.max: $$(cat /sys/fs/cgroup/pids.max)" >> "$$log"; \
	fi; \
	echo "Carp eval-callback acceptance (JVM)" >> "$$log"; \
	timeout 120 ./jperl src/test/resources/unit/issue_1548_carp_eval_callback_args.t >> "$$log" 2>&1; \
	status=$$?; if [ $$status -ne 0 ]; then cat "$$log"; exit $$status; fi; \
	echo "Carp eval-callback acceptance (interpreter)" >> "$$log"; \
	timeout 120 ./jperl --interpreter src/test/resources/unit/issue_1548_carp_eval_callback_args.t >> "$$log" 2>&1; \
	status=$$?; if [ $$status -ne 0 ]; then cat "$$log"; exit $$status; fi; \
	timeout 28800 perl dev/tools/cpan_random_tester.pl \
		--modules "$$modules" --jobs 1 --strict-exit \
		--process-snapshots --progress-interval 10 \
		--timeout 2400 --activity-grace 600 --max-runtime 5400 \
		--perl-oracle never >> "$$log" 2>&1; \
	status=$$?; cat "$$log"; exit $$status

# Image::ExifTool test suite (Image-ExifTool-13.44/t/ directory)
test-exiftool:
	@echo "Running Image::ExifTool tests..."
	@if [ -d Image-ExifTool-13.44/t ]; then \
		perl dev/modules/run_exiftool_tests.pl --output test_exiftool_results.json; \
	else \
		echo "Error: Image-ExifTool-13.44/ directory not found."; \
		exit 1; \
	fi

# Perl 5 core test suite (perl5_t/t/ directory)
# Run 'perl dev/import-perl5/sync.pl' first to populate perl5_t/
test-perl5:
	@echo "Running Perl 5 core test suite..."
	@if [ -d perl5_t/t ]; then \
		perl dev/tools/perl_test_runner.pl --jobs 8 --timeout 60 --output test_results.json perl5_t/t; \
	else \
		echo "Error: perl5_t/t/ directory not found. Run 'perl dev/import-perl5/sync.pl' first."; \
		exit 1; \
	fi

# Perl 5 core acceptance gate. Runs perl5_t/t with the acceptance runner
# options and compares per-file pass counts with the committed baseline. The
# comparison fails on a lost passing test, a missing file, or a timeout, crash,
# or truncated run that the baseline does not already record. Run output stays
# under build/reports/ so the gate needs no path outside the checkout.
PERL5_ACCEPTANCE_BASELINE := dev/import-perl5/perl5-acceptance-baseline.txt
PERL5_ACCEPTANCE_DIR := build/reports/perl5-acceptance
PERL5_ACCEPTANCE_RUNNER_OPTIONS := --jobs 5 --timeout 600

# Run the suite and keep the log. Separate from the comparison so that a first
# baseline can be recorded from a run that has nothing to compare against.
perl5-acceptance-run:
	@if [ ! -d perl5_t/t ]; then \
		echo "Error: perl5_t/t/ directory not found. Run 'perl dev/import-perl5/sync.pl' first."; \
		exit 1; \
	fi
	@mkdir -p $(PERL5_ACCEPTANCE_DIR)
	@rm -f $(PERL5_ACCEPTANCE_DIR)/run.log $(PERL5_ACCEPTANCE_DIR)/results.json \
		$(PERL5_ACCEPTANCE_DIR)/comparison.json $(PERL5_ACCEPTANCE_DIR)/source-commit
	@commit=$$(git rev-parse HEAD); \
	if [ -n "$$(git status --porcelain)" ]; then commit="$$commit-dirty"; fi; \
	echo "$$commit" > $(PERL5_ACCEPTANCE_DIR)/source-commit
	@echo "perl5 acceptance run log: $(PERL5_ACCEPTANCE_DIR)/run.log"
	@timeout 14400 $(PERL) dev/tools/perl_test_runner.pl $(PERL5_ACCEPTANCE_RUNNER_OPTIONS) \
		--output $(PERL5_ACCEPTANCE_DIR)/results.json perl5_t/t \
		> $(PERL5_ACCEPTANCE_DIR)/run.log 2>&1; \
	echo "Runner exit status: $$?"

# The baseline is checked before the multi-hour run so a missing file fails fast.
perl5-acceptance-check-baseline:
	@if [ ! -f $(PERL5_ACCEPTANCE_BASELINE) ]; then \
		echo "Error: $(PERL5_ACCEPTANCE_BASELINE) not found. Record one with 'make perl5-acceptance-run perl5-baseline-update'."; \
		exit 1; \
	fi

test-perl5-acceptance: perl5-acceptance-check-baseline perl5-acceptance-run
	@recorded=$$(sed -n 's/^# perl5-commit: //p' $(PERL5_ACCEPTANCE_BASELINE)); \
	current=$$(git -C perl5 rev-parse HEAD 2>/dev/null); \
	if [ -n "$$recorded" ] && [ "$$recorded" != "$$current" ]; then \
		echo "Warning: baseline was recorded for perl5 $$recorded; the local perl5 checkout is at $${current:-unknown}."; \
	fi
	$(PERL) dev/tools/compare_test_results.pl --fail-on-regression --fail-on-new-invalid \
		--output $(PERL5_ACCEPTANCE_DIR)/comparison.json \
		$(PERL5_ACCEPTANCE_BASELINE) $(PERL5_ACCEPTANCE_DIR)/run.log

# Record the last acceptance run as the baseline. This never starts a run: the
# baseline is replaced only from a finished run of a clean, identified commit.
perl5-baseline-update:
	@if [ ! -f $(PERL5_ACCEPTANCE_DIR)/run.log ]; then \
		echo "Error: no acceptance run found. Run 'make perl5-acceptance-run' first."; \
		exit 1; \
	fi
	@commit=$$(cat $(PERL5_ACCEPTANCE_DIR)/source-commit); \
	case "$$commit" in \
		*-dirty) echo "Error: the acceptance run used an uncommitted tree ($$commit)."; exit 1;; \
	esac; \
	$(PERL) dev/tools/perl5_acceptance_baseline.pl \
		--output $(PERL5_ACCEPTANCE_BASELINE) \
		--perl5-commit "$$(git -C perl5 rev-parse HEAD 2>/dev/null || echo unknown)" \
		--source-commit "$$commit" \
		--runner-options "$(PERL5_ACCEPTANCE_RUNNER_OPTIONS)" \
		$(PERL5_ACCEPTANCE_DIR)/run.log

# Perl 5 module tests (auto-discovers all subdirectories in perl5_t/ except t/)
# Run 'perl dev/import-perl5/sync.pl' first to populate perl5_t/
test-modules:
	@echo "Running Perl 5 module tests..."
	@if [ -d perl5_t ]; then \
		MODULE_DIRS=$$(find perl5_t -maxdepth 1 -type d ! -name perl5_t ! -name t -name '[A-Z]*' 2>/dev/null | sort); \
		if [ -n "$$MODULE_DIRS" ]; then \
			echo "Found module test directories: $$MODULE_DIRS"; \
			perl dev/tools/perl_test_runner.pl --strict-exit --jobs 8 --timeout 60 --output test_modules_results.json $$MODULE_DIRS; \
		else \
			echo "Warning: No module test directories found in perl5_t/. Run 'perl dev/import-perl5/sync.pl' first."; \
		fi \
	else \
		echo "Error: perl5_t/ directory not found. Run 'perl dev/import-perl5/sync.pl' first."; \
		exit 1; \
	fi

# Comprehensive tests - runs both Perl 5 core tests and module tests
test-all: test-perl5 test-modules

# Alternative: Run tests using JUnit/Gradle (for CI/CD integration)
# Uses parallel execution by default (4 JVMs)
test-gradle: test-gradle-parallel

# Fast unit tests via Gradle/JUnit
test-gradle-unit: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) testUnit --rerun-tasks
else
	./gradlew $(GRADLE_LAUNCH_ARGS) testUnit --rerun-tasks
endif

# All tests via Gradle/JUnit
test-gradle-all: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) testAll --rerun-tasks
else
	./gradlew $(GRADLE_LAUNCH_ARGS) testAll --rerun-tasks
endif

# Parallel unit tests via Gradle/JUnit (5 JVMs; last shard isolates heavy tests)
test-gradle-parallel: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) testUnitParallel --parallel --rerun-tasks
else
	./gradlew $(GRADLE_LAUNCH_ARGS) testUnitParallel --parallel --rerun-tasks
endif

# Parallel unit tests via Maven (5 JVMs; last shard isolates heavy tests)
test-maven-parallel:
ifeq ($(OS),Windows_NT)
	start /B mvn test -Pshard1 & start /B mvn test -Pshard2 & start /B mvn test -Pshard3 & start /B mvn test -Pshard4 & start /B mvn test -Pshard5
else
	mvn test -Pshard1 & mvn test -Pshard2 & mvn test -Pshard3 & mvn test -Pshard4 & mvn test -Pshard5 & wait
endif

clean: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) clean
else
	./gradlew $(GRADLE_LAUNCH_ARGS) clean
endif

deb: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) buildDeb
else
	./gradlew $(GRADLE_LAUNCH_ARGS) buildDeb
endif

# SBOM (Software Bill of Materials) generation
# See dev/design/sbom.md for details

# Generate combined SBOM (Java dependencies + Perl modules merged)
sbom: sbom-java sbom-perl
	@echo "Merging SBOMs..."
	perl dev/tools/merge-sbom.pl build/reports/bom.json build/reports/perl-bom.json > build/reports/sbom.json
	@echo "Combined SBOM generated: build/reports/sbom.json"

# Generate Java SBOM using CycloneDX Gradle plugin
sbom-java: check-java-gradle
ifeq ($(OS),Windows_NT)
	gradlew.bat $(GRADLE_LAUNCH_ARGS) cyclonedxBom
else
	./gradlew $(GRADLE_LAUNCH_ARGS) cyclonedxBom
endif

# Generate Perl modules SBOM
sbom-perl:
	@mkdir -p build/reports
	perl dev/tools/generate-perl-sbom.pl > build/reports/perl-bom.json
	@echo "Perl SBOM generated: build/reports/perl-bom.json"

# Clean generated SBOMs
sbom-clean:
	rm -f build/reports/bom.json build/reports/bom.xml build/reports/perl-bom.json build/reports/sbom.json

# Documentation link checker
# Requires: brew install lychee (or cargo install lychee)
check-links:
	@command -v lychee >/dev/null 2>&1 || { echo "Error: lychee not found. Install with: brew install lychee"; exit 1; }
	@echo "Checking documentation links..."
	lychee --offline *.md docs/ dev/ .agents/ .github/
	$(PERL) dev/tools/gen_design_index.pl --check
