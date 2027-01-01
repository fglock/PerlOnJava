package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.ForkOpenState;

import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.core.Configuration;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.mro.InheritanceResolver;
import org.perlonjava.runtime.perlmodule.*;
import org.perlonjava.runtime.regex.RuntimeRegex;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.perlonjava.runtime.runtimetypes.RuntimeIO.initStdHandles;

/**
 * The GlobalContext class simulates Perl namespaces.
 * It manages global variables, arrays, hashes, and other global entities.
 */
public class GlobalContext {

    // Special variables internal names
    public static final String GLOBAL_PHASE = encodeSpecialVar("GLOBAL_PHASE"); // $^GLOBAL_PHASE
    public static final String OPEN = encodeSpecialVar("OPEN"); // $^OPEN
    public static final String WARNING_SCOPE = encodeSpecialVar("WARNING_SCOPE"); // ${^WARNING_SCOPE}
    public static final String DEBUGGER_FLAGS = encodeSpecialVar("P"); // $^P

    /** Keep command-line taint mode isolated between concurrently executing scripts. */
    public static void setThreadTaintMode(boolean enabled) {
        PerlRuntime.current().executionState().taintMode = enabled;
    }

    public static boolean isTaintModeActive() {
        return PerlRuntime.current().executionState().taintMode;
    }

    /** Enable or disable nonfatal taint warnings for command-line {@code -t}. */
    public static void setThreadTaintWarningMode(boolean enabled) {
        PerlRuntime.current().executionState().taintWarnings = enabled;
    }

    public static boolean isTaintWarningModeActive() {
        return PerlRuntime.current().executionState().taintWarnings;
    }

    /** Record the taint state left by join(), used by Perl's legacy taint probe. */
    public static void setThreadJoinTaint(boolean tainted) {
        PerlRuntime.current().executionState().joinTaint = tainted;
    }

    /** Return and clear the taint state left by the immediately preceding join(). */
    public static boolean consumeThreadJoinTaint() {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        boolean tainted = state.joinTaint;
        state.joinTaint = false;
        return tainted;
    }

    // Virtual directory names for JAR-embedded Perl resources
    // E.g., @INC contains "jar-resource:/PERL5LIB", %INC contains
    // "jar-resource:/PERL5LIB/DBI.pm". Jar also accepts the legacy jar: spelling.
    public static final String JAR_PERLLIB = "jar-resource:/PERL5LIB"; // maps to /lib/ in JAR
    public static final String JAR_PERLBIN = "jar:PERL5BIN";   // maps to /bin/ in JAR

    /**
     * Initializes global variables, arrays, hashes, internal modules, file handles, and other entities.
     *
     * @param compilerOptions The compiler options used for initialization.
     */
    public static void initializeGlobals(CompilerOptions compilerOptions) {

        // Clear package versions from previous runs
        ScopedSymbolTable.clearPackageVersions();
        WarningFlags.setCommandLineWarningOverride(compilerOptions.warningOverride);

        // Initialize regex state and special variables
        RuntimeRegex.initialize();

        // Initialize scalar variables
        // Only create the control-letter globals that Perl actually defines.
        // Eagerly populating every $^A..$^Z makes nonexistent typeglobs visible
        // through %main:: (notably to B::Keywords and other stash inspectors).
        for (char c : new char[] {'A', 'C', 'D', 'E', 'F', 'H', 'I', 'L', 'M',
                                  'N', 'O', 'P', 'R', 'S', 'T', 'V', 'W', 'X'}) {
            String varName = "main::" + Character.toString(c - 'A' + 1);
            GlobalVariable.getGlobalVariable(varName);
        }
        GlobalVariable.scalarSlots().put(encodeSpecialVar("N"),
                new ScalarSpecialVariable(ScalarSpecialVariable.Id.LAST_CLOSED_PAREN_MATCH));
        // $^S - current state of the interpreter (undef=compiling, 0=not in eval, 1=in eval)
        GlobalVariable.scalarSlots().put("main::" + Character.toString('S' - 'A' + 1),
                new ScalarSpecialVariable(ScalarSpecialVariable.Id.EVAL_STATE));
        GlobalVariable.scalarSlots().put(
                "main::" + Character.toString('O' - 'A' + 1),
                new OperatingSystemVariable(SystemUtils.getPerlOsName()));    // initialize $^O
        GlobalVariable.getGlobalVariable("main::" + Character.toString('V' - 'A' + 1)).set(Configuration.getPerlVersionVString());    // initialize $^V
        GlobalVariable.getGlobalVariable("main::" + Character.toString('T' - 'A' + 1)).set((int) (System.currentTimeMillis() / 1000));    // initialize $^T to epoch time
        // Initialize $^W based on -w flag
        if (compilerOptions.warnFlag) {
            GlobalVariable.getGlobalVariable("main::" + Character.toString('W' - 'A' + 1)).set(1);    // initialize $^W = 1 for -w flag
        }

        // Initialize $^X - the name used to execute the current copy of Perl
        // PERLONJAVA_EXECUTABLE is set by the `jperl` or `jperl.bat` launcher
        String perlExecutable = System.getenv("PERLONJAVA_SHEBANG_EXECUTABLE");
        if (perlExecutable == null || perlExecutable.isEmpty()) {
            perlExecutable = System.getenv("PERLONJAVA_EXECUTABLE");
        }
        RuntimeScalar executableVariable =
                GlobalVariable.getGlobalVariable("main::" + Character.toString('X' - 'A' + 1));
        if (perlExecutable != null && !perlExecutable.isEmpty()) {
            executableVariable.set(perlExecutable);
        } else {
            // Fallback to "jperl" if environment variable is not set
            executableVariable.set("jperl");
        }
        // Perl's $^X comes from an OS executable path and is ordinarily an
        // unflagged byte string. Mark ASCII paths accordingly so interpolating
        // $^X into a shell command does not upgrade neighboring octets to
        // Unicode before the command reaches ProcessBuilder. Keep non-ASCII
        // Java paths as Unicode because ProcessBuilder must encode them.
        if (executableVariable.toString().chars().allMatch(ch -> ch <= 0x7f)) {
            executableVariable.type = RuntimeScalarType.BYTE_STRING;
        }
        if (compilerOptions.taintMode || compilerOptions.taintWarnings) {
            executableVariable.tainted = true;
        }

        GlobalVariable.getGlobalVariable("main::]").set(Configuration.getPerlVersionOld());    // initialize $] to Perl version
        GlobalVariable.getGlobalVariable("main::@").set("");    // initialize $@ to ""
        GlobalVariable.getGlobalVariable("main::_");    // initialize $_ to "undef"
        GlobalVariable.getGlobalVariable("main::\"").set(" ");    // initialize $" to " "
        GlobalVariable.getGlobalVariable("main::a");    // initialize $a to "undef"
        GlobalVariable.getGlobalVariable("main::b");    // initialize $b to "undef"
        ErrnoVariable errnoVariable = new ErrnoVariable();
        GlobalVariable.scalarSlots().put("main::!", errnoVariable);    // initialize $! with dualvar support
        // Model $^E as $! until platform-specific extended errors are needed.
        GlobalVariable.scalarSlots().put(encodeSpecialVar("E"), errnoVariable);
        // Initialize $, (output field separator) with special variable class
        if (!GlobalVariable.scalarSlots().containsKey("main::,")) {
            var ofs = new OutputFieldSeparator();
            ofs.set("");
            GlobalVariable.scalarSlots().put("main::,", ofs);
        }
        GlobalVariable.scalarSlots().put("main::|", new OutputAutoFlushVariable());
        GlobalVariable.scalarSlots().put("main::~", new CurrentFormatVariable(false));
        GlobalVariable.scalarSlots().put("main::^", new CurrentFormatVariable(true));
        GlobalVariable.scalarSlots().put("main::=", new OutputFormatVariable(OutputFormatVariable.Id.PAGE_LENGTH));
        GlobalVariable.scalarSlots().put("main::-", new OutputFormatVariable(OutputFormatVariable.Id.LINES_LEFT));
        // Only set $\ if it hasn't been set yet - prevents overwriting during re-entrant calls
        if (!GlobalVariable.scalarSlots().containsKey("main::\\")) {
            var ors = new OutputRecordSeparator();
            ors.set(compilerOptions.outputRecordSeparator);    // initialize $\
            GlobalVariable.scalarSlots().put("main::\\", ors);
        }
        GlobalVariable.getGlobalVariable("main::$").set(ForkOpenState.initialProcessId());
        // Perl starts with a successful child status. Leaving this as undef
        // makes numeric loop conditions see a nonzero value and changes
        // control flow before the first child process is run.
        GlobalVariable.getGlobalVariable("main::?").set(0);
        // Only set $0 if it hasn't been set yet - prevents overwriting during re-entrant calls
        // (e.g., when require() is called during module initialization)
        if (!GlobalVariable.scalarSlots().containsKey("main::0")) {
            GlobalVariable.scalarSlots().put("main::0",
                    new ProgramNameVariable().initialize(compilerOptions.fileName));
        }
        if (compilerOptions.taintMode || compilerOptions.taintWarnings) {
            GlobalVariable.getGlobalVariable("main::0").tainted = true;
        }
        GlobalVariable.getGlobalVariable(GLOBAL_PHASE).set("RUN"); // ${^GLOBAL_PHASE}
        // ${^TAINT} distinguishes fatal -T from warning-only -t mode.
        // Only initialize if not already set (to avoid overwriting during re-initialization)
        String taintVarName = encodeSpecialVar("TAINT");
        RuntimeScalar taintStatus = compilerOptions.taintMode
                ? RuntimeScalarCache.scalarOne
                : compilerOptions.taintWarnings ? new RuntimeScalar(-1) : RuntimeScalarCache.scalarZero;
        if (!GlobalVariable.scalarSlots().containsKey(taintVarName)
                || ((compilerOptions.taintMode || compilerOptions.taintWarnings)
                && GlobalVariable.scalarSlots().get(taintVarName) == RuntimeScalarCache.scalarZero)) {
            GlobalVariable.scalarSlots().put(taintVarName, taintStatus);
        }
        GlobalVariable.scalarSlots().put("main::>", new ScalarSpecialVariable(ScalarSpecialVariable.Id.EFFECTIVE_UID));  // $> - effective UID (lazy)
        GlobalVariable.scalarSlots().put("main::<", new ScalarSpecialVariable(ScalarSpecialVariable.Id.REAL_UID));  // $< - real UID (lazy)
        GlobalVariable.getGlobalVariable("main::;").set("\034");  // initialize $; (SUBSEP) to \034
        GlobalVariable.scalarSlots().put("main::(", new ScalarSpecialVariable(ScalarSpecialVariable.Id.REAL_GID));  // $( - real GID (lazy)
        GlobalVariable.scalarSlots().put("main::)", new ScalarSpecialVariable(ScalarSpecialVariable.Id.EFFECTIVE_GID));  // $) - effective GID (lazy)
        // $^ is installed above as a per-filehandle current top-format variable.
        // $: (format lines per page) has Perl's historical default of
        // space, newline, and hyphen. It is writable like an ordinary
        // scalar, but the default is essential to code that uses it as an
        // obfuscated substitution subject.
        GlobalVariable.getGlobalVariable("main:::").set(" \n-");

        // Only set $/ if it hasn't been set yet - prevents overwriting during re-entrant calls
        if (!GlobalVariable.scalarSlots().containsKey("main::/")) {
            GlobalVariable.scalarSlots().put("main::/", new InputRecordSeparator(compilerOptions.inputRecordSeparator)); // initialize $/
        }

        GlobalVariable.scalarSlots().put("main::`", new ScalarSpecialVariable(ScalarSpecialVariable.Id.PREMATCH));
        GlobalVariable.scalarSlots().put("main::&", new ScalarSpecialVariable(ScalarSpecialVariable.Id.MATCH));
        GlobalVariable.scalarSlots().put("main::'", new ScalarSpecialVariable(ScalarSpecialVariable.Id.POSTMATCH));
        GlobalVariable.scalarSlots().put("main::.", new ScalarSpecialVariable(ScalarSpecialVariable.Id.INPUT_LINE_NUMBER)); // $.
        GlobalVariable.scalarSlots().put("main::+", new ScalarSpecialVariable(ScalarSpecialVariable.Id.LAST_PAREN_MATCH));
        GlobalVariable.scalarSlots().put(encodeSpecialVar("LAST_SUCCESSFUL_PATTERN"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.LAST_SUCCESSFUL_PATTERN));
        GlobalVariable.scalarSlots().put(encodeSpecialVar("LAST_FH"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.LAST_FH)); // $^LAST_FH
        GlobalVariable.scalarSlots().put(encodeSpecialVar("H"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.HINTS)); // $^H - compile-time hints
        GlobalVariable.scalarSlots().put(encodeSpecialVar("ENCODING"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.REMOVED_ENCODING));
        // $^R is writable, not read-only - initialize as regular variable instead of ScalarSpecialVariable
        // GlobalVariable.scalarSlots().put(encodeSpecialVar("R"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.LAST_REGEXP_CODE_RESULT)); // $^R
        GlobalVariable.getGlobalVariable(encodeSpecialVar("R"));    // initialize $^R to "undef" - writable variable
        GlobalVariable.getGlobalVariable(encodeSpecialVar("A")).set("");    // initialize $^A to "" - format accumulator variable
        GlobalVariable.getGlobalVariable(encodeSpecialVar("P")).set(0);    // initialize $^P to 0 - debugger flags
        GlobalVariable.getGlobalVariable(encodeSpecialVar("MAX_NESTED_EVAL_BEGIN_BLOCKS")).set(1000);
        GlobalVariable.getGlobalVariable(OPEN);    // initialize ${^OPEN} to undef, but make its typeglob visible
        GlobalVariable.getGlobalVariable(encodeSpecialVar("WARNING_SCOPE")).set(0);    // initialize ${^WARNING_SCOPE} to 0 - runtime warning scope ID
        // Initialize $^I (in-place editing extension) from -i switch
        if (compilerOptions.inPlaceEdit) {
            GlobalVariable.getGlobalVariable(encodeSpecialVar("I")).set(
                compilerOptions.inPlaceExtension != null ? compilerOptions.inPlaceExtension : "");
        }
        GlobalVariable.scalarSlots().put(encodeSpecialVar("LAST_SUCCESSFUL_PATTERN"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.LAST_SUCCESSFUL_PATTERN));
        GlobalVariable.scalarSlots().put(encodeSpecialVar("LAST_FH"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.LAST_FH)); // $^LAST_FH
        GlobalVariable.getGlobalVariable(encodeSpecialVar("UNICODE")).set(0);    // initialize $^UNICODE to 0 - `-C` unicode flags

        GlobalVariable.scalarSlots().put(encodeSpecialVar("PREMATCH"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.P_PREMATCH));
        GlobalVariable.scalarSlots().put(encodeSpecialVar("MATCH"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.P_MATCH));
        GlobalVariable.scalarSlots().put(encodeSpecialVar("POSTMATCH"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.P_POSTMATCH));

        GlobalVariable.getGlobalVariable(encodeSpecialVar("SAFE_LOCALES"));  // TODO

        // Initialize additional magic scalar variables that tests expect to exist at startup
        GlobalVariable.getGlobalVariable(encodeSpecialVar("UTF8LOCALE"));  // ${^UTF8LOCALE}
        GlobalVariable.scalarSlots().put(encodeSpecialVar("WARNING_BITS"), new ScalarSpecialVariable(ScalarSpecialVariable.Id.WARNING_BITS));  // ${^WARNING_BITS}
        GlobalVariable.getGlobalVariable(encodeSpecialVar("UTF8CACHE")).set(0);  // ${^UTF8CACHE}
        GlobalVariable.getGlobalVariable("main::[").set(0);  // $[ (array base, deprecated)
        // $~ is installed above as a per-filehandle current format variable.
        GlobalVariable.scalarSlots().put("main::%", new OutputFormatVariable(OutputFormatVariable.Id.PAGE_NUMBER));
        
        // Initialize capture variables $1-$9 (these are read-only and return undef until a match)
        for (int i = 1; i <= 9; i++) {
            GlobalVariable.getGlobalVariable("main::" + i);
        }

        // Initialize arrays
        RuntimeArray matchEnd = GlobalVariable.getGlobalArray("main::+");
        matchEnd.type = RuntimeArray.READONLY_ARRAY;
        matchEnd.elements = new ArraySpecialVariable(ArraySpecialVariable.Id.LAST_MATCH_END);  // regex @+
        RuntimeArray matchStart = GlobalVariable.getGlobalArray("main::-");
        matchStart.type = RuntimeArray.READONLY_ARRAY;
        matchStart.elements = new ArraySpecialVariable(ArraySpecialVariable.Id.LAST_MATCH_START);  // regex @-
        RuntimeArray capture = GlobalVariable.getGlobalArray(encodeSpecialVar("CAPTURE"));
        capture.type = RuntimeArray.READONLY_ARRAY;
        capture.elements = new ArraySpecialVariable(ArraySpecialVariable.Id.CAPTURE);  // regex @{^CAPTURE}
        GlobalVariable.getGlobalArray("main::'");  // @'
        // @_ is implemented as a call-frame lexical, but its main-package glob
        // still has an ARRAY slot for symbol-table introspection.
        GlobalVariable.getGlobalArray("main::_");
        // CompilerOptions can be constructed by an unbound embedding caller.
        // Once the provider binds the owning runtime, install its detached
        // argument array as this runtime's @ARGV slot.
        GlobalVariable.globalArrays.put("main::ARGV", compilerOptions.argumentList);

        // Initialize default formats
        // Create a default STDOUT format to prevent "Undefined format" errors
        // This allows comp/form_scope.t and other format tests to run
        RuntimeFormat stdoutFormat = GlobalVariable.getGlobalFormatRef("STDOUT");
        stdoutFormat.setTemplate("");  // Empty template - can be overridden by user code

        // Initialize hashes
        // %SIG uses a special hash that auto-qualifies handler names for known signals
        GlobalVariable.globalHashes.put("main::SIG", new RuntimeSigHash());
        GlobalVariable.getGlobalHash(encodeSpecialVar("H")).isHintHash = true;
        GlobalVariable.getGlobalHash(encodeSpecialVar("HOOK")).isRequireHookHash = true;
        // These magic hashes are valid under strict vars but their stash slots
        // are created lazily on first access.
        GlobalVariable.declareGlobalHash("main::!");
        GlobalVariable.declareGlobalHash("main::+");
        GlobalVariable.declareGlobalHash("main::-");
        // Initialize %ENV
        RuntimeHash environmentHash = GlobalVariable.getGlobalHash("main::ENV");
        environmentHash.isEnvironmentHash = true;
        Map<String, RuntimeScalar> env = environmentHash.elements;
        boolean stripCfUserTextEncoding =
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("mac")
                        && Boolean.getBoolean("perlonjava.stripCfUserTextEncoding");
        System.getenv().forEach((k, v) -> {
            if (stripCfUserTextEncoding && "__CF_USER_TEXT_ENCODING".equals(k)) {
                return;
            }
            RuntimeScalar envValue = new RuntimeScalar(v);
            envValue.tainted = compilerOptions.taintMode || compilerOptions.taintWarnings;
            env.put(k, envValue);
        });

        // Command-line arguments are external input just like %ENV and file data.
        if (compilerOptions.taintMode || compilerOptions.taintWarnings) {
            for (RuntimeScalar argument : compilerOptions.argumentList.elements) {
                argument.tainted = true;
            }
        }

        /* Initialize @INC.
           @INC Search order mirrors Perl 5's site_perl > core pattern:
            - "-I" argument              (highest priority, user override)
            - PERL5LIB env               (user environment override)
            - $PERLONJAVA_HOME/lib       (user-installed CPAN modules, like site_perl)
            - JAR_PERLLIB                (bundled modules, like core lib — lowest priority)
           This allows CPAN-installed modules to override bundled ones.
           See also: https://stackoverflow.com/questions/2526804/how-is-perls-inc-constructed
         */
        List<RuntimeScalar> inc = GlobalVariable.getGlobalArray("main::INC").elements;

        inc.addAll(compilerOptions.inc.elements);   // add from `-I`
        // Perl ignores PERL5LIB in taint mode. Explicit -I paths remain
        // available, but inheriting environment library paths would let a
        // -T child process load modules from caller-controlled locations.
        if (!compilerOptions.taintMode) {
            String[] directories = env.getOrDefault("PERL5LIB", new RuntimeScalar(""))
                    .toString().split(Pattern.quote(File.pathSeparator));
            for (String directory : directories) {
                if (!directory.isEmpty()) {
                    inc.add(new RuntimeScalar(directory)); // add from env PERL5LIB
                }
            }
        }
        // Keep the user installation path in @INC even before it exists. A
        // clean jcpan run creates $PERLONJAVA_HOME/lib in a child make process;
        // the long-lived parent must be able to discover those newly-installed
        // prerequisites without restarting.
        addUserLibraryPath(inc, resolvePerlOnJavaHome(System.getenv(), System.getProperty("user.home")));
        inc.add(new RuntimeScalar(JAR_PERLLIB));    // internal src/main/perl/lib (lowest priority)
        inc.add(new RuntimeScalar(JAR_PERLLIB + "/Pod"));

        // Honor PERL_USE_UNSAFE_INC=1 (required by CPAN.pm / Module::Install-based
        // Makefile.PL scripts that expect `.` in @INC). Perl 5.26 removed `.` from
        // @INC by default, but CPAN tooling sets PERL_USE_UNSAFE_INC=1 to restore it.
        String unsafeInc = env.getOrDefault("PERL_USE_UNSAFE_INC", new RuntimeScalar("")).toString();
        if (!unsafeInc.isEmpty() && !unsafeInc.equals("0")) {
            inc.add(new RuntimeScalar("."));
        }

        // Initialize %INC
        GlobalVariable.getGlobalHash("main::INC");

        // Initialize STDOUT, STDERR, STDIN
        initStdHandles();
        // Note: We don't pre-alias ARGV to STDIN here because it prevents proper
        // typeglob aliasing like *ARGV = *DATA in BEGIN blocks.
        // The diamond operator <> in DiamondIO.java handles the STDIN fallback
        // when @ARGV is empty.

        // Initialize built-in Perl classes
        DiamondIO.initialize(compilerOptions);
        Universal.initialize();
        Mro.initialize();  // mro functions available without 'use mro'
        Vars.initialize();
        Subs.initialize();
        // Register XSLoader first: several modules below (and pragmas loaded during
        // their .pm compilation such as 'use strict' inside Exporter.pm) call
        // XSLoader::load at BEGIN time. Defining it up-front avoids an "Undefined
        // subroutine &XSLoader::load" failure in the interpreter backend, where
        // require() actually executes the required file's top-level (including
        // the XSLoader::load call in strict.pm) before XSLoader.initialize() would
        // otherwise have run.
        // Note: XSLoader MUST be initialized before DynaLoader.initialize() because
        // DynaLoader's initializeExporter() triggers require(Exporter.pm), which
        // does `use strict;`, which (re)compiles strict.pm, which calls XSLoader::load.
        XSLoader.initialize();
        Autovivification.initialize();
        DynaLoader.initialize();
        Builtin.initialize();
        FunctionParameters.initialize();
        SyntaxKeywordTry.initialize();
        Base.initialize();
        Symbol.initialize();
        ScalarUtil.initialize();
        OverloadModule.initialize();  // overload::StrVal, overload::AddrRef (bypass overloaded "")
        Strict.initialize();
        IntegerPragma.initialize();
        BytesPragma.initialize();
        OverloadingPragma.initialize();
        Utf8.initialize();
        Feature.initialize();
        Warnings.initialize();
        Internals.initialize();
        Parent.initialize();
        Lib.initialize();
        Re.initialize();
        TieHashNamedCapture.initialize();
        // Cwd.initialize();  // Use Perl Cwd.pm instead (has pure Perl fallbacks)
        FileSpec.initialize();
        // Deferred to XSLoader::load() for faster startup - only loaded when actually used:
        // UnicodeNormalize.initialize();  // Has XSLoader in Perl file
        // TimeHiRes.initialize();  // Has XSLoader in Perl file
        // Encode.initialize();  // Has XSLoader in Perl file - deferred for Encode::Alias support
        UnicodeUCD.initialize();  // No XSLoader in Perl file - needed at startup
        UnicodeBiDiRule.initialize();  // Java replacement for Unicode::BiDiRule XS
        Charnames.initialize();   // Java-side charnames::viacode via ICU4J
        TermReadLine.initialize();  // No Perl file - needed at startup
        TermReadKey.initialize();  // No Perl file - needed at startup
        FileTemp.initialize();  // Perl uses eval require - keep for cleanup hooks
        // JavaSystem.initialize();  // Only for java:: integration
        PerlIO.initialize();
        IOHandle.initialize();  // IO::Handle methods (_sync, _error, etc.)
        GlobalVariable.ensurePackageStash("IO::File");
        GlobalVariable.ensurePackageStash("IO::Seekable");
        Version.initialize();   // Initialize version module for version objects
        GlobalVariable.getGlobalVariable(
                "main::" + Character.toString('V' - 'A' + 1))
                .set(Version.packageDeclarationVersion(
                        "v" + Configuration.getPerlVersionNoV()));
        Attributes.initialize();  // attributes:: XS-equivalent functions (used by attributes.pm)
        Threads.initialize();  // unadvertised ithread API; Config flags remain disabled
        ThreadsShared.initialize();  // shared storage core; locking primitives are Phase 21
        // DBI JDBC backend: with the switch to upstream DBI.pm + DBI::PurePerl,
        // our Java-backed methods register under DBD::JDBC::{dr,db,st} so they
        // can be inherited by JDBC-driven DBDs (DBD::SQLite, DBD::Mem, ...).
        // This runs at startup so the methods exist before any `use DBI`.
        DBI.initialize();
        // Portable SQLite-backed implementation used by dbmopen/dbmclose.
        DBM.initialize();
        // Filter::Util::Call will be loaded via XSLoader when needed

        // Reset method cache after initializing UNIVERSAL
        InheritanceResolver.invalidateCache();
    }

    static java.nio.file.Path resolvePerlOnJavaHome(Map<String, String> env, String userHome) {
        String override = env.get("PERLONJAVA_HOME");
        if (override != null && !override.isBlank()) {
            return java.nio.file.Path.of(override);
        }
        if (userHome == null || userHome.isEmpty()) {
            return java.nio.file.Path.of(".perlonjava");
        }
        return java.nio.file.Path.of(userHome, ".perlonjava");
    }

    static void addUserLibraryPath(List<RuntimeScalar> inc, java.nio.file.Path perlonjavaHome) {
        if (perlonjavaHome == null) {
            return;
        }
        String userLib = perlonjavaHome.resolve("lib").toString();
        inc.add(new RuntimeScalar(userLib));
    }

    public static String encodeSpecialVar(String name) {
        // Perl's $^X is represented as "main::" + (char)('X' - 'A' + 1) + "..."
        return "main::" + (char) (name.charAt(0) - 'A' + 1) + name.substring(1);
    }
}
