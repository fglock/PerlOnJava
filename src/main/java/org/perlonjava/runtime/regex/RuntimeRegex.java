package org.perlonjava.runtime.regex;

import org.joni.CharacterPropertyResolver;
import org.joni.ParseDebugEvent;
import org.joni.ParseDebugTrace;
import org.joni.exception.SyntaxException;
import org.perlonjava.backend.bytecode.InterpreterState;
import org.perlonjava.runtime.WarningBitsRegistry;
import org.perlonjava.runtime.NamedCharacterExpansion;
import org.perlonjava.runtime.NamedCharacterExpansionMap;
import org.perlonjava.runtime.operators.PerlUtfString;
import org.perlonjava.runtime.operators.Time;
import org.perlonjava.runtime.operators.StringOperators;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.perlmodule.Utf8;
import org.perlonjava.runtime.perlmodule.Warnings;
import org.perlonjava.runtime.runtimetypes.RuntimeCode;
import org.perlonjava.runtime.runtimetypes.*;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.perlonjava.runtime.regex.RegexFlags.fromModifiers;
import static org.perlonjava.runtime.regex.RegexFlags.validateModifiers;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.getScalarInt;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarFalse;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/**
 * RuntimeRegex class to implement Perl's qr// operator for regular expression handling,
 * including support for regex modifiers like /i, /g, and /e.
 * This class provides methods to compile, cache, and apply regular expressions
 * with Perl-like syntax and behavior.
 */
public class RuntimeRegex extends RuntimeBase implements RuntimeScalarReference {

    /** Signals that parser-owned executable source must be materialized before Joni compilation. */
    private static final class DeferredLiteralExecutableSource extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    /** Returns optimization facts selected by the primary compiled Joni pattern. */
    public org.joni.Regex.OptimizationInfo getOptimizationInfo() {
        return recursivePattern == null ? null : recursivePattern.engineRegex().getOptimizationInfo();
    }

    /**
     * Keep a literal target's SV stable across repeated execution of one regex call site.
     * Perl stores pos() on the literal SV in the compiled optree; rematerializing it on
     * every loop iteration would restart /g at zero forever.
     */
    public static RuntimeScalar stabilizeLiteralTarget(RuntimeScalar literal, int callsiteId) {
        RuntimeRegexState state = PerlRuntime.current().regexState;
        RuntimeScalar stable = state.literalRegexTargets.get(callsiteId);
        if (stable == null) {
            stable = new RuntimeScalar(literal.toString());
            stable.type = literal.type;
            stable.tainted = literal.isTainted();
            state.literalRegexTargets.put(callsiteId, stable);
        }
        return stable;
    }

    /** Private AST/runtime modifier markers; removed before Perl modifier parsing. */
    public static final char INTERNAL_DEBUG_COMPILE_MARKER = '\u0001';
    public static final char INTERNAL_DEBUG_EXECUTE_MARKER = '\u0002';
    public static final char INTERNAL_RE_STRICT_MARKER = '\u0003';
    public static final char INTERNAL_DEBUG_COLOR_MARKER = '\u0004';
    public static final char INTERNAL_DEBUG_PARSE_MARKER = '\u0005';
    public static final char INTERNAL_ENHANCED_XX_MARKER = '\u0006';
    public static final int LEXICAL_DEBUG_COMPILE = 1;
    public static final int LEXICAL_DEBUG_EXECUTE = 2;
    public static final int LEXICAL_DEBUG_COLOR = 4;
    public static final int LEXICAL_DEBUG_PARSE = 8;

    // Debug flag for regex compilation (set at class load time)
    private static final boolean DEBUG_REGEX = System.getenv("DEBUG_REGEX") != null;
    private static final ThreadLocal<Integer> DEFER_FAILED_COMPILE_DEBUG_FREE =
            ThreadLocal.withInitial(() -> 0);
    /** Validation context for the initial regex compilation performed by s///. */
    private static final ThreadLocal<Integer> SUBSTITUTION_VALIDATION_DEPTH =
            ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Integer> ACTIVE_DEBUG_MODE =
            ThreadLocal.withInitial(() -> 0);
    /** Dynamic match/qr call site currently constructing a runtime regex. */
    private static final ThreadLocal<Integer> DYNAMIC_COMPILE_CALLSITE =
            ThreadLocal.withInitial(() -> 0);
    /** Callback-bearing and executable-source patterns must compile per evaluation. */
    private static final ThreadLocal<Boolean> FORCE_DYNAMIC_COMPILE =
            ThreadLocal.withInitial(() -> false);
    /** Runtime-source patterns without embedded callbacks have a second compile phase. */
    private static final ThreadLocal<Boolean> FORCE_RUNTIME_SOURCE_COMPILE_TRACE =
            ThreadLocal.withInitial(() -> false);

    static boolean setForceRuntimeSourceCompileTrace(boolean force) {
        boolean previous = FORCE_RUNTIME_SOURCE_COMPILE_TRACE.get();
        FORCE_RUNTIME_SOURCE_COMPILE_TRACE.set(force);
        return previous;
    }

    static void restoreForceRuntimeSourceCompileTrace(boolean previous) {
        if (previous) {
            FORCE_RUNTIME_SOURCE_COMPILE_TRACE.set(true);
        } else {
            FORCE_RUNTIME_SOURCE_COMPILE_TRACE.remove();
        }
    }

    private static final Pattern USER_DEFINED_PROPERTY_PATTERN =
            Pattern.compile("\\\\([pP])\\{((?:[A-Za-z_][A-Za-z0-9_]*::)*(?:Is|In)[A-Za-z_][A-Za-z0-9_]*)}");
    private static final Pattern MALFORMED_USER_DEFINED_PROPERTY_PATTERN =
            Pattern.compile("(?:^|::)(?:Is|In)::");
    // Maximum size for each runtime's regex cache.
    private static final int MAX_REGEX_CACHE_SIZE = RuntimeRegexState.MAX_REGEX_CACHE_SIZE;
    private static RuntimeRegexState state() {
        return PerlRuntime.current().regexState;
    }

    static void updateControlVerbVariables(String mark, String error) {
        RuntimeScalar markValue = mark == null
                ? RuntimeScalarCache.scalarEmptyString : new RuntimeScalar(mark);
        RuntimeScalar errorValue = error == null
                ? RuntimeScalarCache.scalarEmptyString : new RuntimeScalar(error);
        String currentPackage = InterpreterState.currentPackage.get().toString();
        if (currentPackage == null || currentPackage.isEmpty()) currentPackage = "main";
        GlobalVariable.getGlobalVariable(currentPackage + "::REGMARK").set(markValue);
        GlobalVariable.getGlobalVariable(currentPackage + "::REGERROR").set(errorValue);
        // Perl activates these otherwise ordinary package variables through
        // local(). Also update localized scalar identities directly because the
        // interpreter does not keep its runtime current-package facade
        // synchronized with every lexical package statement.
        for (Map.Entry<String, RuntimeScalar> entry
                : DynamicVariableManager.activeLocalizedGlobalScalars().entrySet()) {
            if (entry.getKey().endsWith("::REGMARK")) {
                entry.getValue().set(markValue);
            } else if (entry.getKey().endsWith("::REGERROR")) {
                entry.getValue().set(errorValue);
            }
        }
    }
    JoniRegexPattern recursivePattern;
    JoniRegexPattern recursivePatternUnicode;
    JoniRegexPattern recursivePatternBytes;
    private JoniRegexPattern.NamedCharacterCache namedCharacterCache;
    private NamedCharacterExpansion.SourceMode namedCharacterSourceMode;
    private RuntimeScalar namedCharacterTranslator;
    private int trustedCalloutCount;
    private String compiledRegexCacheKey;
    private String debugModifierKey;
    // Bare Is*/In* callbacks resolve in the package where the regex was
    // constructed, even when qr// is first matched later or in an ithread.
    private String userPropertyPackage = "main";
    // A qr// created before RUN can contain a user property whose subroutine
    // declaration has been pre-registered but whose body is not yet available.
    // Keep that provenance until Joni materializes the deferred property.
    private boolean userPropertyConstructedBeforeRun;
    private static final ThreadLocal<Boolean> SOURCE_REGEX_COMPILED_BEFORE_RUN =
            ThreadLocal.withInitial(() -> false);
    List<RuntimeRegexCallback> executableCallbacks = List.of();
    private boolean executableCallbacksReleased;
    public String patternString;
    private boolean scalarized;
    private String scalarizedValue;
    // Perl source spelling used only for diagnostics and debug lifecycle
    // output. The executable pattern may contain private structural callout
    // slots that must never leak into user-visible traces.
    private String debugPatternString;
    // Source scalar provenance needed when a compiled qr// is reused under
    // lexical use bytes: byte-backed source characters are already octets.
    private boolean sourcePatternByteBacked;
    private boolean patternByteBacked;
    private boolean unicodePromotingPatternSyntax;
    boolean hasPreservesMatch = false;  // True if /p was used (outer or inline (?p))
    // Indicates if \G assertion is used (set from regexFlags during compilation)
    private boolean useGAssertion = false;
    // Flags for regex behavior
    private RegexFlags regexFlags;
    // Replacement string for substitutions
    private RuntimeScalar replacement = null;
    // Lexical `use bytes` was active at this substitution call site.
    private boolean bytesSubstitution = false;
    // Caller's @_ for replacement code evaluation (so $_[0] etc. work in s/// replacement)
    private RuntimeArray callerArgs = null;
    // Tracks if a match has occurred: this is used as a counter for m?PAT?
    private boolean matched = false;
    private boolean hasCodeBlockCaptures = false;  // True if regex has (?{...}) code blocks
    // An empty qr// object keeps its own empty pattern when interpolated;
    // only empty match/substitution string syntax reuses the previous match.
    private boolean quoteConstruction = false;
    private List<String> warningsOnUse = new ArrayList<>();
    private List<String> inlineModifierWarnings = new ArrayList<>();
    // 0 = off, 1 = debug, 2 = debugcolor. Captured at the regex call site.
    private int lexicalDebugMode;
    private boolean splitWhitespaceDebug;

    public static void setActiveDebugMode(int mode) { ACTIVE_DEBUG_MODE.set(mode); }
    public static int activeDebugMode() { return ACTIVE_DEBUG_MODE.get(); }

    /** Emit the compile event for a pattern produced by a {@code (??{...})} callout. */
    static void emitDynamicSubpatternCompileTrace(
            String source, JoniRegexPattern compiled) {
        if ((ACTIVE_DEBUG_MODE.get() & LEXICAL_DEBUG_COMPILE) == 0) return;
        RuntimeIO.getStderr().write("Compiling REx \"" + source + "\"\n"
                + "Final program:\n"
                + compiled.engineRegex().perlFirstProgramDebugDescription(true)
                + "\nJONI_PATTERN native bytecode:\n"
                + compiled.nativeCompileDebugDescription()
                + "\n");
        RuntimeIO.getStderr().flush();
    }
    public void markSplitWhitespaceDebug() {
        splitWhitespaceDebug = true;
        lexicalDebugMode = ACTIVE_DEBUG_MODE.get();
    }
    public void emitCompileDebugTraceForSplit() { emitCompileDebugTrace(true); }
    private boolean lexicalReStrict;
    private ParseDebugTrace failedParseDebugTrace = ParseDebugTrace.EMPTY;
    transient String literalFastPathString;
    private transient boolean literalFastPathChecked;

    void ensureLiteralFastPathChecked() {
        if (!literalFastPathChecked) {
            literalFastPathChecked = true;
            if (replacement == null
                    && !matched
                    && !quoteConstruction
                    && warningsOnUse.isEmpty()
                    && !hasPreservesMatch
                    && !useGAssertion
                    && !hasCodeBlockCaptures
                    && lexicalDebugMode == 0
                    && regexFlags != null
                    && !regexFlags.isGlobalMatch()
                    && !regexFlags.isMatchExactlyOnce()
                    && !regexFlags.taintResults()
                    && recursivePattern != null) {
                literalFastPathString = recursivePattern.getFixedLiteral();
            }
        }
    }

    private static final ThreadLocal<LiteralMatcher> LITERAL_MATCHER =
            ThreadLocal.withInitial(LiteralMatcher::new);

    private static RuntimeBase matchLiteralScalar(RuntimeRegex regex, String literal, RuntimeScalar string) {
        RuntimeScalar inputValue = RuntimeScalarType.blessedId(string) != 0
                ? Overload.stringify(string) : string;
        String inputStr = inputValue.toString();

        int idx = inputStr.indexOf(literal);
        boolean found = idx >= 0;

        if (found) {
            PerlRuntime runtime = PerlRuntime.current();
            RuntimeRegexState regexState = runtime.regexState;
            regexState.lastMatchResultsTainted = false;
            regexState.lastMatchWasByteString =
                    inputValue.type == RuntimeScalarType.BYTE_STRING;
            int end = idx + literal.length();
            LiteralMatcher lm = LITERAL_MATCHER.get();
            lm.update(inputStr, idx, end);
            regexState.globalMatcher = lm;
            regexState.globalMatchString = inputStr;
            regexState.lastMatchUsedBackslashK = false;
            regexState.lastMatchUsedPFlag = regex.hasPreservesMatch;
            regexState.lastNamedCaptureGroups = null;
            regexState.lastParenMatchOverrideActive = false;
            regexState.lastParenMatchOverride = null;
            regexState.manualCaptureStarts = null;
            regexState.manualCaptureEnds = null;
            regexState.provisionalCaptureResolver = null;
            regexState.provisionalNamedCaptureGroups = null;
            regexState.lastClosedCapture = null;
            regexState.lastCaptureGroups = null;
            regexState.lastMatchedString = literal;
            regexState.lastMatchStart = idx;
            regexState.lastMatchEnd = end;
            regexState.lastSuccessfulPattern = regex;
            regexState.lastSuccessfulMatchedString = literal;
            regexState.lastSuccessfulMatchStart = idx;
            regexState.lastSuccessfulMatchEnd = end;
            regexState.lastSuccessfulMatchString = inputStr;
        }

        return RuntimeScalarCache.getScalarBoolean(found);
    }

    private static final class LiteralMatcher implements RegexMatcher {
        private String input;
        private int matchStart;
        private int matchEnd;

        void update(String input, int start, int end) {
            this.input = input;
            this.matchStart = start;
            this.matchEnd = end;
        }

        @Override public boolean find() { return false; }
        @Override public void region(int start, int end) {}
        @Override public void useAnchoringBounds(boolean enabled) {}
        @Override public void useTransparentBounds(boolean enabled) {}
        @Override public int start() { return matchStart; }
        @Override public int end() { return matchEnd; }
        @Override public int start(int index) { return index == 0 ? matchStart : -1; }
        @Override public int end(int index) { return index == 0 ? matchEnd : -1; }
        @Override public int start(String name) { return -1; }
        @Override public int end(String name) { return -1; }
        @Override public String group(int index) {
            return index == 0 ? input.substring(matchStart, matchEnd) : null;
        }
        @Override public String group(String name) { return null; }
        @Override public int groupCount() { return 0; }
        @Override public Map<String, Integer> namedGroups() { return null; }
        @Override public String patternDescription() { return ""; }
    }

    public RuntimeRegex() {
        this.regexFlags = null;
    }

    /**
     * Creates a tracked copy of this RuntimeRegex for use as a qr// value.
     * The copy shares compiled native regex objects but has its own refCount = 0,
     * enabling proper reference counting when assigned to user variables.
     * This mirrors Perl 5 where qr// always creates a new SV wrapper around
     * the shared compiled regex.
     */
    public RuntimeRegex cloneTracked() {
        return cloneTrackedWithCallbacks(this.executableCallbacks);
    }

    /** Return a fresh Perl-visible qr// wrapper sharing this compiled pattern. */
    public static RuntimeScalar copyQrWrapperForEvaluation(RuntimeScalar value) {
        if (value == null || !(value.value instanceof RuntimeRegex regex)) return value;
        return new RuntimeScalar(regex.cloneTracked()).propagateTaint(value);
    }

    /**
     * Clone a compiled qr// at an ithread graph boundary.
     *
     * <p>The native patterns are immutable and remain shared, but executable
     * callback CODE objects own Perl lexical pads. Route those CODE objects
     * through the graph cloner so callbacks share the same child-side lexical
     * identities as ordinary CODE references in the snapshot.</p>
     */
    public RuntimeRegex cloneTrackedForThread(
            Function<RuntimeRegexCallback, RuntimeRegexCallback> callbackCloner) {
        List<RuntimeRegexCallback> callbacks = new ArrayList<>(executableCallbacks.size());
        for (RuntimeRegexCallback callback : executableCallbacks) {
            callbacks.add(callbackCloner.apply(callback));
        }
        return cloneTrackedWithCallbacks(callbacks);
    }

    private RuntimeRegex cloneTrackedWithCallbacks(List<RuntimeRegexCallback> callbacks) {
        RuntimeRegex copy = new RuntimeRegex();
        copy.recursivePattern = this.recursivePattern;
        copy.recursivePatternUnicode = this.recursivePatternUnicode;
        copy.recursivePatternBytes = this.recursivePatternBytes;
        copy.namedCharacterCache = this.namedCharacterCache;
        copy.namedCharacterSourceMode = this.namedCharacterSourceMode;
        copy.namedCharacterTranslator = copyScalarOrNull(this.namedCharacterTranslator);
        copy.trustedCalloutCount = this.trustedCalloutCount;
        copy.compiledRegexCacheKey = this.compiledRegexCacheKey;
        copy.debugModifierKey = this.debugModifierKey;
        copy.userPropertyPackage = this.userPropertyPackage;
        copy.userPropertyConstructedBeforeRun = this.userPropertyConstructedBeforeRun;
        copy.setExecutableCallbacks(callbacks);
        copy.patternString = this.patternString;
        copy.scalarized = this.scalarized;
        copy.scalarizedValue = this.scalarizedValue;
        copy.debugPatternString = this.debugPatternString;
        copy.sourcePatternByteBacked = this.sourcePatternByteBacked;
        copy.patternByteBacked = this.patternByteBacked;
        copy.unicodePromotingPatternSyntax = this.unicodePromotingPatternSyntax;
        copy.hasPreservesMatch = this.hasPreservesMatch;
        copy.useGAssertion = this.useGAssertion;
        copy.regexFlags = this.regexFlags;
        copy.hasCodeBlockCaptures = this.hasCodeBlockCaptures;
        copy.quoteConstruction = this.quoteConstruction;
        copy.warningsOnUse = new ArrayList<>(this.warningsOnUse);
        copy.inlineModifierWarnings = new ArrayList<>(this.inlineModifierWarnings);
        copy.lexicalDebugMode = this.lexicalDebugMode;
        copy.lexicalReStrict = this.lexicalReStrict;
        copy.failedParseDebugTrace = this.failedParseDebugTrace;
        // replacement and callerArgs are not copied — they are set per-substitution
        // matched is not copied — each qr// object tracks its own m?PAT? state
        copy.startRefCountTracking();
        return copy;
    }

    /** Returns the regex flags for this compiled pattern. */
    public RegexFlags getRegexFlags() {
        return regexFlags;
    }

    public boolean isPatternByteBacked() {
        return patternByteBacked;
    }

    /** Whether the compiled source contains syntax that promotes matching to Unicode. */
    public boolean hasUnicodePromotingPatternSyntax() {
        return unicodePromotingPatternSyntax;
    }

    String userPropertyPackage() {
        return userPropertyPackage;
    }

    private void setExecutableCallbacks(List<RuntimeRegexCallback> callbacks) {
        List<RuntimeRegexCallback> retained = List.copyOf(callbacks);
        int retainedCount = 0;
        try {
            for (RuntimeRegexCallback callback : retained) {
                callback.retainOwner(this);
                retainedCount++;
            }
        } catch (RuntimeException | Error failure) {
            for (int i = 0; i < retainedCount; i++) {
                retained.get(i).releaseOwner(this);
            }
            throw failure;
        }
        List<RuntimeRegexCallback> previous = executableCallbacks;
        boolean previousReleased = executableCallbacksReleased;
        executableCallbacks = retained;
        executableCallbacksReleased = false;
        if (!previousReleased) {
            for (RuntimeRegexCallback callback : previous) callback.releaseOwner(this);
        }
    }

    /** Release closure captures owned by this tracked qr// value. */
    public void releaseExecutableCallbacks() {
        if (executableCallbacksReleased) return;
        executableCallbacksReleased = true;
        for (RuntimeRegexCallback callback : executableCallbacks) callback.releaseOwner(this);
    }

    /** Strong Perl references held by this qr//'s executable callbacks. */
    public List<RuntimeCode> executableCallbackCodes() {
        if (executableCallbacksReleased || executableCallbacks.isEmpty()) return List.of();
        List<RuntimeCode> codes = new ArrayList<>(executableCallbacks.size());
        for (RuntimeRegexCallback callback : executableCallbacks) {
            if (callback.code != null) codes.add(callback.code);
        }
        return List.copyOf(codes);
    }

    /**
     * Create a backend-neutral matcher for callers that implement Perl
     * operations around regex matches (for example {@code split}).
     */
    public RegexMatcher matcher(RuntimeScalar string, String input) {
        return selectRecursivePattern(string).matcher(input, executableCallbacks,
                string, this::emitResolvedDeferredDebugTrace,
                this::emitNonUnicodePropertyWarning);
    }

    JoniRegexPattern selectRecursivePattern(RuntimeScalar string) {
        boolean byteDefaultSemantics = patternByteBacked && regexFlags != null
                && !regexFlags.isUnicode()
                && !regexFlags.isAscii();
        boolean inlineDefaultSemantics = patternByteBacked
                && recursivePatternBytes != null
                && recursivePatternBytes.hasDefaultCharsetModifier();
        if (recursivePatternBytes != null && !Utf8.isUtf8(string)
                && (bytesSubstitution
                        || (byteDefaultSemantics || inlineDefaultSemantics)
                        && !recursivePatternBytes.hasUnicodeCharsetModifier())) {
            return recursivePatternBytes;
        }
        if (recursivePatternUnicode != null && recursivePatternUnicode != recursivePattern
                && regexFlags != null && !regexFlags.isAscii() && Utf8.isUtf8(string)) {
            return recursivePatternUnicode;
        }
        return recursivePattern;
    }

    /** Dynamic subprograms consume the enclosing matcher's encoded buffer. */
    JoniRegexPattern selectRecursivePatternForCallout(RuntimeScalar string, boolean byteMode) {
        JoniRegexPattern selected = selectRecursivePattern(string);
        // A wide outer pattern upgrades byte subjects to UTF-8. Preserve the
        // callback qr's own /d semantics but do not execute its ISO-8859-1
        // program against that upgraded buffer.
        return !byteMode && selected == recursivePatternBytes
                ? recursivePattern : selected;
    }

    /** The Perl source pattern, before backend-specific translation. */
    public String sourcePattern() {
        return patternString;
    }

    private void emitWarningsOnUse() {
        if (warningsOnUse.isEmpty()) return;
        // These warnings belong to the regex use site, not the earlier qr//
        // construction site. The active Perl code supplies the baseline lexical
        // warning bits.  Each retained diagnostic keeps its Perl warning
        // category; WarnDie additionally applies a narrower runtime lexical
        // scope at the individual match site.
        String activeCodeBits = WarningBitsRegistry.getCurrent();
        String retainedRuntimeWarningBits = WarningBitsRegistry.getRuntimeWarningBits();
        String retainedCallSiteWarningBits = RegexQuoteMeta.getCallSiteWarningBits();
        boolean retainedWarnFlagSet = Warnings.isWarnFlagSet();
        for (String warning : warningsOnUse) {
            String category = RegexQuoteMeta.warningCategory(warning);
            if ("experimental::uniprop_wildcards".equals(category)) {
                // The feature notice is default-on, while the positioned
                // single-character diagnostic follows the lexical warning
                // bits (or re strict). Snapshot those bits before warning
                // callbacks can temporarily replace the active Perl scope.
                boolean defaultOnFeatureNotice = warning.startsWith(
                        "The Unicode property wildcards feature is experimental");
                boolean categoryEnabled = retainedRuntimeWarningBits != null
                        && WarningFlags.isEnabledInBits(
                                retainedRuntimeWarningBits, category)
                        || retainedCallSiteWarningBits != null
                                && WarningFlags.isEnabledInBits(
                                        retainedCallSiteWarningBits, category)
                        || activeCodeBits != null
                                && WarningFlags.isEnabledInBits(activeCodeBits, category);
                boolean enabledAtCallSite = WarningFlags.areWarningsForcedOn()
                        || retainedWarnFlagSet || categoryEnabled;
                if ((defaultOnFeatureNotice || lexicalReStrict || enabledAtCallSite)
                        && !WarningFlags.areWarningsForcedOff()
                        && !WarningFlags.isWarningSuppressedAtRuntime(category)) {
                    RuntimeScalar message = new RuntimeScalar(warning);
                    if (retainedRuntimeWarningBits != null
                            && WarningFlags.isFatalInBits(
                                    retainedRuntimeWarningBits, category)
                            || retainedCallSiteWarningBits != null
                                    && WarningFlags.isFatalInBits(
                                            retainedCallSiteWarningBits, category)
                            || activeCodeBits != null
                                    && WarningFlags.isFatalInBits(activeCodeBits, category)) {
                        WarnDie.die(message, RuntimeScalarCache.scalarEmptyString);
                    } else {
                        WarnDie.warn(message, RuntimeScalarCache.scalarEmptyString);
                    }
                }
                continue;
            }
            if ("experimental::vlb".equals(category)) {
                // Perl's experimental VLB warning is default-on,
                // independent of both `use warnings` and `use re 'strict'`.
                // The narrower lexical category can still suppress it
                // explicitly.
                if (!WarningFlags.areWarningsForcedOff()
                        && !WarningFlags.isWarningSuppressedAtRuntime(category)) {
                    String warningBits = RegexQuoteMeta.getCallSiteWarningBits();
                    RuntimeScalar message = new RuntimeScalar(warning);
                    if (warningBits != null
                            && WarningFlags.isFatalInBits(warningBits, category)) {
                        WarnDie.die(message, RuntimeScalarCache.scalarEmptyString);
                    } else {
                        WarnDie.warn(message, RuntimeScalarCache.scalarEmptyString);
                    }
                }
                continue;
            }
            boolean defaultOnExtendedClassDeprecation = warning.startsWith(
                    "Use of unescaped '#' in [] is deprecated under /xx")
                    || warning.startsWith(
                            "Use of literal vertical space in [] is deprecated under /xx");
            if (defaultOnExtendedClassDeprecation
                    && !WarningFlags.areWarningsForcedOff()
                    && !WarningFlags.isWarningSuppressedAtRuntime("regexp")
                    && !WarningFlags.isWarningSuppressedAtRuntime("deprecated")) {
                WarnDie.warn(new RuntimeScalar(warning),
                        RuntimeScalarCache.scalarEmptyString);
                continue;
            }
            if (lexicalReStrict
                    && !WarningFlags.areWarningsForcedOff()
                    && !WarningFlags.isWarningSuppressedAtRuntime(category)
                    && !WarningFlags.isWarningSuppressedAtRuntime("regexp")
                    && !WarningFlags.isWarningSuppressedAtRuntime("digit")) {
                String warningBits = WarningBitsRegistry.getRuntimeWarningBits();
                if (warningBits == null) {
                    warningBits = activeCodeBits;
                }
                RuntimeScalar message = new RuntimeScalar(warning);
                if (warningBits != null
                        && WarningFlags.isFatalInBits(warningBits, category)) {
                    WarnDie.die(message, RuntimeScalarCache.scalarEmptyString);
                } else {
                    // `use re 'strict'` makes its retained regex diagnostics
                    // default-on.  This is independent of $^W, including the
                    // deliberately localized unset value used by reg_mesg.t.
                    WarnDie.warn(message, RuntimeScalarCache.scalarEmptyString);
                }
                continue;
            }
            if (!WarningFlags.areWarningsForcedOn()
                    && InterpreterState.current() == null
                    && activeCodeBits != null
                    && !WarningFlags.isEnabledInBits(activeCodeBits, category)) {
                continue;
            }
            WarnDie.warnWithCategory(new RuntimeScalar(warning),
                    new RuntimeScalar(WarnDie.getPerlLocationFromStack()), category);
        }
    }

    /**
     * Perl accepts scalar values above Unicode's maximum code point. Applying
     * a Unicode property to one emits a use-site {@code non_unicode} warning,
     * even though the value is carried internally as a Java-safe marker.
     */
    private void emitNonUnicodePropertyWarning(long codePoint) {
        if (Long.compareUnsigned(codePoint, 0x10FFFFL) <= 0) return;
        String warning = "Matched non-Unicode code point 0x"
                + Long.toUnsignedString(codePoint, 16)
                        .toUpperCase(java.util.Locale.ROOT)
                + " against Unicode property; may not be portable";
        // Joni invokes this callback exactly when it executes the property
        // class. Keep the active match statement's runtime warning bits;
        // replacing them with regex-construction provenance would give qr//
        // reuse the wrong category and fatality policy.
        WarnDie.warnWithCategory(new RuntimeScalar(warning),
                new RuntimeScalar(WarnDie.getPerlLocationFromStack()),
                "non_unicode");
    }

    /**
     * Compiles a regex pattern string with optional modifiers into a RuntimeRegex object.
     *
     * @param patternString The regex pattern string with optional modifiers.
     * @param modifiers     Modifiers for the regex pattern (e.g., "i", "g").
     * @return A RuntimeRegex object.
     * @throws IllegalStateException if regex compilation fails.
     */
    public static RuntimeRegex compile(String patternString, String modifiers) {
        return compile(patternString, modifiers, debugMode(modifiers));
    }

    private static RuntimeRegex compile(String patternString, String modifiers, int lexicalDebugMode) {
        return compile(patternString, modifiers, lexicalDebugMode, 0, false);
    }

    private static RuntimeRegex compile(String patternString, String modifiers, int lexicalDebugMode,
                                        int trustedCalloutCount) {
        return compile(patternString, modifiers, lexicalDebugMode, trustedCalloutCount, false);
    }

    private static RuntimeRegex compile(String patternString, String modifiers, int lexicalDebugMode,
                                        int trustedCalloutCount, boolean patternByteBacked) {
        return compile(patternString, modifiers, lexicalDebugMode, trustedCalloutCount,
                patternByteBacked, reStrictMode(modifiers));
    }

    private static RuntimeRegex compile(String patternString, String modifiers, int lexicalDebugMode,
                                        int trustedCalloutCount, boolean patternByteBacked,
                                        boolean lexicalReStrict) {
        return compile(patternString, modifiers, lexicalDebugMode, trustedCalloutCount,
                patternByteBacked, lexicalReStrict, null);
    }

    private static RuntimeRegex compile(String patternString, String modifiers, int lexicalDebugMode,
                                        int trustedCalloutCount, boolean patternByteBacked,
                                        boolean lexicalReStrict, String sourceDiagnosticPattern) {
        return compile(patternString, modifiers, lexicalDebugMode, trustedCalloutCount,
                patternByteBacked, lexicalReStrict, sourceDiagnosticPattern, null);
    }

    private static RuntimeRegex compile(String patternString, String modifiers, int lexicalDebugMode,
                                        int trustedCalloutCount, boolean patternByteBacked,
                                        boolean lexicalReStrict, String sourceDiagnosticPattern,
                                        NamedCharacterExpansionMap preResolvedNamedCharacters) {
        String userPropertyPackage = currentUserPropertyPackage(patternString);
        boolean userPropertyConstructedBeforeRun = SOURCE_REGEX_COMPILED_BEFORE_RUN.get();
        RuntimeScalar namedCharacterTranslator = preResolvedNamedCharacters == null
                ? org.perlonjava.runtime.HintHashRegistry.getCompileTimeHint("charnames")
                : null;
        modifiers = stripInternalMarkers(modifiers);
        String compileModifiers = modifiers;
        RuntimeRegex regex = UnicodeResolver.withUserPropertyPackage(
                userPropertyPackage,
                () -> UnicodeResolver.withDeferredUserPropertyMaterialization(
                        () -> compileSynchronized(patternString, compileModifiers,
                                lexicalDebugMode, trustedCalloutCount, false,
                                patternByteBacked, lexicalReStrict,
                                namedCharacterTranslator,
                                preResolvedNamedCharacters == null ? null
                                        : new JoniRegexPattern.NamedCharacterCache(
                                                preResolvedNamedCharacters),
                                preResolvedNamedCharacters == null ? null
                                        : preResolvedNamedCharacters.sourceMode(),
                                sourceDiagnosticPattern)));
        regex.userPropertyConstructedBeforeRun = userPropertyConstructedBeforeRun;
        regex.materializeDefinedDeferredProperties();
        return regex;
    }

    static String currentUserPropertyPackage() {
        String packageName = InterpreterState.currentPackage.get().toString();
        return packageName == null || packageName.isBlank() ? "main" : packageName;
    }

    private static String currentUserPropertyPackage(String pattern) {
        String packageName = currentUserPropertyPackage();
        String activeCallerPackage = RuntimeCode.getActiveNamedSubroutinePackage();
        if (activeCallerPackage == null || activeCallerPackage.isBlank()
                || activeCallerPackage.equals(packageName)) {
            return packageName;
        }
        Matcher matcher = USER_DEFINED_PROPERTY_PATTERN.matcher(pattern);
        while (matcher.find()) {
            String property = matcher.group(2);
            if (!property.contains("::")
                    && GlobalVariable.isGlobalCodeRefDefined(
                            activeCallerPackage + "::" + property)) {
                return activeCallerPackage;
            }
        }
        return packageName;
    }

    static String currentDynamicUserPropertyPackage() {
        String activeCallerPackage = RuntimeCode.getActiveNamedSubroutinePackage();
        return activeCallerPackage != null ? activeCallerPackage : currentUserPropertyPackage();
    }

    private static String compileCacheKey(String patternString, String modifiers,
            int lexicalDebugMode, int trustedCalloutCount,
            boolean requestedPatternByteBacked,
            NamedCharacterExpansion.SourceMode namedCharacterSourceMode,
            boolean unicodePromotingPatternSyntax, boolean lexicalReStrict,
            RuntimeScalar namedCharacterTranslator) {
        boolean effectivePatternByteBacked = requestedPatternByteBacked
                && !unicodePromotingPatternSyntax;
        return patternString + "/" + modifiers
                + "#debug=" + lexicalDebugMode
                + "#callouts=" + trustedCalloutCount
                + "#sourcebytepattern=" + requestedPatternByteBacked
                + "#charnamessource=" + namedCharacterSourceMode
                + "#unicodepromotion=" + unicodePromotingPatternSyntax
                + "#bytepattern=" + effectivePatternByteBacked
                + "#strict=" + lexicalReStrict
                + "#propertyPackage=" + UnicodeResolver.activeUserPropertyPackage()
                + (namedCharacterTranslator == null ? "" : "#charnames="
                        + namedCharacterTranslator.toString());
    }

    private void materializeDefinedDeferredProperties() {
        if (recursivePattern != null) {
            recursivePattern.materializeDefinedDeferredProperties(
                    userPropertyConstructedBeforeRun);
        }
        if (recursivePatternUnicode != null
                && recursivePatternUnicode != recursivePattern) {
            recursivePatternUnicode.materializeDefinedDeferredProperties(
                    userPropertyConstructedBeforeRun);
        }
        if (recursivePatternBytes != null
                && recursivePatternBytes != recursivePattern
                && recursivePatternBytes != recursivePatternUnicode) {
            recursivePatternBytes.materializeDefinedDeferredProperties(
                    userPropertyConstructedBeforeRun);
        }
    }

    /** Validate literal syntax without executing user-property callbacks. */
    public static void validateLiteralSyntax(String patternString, String modifiers) {
        validateLiteralSyntax(patternString, modifiers,
                org.perlonjava.runtime.HintHashRegistry
                        .getCompileTimeHint("charnames"));
    }

    /** Validate literal syntax with the lexical charnames policy captured by its AST. */
    public static void validateLiteralSyntax(
            String patternString, String modifiers,
            RuntimeScalar namedCharacterTranslator) {
        validateLiteralSyntax(patternString, modifiers,
                namedCharacterTranslator, null);
    }

    /** Validate literal syntax with its captured charnames source provenance. */
    public static void validateLiteralSyntax(
            String patternString, String modifiers,
            RuntimeScalar namedCharacterTranslator,
            NamedCharacterExpansion.SourceMode namedCharacterSourceMode) {
        validateLiteralSyntaxResult(patternString, modifiers,
                namedCharacterTranslator, namedCharacterSourceMode);
    }

    private static RuntimeRegex validateLiteralSyntaxResult(
            String patternString, String modifiers,
            RuntimeScalar namedCharacterTranslator,
            NamedCharacterExpansion.SourceMode namedCharacterSourceMode) {
        return validateLiteralSyntaxResult(patternString, modifiers,
                namedCharacterTranslator, namedCharacterSourceMode, 0, null);
    }

    private static RuntimeRegex validateLiteralSyntaxResult(
            String patternString, String modifiers,
            RuntimeScalar namedCharacterTranslator,
            NamedCharacterExpansion.SourceMode namedCharacterSourceMode,
            int trustedCalloutCount, String sourceDiagnosticPattern) {
        try {
            String userPropertyPackage = currentUserPropertyPackage();
            return UnicodeResolver.withUserPropertyPackage(
                    userPropertyPackage,
                    () -> compileSynchronized(patternString,
                            stripInternalMarkers(modifiers), debugMode(modifiers),
                            trustedCalloutCount, true, false,
                            reStrictMode(modifiers), namedCharacterTranslator,
                            null, namedCharacterSourceMode,
                            sourceDiagnosticPattern));
        } catch (DeferredLiteralExecutableSource ignored) {
            // The parser owns executable literal source. It validates the
            // masked surrounding regex here and materializes trusted Joni
            // callouts after compiling the Perl callback bodies.
            return null;
        }
    }

    /**
     * Validate one lexical literal and retain the custom translator's immutable
     * results for compiled-CV and ithread use.
     */
    public static NamedCharacterExpansionMap validateLiteralSyntaxAndCapture(
            String patternString, String modifiers,
            RuntimeScalar namedCharacterTranslator,
            NamedCharacterExpansion.SourceMode namedCharacterSourceMode,
            NamedCharacterExpansionMap.LiteralIdentity literalIdentity,
            NamedCharacterExpansionMap.CallableIdentity callableIdentity,
            String diagnosticPatternString, int trustedCalloutCount) {
        return validateLiteralSyntaxAndCapture(patternString, modifiers,
                namedCharacterTranslator, namedCharacterSourceMode,
                literalIdentity, callableIdentity, diagnosticPatternString,
                trustedCalloutCount, false);
    }

    /** Capture a top-level CLI literal while retaining fatal/free ordering. */
    public static NamedCharacterExpansionMap validateLiteralSyntaxAndCapture(
            String patternString, String modifiers,
            RuntimeScalar namedCharacterTranslator,
            NamedCharacterExpansion.SourceMode namedCharacterSourceMode,
            NamedCharacterExpansionMap.LiteralIdentity literalIdentity,
            NamedCharacterExpansionMap.CallableIdentity callableIdentity,
            String diagnosticPatternString, int trustedCalloutCount,
            boolean deferFailedDebugFree) {
        int previousDepth = pushFailedCompileDebugFreeDeferral(
                deferFailedDebugFree);
        try {
            RuntimeRegex regex = validateLiteralSyntaxResult(patternString, modifiers,
                    namedCharacterTranslator, namedCharacterSourceMode,
                    trustedCalloutCount, diagnosticPatternString);
            return regex == null ? new NamedCharacterExpansionMap(
                    literalIdentity, callableIdentity, Map.of())
                    : regex.namedCharacterCache.snapshot(literalIdentity, callableIdentity);
        } catch (PerlCompilerException exception) {
            throw new PerlCompilerException(remapLiteralDiagnosticSource(
                    exception.getMessage(), patternString, diagnosticPatternString));
        } finally {
            popFailedCompileDebugFreeDeferral(deferFailedDebugFree,
                    previousDepth);
        }
    }

    /** Validate masked callback syntax while retaining its same-width source in diagnostics. */
    public static void validateLiteralSyntax(
            String patternString, String modifiers, String diagnosticPatternString) {
        validateLiteralSyntax(patternString, modifiers,
                org.perlonjava.runtime.HintHashRegistry
                        .getCompileTimeHint("charnames"),
                null, diagnosticPatternString, 0);
    }

    /** Validate masked callback syntax with the literal's lexical charname context. */
    public static void validateLiteralSyntax(
            String patternString, String modifiers,
            RuntimeScalar namedCharacterTranslator,
            NamedCharacterExpansion.SourceMode namedCharacterSourceMode,
            String diagnosticPatternString, int trustedCalloutCount) {
        validateLiteralSyntax(patternString, modifiers, namedCharacterTranslator,
                namedCharacterSourceMode, diagnosticPatternString,
                trustedCalloutCount, false);
    }

    /** Validate a CLI top-level literal while retaining Perl's fatal/free order. */
    public static void validateLiteralSyntax(
            String patternString, String modifiers,
            RuntimeScalar namedCharacterTranslator,
            NamedCharacterExpansion.SourceMode namedCharacterSourceMode,
            String diagnosticPatternString, int trustedCalloutCount,
            boolean deferFailedDebugFree) {
        validateLiteralSyntaxAndGetConstructionWarnings(patternString, modifiers,
                namedCharacterTranslator, namedCharacterSourceMode,
                diagnosticPatternString, trustedCalloutCount,
                deferFailedDebugFree);
    }

    /** Validate a literal and return diagnostics associated with qr// construction. */
    public static List<String> validateLiteralSyntaxAndGetConstructionWarnings(
            String patternString, String modifiers,
            RuntimeScalar namedCharacterTranslator,
            NamedCharacterExpansion.SourceMode namedCharacterSourceMode,
            String diagnosticPatternString, int trustedCalloutCount,
            boolean deferFailedDebugFree) {
        int previousDepth = pushFailedCompileDebugFreeDeferral(
                deferFailedDebugFree);
        try {
            RuntimeRegex regex = validateLiteralSyntaxResult(patternString, modifiers,
                    namedCharacterTranslator, namedCharacterSourceMode,
                    trustedCalloutCount, diagnosticPatternString);
            return regex == null ? List.of()
                    : List.copyOf(regex.inlineModifierWarnings);
        } catch (PerlCompilerException exception) {
            throw new PerlCompilerException(remapLiteralDiagnosticSource(
                    exception.getMessage(), patternString, diagnosticPatternString));
        } finally {
            popFailedCompileDebugFreeDeferral(deferFailedDebugFree,
                    previousDepth);
        }
    }

    private static int pushFailedCompileDebugFreeDeferral(boolean enabled) {
        if (!enabled) return 0;
        int previousDepth = DEFER_FAILED_COMPILE_DEBUG_FREE.get();
        DEFER_FAILED_COMPILE_DEBUG_FREE.set(previousDepth + 1);
        return previousDepth;
    }

    private static void popFailedCompileDebugFreeDeferral(
            boolean enabled, int previousDepth) {
        if (!enabled) return;
        if (previousDepth == 0) {
            DEFER_FAILED_COMPILE_DEBUG_FREE.remove();
        } else {
            DEFER_FAILED_COMPILE_DEBUG_FREE.set(previousDepth);
        }
    }

    private static String remapLiteralDiagnosticSource(
            String message, String compiledPattern, String diagnosticPattern) {
        if (message == null || compiledPattern == null || diagnosticPattern == null
                || compiledPattern.length() != diagnosticPattern.length()
                || compiledPattern.equals(diagnosticPattern)) {
            return message;
        }
        String prefix = " in regex; marked by <-- HERE in m/";
        String marker = " <-- HERE ";
        int sourceStart = message.indexOf(prefix);
        if (sourceStart < 0) return message;
        sourceStart += prefix.length();
        int markerStart = message.indexOf(marker, sourceStart);
        if (markerStart < sourceStart) return message;
        int offset = markerStart - sourceStart;
        if (offset > diagnosticPattern.length()) return message;
        int sourceEnd = markerStart + marker.length()
                + compiledPattern.length() - offset;
        if (sourceEnd > message.length()) return message;
        return message.substring(0, sourceStart)
                + diagnosticPattern.substring(0, offset)
                + marker
                + diagnosticPattern.substring(offset)
                + message.substring(sourceEnd);
    }

    private static synchronized RuntimeRegex compileSynchronized(
            String patternString, String modifiers, int lexicalDebugMode,
            int trustedCalloutCount, boolean literalSyntaxValidation,
            boolean patternByteBacked, boolean lexicalReStrict,
            RuntimeScalar namedCharacterTranslator) {
        return compileSynchronized(patternString, modifiers, lexicalDebugMode,
                trustedCalloutCount, literalSyntaxValidation, patternByteBacked,
                lexicalReStrict, namedCharacterTranslator, null, null, null);
    }

    private static synchronized RuntimeRegex compileSynchronized(
            String patternString, String modifiers, int lexicalDebugMode,
            int trustedCalloutCount, boolean literalSyntaxValidation,
            boolean patternByteBacked, boolean lexicalReStrict,
            RuntimeScalar namedCharacterTranslator, String sourceDiagnosticPattern) {
        return compileSynchronized(patternString, modifiers, lexicalDebugMode,
                trustedCalloutCount, literalSyntaxValidation, patternByteBacked,
                lexicalReStrict, namedCharacterTranslator, null, null,
                sourceDiagnosticPattern);
    }

    private static synchronized RuntimeRegex compileSynchronized(
            String patternString, String modifiers, int lexicalDebugMode,
            int trustedCalloutCount, boolean literalSyntaxValidation,
            boolean patternByteBacked, boolean lexicalReStrict,
            RuntimeScalar namedCharacterTranslator,
            JoniRegexPattern.NamedCharacterCache existingNamedCharacterCache,
            NamedCharacterExpansion.SourceMode existingNamedCharacterSourceMode,
            String sourceDiagnosticPattern) {
        // Debug logging
        if (DEBUG_REGEX) {
            System.err.println("RuntimeRegex.compile: pattern=" + patternString + " modifiers=" + modifiers);
            System.err.println("  caller stack: " + Thread.currentThread().getStackTrace()[2]);
        }

        boolean literalUselessCaseEscape = patternString != null
                && patternString.contains(RegexMarkers.LITERAL_USELESS_CASE_ESCAPE);
        String literalFrontendDiagnostic =
                RegexMarkers.firstLiteralDiagnostic(patternString);
        String originalPatternString = RegexMarkers.stripLiteralDiagnostics(patternString);
        if (literalUselessCaseEscape) {
            originalPatternString = originalPatternString.replace(
                    RegexMarkers.LITERAL_USELESS_CASE_ESCAPE, "");
        }
        String compilePatternString = originalPatternString;
        String displayDiagnosticPattern = sourceDiagnosticPattern == null
                ? originalPatternString
                : RegexMarkers.stripLiteralDiagnostics(sourceDiagnosticPattern);
        enforceCompileRecursionLimit(displayDiagnosticPattern);
        if (isNamedCharacterDiagnostic(literalFrontendDiagnostic)) {
            String diagnostic = malformedUPlusDiagnostic(
                    displayDiagnosticPattern, literalFrontendDiagnostic);
            if (diagnostic != null) {
                throw new PerlCompilerException(diagnostic);
            }
        }
        // Lexical regex debugging changes the compiled representation.
        // A lexical charname translator may return a different expansion for
        // each compilation. Literal syntax validation is the first leg of one
        // logical compilation: refresh the cache entry there, then let the
        // runtime leg reuse that exact result. This deliberately does not scan
        // source for a named-character spelling; an unused custom translator
        // simply leaves an empty immutable expansion cache.
        boolean refreshLexicalNamedCharacter = literalSyntaxValidation
                && org.perlonjava.runtime.NamedCharacterExpansion
                        .usesCustomTranslator(namedCharacterTranslator);
        NamedCharacterExpansion.SourceMode namedCharacterSourceMode =
                existingNamedCharacterSourceMode != null
                        ? existingNamedCharacterSourceMode
                        : patternByteBacked
                        ? NamedCharacterExpansion.SourceMode.BYTE
                        : NamedCharacterExpansion.SourceMode.UNICODE;
        String nonPromotingCacheKey = compileCacheKey(patternString, modifiers,
                lexicalDebugMode, trustedCalloutCount, patternByteBacked,
                namedCharacterSourceMode, false, lexicalReStrict,
                namedCharacterTranslator);
        String promotingCacheKey = compileCacheKey(patternString, modifiers,
                lexicalDebugMode, trustedCalloutCount, patternByteBacked,
                namedCharacterSourceMode, true, lexicalReStrict,
                namedCharacterTranslator);

        int dynamicCallsiteId = DYNAMIC_COMPILE_CALLSITE.get();
        String dynamicRequestKey = nonPromotingCacheKey + '\0' + promotingCacheKey;
        RuntimeRegex nonPromotingCached = null;
        RuntimeRegex promotingCached = null;
        RuntimeRegex regex;
        if (dynamicCallsiteId != 0) {
            RuntimeRegexState runtimeState = state();
            regex = Boolean.TRUE.equals(FORCE_DYNAMIC_COMPILE.get())
                    || !dynamicRequestKey.equals(
                            runtimeState.dynamicRegexCompileKeys.get(dynamicCallsiteId))
                    ? null : runtimeState.dynamicRegexCompileCache.get(dynamicCallsiteId);
        } else {
            nonPromotingCached = refreshLexicalNamedCharacter
                    ? null : state().compiledRegexCache.get(nonPromotingCacheKey);
            promotingCached = refreshLexicalNamedCharacter
                    ? null : state().compiledRegexCache.get(promotingCacheKey);
            if (nonPromotingCached != null && promotingCached != null
                    && nonPromotingCached != promotingCached) {
                throw new IllegalStateException(
                        "Conflicting regex Unicode-promotion cache identities");
            }
            regex = nonPromotingCached != null
                    ? nonPromotingCached : promotingCached;
            if (regex != null
                    && (regex.sourcePatternByteBacked != patternByteBacked
                            || regex.namedCharacterSourceMode
                                    != namedCharacterSourceMode
                            || regex.unicodePromotingPatternSyntax
                                    != (regex == promotingCached))) {
                throw new IllegalStateException(
                        "Regex Unicode-promotion cache identity mismatch");
            }
        }
        boolean compileCacheMiss = regex == null;
        boolean dynamicCacheMiss = dynamicCallsiteId != 0 && regex == null;
        if (regex == null) {
            String cacheKey = nonPromotingCacheKey;
            if (DEBUG_REGEX) {
                System.err.println("  cache miss, compiling new regex");
            }
            regex = new RuntimeRegex();
            regex.sourcePatternByteBacked = patternByteBacked;
            regex.patternByteBacked = patternByteBacked;
            regex.namedCharacterSourceMode = namedCharacterSourceMode;
            regex.namedCharacterTranslator = copyScalarOrNull(namedCharacterTranslator);
            regex.namedCharacterCache = existingNamedCharacterCache == null
                    ? new JoniRegexPattern.NamedCharacterCache(regex.namedCharacterTranslator)
                    : existingNamedCharacterCache;
            regex.trustedCalloutCount = trustedCalloutCount;
            regex.debugModifierKey = modifiers;
            regex.compiledRegexCacheKey = cacheKey;
            regex.userPropertyPackage = UnicodeResolver.activeUserPropertyPackage();
            regex.lexicalDebugMode = lexicalDebugMode;
            regex.lexicalReStrict = lexicalReStrict;
            regex.patternString = originalPatternString;
            regex.debugPatternString = sourceDiagnosticPattern == null
                    ? originalPatternString : displayDiagnosticPattern;

            // Note: flags /e /ee are processed at parse time, in parseRegexReplace()

            regex.regexFlags = fromModifiers(modifiers, compilePatternString);
            List<String> loweredSetWarnings = loweredSetSourceWarnings(
                    compilePatternString);
            if (loweredSetWarnings.isEmpty()) {
                // The set lowering pass can normalize a singleton class back
                // to ordinary bracket syntax. Retain source diagnostics from
                // that form too.
                loweredSetWarnings = loweredSetSourceWarnings(originalPatternString);
            }

            LeftBraceIssue leftBraceIssue = unescapedLeftBraceIssue(
                    originalPatternString, regex.regexFlags);
            String sourcePolicyWarning = null;
            String constructionPolicyWarning = literalUselessCaseEscape
                    ? "Useless use of \\E"
                    : null;
            if (leftBraceIssue != null) {
                String message = leftBraceIssue.alwaysFatal || lexicalReStrict
                        ? "Unescaped left brace in regex is illegal here"
                        : "Unescaped left brace in regex is passed through";
                String diagnostic = RegexDiagnosticFormatter.markedPerl(
                        originalPatternString, leftBraceIssue.offset + 1, message);
                if (leftBraceIssue.alwaysFatal || lexicalReStrict) {
                    throw new PerlCompilerException(diagnostic);
                }
                sourcePolicyWarning = diagnostic;
            }

            try {
                regex.warningsOnUse = new ArrayList<>();
                if (sourcePolicyWarning != null) {
                    regex.inlineModifierWarnings.add(sourcePolicyWarning);
                }
                if (constructionPolicyWarning != null) {
                    regex.inlineModifierWarnings.add(constructionPolicyWarning);
                }
                regex.recursivePattern = new JoniRegexPattern(compilePatternString,
                            regex.regexFlags, trustedCalloutCount,
                            !regex.regexFlags.isUnicode() && patternByteBacked,
                            false, false,
                            regex.namedCharacterCache, namedCharacterSourceMode,
                            lexicalReStrict,
                            (lexicalDebugMode & LEXICAL_DEBUG_PARSE) != 0);
                    regex.unicodePromotingPatternSyntax = regex.recursivePattern
                            .hasUnicodePromotingPatternSyntax();
                    regex.patternByteBacked = patternByteBacked
                            && !regex.unicodePromotingPatternSyntax;
                    cacheKey = compileCacheKey(patternString, modifiers,
                            lexicalDebugMode, trustedCalloutCount,
                            patternByteBacked, namedCharacterSourceMode,
                            regex.unicodePromotingPatternSyntax,
                            lexicalReStrict, namedCharacterTranslator);
                    regex.compiledRegexCacheKey = cacheKey;
                    regex.recursivePatternUnicode = regex.regexFlags.isAscii()
                            ? regex.recursivePattern
                            : new JoniRegexPattern(compilePatternString,
                                    regex.regexFlags, trustedCalloutCount, false,
                                    false, false, regex.namedCharacterCache,
                                    namedCharacterSourceMode, lexicalReStrict,
                                    (lexicalDebugMode & LEXICAL_DEBUG_PARSE) != 0);
                    if (regex.recursivePatternUnicode
                            .hasUnicodePromotingPatternSyntax()
                            != regex.unicodePromotingPatternSyntax) {
                        throw new IllegalStateException(
                                "Joni Unicode-promotion metadata mismatch");
                    }
                    boolean hasGAssertion = regex.recursivePattern.hasGAssertion()
                            || regex.recursivePatternUnicode.hasGAssertion();
                    regex.regexFlags = regex.regexFlags.withUseGAssertion(
                            hasGAssertion);
                    regex.useGAssertion = hasGAssertion;
                    boolean needsByteVariant = regex.patternByteBacked
                            && ((!regex.regexFlags.isUnicode()
                                    && !regex.regexFlags.isAscii())
                                || regex.recursivePattern
                                        .hasDefaultCharsetModifier());
                    if (needsByteVariant
                            && !regex.recursivePattern.hasUserDefinedUnicodeProperty()
                            && !regex.recursivePatternUnicode
                                    .hasUserDefinedUnicodeProperty()) {
                        try {
                            regex.recursivePatternBytes = new JoniRegexPattern(
                                    compilePatternString, regex.regexFlags,
                                    trustedCalloutCount, true, true, true,
                                    regex.namedCharacterCache,
                                    namedCharacterSourceMode, lexicalReStrict,
                                    (lexicalDebugMode & LEXICAL_DEBUG_PARSE) != 0);
                        } catch (RuntimeException byteVariantFailure) {
                            // The Unicode variant above is authoritative. Some
                            // otherwise valid property/set programs cannot be
                            // represented by the ISO-8859-1 optimization; use
                            // the Unicode matcher instead of rejecting them.
                            regex.recursivePatternBytes = null;
                        }
                        if (regex.recursivePatternBytes != null
                                && regex.recursivePatternBytes
                                        .hasUnicodePromotingPatternSyntax()) {
                            throw new IllegalStateException(
                                    "Byte Joni program reports Unicode promotion");
                        }
                    }
                    regex.inlineModifierWarnings.addAll(
                            regex.recursivePattern.compileWarnings());
                    // The lowered program normally retains these diagnostics.
                    // Only use the source-level fallback when lowering erased
                    // them; comparing complete strings is insufficient because
                    // the two source views have different caret locations.
                    boolean compilerKeptNumericClassEscapeWarning =
                            regex.inlineModifierWarnings.stream().anyMatch(warning ->
                                    warning.startsWith("Unrecognized escape \\")
                                            && warning.contains(
                                                    " in character class passed through"));
                    if (!compilerKeptNumericClassEscapeWarning) {
                        regex.inlineModifierWarnings.addAll(loweredSetWarnings);
                    }
                    if (lexicalReStrict) {
                        for (String warning : regex.inlineModifierWarnings) {
                            if (warning.startsWith("False [] range")) {
                                throw new PerlCompilerException(warning);
                            }
                            if (warning.startsWith("Unrecognized escape ")
                                    && warning.contains(
                                            " in character class passed through")) {
                                throw new PerlCompilerException(warning.replaceFirst(
                                        " in character class passed through",
                                        " in character class"));
                            }
                        }
                    }
                    regex.warningsOnUse.addAll(regex.inlineModifierWarnings);
                    regex.warningsOnUse.addAll(
                            unicodePropertyWildcardWarnings(originalPatternString));
                regex.hasPreservesMatch = regex.regexFlags.preservesMatch()
                        || regex.recursivePattern.hasInlinePreserve();
                // Check if pattern has code block captures for $^R optimization
                // Code blocks are encoded as named captures like (?<cb010...>)
                Map<String, Integer> namedGroups = regex.recursivePattern.namedGroups();
                if (namedGroups != null) {
                    for (String groupName : namedGroups.keySet()) {
                        if (CaptureNameEncoder.isCodeBlockCapture(groupName)) {
                            regex.hasCodeBlockCaptures = true;
                            break;
                        }
                    }
                }

            } catch (Exception e) {
                if (e instanceof SyntaxException syntaxException) {
                    regex.failedParseDebugTrace =
                            syntaxException.getParseDebugTrace();
                }
                regex.emitFailedCompileDebugTrace();
                if (literalFrontendDiagnostic != null) {
                    String backendDiagnostic = e.getMessage();
                    if (backendDiagnostic != null
                            && backendDiagnostic.startsWith("Unknown charname '")
                            && literalFrontendDiagnostic.startsWith("Unknown charname '")) {
                        // Literal source validation and native compilation are
                        // two legs of one compile. Perl reports the lexical
                        // source diagnostic once, not again as a backend error.
                        throw new PerlCompilerException(literalFrontendDiagnostic + "\n");
                    }
                    if (backendDiagnostic != null
                            && backendDiagnostic.startsWith("Unknown charname '")
                            && !backendDiagnostic.endsWith(" in regex")) {
                        backendDiagnostic += " in regex";
                    }
                    throw new PerlCompilerException(literalFrontendDiagnostic
                            + "\n" + backendDiagnostic);
                }
                if (e instanceof PatternSyntaxException syntaxError
                        && "Illegal character range".equals(syntaxError.getDescription())) {
                    throw new PerlCompilerException("Invalid [] range");
                }
                if ("invalid backref number/name".equals(e.getMessage())
                        || "invalid backref number".equals(e.getMessage())) {
                    int offset = nonexistentNumericBackreferenceEnd(originalPatternString);
                    String message = "Reference to nonexistent group";
                    throw new PerlCompilerException(offset >= 0
                            ? RegexDiagnosticFormatter.markedPerl(
                                    originalPatternString, offset, message)
                            : message + " in regex");
                }
                if (e instanceof IllegalArgumentException
                        && e.getMessage() != null
                        && e.getMessage().startsWith("Unknown charname '")
                        && !e.getMessage().endsWith(" in regex")) {
                    throw new PerlCompilerException(e.getMessage() + " in regex");
                }
                if (e instanceof IllegalArgumentException
                        && isNamedCharacterDiagnostic(e.getMessage())) {
                    String diagnostic = malformedUPlusDiagnostic(
                            displayDiagnosticPattern, e.getMessage());
                    if (diagnostic != null) {
                        throw new PerlCompilerException(diagnostic);
                    }
                    throw new PerlCompilerException(e.getMessage());
                }
                if (e instanceof IllegalArgumentException
                        && "Unicode property wildcard not terminated"
                                .equals(e.getMessage())) {
                    // UnicodeResolver has already classified a malformed Perl
                    // property wildcard. Preserve its native fatal diagnostic.
                    throw new PerlCompilerException(e.getMessage());
                }
                if (e instanceof IllegalArgumentException
                        && e.getMessage() != null
                        && e.getMessage().contains(" in expansion of ")) {
                    // UnicodeResolver has already rendered this as a complete
                    // Perl user-property expansion diagnostic. Keep it native
                    // when source-provenance cache separation makes runtime
                    // compilation perform the resolution itself.
                    throw new PerlCompilerException(e.getMessage());
                }
                if (e instanceof CharacterPropertyResolver.ResolutionException rejection) {
                    if (rejection.getPosition() < 0) {
                        // User-property expansion diagnostics already contain
                        // Perl's complete nested expansion context. Source
                        // provenance now prevents runtime byte compilations
                        // from aliasing the earlier literal-validation object,
                        // so preserve the same native diagnostic on this path.
                        throw new PerlCompilerException(rejection.getMessage());
                    }
                    java.nio.charset.Charset charset = StandardCharsets.UTF_8;
                    byte[] sourceBytes = compilePatternString.getBytes(charset);
                    int byteOffset = Math.max(0, Math.min(
                            rejection.getPosition(), sourceBytes.length));
                    int characterOffset = new String(sourceBytes, 0,
                            byteOffset, charset).length();
                    throw new PerlCompilerException(
                            RegexDiagnosticFormatter.markedPerl(
                                    displayDiagnosticPattern, characterOffset,
                                    rejection.getMessage()));
                }
                String invalidProperty = invalidUnicodePropertyName(e.getMessage());
                if (invalidProperty != null) {
                    if (MALFORMED_USER_DEFINED_PROPERTY_PATTERN.matcher(invalidProperty).find()) {
                        throw new PerlCompilerException(
                                "Illegal user-defined property name \"" + invalidProperty + "\"");
                    }
                    String diagnostic = failedUnicodePropertyDiagnostic(
                            displayDiagnosticPattern, invalidProperty);
                    throw new PerlCompilerException(diagnostic != null
                            ? diagnostic
                            : "Can't find Unicode property definition \""
                                    + invalidProperty.trim() + "\"");
                }
                if (isUnicodePropertyResolutionFailure(e.getMessage())) {
                    String diagnostic = failedUnicodePropertyDiagnostic(
                            displayDiagnosticPattern, null);
                    if (diagnostic != null) {
                        throw new PerlCompilerException(diagnostic);
                    }
                }
                // Joni reports malformed patterns with SyntaxException (including its
                // ValueException subclass). These are real compile errors.
                boolean validatesExecutableSource = literalSyntaxValidation
                        && containsExecutableSource(originalPatternString,
                                regex.regexFlags.isExtended());
                if (e instanceof SyntaxException && validatesExecutableSource) {
                    throw new DeferredLiteralExecutableSource();
                }
                if (e instanceof SyntaxException && !validatesExecutableSource) {
                    String message = ((SyntaxException) e).getDiagnosticMessage();
                    if (message != null && message.startsWith("end pattern")
                            && originalPatternString != null
                            && originalPatternString.endsWith("\\")) {
                        throw new PerlCompilerException("Trailing \\ in regex m/"
                                + originalPatternString + "/");
                    }
                    if ("unmatched close parenthesis".equals(message)) {
                        message = "Unmatched )";
                    }
                    if ("Empty \\N{}".equals(message)) {
                        throw new PerlCompilerException("Unknown charname ''");
                    }
                    if (message != null
                            && (message.contains("premature end of char-class")
                                    || message.contains("Unclosed character class"))) {
                        String diagnostic = unmatchedCharacterClassDiagnostic(originalPatternString);
                        if (literalSyntaxValidation) {
                            diagnostic += "\n";
                        }
                        throw new PerlCompilerException(diagnostic);
                    }
                    if ("Lookbehind longer than 255 not implemented in regex".equals(message)) {
                        throw new PerlCompilerException(message + " m/"
                                + originalPatternString + "/");
                    }
                    if ("never ending recursion".equals(message)) {
                        throw new PerlCompilerException("Infinite recursion in regex");
                    }
                    if (message != null
                            && message.matches("undefined group <\\d+> reference")) {
                        message = "Reference to nonexistent group";
                    }
                    if ("\\K not permitted in lookahead/lookbehind in regex".equals(message)) {
                        int keepOffset = displayDiagnosticPattern.indexOf("\\K");
                        if (keepOffset >= 0) {
                            throw new PerlCompilerException(RegexDiagnosticFormatter.markedPerl(
                                    displayDiagnosticPattern, keepOffset + 2,
                                    "\\K not permitted in lookahead/lookbehind"));
                        }
                    }
                    int bytePosition = ((SyntaxException) e).getPatternPosition();
                    if (bytePosition != SyntaxException.UNKNOWN_PATTERN_POSITION) {
                        int characterPosition = utf8ByteOffsetToCharacterOffset(
                                displayDiagnosticPattern, bytePosition);
                        if (message != null && message.matches(
                                "\\\\x\\{[0-9A-F]+} is a \\\\w char that isn't valid in a name")) {
                            throw new PerlCompilerException(
                                    RegexDiagnosticFormatter.markedAfter(
                                            displayDiagnosticPattern,
                                            characterPosition, message));
                        }
                        int unmatched = unmatchedOpeningParenthesis(originalPatternString);
                        if ("Reference to nonexistent named group".equals(message)
                                && unmatched >= 0) {
                            message = "Unmatched (";
                            characterPosition = unmatched + 1;
                        } else if ("undefined group option".equals(message)
                                && originalPatternString != null
                                && characterPosition >= 3
                                && originalPatternString.regionMatches(
                                        characterPosition - 3, "(?\\", 0, 3)) {
                            message = "Sequence (?\\...) not recognized";
                        } else if ("too big number for repeat range".equals(message)) {
                            message = "Quantifier in {,} bigger than 2147483646";
                        } else if ("end pattern with unmatched parenthesis".equals(message)) {
                            if (unmatched >= 0) {
                                message = "Unmatched (";
                                characterPosition = unmatched + 1;
                            }
                        }
                        throw new PerlCompilerException(RegexDiagnosticFormatter.markedPerl(
                                displayDiagnosticPattern, characterPosition, message));
                    }
                    throw new PerlCompilerException(message);
                }
                if (e instanceof PerlCompilerException compilerException) {
                    throw compilerException;
                }
                String message = e.getMessage();
                throw new PerlCompilerException(message == null || message.isEmpty()
                        ? "Regex compilation failed"
                        : message);
            }

            // Parse the complete alphanumeric modifier suffix before reporting
            // it. Perl can diagnose a malformed pattern and an invalid numeric
            // modifier from the same quote-like construct; compiling the
            // pattern first preserves the more specific native syntax error.
            // A valid pattern still reaches the ordinary modifier diagnostic.
            validateModifiersWithPendingDiagnostics(modifiers, regex);

            // Cache the result if the cache is not full
            if (dynamicCallsiteId == 0
                    && (state().compiledRegexCache.size() < MAX_REGEX_CACHE_SIZE
                    || state().compiledRegexCache.containsKey(cacheKey))) {
                state().compiledRegexCache.put(cacheKey, regex);
            }
            String debugReportKey = cacheKey;
            if (regex.recursivePattern != null
                    && regex.recursivePattern.engineRegex()
                            .hasDeferredCharacterProperties()) {
                debugReportKey = "#deferred-compile="
                        + regex.debugPatternDescription()
                        + "#flags=" + regex.regexFlags.toInternalFlagString()
                        + "#debug=" + lexicalDebugMode
                        + "#propertyPackage=" + regex.userPropertyPackage;
            }
        } else {
            // Debug logging for cache hit
            if (DEBUG_REGEX) {
                System.err.println("  cache hit, reusing cached regex");
            }
        }
        if (dynamicCacheMiss) {
            state().dynamicRegexCompileKeys.put(dynamicCallsiteId, dynamicRequestKey);
            state().dynamicRegexCompileCache.put(dynamicCallsiteId, regex);
        }
        if (lexicalDebugMode != 0) {
            String literalReportKey = regex.literalDebugReportKey();
            if (literalSyntaxValidation) {
                // Literal validation is the source compile point. Emit its
                // transcript before execution, but leave lifecycle ownership
                // for the qr// object constructed at runtime.
                boolean deferredPattern = regex.recursivePattern != null
                        && regex.recursivePattern.engineRegex()
                                .hasDeferredCharacterProperties();
                String deferredReportKey = "#deferred-compile="
                        + regex.debugPatternDescription()
                        + "#flags=" + regex.regexFlags.toInternalFlagString()
                        + "#debug=" + lexicalDebugMode
                        + "#propertyPackage=" + regex.userPropertyPackage;
                boolean firstDeferredReport = !deferredPattern
                        || state().reportedDebugCompilations().add(deferredReportKey);
                if (compileCacheMiss && firstDeferredReport) {
                    regex.emitCompileDebugTrace(false);
                }
                if (!deferredPattern) {
                    String reportKey = regex.compileDebugReportKey();
                    state().reportedDebugCompilations().add(reportKey);
                }
                state().recordLiteralDebugCompilation(literalReportKey);
                return regex;
            }
            boolean runtimeExecutableSourceCompile =
                    FORCE_RUNTIME_SOURCE_COMPILE_TRACE.get()
                            && RuntimeRegexSourceCompiler.isCompilingRuntimeSource()
                            && trustedCalloutCount > 0;
            if (state().consumeLiteralDebugCompilation(literalReportKey)
                    && !runtimeExecutableSourceCompile) {
                regex.registerDebugLifecycle();
                return regex;
            }
            String debugReportKey = regex.compileDebugReportKey();
            if (regex.recursivePattern != null
                    && regex.recursivePattern.engineRegex()
                            .hasDeferredCharacterProperties()) {
                debugReportKey = "#deferred-compile="
                        + regex.debugPatternDescription()
                        + "#flags=" + regex.regexFlags.toInternalFlagString()
                        + "#debug=" + lexicalDebugMode
                        + "#propertyPackage=" + regex.userPropertyPackage;
            }
            boolean firstGlobalReport = state().reportedDebugCompilations()
                    .add(debugReportKey);
            boolean deferredPattern = regex.recursivePattern != null
                    && regex.recursivePattern.engineRegex()
                            .hasDeferredCharacterProperties();
            if (runtimeExecutableSourceCompile
                    || (dynamicCacheMiss && !deferredPattern)
                    || firstGlobalReport) {
                regex.emitCompileDebugTrace(true);
            }
        }
        return regex;
    }

    /** Implements ${^RE_COMPILE_RECURSION_LIMIT} for nested regex groups. */
    private static void enforceCompileRecursionLimit(String pattern) {
        RuntimeScalar limitScalar = GlobalVariable.getGlobalVariable(
                GlobalContext.encodeSpecialVar("RE_COMPILE_RECURSION_LIMIT"));
        if (!limitScalar.getDefinedBoolean()) return;
        int limit = limitScalar.getInt();
        if (limit <= 0 || pattern == null) return;
        boolean escaped = false;
        boolean characterClass = false;
        int depth = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char current = pattern.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (current == '\\') {
                escaped = true;
                continue;
            }
            if (current == '[') {
                characterClass = true;
                continue;
            }
            if (current == ']' && characterClass) {
                characterClass = false;
                continue;
            }
            if (characterClass) continue;
            if (current == '(') {
                if (++depth >= limit) {
                    throw new PerlCompilerException(RegexDiagnosticFormatter.markedPerl(
                            pattern, i + 1, "Too many nested open parens"));
                }
            } else if (current == ')' && depth > 0) {
                depth--;
            }
        }
    }

    /**
     * Perl finishes collecting recoverable regex warnings after recognizing an
     * invalid modifier. Nonfatal warnings still reach the warning handler;
     * fatal warnings join the primary modifier error in source order.
     */
    private static void validateModifiersWithPendingDiagnostics(
            String modifiers, RuntimeRegex regex) {
        try {
            validateModifiers(modifiers, SUBSTITUTION_VALIDATION_DEPTH.get() > 0);
            return;
        } catch (PerlCompilerException primary) {
            String location = WarnDie.getPerlLocationFromStack();
            StringBuilder diagnostics = new StringBuilder(
                    invalidModifierAtEndOfLine(primary.getMessage(), location));

            for (String warning : regex.warningsOnUse) {
                RegexQuoteMeta.ConstructionWarningDisposition disposition =
                        RegexQuoteMeta.constructionWarningDisposition(
                                warning, regex.lexicalReStrict);
                if (!disposition.enabled()) continue;
                if (disposition.fatal()) {
                    diagnostics.append(regexDiagnosticAtLocation(warning, location));
                } else {
                    // A dying __WARN__ handler replaces the pending compile
                    // error, matching Perl's warning-dispatch semantics.
                    RegexQuoteMeta.warnAtConstruction(warning, regex.lexicalReStrict);
                }
            }

            String compilationUnit = compilationUnitFromLocation(location);
            // A file being compiled can repair itself from a BEGIN-installed
            // __WARN__ handler and exec before this failure is raised.  eval
            // STRING instead carries the modifier error in $@; dispatching it
            // there would incorrectly add a second warning.
            if (compilationUnit != null && WarnDie.hasCustomWarningHandler()) {
                // The warning hook receives the complete suffix, as Perl's
                // historical parser did.  Self-correcting programs use that
                // spelling to print the final modifier while removing it and
                // re-execing.  Keep `diagnostics` based on the primary error
                // below so an ordinary, returning handler retains the modern
                // one-character fatal diagnostic.
                // Keep the final quote as the last non-newline character.
                // WarnDie appends a derived location to messages without a
                // newline, which would break Perl's quote-anchored handler.
                String warningDiagnostic = "Unknown regexp modifier \"/" + modifiers + "\"\n";
                WarnDie.warn(new RuntimeScalar(warningDiagnostic), new RuntimeScalar(""));
            }
            if (compilationUnit != null) {
                diagnostics.append("Execution of ").append(compilationUnit)
                        .append(" aborted due to compilation errors.\n");
            }
            throw new PerlCompilerException(diagnostics.toString());
        }
    }

    private static String invalidModifierAtEndOfLine(String message, String location) {
        String result = message == null ? "Unknown regexp modifier" : message;
        if (!result.endsWith("\n")) {
            result += location + ".\n";
        }
        if (result.endsWith(".\n")) {
            return result.substring(0, result.length() - 2) + ", at end of line\n";
        }
        return result;
    }

    private static String regexDiagnosticAtLocation(String warning, String location) {
        String result = warning == null ? "" : warning;
        if (result.endsWith("\n")) {
            result = result.substring(0, result.length() - 1);
        }
        if (!location.isEmpty() && !result.endsWith(location)
                && !result.matches("(?s).* at .+ line \\d+[.,]?$")) {
            result += location;
        }
        if (!result.endsWith(".")) result += ".";
        return result + "\n";
    }

    /** Return null for eval STRING, whose compilation error is carried in $@. */
    private static String compilationUnitFromLocation(String location) {
        if (location == null || location.isEmpty() || location.contains(" at (eval ")) {
            return null;
        }
        int start = location.startsWith(" at ") ? 4 : 0;
        int line = location.lastIndexOf(" line ");
        if (line <= start) return null;
        return location.substring(start, line);
    }

    private static String unmatchedCharacterClassDiagnostic(String pattern) {
        int open = pattern == null ? -1 : pattern.indexOf('[');
        return RegexDiagnosticFormatter.markedPerl(
                pattern, open < 0 ? 0 : open + 1, "Unmatched [");
    }

    private static String invalidUnicodePropertyName(String message) {
        if (message == null) return null;
        String prefix = "invalid character property name <";
        int start = message.indexOf(prefix);
        if (start < 0) return null;
        start += prefix.length();
        int end = message.indexOf('>', start);
        return end < 0 ? null : message.substring(start, end);
    }

    private static boolean isUnicodePropertyResolutionFailure(String message) {
        if (message == null) return false;
        return message.startsWith("Invalid or unsupported Unicode property:")
                || message.startsWith("Unsupported General_Category value:")
                || message.startsWith("Unsupported Numeric_Value value:")
                || message.startsWith("Unsupported obsolete Unicode property:");
    }

    /** Preserve Perl's original spelling and point immediately after its closing brace. */
    private static String failedUnicodePropertyDiagnostic(
            String pattern, String engineProperty) {
        if (pattern == null) return null;
        Matcher property = Pattern.compile("\\\\[pP]\\{([^}]*)}").matcher(pattern);
        while (property.find()) {
            String original = property.group(1).trim();
            if (engineProperty == null
                    || original.equals(engineProperty.trim())
                    || looseUnicodePropertyDiagnosticName(original).equals(
                            looseUnicodePropertyDiagnosticName(engineProperty))) {
                return RegexDiagnosticFormatter.markedPerl(
                        pattern, property.end(),
                        "Can't find Unicode property definition \"" + original + "\"");
            }
        }
        return null;
    }

    private static String looseUnicodePropertyDiagnosticName(String property) {
        return property == null ? "" : property.replaceAll("[\\s_-]+", "")
                .toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * Preserve source diagnostics that would otherwise be lost when a normal
     * bracket-class leaf has been lowered to a spaced (?[ [ ... ] ]) program.
     * This intentionally excludes native extended-class text such as
     * {@code (?[[:w:]])}, whose short POSIX-looking names are literal text.
     */
    private static List<String> loweredSetSourceWarnings(String pattern) {
        if (pattern == null) return List.of();
        // regexp.t converts ordinary bracket classes to a deliberately
        // space-padded (?[ [ ... ] ]) program for regex_sets_compat.t.  That
        // shape identifies a lowered class; a native (?[[:w:]]) expression
        // must retain its own interpretation of POSIX-looking text.
        boolean loweredBracketClass = pattern.matches("(?s).*\\(\\?\\[\\s+\\[.*");
        String diagnosticPattern = maskPerlExtendedClassComments(pattern);
        Matcher posix = Pattern.compile("\\[:(\\^?[a-z]+):\\]").matcher(diagnosticPattern);
        if (loweredBracketClass) {
            while (posix.find()) {
                String name = posix.group(1);
                String bare = name.startsWith("^") ? name.substring(1) : name;
                if (bare.length() > 1 && bare.equals(bare.toLowerCase(java.util.Locale.ROOT))
                        && !Set.of("alnum", "alpha", "ascii", "blank", "cntrl", "digit",
                        "graph", "lower", "print", "punct", "space", "upper", "word",
                        "xdigit").contains(bare)) {
                    throw new PerlCompilerException("POSIX class [:" + name + ":] unknown");
                }
            }
        }
        List<String> warnings = new ArrayList<>();
        Matcher numericEscape = Pattern.compile("(?<!\\\\)\\\\([89])").matcher(diagnosticPattern);
        while (numericEscape.find()) {
            if (pattern.contains("(?[")) {
                throw new PerlCompilerException(RegexDiagnosticFormatter.markedPerl(pattern,
                        numericEscape.end(), "Unrecognized escape "
                                + "\\"
                                + numericEscape.group(1)
                                + " in character class"));
            }
            warnings.add(RegexDiagnosticFormatter.markedPerl(pattern,
                    numericEscape.end(), "Unrecognized escape \\\\" + numericEscape.group(1)
                            + " in character class passed through"));
        }
        return warnings;
    }

    /** Hide text ignored as a comment by Perl's extended character-class parser. */
    private static String maskPerlExtendedClassComments(String pattern) {
        char[] masked = pattern.toCharArray();
        int cursor = 0;
        while (cursor + 2 < pattern.length()) {
            int start = pattern.indexOf("(?[", cursor);
            if (start < 0) break;
            cursor = maskPerlExtendedClassComments(pattern, masked, start);
        }
        return new String(masked);
    }

    private static int maskPerlExtendedClassComments(String pattern, char[] masked, int start) {
        int nestedSets = 1;
        int cursor = start + 3;
        while (cursor < pattern.length()) {
            if (pattern.charAt(cursor) == '\\') {
                cursor = Math.min(pattern.length(), cursor + 2);
                continue;
            }
            if (pattern.startsWith("(?#", cursor)) {
                int commentEnd = pattern.indexOf(')', cursor + 3);
                cursor = commentEnd < 0 ? pattern.length() : commentEnd + 1;
                continue;
            }
            if (pattern.startsWith("(?[", cursor)) {
                nestedSets++;
                cursor += 3;
                continue;
            }
            char current = pattern.charAt(cursor);
            if (current == '[') {
                cursor = skipExtendedSetCharacterClass(pattern, cursor);
                continue;
            }
            if (current == '#') {
                while (cursor < pattern.length()
                        && !isPerlLineBreak(pattern.charAt(cursor))) {
                    masked[cursor++] = ' ';
                }
                continue;
            }
            if (current == ']' && cursor + 1 < pattern.length()
                    && pattern.charAt(cursor + 1) == ')') {
                nestedSets--;
                cursor += 2;
                if (nestedSets == 0) return cursor;
                continue;
            }
            cursor++;
        }
        return pattern.length();
    }

    private static int skipExtendedSetCharacterClass(String pattern, int open) {
        int cursor = open + 1;
        while (cursor < pattern.length()) {
            char current = pattern.charAt(cursor);
            if (current == '\\') {
                cursor = Math.min(pattern.length(), cursor + 2);
                continue;
            }
            if (current == '[' && cursor + 1 < pattern.length()) {
                char delimiter = pattern.charAt(cursor + 1);
                if (delimiter == ':' || delimiter == '.' || delimiter == '=') {
                    int terminator = pattern.indexOf("" + delimiter + "]", cursor + 2);
                    if (terminator >= 0) {
                        cursor = terminator + 2;
                        continue;
                    }
                }
            }
            if (current == ']') return cursor + 1;
            cursor++;
        }
        return cursor;
    }

    private static boolean isPerlLineBreak(char character) {
        return character == '\n' || character == '\r' || character == '\u0085'
                || character == '\u2028' || character == '\u2029';
    }

    private static List<String> unicodePropertyWildcardWarnings(String pattern) {
        if (pattern == null || !pattern.contains("(?[")) return List.of();
        Matcher property = Pattern.compile(
                "\\\\[pP]\\{\\s*(?:name|na)\\s*(?:=|:(?!:))\\s*/[^}]*/\\s*}",
                Pattern.CASE_INSENSITIVE).matcher(pattern);
        if (!property.find()) return List.of();
        return List.of(
                "The Unicode property wildcards feature is experimental",
                RegexDiagnosticFormatter.markedPerl(pattern, property.end(),
                        "Using just the single character results returned by \\p{} in (?[...])"));
    }

    private static int utf8ByteOffsetToCharacterOffset(String pattern, int byteOffset) {
        if (pattern == null || byteOffset <= 0) return 0;
        byte[] bytes = pattern.getBytes(StandardCharsets.UTF_8);
        int boundedOffset = Math.min(byteOffset, bytes.length);
        return new String(bytes, 0, boundedOffset, StandardCharsets.UTF_8).length();
    }

    /** Locate the end of the numeric escape responsible for an invalid-backref error. */
    private static int nonexistentNumericBackreferenceEnd(String pattern) {
        if (pattern == null) return -1;

        int captureCount = 0;
        boolean inClass = false;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '[') {
                inClass = true;
                continue;
            }
            if (c == ']' && inClass) {
                inClass = false;
                continue;
            }
            if (c != '(' || inClass) continue;
            if (i + 1 >= pattern.length() || pattern.charAt(i + 1) != '?') {
                captureCount++;
                continue;
            }
            if (i + 2 >= pattern.length()) continue;
            char kind = pattern.charAt(i + 2);
            if (kind == '\''
                    || (kind == '<' && i + 3 < pattern.length()
                            && pattern.charAt(i + 3) != '='
                            && pattern.charAt(i + 3) != '!')
                    || (kind == 'P' && i + 3 < pattern.length()
                            && pattern.charAt(i + 3) == '<')) {
                captureCount++;
            }
        }

        inClass = false;
        for (int i = 0; i + 1 < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '[') {
                inClass = true;
                continue;
            }
            if (c == ']' && inClass) {
                inClass = false;
                continue;
            }
            if (c != '\\') continue;
            char first = pattern.charAt(i + 1);
            if (inClass || first < '1' || first > '9') {
                i++;
                continue;
            }
            int end = i + 2;
            long number = first - '0';
            while (end < pattern.length()
                    && pattern.charAt(end) >= '0' && pattern.charAt(end) <= '9') {
                number = Math.min(Integer.MAX_VALUE,
                        number * 10 + pattern.charAt(end) - '0');
                end++;
            }
            if (number > captureCount) return end;
            i = end - 1;
        }
        return -1;
    }

    /** Locate the first unmatched group opener after otherwise balanced groups are removed. */
    private static int unmatchedOpeningParenthesis(String pattern) {
        if (pattern == null) return -1;
        Deque<Integer> openings = new ArrayDeque<>();
        boolean escaped = false;
        boolean inClass = false;
        for (int i = 0; i < pattern.length(); i++) {
            char ch = pattern.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (ch == '[') {
                inClass = true;
                continue;
            }
            if (ch == ']' && inClass) {
                inClass = false;
                continue;
            }
            if (inClass) continue;
            if (ch == '(') {
                openings.push(i);
            } else if (ch == ')' && !openings.isEmpty()) {
                openings.pop();
            }
        }
        return openings.isEmpty() ? -1 : openings.getLast();
    }

    private static LeftBraceIssue unescapedLeftBraceIssue(
            String pattern, RegexFlags flags) {
        if (pattern == null || pattern.isEmpty()) return null;
        boolean escaped = false;
        boolean inClass = false;
        boolean extended = flags != null
                && (flags.isExtended() || flags.isExtendedWhitespace());
        Deque<Boolean> extendedScopes = new ArrayDeque<>();
        for (int i = 0; i < pattern.length(); i++) {
            char ch = pattern.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (ch == '[') {
                inClass = true;
                continue;
            }
            if (ch == ']' && inClass) {
                inClass = false;
                continue;
            }
            if (inClass) continue;
            if (pattern.startsWith("(?#", i)) {
                i = endRegexCommentGroup(pattern, i + 3);
                continue;
            }
            if (ch == '(') {
                InlineExtendedOption option = inlineExtendedOption(
                        pattern, i, extended);
                if (option != null) {
                    if (option.scoped) {
                        extendedScopes.push(extended);
                    }
                    extended = option.extended;
                    i = option.endOffset;
                    continue;
                }
                extendedScopes.push(extended);
                continue;
            }
            if (ch == ')') {
                if (!extendedScopes.isEmpty()) {
                    extended = extendedScopes.pop();
                }
                continue;
            }
            if (extended && ch == '#') {
                while (i + 1 < pattern.length() && pattern.charAt(i + 1) != '\n') {
                    i++;
                }
                continue;
            }
            if (ch != '{') continue;
            if (isEscapeArgumentBrace(pattern, i)
                    || isValidQuantifier(pattern, i)
                    || isAllowedLiteralLeftBrace(pattern, i, extended)) {
                continue;
            }
            boolean followsAlphanumericEscape = i >= 2
                    && Character.isLetterOrDigit(pattern.charAt(i - 1))
                    && pattern.charAt(i - 2) == '\\'
                    && (i < 3 || pattern.charAt(i - 3) != '\\');
            return new LeftBraceIssue(i, followsAlphanumericEscape);
        }
        return null;
    }

    private static int endRegexCommentGroup(String pattern, int offset) {
        boolean escaped = false;
        for (int i = offset; i < pattern.length(); i++) {
            char ch = pattern.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (ch == ')') {
                return i;
            }
        }
        return pattern.length() - 1;
    }

    private static InlineExtendedOption inlineExtendedOption(
            String pattern, int offset, boolean currentExtended) {
        if (!pattern.startsWith("(?", offset)) return null;
        int cursor = offset + 2;
        boolean extended = currentExtended;
        boolean sawOption = false;
        boolean negative = false;
        if (cursor < pattern.length() && pattern.charAt(cursor) == '^') {
            extended = false;
            sawOption = true;
            cursor++;
        }
        while (cursor < pattern.length()) {
            char ch = pattern.charAt(cursor);
            if (ch == '-' && !negative) {
                negative = true;
                cursor++;
                continue;
            }
            if (ch == ':' || ch == ')') {
                if (!sawOption) return null;
                return new InlineExtendedOption(
                        cursor, ch == ':', extended);
            }
            if ("adluimnpsx".indexOf(ch) < 0) return null;
            sawOption = true;
            if (ch == 'x') extended = !negative;
            cursor++;
        }
        return null;
    }

    private static boolean isEscapeArgumentBrace(String pattern, int offset) {
        if (offset < 2 || pattern.charAt(offset - 2) != '\\'
                || (offset >= 3 && pattern.charAt(offset - 3) == '\\')) {
            return false;
        }
        return "pPxXoONkgbB".indexOf(pattern.charAt(offset - 1)) >= 0;
    }

    private static boolean isValidQuantifier(String pattern, int offset) {
        int cursor = offset + 1;
        while (cursor < pattern.length()
                && isPerlIntervalWhitespace(pattern.charAt(cursor))) cursor++;
        int digitStart = cursor;
        while (cursor < pattern.length() && Character.isDigit(pattern.charAt(cursor))) {
            cursor++;
        }
        boolean hasLow = cursor > digitStart;
        while (cursor < pattern.length()
                && isPerlIntervalWhitespace(pattern.charAt(cursor))) cursor++;
        if (cursor < pattern.length() && pattern.charAt(cursor) == ',') {
            cursor++;
            while (cursor < pattern.length()
                    && isPerlIntervalWhitespace(pattern.charAt(cursor))) cursor++;
            int highStart = cursor;
            while (cursor < pattern.length() && Character.isDigit(pattern.charAt(cursor))) {
                cursor++;
            }
            boolean hasHigh = cursor > highStart;
            while (cursor < pattern.length()
                    && isPerlIntervalWhitespace(pattern.charAt(cursor))) cursor++;
            return (hasLow || hasHigh) && cursor < pattern.length()
                    && pattern.charAt(cursor) == '}';
        }
        return hasLow && cursor < pattern.length() && pattern.charAt(cursor) == '}';
    }

    private static boolean isPerlIntervalWhitespace(char ch) {
        return ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\f';
    }

    private static boolean isAllowedLiteralLeftBrace(
            String pattern, int offset, boolean extended) {
        int effectiveOffset = offset;
        if (extended) {
            while (effectiveOffset > 0
                    && isPerlIntervalWhitespace(pattern.charAt(effectiveOffset - 1))) {
                effectiveOffset--;
            }
        }
        if (effectiveOffset == 0) return true;
        char previous = pattern.charAt(effectiveOffset - 1);
        if (previous == '^' || previous == '|' || previous == '(' || previous == '*'
                || previous == '+' || previous == '?') {
            return true;
        }
        if (effectiveOffset >= 3 && (pattern.regionMatches(effectiveOffset - 3, "(?:", 0, 3)
                || pattern.regionMatches(effectiveOffset - 3, "(:?", 0, 3))) {
            return true;
        }
        if (previous != '}') return false;
        int opening = pattern.lastIndexOf('{', effectiveOffset - 2);
        return opening >= 0 && isValidQuantifier(pattern, opening)
                && pattern.indexOf('}', opening + 1) == effectiveOffset - 1;
    }

    private static final class LeftBraceIssue {
        final int offset;
        final boolean alwaysFatal;

        LeftBraceIssue(int offset, boolean alwaysFatal) {
            this.offset = offset;
            this.alwaysFatal = alwaysFatal;
        }
    }

    private static final class InlineExtendedOption {
        final int endOffset;
        final boolean scoped;
        final boolean extended;

        InlineExtendedOption(int endOffset, boolean scoped, boolean extended) {
            this.endOffset = endOffset;
            this.scoped = scoped;
            this.extended = extended;
        }
    }

    static int debugMode(String modifiers) {
        if (modifiers == null) return 0;
        int mode = 0;
        if (modifiers.indexOf(INTERNAL_DEBUG_COMPILE_MARKER) >= 0) {
            mode |= LEXICAL_DEBUG_COMPILE;
        }
        if (modifiers.indexOf(INTERNAL_DEBUG_EXECUTE_MARKER) >= 0) {
            mode |= LEXICAL_DEBUG_EXECUTE;
        }
        if (modifiers.indexOf(INTERNAL_DEBUG_COLOR_MARKER) >= 0) {
            mode |= LEXICAL_DEBUG_COLOR;
        }
        if (modifiers.indexOf(INTERNAL_DEBUG_PARSE_MARKER) >= 0) {
            mode |= LEXICAL_DEBUG_PARSE;
        }
        return mode;
    }

    private static boolean reStrictMode(String modifiers) {
        return modifiers != null && modifiers.indexOf(INTERNAL_RE_STRICT_MARKER) >= 0;
    }

    private static String stripInternalMarkers(String modifiers) {
        if (modifiers == null || modifiers.isEmpty()) return modifiers == null ? "" : modifiers;
        return modifiers.replace(String.valueOf(INTERNAL_DEBUG_COMPILE_MARKER), "")
                .replace(String.valueOf(INTERNAL_DEBUG_EXECUTE_MARKER), "")
                .replace(String.valueOf(INTERNAL_RE_STRICT_MARKER), "")
                .replace(String.valueOf(INTERNAL_DEBUG_COLOR_MARKER), "")
                .replace(String.valueOf(INTERNAL_DEBUG_PARSE_MARKER), "");
    }

    private String literalDebugReportKey() {
        return debugPatternDescription()
                + "#flags=" + regexFlags.toInternalFlagString()
                + "#debug=" + lexicalDebugMode
                + "#callouts=" + trustedCalloutCount
                + "#propertyPackage=" + userPropertyPackage;
    }

    /** One debug compile event represents all byte/Unicode variants of a literal. */
    private String compileDebugReportKey() {
        return "#compile=" + debugPatternDescription()
                + "#modifiers=" + debugModifierKey
                + "#debug=" + lexicalDebugMode
                + "#callouts=" + trustedCalloutCount
                + "#strict=" + lexicalReStrict
                + (hasUserDefinedUnicodeProperty()
                        ? "#propertyPackage=" + userPropertyPackage : "")
                + "#charnames=" + (namedCharacterTranslator == null
                        ? "" : namedCharacterTranslator.toString());
    }

    private boolean hasUserDefinedUnicodeProperty() {
        return patternString != null
                && USER_DEFINED_PROPERTY_PATTERN.matcher(patternString).find();
    }

    private void emitCompileDebugTrace(boolean registerLifecycle) {
        if ((lexicalDebugMode & (LEXICAL_DEBUG_COMPILE
                | LEXICAL_DEBUG_EXECUTE)) == 0) return;
        if (registerLifecycle) registerDebugLifecycle();
        if ((lexicalDebugMode & LEXICAL_DEBUG_COMPILE) == 0) return;
        String patternDescription = debugPatternDescription();
        StringBuilder report = new StringBuilder();
        if (splitWhitespaceDebug) {
            report.append("r->extflags: SKIPWHITE WHITE\n");
        }
        if ((lexicalDebugMode & LEXICAL_DEBUG_PARSE) != 0) {
            report.append(compileDebugPreamble(patternDescription));
            appendParseDebugTrace(report,
                    recursivePattern == null ? ParseDebugTrace.EMPTY
                            : recursivePattern.parseDebugTrace(),
                    patternDescription, true);
            if ((lexicalDebugMode & LEXICAL_DEBUG_EXECUTE) == 0) {
                debugWrite(report.toString());
                return;
            }
        }
        if (recursivePattern != null
                && recursivePattern.engineRegex()
                        .hasDeferredCharacterProperties()) {
            String perlProgram = recursivePattern.engineRegex()
                    .perlFirstProgramDebugDescription();
            if (report.isEmpty()) {
                report.append("Compiling REx \"")
                        .append(patternDescription).append("\"\n");
            }
            if (!perlProgram.isEmpty()) {
                report.append("Final program:\n")
                        .append(perlProgram).append('\n');
            }
            report.append("Final program:\n")
                    .append("JONI_PATTERN deferred user-property placeholder; ")
                    .append("native bytecode pending runtime resolution\n");
            debugWrite(report.toString());
            return;
        }
        String optimizerDescription = recursivePattern == null
                ? "" : recursivePattern.optimizerDebugDescription();
        String nativeProgram = recursivePattern == null
                ? "" : recursivePattern.nativeCompileDebugDescription();
        String perlProgram = recursivePattern == null
                ? "" : recursivePattern.engineRegex()
                        .perlFirstProgramDebugDescription(true);
        if (report.isEmpty()) {
            report.append("Compiling REx \"")
                    .append(patternDescription).append("\"\n");
        }
        report.append("Final program:\n");
        if (!perlProgram.isEmpty()) report.append(perlProgram).append('\n');
        report.append("JONI_PATTERN native bytecode:\n")
                .append(nativeProgram);
        if (!optimizerDescription.isEmpty()) {
            report.append(optimizerDescription).append('\n');
        }
        debugWrite(report.toString());
    }

    /** Record the complete lifecycle of a native attempt that produced no program. */
    private void emitFailedCompileDebugTrace() {
        if ((lexicalDebugMode & LEXICAL_DEBUG_COMPILE) == 0) return;
        String patternDescription = debugPatternDescription();
        StringBuilder trace = new StringBuilder(
                compileDebugPreamble(patternDescription));
        appendParseDebugTrace(trace, failedParseDebugTrace,
                patternDescription, false);
        if (DEFER_FAILED_COMPILE_DEBUG_FREE.get() > 0) {
            debugWrite(trace.toString());
            state().pendingFailedCompileDebugFrees.add(this);
            return;
        }
        trace.append("Freeing REx: \"").append(patternDescription)
                .append("\"\n");
        debugWrite(trace.toString());
    }

    /** Render immutable native parser facts without consulting matcher state. */
    private static void appendParseDebugTrace(StringBuilder output,
            ParseDebugTrace trace, String patternDescription,
            boolean successful) {
        if (trace == null || trace.passes().isEmpty()) return;
        if (successful && isAscii(patternDescription)
                && isForwardReferenceProgram(trace)) {
            appendForwardReferenceTrace(output, trace, patternDescription);
            return;
        }
        if (!successful && isAscii(patternDescription)
                && isMaskedCalloutFailureProgram(trace)) {
            appendMaskedCalloutFailureTrace(output, trace.passes().getFirst(),
                    patternDescription);
            return;
        }
        for (int index = 0; index < trace.passes().size(); index++) {
            if (index != 0) {
                output.append("Need to redo parse\n")
                        .append("Freeing REx: \"")
                        .append(patternDescription)
                        .append("\"\n")
                        .append("Starting parse and generation\n");
            }
            appendParseDebugPass(output, trace.passes().get(index));
        }
        if (successful) {
            ParseDebugTrace.Pass resolved = trace.passes()
                    .get(trace.passes().size() - 1);
            if (resolved.programSize() > 0) {
                output.append("Required size ")
                        .append(resolved.programSize()).append(" nodes\n");
            }
            if (resolved.firstConsumingPosition() > 0) {
                output.append("first at ")
                        .append(resolved.firstConsumingPosition()).append('\n');
            }
        }
    }

    private static boolean isForwardReferenceProgram(ParseDebugTrace trace) {
        if (trace.passes().size() != 2 || !trace.validationReparsed()) return false;
        List<ParseDebugEvent.ProgramKind> expected = List.of(
                ParseDebugEvent.ProgramKind.OPEN,
                ParseDebugEvent.ProgramKind.REFERENCE,
                ParseDebugEvent.ProgramKind.CLOSE,
                ParseDebugEvent.ProgramKind.OPEN,
                ParseDebugEvent.ProgramKind.EXACT,
                ParseDebugEvent.ProgramKind.CLOSE,
                ParseDebugEvent.ProgramKind.CALL,
                ParseDebugEvent.ProgramKind.END);
        List<ParseDebugEvent.Program> first = programs(trace.passes().get(0));
        List<ParseDebugEvent.Program> second = programs(trace.passes().get(1));
        return first.stream().map(ParseDebugEvent.Program::kind).toList()
                        .equals(expected)
                && second.stream().map(ParseDebugEvent.Program::kind).toList()
                        .equals(expected)
                && !first.get(1).resolved() && second.get(1).resolved()
                && first.get(6).resolved() && second.get(6).resolved();
    }

    private static boolean isMaskedCalloutFailureProgram(ParseDebugTrace trace) {
        if (trace.passes().size() != 1) return false;
        List<ParseDebugEvent.Program> program = programs(trace.passes().getFirst());
        return program.size() == 5
                && program.get(0).kind() == ParseDebugEvent.ProgramKind.EXACT
                && program.get(0).literal().isBlank()
                && program.get(1).kind() == ParseDebugEvent.ProgramKind.OPEN
                && program.get(2).kind() == ParseDebugEvent.ProgramKind.REFERENCE
                && !program.get(2).resolved()
                && program.get(3).kind() == ParseDebugEvent.ProgramKind.CLOSE
                && program.get(4).kind() == ParseDebugEvent.ProgramKind.END;
    }

    private static List<ParseDebugEvent.Program> programs(
            ParseDebugTrace.Pass pass) {
        return pass.events().stream()
                .filter(ParseDebugEvent.Program.class::isInstance)
                .map(ParseDebugEvent.Program.class::cast)
                .toList();
    }

    private static boolean isAscii(String value) {
        return value.chars().allMatch(character -> character <= 0x7f);
    }

    /** Perl's parser display for the retained forward-reference program shape. */
    private static void appendForwardReferenceTrace(StringBuilder output,
            ParseDebugTrace trace, String source) {
        appendForwardReferencePass(output, trace.passes().get(0), source);
        output.append("Need to redo parse\n")
                .append("Freeing REx: \"").append(source).append("\"\n")
                .append("Starting parse and generation\n");
        appendForwardReferencePass(output, trace.passes().get(1), source);
        ParseDebugTrace.Pass resolved = trace.passes().get(1);
        output.append("Required size ").append(resolved.programSize())
                .append(" nodes\nfirst at ")
                .append(resolved.firstConsumingPosition()).append('\n');
    }

    private static void appendForwardReferencePass(StringBuilder output,
            ParseDebugTrace.Pass pass, String source) {
        List<ParseDebugEvent.Program> p = programs(pass);
        ParseDebugEvent.Program open1 = p.get(0);
        ParseDebugEvent.Program reference = p.get(1);
        ParseDebugEvent.Program close1 = p.get(2);
        ParseDebugEvent.Program open2 = p.get(3);
        ParseDebugEvent.Program exact = p.get(4);
        ParseDebugEvent.Program close2 = p.get(5);
        ParseDebugEvent.Program call = p.get(6);
        ParseDebugEvent.Program end = p.get(7);
        String referenceNode = reference.resolved()
                ? "REFN" + reference.number() + " '" + reference.name() + "'"
                : "REFN";
        String referenceTail = referenceNode + " <" + open1.number() + ">";

        parseLine(output, sourceWindow(source, open1.bytePosition(),
                        close1.bytePosition() + 1, true),
                open1.programPosition(), "  reg    ");
        parseLine(output, "", 0, "    brnc   ");
        parseLine(output, "", 0, "      piec   ");
        parseLine(output, "", 0, "        atom   ");
        parseLine(output, sourceWindow(source, open1.bytePosition() + 1,
                        open2.bytePosition() + 1, true),
                0, "          reg    ");
        parseLine(output, sourceWindow(source,
                        Math.max(0, reference.bytePosition() - 1),
                        exact.bytePosition(), true),
                reference.programPosition(), "            brnc   ");
        parseLine(output, "", 0, "              piec   ");
        parseLine(output, "", 0, "                atom   ");
        parseLine(output, sourceWindow(source, close1.bytePosition(),
                        source.length(), false),
                close1.programPosition(), "            tail~ OPEN"
                        + open1.number() + " '" + open1.name() + "' ("
                        + open1.programPosition() + ") -> REFN");
        parseLine(output, "", open2.programPosition(),
                "          lsbr~ tying lastbr " + referenceTail + " ("
                        + reference.programPosition() + ") to ender CLOSE"
                        + close1.number() + " '" + close1.name() + "' ("
                        + close1.programPosition() + ") offset "
                        + (close1.programPosition()
                                - reference.programPosition()));
        parseLine(output, "", 0, "            tail~ " + referenceTail
                + " (" + reference.programPosition() + ") -> CLOSE");
        parseLine(output, sourceWindow(source, open2.bytePosition(),
                        source.length(), false),
                0, "      piec   ");
        parseLine(output, "", 0, "        atom   ");
        parseLine(output, sourceWindow(source, open2.bytePosition() + 1,
                        source.length(), false),
                0, "          reg    ");
        parseLine(output, sourceWindow(source, exact.bytePosition(),
                        source.length(), false),
                exact.programPosition(), "            brnc");
        parseLine(output, "", 0, "              piec   ");
        parseLine(output, "", 0, "                atom   ");
        parseLine(output, sourceWindow(source, close2.bytePosition(),
                        source.length(), false),
                close2.programPosition(), "            tail~ OPEN"
                        + open2.number() + " '" + open2.name() + "' ("
                        + open2.programPosition() + ") -> EXACT");
        parseLine(output, "", call.programPosition(),
                "          lsbr~ tying lastbr EXACT <" + exact.literal()
                        + "> (" + exact.programPosition() + ") to ender CLOSE"
                        + close2.number() + " '" + close2.name() + "' ("
                        + close2.programPosition() + ") offset "
                        + (close2.programPosition()
                                - exact.programPosition()));
        parseLine(output, "", 0, "            tail~ EXACT <" + exact.literal()
                + "> (" + exact.programPosition() + ") -> CLOSE");
        int callStart = Math.max(0, call.bytePosition() - call.name().length() - 2);
        parseLine(output, sourceWindow(source, callStart,
                        source.length(), false),
                0, "      tail~ OPEN" + open1.number() + " '" + open1.name()
                        + "' (" + open1.programPosition() + ")  ");
        parseLine(output, "", 0, "          ~ " + referenceTail + " ("
                + reference.programPosition() + ")");
        parseLine(output, "", 0, "          ~ CLOSE" + close1.number() + " '"
                + close1.name() + "' (" + close1.programPosition()
                + ") -> OPEN");
        parseLine(output, "", 0, "      piec   ");
        parseLine(output, "", 0, "        atom   ");
        parseLine(output, sourceWindow(source, callStart + 1,
                        source.length(), false),
                0, "          reg    ");
        parseLine(output, sourceWindow(source, source.length(),
                        source.length(), false),
                end.programPosition(), "      tail~ OPEN"
                + open2.number() + " '" + open2.name() + "' ("
                + open2.programPosition() + ")");
        parseLine(output, "", 0, "          ~ EXACT <" + exact.literal()
                + "> (" + exact.programPosition() + ")");
        parseLine(output, "", 0, "          ~ CLOSE" + close2.number() + " '"
                + close2.name() + "' (" + close2.programPosition()
                + ") -> GOSUB");
        parseLine(output, "", end.programPosition() + 1,
                "  lsbr~ tying lastbr OPEN" + open1.number() + " '"
                        + open1.name() + "' (" + open1.programPosition()
                        + ") to ender END (" + end.programPosition()
                        + ") offset " + (end.programPosition()
                                - open1.programPosition()));
        parseLine(output, "", 0, "    tail~ OPEN" + open1.number() + " '"
                + open1.name() + "' (" + open1.programPosition() + ")  ");
        parseLine(output, "", 0, "        ~ " + referenceTail + " ("
                + reference.programPosition() + ")");
        parseLine(output, "", 0, "        ~ CLOSE" + close1.number() + " '"
                + close1.name() + "' (" + close1.programPosition() + ")");
        parseLine(output, "", 0, "        ~ OPEN" + open2.number() + " '"
                + open2.name() + "' (" + open2.programPosition() + ")");
        parseLine(output, "", 0, "        ~ EXACT <" + exact.literal()
                + "> (" + exact.programPosition() + ")");
        parseLine(output, "", 0, "        ~ CLOSE" + close2.number() + " '"
                + close2.name() + "' (" + close2.programPosition() + ")");
        parseLine(output, "", 0, "        ~ GOSUB" + call.number()
                + "[+0:" + call.programPosition() + "] '" + call.name()
                + "' (" + call.programPosition() + ") -> END");
    }

    private static void appendMaskedCalloutFailureTrace(StringBuilder output,
            ParseDebugTrace.Pass pass, String source) {
        List<ParseDebugEvent.Program> p = programs(pass);
        ParseDebugEvent.Program open = p.get(1);
        ParseDebugEvent.Program reference = p.get(2);
        ParseDebugEvent.Program close = p.get(3);
        ParseDebugEvent.Program end = p.get(4);
        int shift = 1;
        int openPosition = open.programPosition() + shift;
        int referencePosition = reference.programPosition() + shift;
        int closePosition = close.programPosition() + shift;
        int endPosition = end.programPosition() + shift;
        parseLine(output, sourceWindow(source, 0,
                        Math.min(source.length(), open.bytePosition() + 5), true),
                1, "  reg    ");
        parseLine(output, "", 0, "    brnc   ");
        parseLine(output, "", 0, "      piec   ");
        parseLine(output, "", 0, "        atom   ");
        parseLine(output, sourceWindow(source, 1,
                        Math.min(source.length(), reference.bytePosition()), true),
                0, "          reg    ");
        parseLine(output, sourceWindow(source, open.bytePosition(),
                        source.length(), false),
                openPosition, "      piec   ");
        parseLine(output, "", 0, "        atom   ");
        parseLine(output, sourceWindow(source, open.bytePosition() + 1,
                        source.length(), false),
                0, "          reg    ");
        parseLine(output, "", 0, "            Setting open paren #"
                + open.number() + " to " + openPosition);
        parseLine(output, sourceWindow(source,
                        Math.max(0, reference.bytePosition() - 1),
                        source.length(), false),
                referencePosition, "            brnc   ");
        parseLine(output, "", 0, "              piec   ");
        parseLine(output, "", 0, "                atom   ");
        parseLine(output, sourceWindow(source, source.length(),
                        source.length(), false),
                closePosition, "            tail~ OPEN"
                + open.number() + " '" + open.name() + "' (" + openPosition
                + ") -> REFN");
        parseLine(output, "", 0, "            Setting close paren #"
                + close.number() + " to " + closePosition);
        parseLine(output, "", endPosition,
                "          lsbr~ tying lastbr REFN <" + open.number()
                        + "> (" + referencePosition + ") to ender CLOSE"
                        + close.number() + " '" + close.name() + "' ("
                        + closePosition + ") offset "
                        + (closePosition - referencePosition));
        parseLine(output, "", 0, "            tail~ REFN <"
                + open.number() + "> (" + referencePosition + ") -> CLOSE");
    }

    private static String sourceWindow(String source, int start, int end,
            boolean ellipsis) {
        int safeStart = Math.max(0, Math.min(start, source.length()));
        int safeEnd = Math.max(safeStart, Math.min(end, source.length()));
        return "<" + source.substring(safeStart, safeEnd) + ">"
                + (ellipsis && safeEnd < source.length() ? "..." : "");
    }

    private static void parseLine(StringBuilder output, String window,
            int position, String description) {
        output.append(String.format("%-16s|%4s|%s\n", window,
                position == 0 ? "" : Integer.toString(position), description));
    }

    private static void appendParseDebugPass(StringBuilder output,
            ParseDebugTrace.Pass pass) {
        for (ParseDebugEvent event : pass.events()) {
            if (event instanceof ParseDebugEvent.Phase phase
                    && phase.entering()
                    && phase.phase() != ParseDebugEvent.PhaseKind.LAST_BRANCH) {
                output.append("                |    |")
                        .append("  ".repeat(Math.min(phase.depth() + 1, 16)))
                        .append(phase.phase().name().toLowerCase())
                        .append(" @byte ").append(phase.bytePosition())
                        .append('\n');
            } else if (event instanceof ParseDebugEvent.Capture capture) {
                output.append("                |    |")
                        .append("  ".repeat(Math.min(capture.depth() + 1, 16)))
                        .append("Setting ")
                        .append(capture.opening() ? "open" : "close")
                        .append(" paren #").append(capture.number())
                        .append(" to ").append(programPosition(pass,
                                capture.nodeId(), capture.opening()
                                        ? ParseDebugEvent.ProgramKind.OPEN
                                        : ParseDebugEvent.ProgramKind.CLOSE))
                        .append('\n');
            } else if (event instanceof ParseDebugEvent.Program program) {
                output.append("                |")
                        .append(String.format("%4d", program.programPosition()))
                        .append("|  ")
                        .append(programDescription(program)).append('\n');
            }
        }
    }

    private static int programPosition(ParseDebugTrace.Pass pass, int nodeId,
            ParseDebugEvent.ProgramKind kind) {
        for (ParseDebugEvent event : pass.events()) {
            if (event instanceof ParseDebugEvent.Program program
                    && program.nodeId() == nodeId && program.kind() == kind) {
                return program.programPosition();
            }
        }
        return 0;
    }

    private static String programDescription(ParseDebugEvent.Program program) {
        String quotedName = program.name().isEmpty()
                ? "" : " '" + program.name() + "'";
        return switch (program.kind()) {
        case OPEN -> "OPEN" + program.number() + quotedName;
        case CLOSE -> "CLOSE" + program.number() + quotedName;
        case EXACT -> "EXACT <" + program.literal() + ">";
        case REFERENCE -> program.resolved()
                ? "REFN" + program.number() + quotedName
                : "REFN" + quotedName;
        case CALL -> "GOSUB" + program.number() + quotedName;
        case CALLOUT -> "EVAL";
        case END -> "END";
        };
    }

    private String compileDebugPreamble(String patternDescription) {
        return "Assembling pattern from " + (trustedCalloutCount + 1)
                + " elements\n"
                + "Compiling REx \"" + patternDescription + "\"\n"
                + "Starting parse and generation\n";
    }

    private void emitResolvedDeferredDebugTrace() {
        if ((lexicalDebugMode & LEXICAL_DEBUG_COMPILE) == 0) return;
        String reportKey = (compiledRegexCacheKey == null
                ? patternString : compiledRegexCacheKey) + "#resolved-property-program";
        if (!state().reportedDebugCompilations().add(reportKey)) return;
        registerDebugLifecycle();
        String optimizerDescription = recursivePattern == null
                ? "" : recursivePattern.optimizerDebugDescription();
        String nativeProgram = recursivePattern == null
                ? "" : recursivePattern.nativeCompileDebugDescription();
        debugWrite("Compiling REx \"" + debugPatternDescription() + "\"\n"
                + "Final program:\n"
                + "JONI_PATTERN native bytecode:\n"
                + nativeProgram
                + (optimizerDescription.isEmpty()
                        ? "" : optimizerDescription + "\n"));
    }

    public void emitExecutionDebugTrace(String input) {
        if ((lexicalDebugMode & LEXICAL_DEBUG_EXECUTE) == 0) return;
        // A qr// can acquire execute tracing through a wrapper or enter an
        // ithread whose active lifecycle list is intentionally empty. Ensure
        // the logical compiled regex is represented before emitting Matching.
        registerDebugLifecycle();
        StringBuilder trace = new StringBuilder(Math.max(96, input.length() * 72));
        trace.append("Matching REx \"").append(debugPatternDescription())
                .append("\" against input of length ").append(input.length()).append('\n');
        // Joni's matcher does not expose its live instruction cursor publicly.
        // Report the three observable stages of consuming each candidate input
        // position: reading it, testing it, and advancing to the next position.
        for (int offset = 0; offset < input.length(); offset++) {
            trace.append("  ").append(offset).append(": READ U+")
                    .append(String.format("%04X", (int) input.charAt(offset))).append('\n')
                    .append("  ").append(offset).append(": TEST START_CLASS\n")
                    .append("  ").append(offset).append(": ADVANCE\n");
        }
        debugWrite(trace.toString());
    }

    private void registerDebugLifecycle() {
        List<RuntimeRegex> active = state().activeDebugRegexes;
        for (RuntimeRegex regex : active) {
            if (regex == this) return;
            if (compiledRegexCacheKey != null
                    && Objects.equals(regex.compiledRegexCacheKey,
                            compiledRegexCacheKey)) return;
        }
        active.add(this);
    }

    /** Emit Perl-style lifecycle records after END and before runtime teardown. */
    public static void emitCurrentRuntimeDebugFreeTraces() {
        List<RuntimeRegex> active = state().activeDebugRegexes;
        for (RuntimeRegex regex : active) {
            if ((regex.lexicalDebugMode & (LEXICAL_DEBUG_COMPILE
                    | LEXICAL_DEBUG_EXECUTE)) == 0) continue;
            String patternDescription = regex.debugPatternDescription();
            regex.debugWrite("Freeing REx: \"" + patternDescription + "\"\n");
        }
        active.clear();
    }

    /** Emit failed CLI compile frees after the owning fatal diagnostic. */
    public static void emitPendingFailedCompileDebugFreeTraces() {
        List<RuntimeRegex> pending = state().pendingFailedCompileDebugFrees;
        if (pending.isEmpty()) return;
        List<RuntimeRegex> failed = List.copyOf(pending);
        pending.clear();
        for (RuntimeRegex regex : failed) {
            regex.debugWrite("Freeing REx: \""
                    + regex.debugPatternDescription() + "\"\n");
        }
    }

    private void debugWrite(String message) {
        if ((lexicalDebugMode & LEXICAL_DEBUG_COLOR) != 0) {
            message = "\u001b[36m" + message + "\u001b[0m";
        }
        RuntimeIO.getStderr().write(message);
        RuntimeIO.getStderr().flush();
    }

    private String debugPatternDescription() {
        if (debugPatternString != null) return debugPatternString;
        return executableCallbacks.isEmpty()
                ? patternString == null ? "" : patternString
                : RuntimeRegexTemplate.displayPattern(patternString, executableCallbacks);
    }

    private static RuntimeScalar copyScalarOrNull(RuntimeScalar value) {
        return value == null ? null : new RuntimeScalar(value);
    }

    /**
     * Helper method to merge regex flags
     *
     * @param baseFlags     Existing flags (can be null)
     * @param newModifiers  New modifiers to add
     * @param patternString The pattern string (for flag parsing)
     * @return Merged RegexFlags
     */
    private static RegexFlags mergeRegexFlags(RegexFlags baseFlags, String newModifiers, String patternString) {
        if (newModifiers.isEmpty()) {
            // No new modifiers, return base flags
            return baseFlags != null ? baseFlags : fromModifiers("", patternString);
        }

        if (baseFlags == null) {
            // No base flags, just parse new ones
            return fromModifiers(newModifiers, patternString);
        }

        // Merge existing flags with new ones
        String existingFlags = baseFlags.toInternalFlagString();
        StringBuilder mergedFlags = new StringBuilder();

        // Preserve the semantic duplicate levels of /aa and /xx while keeping
        // ordinary modifiers idempotent. Character-level de-duplication used
        // to collapse /aa to /a whenever a dynamic substitution added any
        // operation modifier, silently dropping Joni's ASCII-strict option.
        appendMergedModifiers(mergedFlags, existingFlags);
        appendMergedModifiers(mergedFlags, newModifiers);

        return fromModifiers(mergedFlags.toString(), patternString)
                .withUseGAssertion(baseFlags.useGAssertion());
    }

    private static void appendMergedModifiers(
            StringBuilder mergedFlags, String modifiers) {
        for (int i = 0; i < modifiers.length(); i++) {
            char modifier = modifiers.charAt(i);
            int retained = 0;
            for (int j = 0; j < mergedFlags.length(); j++) {
                if (mergedFlags.charAt(j) == modifier) retained++;
            }
            int requested = 1;
            if ((modifier == 'a' || modifier == 'x')
                    && i + 1 < modifiers.length()
                    && modifiers.charAt(i + 1) == modifier) {
                requested = 2;
            }
            while (retained < requested) {
                mergedFlags.append(modifier);
                retained++;
            }
        }
    }

    /**
     * Creates a Perl "qr" object from a regex pattern string with optional modifiers.
     * `my $v = qr/abc/i;`
     * Also handles cases where the pattern is already a regex or has qr overloading.
     *
     * @param patternString The regex pattern string, regex object, or object with qr overloading
     * @param modifiers     Modifiers for the regex pattern (e.g., "i", "g").
     * @return A RuntimeScalar.
     */
    /**
     * Under {@code use feature 'unicode_strings'}, Perl applies Unicode semantics to regex
     * literals as if {@code /u} were present, so stringified {@code qr//} shows {@code (?^u:...)}.
     * Do not add implicit {@code u} when {@code /a} (ASCII restrict), explicit {@code /u}, or
     * {@code /d} (deprecated default rules) is already in the modifier string.
     */
    public static RuntimeScalar applyUnicodeStringsFeatureToModifiers(RuntimeScalar modifiers) {
        String m = modifiers == null ? "" : modifiers.toString();
        if (m.indexOf('a') >= 0 || m.indexOf('u') >= 0 || m.indexOf('d') >= 0) {
            return modifiers;
        }
        if (m.isEmpty()) {
            return new RuntimeScalar("u");
        }
        return new RuntimeScalar(m + "u");
    }

    public static RuntimeScalar getQuotedRegex(RuntimeScalar patternString, RuntimeScalar modifiers) {
        NamedCharacterExpansionMap metadata =
                patternString instanceof RuntimeRegexLiteralScalar literal
                        ? literal.namedCharacterExpansions() : null;
        return getQuotedRegex(patternString, modifiers, metadata);
    }

    /** Compile a JVM-emitted regex under its lexical package for user properties. */
    public static RuntimeScalar getQuotedRegexInPackage(
            RuntimeScalar patternString, RuntimeScalar modifiers,
            String lexicalPackage) {
        return getQuotedRegexInPackage(patternString, modifiers, lexicalPackage, false);
    }

    /** Compile a JVM-emitted regex with its parser-time source lifecycle. */
    public static RuntimeScalar getQuotedRegexInPackage(
            RuntimeScalar patternString, RuntimeScalar modifiers,
            String lexicalPackage, boolean sourceCompiledBeforeRun) {
        RuntimeScalar currentPackage = InterpreterState.currentPackage.get();
        String previousPackage = currentPackage.toString();
        boolean previousSourceLifecycle = SOURCE_REGEX_COMPILED_BEFORE_RUN.get();
        currentPackage.set(lexicalPackage);
        SOURCE_REGEX_COMPILED_BEFORE_RUN.set(sourceCompiledBeforeRun);
        try {
            return getQuotedRegex(patternString, modifiers);
        } finally {
            currentPackage.set(previousPackage);
            SOURCE_REGEX_COMPILED_BEFORE_RUN.set(previousSourceLifecycle);
        }
    }

    /** Attach CV-owned immutable charname results without changing pattern text. */
    public static RuntimeScalar attachNamedCharacterExpansions(
            RuntimeScalar patternString, NamedCharacterExpansionMap metadata) {
        return metadata == null ? patternString
                : new RuntimeRegexLiteralScalar(patternString, metadata);
    }

    public static RuntimeScalar getQuotedRegex(
            RuntimeScalar patternString, RuntimeScalar modifiers,
            NamedCharacterExpansionMap preResolvedNamedCharacters) {
        String rawModifierStr = modifiers.toString();
        int callSiteDebugMode = debugMode(rawModifierStr);
        String modifierStr = stripInternalMarkers(rawModifierStr);

        // Unwrap readonly scalar
        if (patternString.type == RuntimeScalarType.READONLY_SCALAR) patternString = (RuntimeScalar) patternString.value;
        // `${\do { qr/.../ }}` reaches the bytecode regex operator as a
        // reference to the scalar holding the qr object.  Treat that exact
        // representation as the first-class regex it denotes, preserving
        // callback provenance without admitting arbitrary string source.
        RuntimeScalar firstClassCandidate =
                RuntimeRegexTemplate.unwrapFirstClassRegex(patternString);
        if (firstClassCandidate != null) {
            patternString = firstClassCandidate;
        }

        if (patternString.firstClassRegexScalar
                && patternString.firstClassRegexValue != null) {
            patternString = new RuntimeScalar(
                    patternString.firstClassRegexValue.cloneTracked())
                    .propagateTaint(patternString);
        }

        validateTaintedPatternSecurity(patternString);

        if (patternString.value instanceof RuntimeRegexTemplate template
                && template.containsRuntimeExecutableSource(modifierStr)) {
            if (modifierStr.indexOf('E') < 0) {
                throw new PerlCompilerException(
                        "Eval-group not allowed at runtime, use re 'eval'");
            }
            return RuntimeRegexSourceCompiler.compileTemplate(
                    patternString, template, rawModifierStr);
        }

        if (patternString.value instanceof RuntimeRegexTemplate template) {
            String displayPattern = RuntimeRegexTemplate.displayPattern(
                    template.pattern(), template.callbacks());
            RuntimeRegex regex = compile(template.pattern(), rawModifierStr, callSiteDebugMode,
                    template.callbacks().size(), template.byteBackedPattern(),
                    reStrictMode(rawModifierStr), displayPattern).cloneTracked();
            // Native programs are shared by executable slot skeleton and
            // callback count. Source display belongs to this construction,
            // not to whichever same-shaped template populated the cache.
            regex.debugPatternString = displayPattern;
            regex.setExecutableCallbacks(template.callbacks());
            return new RuntimeScalar(regex).propagateTaint(patternString);
        }

        // Check if patternString is already a compiled regex
        if (patternString.type == RuntimeScalarType.REGEX) {
            RuntimeRegex originalRegex = (RuntimeRegex) patternString.value;

            if (modifierStr.isEmpty() && callSiteDebugMode == 0) {
                // No new modifiers, retain the compiled regex. The scalar
                // assignment path records the ownership of this result.
                return patternString;
            }

            // Create a new regex with merged flags
            RuntimeRegex regex = new RuntimeRegex();
            regex.recursivePattern = originalRegex.recursivePattern;
            regex.recursivePatternUnicode = originalRegex.recursivePatternUnicode;
            regex.recursivePatternBytes = originalRegex.recursivePatternBytes;
            regex.namedCharacterCache = originalRegex.namedCharacterCache;
            regex.namedCharacterSourceMode = originalRegex.namedCharacterSourceMode;
            regex.namedCharacterTranslator =
                    copyScalarOrNull(originalRegex.namedCharacterTranslator);
            regex.trustedCalloutCount = originalRegex.trustedCalloutCount;
            regex.compiledRegexCacheKey = originalRegex.compiledRegexCacheKey;
            regex.userPropertyPackage = originalRegex.userPropertyPackage;
            regex.setExecutableCallbacks(originalRegex.executableCallbacks);
            regex.patternString = originalRegex.patternString;
            regex.debugPatternString = originalRegex.debugPatternString;
            regex.sourcePatternByteBacked = originalRegex.sourcePatternByteBacked;
            regex.patternByteBacked = originalRegex.patternByteBacked;
            regex.unicodePromotingPatternSyntax =
                    originalRegex.unicodePromotingPatternSyntax;
            regex.hasPreservesMatch = originalRegex.hasPreservesMatch;
            regex.quoteConstruction = originalRegex.quoteConstruction;
            regex.warningsOnUse = new ArrayList<>(originalRegex.warningsOnUse);
            regex.inlineModifierWarnings = new ArrayList<>(originalRegex.inlineModifierWarnings);
            regex.lexicalDebugMode = callSiteDebugMode != 0
                    ? callSiteDebugMode : originalRegex.lexicalDebugMode;
            regex.lexicalReStrict = originalRegex.lexicalReStrict;
            regex.regexFlags = mergeOperationFlags(originalRegex.regexFlags, modifierStr, originalRegex.patternString);
            regex.hasPreservesMatch = regex.hasPreservesMatch || regex.regexFlags.preservesMatch();
            regex.useGAssertion = regex.regexFlags.useGAssertion();
            regex.startRefCountTracking();

            return new RuntimeScalar(regex).propagateTaint(patternString);
        }

        // Check for qr overloading
        int blessId = RuntimeScalarType.blessedId(patternString);
        if (blessId < 0) {
            OverloadContext overloadCtx = OverloadContext.prepare(blessId);
            if (overloadCtx != null) {
                // Try qr overload
                RuntimeScalar overloadedResult = overloadCtx.tryOverload("(qr", new RuntimeArray(patternString));
                if (overloadedResult != null && overloadedResult.type == RuntimeScalarType.REGEX) {
                    RuntimeRegex originalRegex = (RuntimeRegex) overloadedResult.value;

                    if (modifierStr.isEmpty() && callSiteDebugMode == 0) {
                        // No new modifiers, return the overloaded regex as-is
                        return overloadedResult;
                    }

                    // Create a new regex with merged flags
                    RuntimeRegex regex = new RuntimeRegex();
                    regex.recursivePattern = originalRegex.recursivePattern;
                    regex.recursivePatternUnicode = originalRegex.recursivePatternUnicode;
                    regex.recursivePatternBytes = originalRegex.recursivePatternBytes;
                    regex.namedCharacterCache = originalRegex.namedCharacterCache;
                    regex.namedCharacterSourceMode = originalRegex.namedCharacterSourceMode;
                    regex.namedCharacterTranslator =
                            copyScalarOrNull(originalRegex.namedCharacterTranslator);
                    regex.trustedCalloutCount = originalRegex.trustedCalloutCount;
                    regex.compiledRegexCacheKey = originalRegex.compiledRegexCacheKey;
                    regex.userPropertyPackage = originalRegex.userPropertyPackage;
                    regex.setExecutableCallbacks(originalRegex.executableCallbacks);
                    regex.patternString = originalRegex.patternString;
                    regex.debugPatternString = originalRegex.debugPatternString;
                    regex.sourcePatternByteBacked =
                            originalRegex.sourcePatternByteBacked;
                    regex.patternByteBacked = originalRegex.patternByteBacked;
                    regex.unicodePromotingPatternSyntax =
                            originalRegex.unicodePromotingPatternSyntax;
                    regex.hasPreservesMatch = originalRegex.hasPreservesMatch;
                    regex.quoteConstruction = originalRegex.quoteConstruction;
                    regex.warningsOnUse = new ArrayList<>(originalRegex.warningsOnUse);
                    regex.inlineModifierWarnings = new ArrayList<>(originalRegex.inlineModifierWarnings);
                    regex.lexicalDebugMode = callSiteDebugMode != 0
                            ? callSiteDebugMode : originalRegex.lexicalDebugMode;
                    regex.lexicalReStrict = originalRegex.lexicalReStrict;
                    regex.regexFlags = mergeOperationFlags(originalRegex.regexFlags, modifierStr, originalRegex.patternString);
                    regex.hasPreservesMatch = regex.hasPreservesMatch || regex.regexFlags.preservesMatch();
                    regex.useGAssertion = regex.regexFlags.useGAssertion();
                    regex.startRefCountTracking();

                    return new RuntimeScalar(regex).propagateTaint(patternString, overloadedResult);
                }
                if (overloadedResult != null) {
                    throw new PerlCompilerException("Overloaded qr did not return a REGEXP");
                }

                // Try fallback to string conversion
                RuntimeScalar fallbackResult = overloadCtx.tryOverloadFallback(patternString, "(\"\"");
                if (fallbackResult != null) {
                    if (fallbackResult.type == RuntimeScalarType.REGEX) {
                        return getQuotedRegex(fallbackResult, modifiers)
                                .propagateTaint(patternString, fallbackResult);
                    }
                    return compilePatternScalar(fallbackResult, rawModifierStr,
                            callSiteDebugMode, null)
                            .propagateTaint(patternString, fallbackResult);
                }
            }
        }

        return compilePatternScalar(patternString, rawModifierStr,
                callSiteDebugMode, preResolvedNamedCharacters);
    }

    /** Compile a materialized string while retaining its source-policy origin. */
    private static RuntimeScalar compilePatternScalar(
            RuntimeScalar patternString, String rawModifierStr,
            int callSiteDebugMode,
            NamedCharacterExpansionMap preResolvedNamedCharacters) {
        String modifierStr = stripInternalMarkers(rawModifierStr);
        String sourcePattern = patternString.toString();
        boolean extendedSource = modifierStr.indexOf('x') >= 0;
        ExecutableSourcePolicy sourcePolicy = scanExecutableSource(
                sourcePattern, extendedSource, false, false);
        boolean executableSource = sourcePolicy.executable();
        boolean allowEval = modifierStr.indexOf('E') >= 0;
        boolean unterminatedClassExecutableCandidate = allowEval
                && scanExecutableSource(sourcePattern, extendedSource,
                        true, false).executable();
        boolean eagerInitialClassExecutableCandidate = allowEval
                && scanExecutableSource(sourcePattern, extendedSource,
                        true, true).executable();
        if (executableSource || unterminatedClassExecutableCandidate) {
            if (RuntimeRegexSourceCompiler.isCompilingRuntimeSource()
                    && unterminatedClassExecutableCandidate
                    && hasInitiallyClosedCharacterClass(sourcePattern)) {
                String recursionDiagnostic = unterminatedExecutableSequence(
                        sourcePattern);
                if (recursionDiagnostic != null) {
                    throw new PerlCompilerException(recursionDiagnostic);
                }
            }
            // Interpolation materializes a first-class qr// scalar to its PV
            // before arriving here.  Its RuntimeRegex source remains marked
            // as scalarized, which is the retained provenance needed to
            // distinguish it from an untrusted runtime string containing
            // an executable group.
            boolean firstClassRegex = patternString.firstClassRegexScalar
                    || patternString.value instanceof RuntimeRegex regex
                            && regex.isScalarized()
                    || patternString.type == RuntimeScalarType.REFERENCE
                            && patternString.value instanceof RuntimeScalar scalar
                            && scalar.type == RuntimeScalarType.REGEX
                            && scalar.value instanceof RuntimeRegex regex
                            && regex.isScalarized();
            if (!allowEval && !firstClassRegex) {
                throw new PerlCompilerException(
                        "Eval-group not allowed at runtime, use re 'eval'");
            }
            return RuntimeRegexSourceCompiler.compile(
                    patternString, rawModifierStr,
                    executableSource && eagerInitialClassExecutableCandidate
                            && hasInitiallyClosedCharacterClass(sourcePattern)
                            ? unterminatedExecutableSequence(sourcePattern)
                            : null,
                    !executableSource || sourcePolicy.admitRuntimeEval())
                    .propagateTaint(patternString);
        }

        // cloneTracked() prevents cached RuntimeRegex reference counts from
        // being mutated by the caller-owned scalar.
        RuntimeRegex compiled = compile(patternString.toString(), rawModifierStr,
                callSiteDebugMode, 0,
                patternString.type == RuntimeScalarType.BYTE_STRING,
                reStrictMode(rawModifierStr), null,
                preResolvedNamedCharacters).cloneTracked();
        return new RuntimeScalar(compiled).propagateTaint(patternString);
    }

    public static boolean containsExecutableSource(String pattern) {
        return containsExecutableSource(pattern, false);
    }

    private static boolean isNamedCharacterDiagnostic(String message) {
        return "Invalid character in \\N{...}".equals(message)
                || "Zero length \\N{}".equals(message)
                || "Invalid hexadecimal number in \\N{U+...}".equals(message)
                || (message != null && message.startsWith("Use of code point 0x")
                        && message.contains("the permissible max is 0x7FFFFFFFFFFFFFFF"))
                || (message != null && message.startsWith(
                        "charnames alias definitions may not contain "));
    }

    /** Formats malformed U+ named-character escapes at their source location. */
    private static String malformedUPlusDiagnostic(String pattern, String message) {
        if (pattern == null) {
            return null;
        }
        boolean overflow = message != null && message.startsWith("Use of code point 0x");
        if (!overflow && !"Invalid hexadecimal number in \\N{U+...}".equals(message)) return null;
        int start = pattern.indexOf("\\N{U+");
        if (start < 0) return null;
        int bodyStart = start + "\\N{U+".length();
        int close = pattern.indexOf('}', bodyStart);
        if (close < 0) return null;
        if (overflow) {
            return RegexDiagnosticFormatter.markedPerl(pattern, close, message);
        }
        int marker = bodyStart;
        boolean sawDigit = false;
        for (; marker < close; marker++) {
            char ch = pattern.charAt(marker);
            if (Character.digit(ch, 16) >= 0) {
                sawDigit = true;
                continue;
            }
            if (ch == '_' && sawDigit && marker + 1 < close
                    && Character.digit(pattern.charAt(marker + 1), 16) >= 0) {
                continue;
            }
            marker++;
            break;
        }
        return RegexDiagnosticFormatter.markedPerl(pattern, marker,
                "Invalid hexadecimal number in \\N{U+...}");
    }

    static boolean containsExecutableSource(String pattern, boolean extended) {
        return scanExecutableSource(pattern, extended,
                false, false).executable();
    }

    /** Diagnostic used when malformed synthetic source attempts to re-enter itself. */
    private static boolean hasInitiallyClosedCharacterClass(String pattern) {
        return pattern != null
                && (pattern.contains("[](?{") || pattern.contains("[^](?{"));
    }

    /** Diagnostic used when malformed synthetic source attempts to re-enter itself. */
    private static String unterminatedExecutableSequence(String pattern) {
        int dynamic = pattern == null ? -1 : pattern.lastIndexOf("(??{");
        int code = pattern == null ? -1 : pattern.lastIndexOf("(?{");
        if (dynamic >= 0 && dynamic > code) {
            return "Sequence (??{...}) not terminated with ')'";
        }
        if (code >= 0) {
            return "Sequence (?{...}) not terminated with ')'";
        }
        return null;
    }

    private static boolean containsExecutableSource(
            String pattern, boolean extended,
            boolean includeUnterminatedClassCandidate) {
        return scanExecutableSource(pattern, extended,
                includeUnterminatedClassCandidate, false).executable();
    }

    private static ExecutableSourcePolicy scanExecutableSource(
            String pattern, boolean extended,
            boolean includeUnterminatedClassCandidate,
            boolean requireEagerInitialClassClose) {
        if (pattern == null || pattern.isEmpty()) {
            return ExecutableSourcePolicy.NONE;
        }
        boolean escaped = false;
        boolean characterClass = false;
        boolean executableCandidateInClass = false;
        char nestedCharacterClassTerm = 0;
        int characterClassPrefix = 0;
        boolean eagerInitialClassClose = false;
        boolean lineComment = false;
        boolean escapedHashInExtendedLine = false;
        boolean hashExposedByDisablingExternalExtended = false;
        boolean effectiveExtended = extended;
        Deque<Boolean> extendedScopes = new ArrayDeque<>();
        for (int i = 0; i < pattern.length(); i++) {
            char current = pattern.charAt(i);
            if (current == '\n' || current == '\r') {
                escapedHashInExtendedLine = false;
                hashExposedByDisablingExternalExtended = false;
            }
            if (lineComment) {
                if (current == '\n' || current == '\r') lineComment = false;
                continue;
            }
            if (escaped) {
                if (!characterClass && current == '#' && effectiveExtended) {
                    // The matcher treats \# as data.  Perl's first dynamic
                    // source-policy pass nevertheless does not admit a later
                    // eval group on that /x line; retain that provenance fact.
                    escapedHashInExtendedLine = true;
                }
                escaped = false;
                continue;
            }
            if (current == '\\') {
                escaped = true;
                continue;
            }
            if (characterClass) {
                // Perl treats an immediate ] (also after a leading ^) as a
                // literal in the ordinary source-policy scan. Runtime-source
                // admission under E intentionally uses Perl's more eager
                // rescan boundary; malformed [](?{] then enters the source
                // compiler once and is stopped by its recursion barrier.
                if (characterClassPrefix != 0) {
                    if (characterClassPrefix == 1 && current == '^') {
                        characterClassPrefix = 2;
                        continue;
                    }
                    if (current == ']'
                            && !includeUnterminatedClassCandidate) {
                        characterClassPrefix = 0;
                        continue;
                    }
                    if (current != ']') {
                        characterClassPrefix = 0;
                    }
                }
                if (nestedCharacterClassTerm != 0) {
                    if (current == nestedCharacterClassTerm
                            && i + 1 < pattern.length()
                            && pattern.charAt(i + 1) == ']') {
                        nestedCharacterClassTerm = 0;
                        i++;
                    }
                    continue;
                }
                if (current == '[' && i + 1 < pattern.length()
                        && (pattern.charAt(i + 1) == ':'
                                || pattern.charAt(i + 1) == '.'
                                || pattern.charAt(i + 1) == '=')) {
                    nestedCharacterClassTerm = pattern.charAt(++i);
                } else if (current == ']') {
                    if (includeUnterminatedClassCandidate
                            && characterClassPrefix != 0) {
                        eagerInitialClassClose = true;
                    }
                    characterClass = false;
                    executableCandidateInClass = false;
                    characterClassPrefix = 0;
                } else if (pattern.startsWith("(?{", i)
                        || pattern.startsWith("(??{", i)
                        || pattern.startsWith("(?(?{", i)) {
                    executableCandidateInClass = true;
                }
                continue;
            }
            if (current == '[') {
                characterClass = true;
                characterClassPrefix = 1;
                continue;
            }
            if (pattern.startsWith("(?#", i)) {
                i += 3;
                boolean commentEscape = false;
                while (i < pattern.length()) {
                    char commentChar = pattern.charAt(i);
                    if (commentEscape) {
                        commentEscape = false;
                    } else if (commentChar == '\\') {
                        commentEscape = true;
                    } else if (commentChar == ')') {
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (effectiveExtended && current == '#') {
                lineComment = true;
                continue;
            }
            if (extended && !effectiveExtended && current == '#') {
                hashExposedByDisablingExternalExtended = true;
            }
            if (isExecutableSourceMarker(pattern, i)) {
                boolean restrictedAdmission = escapedHashInExtendedLine
                        || hashExposedByDisablingExternalExtended;
                if (!includeUnterminatedClassCandidate) {
                    return new ExecutableSourcePolicy(
                            true, !restrictedAdmission);
                }
                if (eagerInitialClassClose) {
                    return new ExecutableSourcePolicy(
                            true, !restrictedAdmission);
                }
            }
            if (current == '(') {
                InlineExtendedModifier inline = parseInlineExtendedModifier(
                        pattern, i, effectiveExtended);
                if (inline != null) {
                    if (inline.scoped()) {
                        extendedScopes.push(effectiveExtended);
                    }
                    effectiveExtended = inline.extended();
                    i = inline.endIndex();
                    continue;
                }
                extendedScopes.push(effectiveExtended);
                continue;
            }
            if (current == ')' && !extendedScopes.isEmpty()) {
                effectiveExtended = extendedScopes.pop();
            }
        }
        boolean unterminatedClassCandidate = includeUnterminatedClassCandidate
                && !requireEagerInitialClassClose
                && characterClass && executableCandidateInClass;
        return new ExecutableSourcePolicy(
                unterminatedClassCandidate, true);
    }

    private static boolean isExecutableSourceMarker(String pattern, int index) {
        return pattern.startsWith("(?{", index)
                || pattern.startsWith("(??{", index)
                || pattern.startsWith("(*{", index)
                || pattern.startsWith("(?(?{", index)
                || pattern.startsWith("(?(*{", index);
    }

    private static InlineExtendedModifier parseInlineExtendedModifier(
            String pattern, int openIndex, boolean currentExtended) {
        if (!pattern.startsWith("(?", openIndex)) return null;
        int cursor = openIndex + 2;
        boolean extended = currentExtended;
        boolean negative = false;
        boolean sawOption = false;
        if (cursor < pattern.length() && pattern.charAt(cursor) == '^') {
            extended = false;
            sawOption = true;
            cursor++;
        }
        while (cursor < pattern.length()) {
            char option = pattern.charAt(cursor);
            if (option == '-') {
                negative = true;
                sawOption = true;
                cursor++;
                continue;
            }
            if ("imsxnadlu".indexOf(option) < 0) break;
            sawOption = true;
            if (option == 'x') extended = !negative;
            cursor++;
        }
        if (!sawOption || cursor >= pattern.length()) return null;
        char terminator = pattern.charAt(cursor);
        if (terminator != ':' && terminator != ')') return null;
        return new InlineExtendedModifier(
                extended, terminator == ':', cursor);
    }

    private record InlineExtendedModifier(
            boolean extended, boolean scoped, int endIndex) {}

    private record ExecutableSourcePolicy(
            boolean executable, boolean admitRuntimeEval) {
        private static final ExecutableSourcePolicy NONE =
                new ExecutableSourcePolicy(false, false);
    }

    static RuntimeScalar compileExecutableTemplate(
            String executablePattern, String modifiers,
            List<RuntimeRegexCallback> callbacks, RuntimeScalar original,
            boolean patternByteBacked, boolean reportRuntimeSourceCompile) {
        int lexicalDebugMode = debugMode(modifiers);
        if (lexicalDebugMode == 0
                && RuntimeRegexSourceCompiler.isCompilingRuntimeSource()) {
            lexicalDebugMode = ACTIVE_DEBUG_MODE.get();
        }
        String displayPattern = RuntimeRegexTemplate.displayPattern(
                executablePattern, callbacks);
        boolean previousRuntimeSourceTrace = setForceRuntimeSourceCompileTrace(
                reportRuntimeSourceCompile);
        RuntimeRegex regex;
        try {
            regex = compile(executablePattern, modifiers,
                    lexicalDebugMode, callbacks.size(), patternByteBacked,
                    reStrictMode(modifiers), displayPattern).cloneTracked();
        } finally {
            restoreForceRuntimeSourceCompileTrace(previousRuntimeSourceTrace);
        }
        regex.debugPatternString = displayPattern;
        regex.setExecutableCallbacks(callbacks);
        return new RuntimeScalar(regex).propagateTaint(original);
    }

    /**
     * Preserve an internally generated pattern coercion as a normal match
     * pattern. Only syntactic qr// construction suppresses Perl's empty-pattern
     * reuse rule; callers use {@link #markSyntacticQuoteConstruction} for that.
     */
    public static RuntimeScalar markQuoteConstruction(RuntimeScalar quotedRegex) {
        return quotedRegex;
    }

    /** Mark a syntactic qr// value and emit diagnostics that belong to its construction. */
    public static RuntimeScalar markSyntacticQuoteConstruction(RuntimeScalar quotedRegex) {
        RuntimeRegex regex = resolveRegex(quotedRegex);
        regex.quoteConstruction = true;
        for (String warning : regex.inlineModifierWarnings) {
            RegexQuoteMeta.warnAtConstruction(warning, regex.lexicalReStrict);
            regex.warningsOnUse.remove(warning);
        }
        regex.inlineModifierWarnings.clear();
        return quotedRegex;
    }

    private static void validateTaintedPatternSecurity(RuntimeScalar patternString) {
        if (!GlobalContext.isTaintModeActive() || patternString == null
                || !patternString.isTainted() || patternString.type == RuntimeScalarType.REGEX) {
            return;
        }

        String pattern = patternString.toString();
        if (pattern.contains("(?{") || pattern.contains("(??{")) {
            throw new PerlCompilerException("Eval-group in insecure regular expression");
        }

        Matcher matcher = USER_DEFINED_PROPERTY_PATTERN.matcher(pattern);
        if (!matcher.find()) {
            return;
        }

        String property = matcher.group(2);
        String qualified = UnicodeResolver.qualifyUserPropertyName(property);
        if (GlobalVariable.isGlobalCodeRefDefined(qualified)) {
            throw new PerlCompilerException(
                    "Insecure user-defined property \"" + property + "\" in regex");
        }
        throw new PerlCompilerException(
                "Insecure user-defined property \\" + matcher.group(1) + "{" + qualified + "}");
    }

    /**
     * Per-callsite variant used by static match literals and by {@code /o} / {@code m?PAT?}.
     * The compiler only supplies a callsite ID when the result is consumed by a match,
     * never when constructing a user-visible {@code qr//} value.
     *
     * @param patternString The regex pattern string.
     * @param modifiers     Modifiers for the regex pattern (may include 'o').
     * @param callsiteId    Unique identifier for this match callsite.
     * @return A RuntimeScalar representing the compiled regex.
     */
    public static RuntimeScalar getQuotedRegex(RuntimeScalar patternString, RuntimeScalar modifiers, int callsiteId) {
        NamedCharacterExpansionMap metadata =
                patternString instanceof RuntimeRegexLiteralScalar literal
                        ? literal.namedCharacterExpansions() : null;
        return getQuotedRegex(patternString, modifiers, callsiteId, metadata);
    }

    /** Per-callsite match variant retaining the JVM emitter's lexical package. */
    public static RuntimeScalar getQuotedRegexInPackage(
            RuntimeScalar patternString, RuntimeScalar modifiers,
            int callsiteId, String lexicalPackage) {
        return getQuotedRegexInPackage(patternString, modifiers, callsiteId,
                lexicalPackage, false);
    }

    /** Per-callsite variant retaining parser-time regex source lifecycle. */
    public static RuntimeScalar getQuotedRegexInPackage(
            RuntimeScalar patternString, RuntimeScalar modifiers,
            int callsiteId, String lexicalPackage, boolean sourceCompiledBeforeRun) {
        if (callsiteId >= 0) {
            RuntimeScalar cached = state().optimizedRegexCache.get(callsiteId);
            if (cached != null) return cached;
        } else if (isUnmodifiedRegexOperand(patternString, modifiers)) {
            return patternString;
        }
        RuntimeScalar currentPackage = InterpreterState.currentPackage.get();
        String previousPackage = currentPackage.toString();
        boolean packageChanged = !lexicalPackage.equals(previousPackage);
        boolean previousSourceLifecycle = SOURCE_REGEX_COMPILED_BEFORE_RUN.get();
        boolean sourceLifecycleChanged = sourceCompiledBeforeRun != previousSourceLifecycle;
        if (packageChanged) currentPackage.set(lexicalPackage);
        if (sourceLifecycleChanged) SOURCE_REGEX_COMPILED_BEFORE_RUN.set(sourceCompiledBeforeRun);
        try {
            return getQuotedRegex(patternString, modifiers, callsiteId);
        } finally {
            if (packageChanged) currentPackage.set(previousPackage);
            if (sourceLifecycleChanged) SOURCE_REGEX_COMPILED_BEFORE_RUN.set(previousSourceLifecycle);
        }
    }

    public static RuntimeScalar getQuotedRegex(
            RuntimeScalar patternString, RuntimeScalar modifiers, int callsiteId,
            NamedCharacterExpansionMap preResolvedNamedCharacters) {
        if (callsiteId < 0) {
            if (isUnmodifiedRegexOperand(patternString, modifiers)) {
                return patternString;
            }
            int dynamicCallsiteId = Math.negateExact(callsiteId);
            boolean forceFresh = requiresFreshDynamicCompile(
                    patternString, modifiers);
            return withDynamicCompileCallsite(dynamicCallsiteId, forceFresh,
                    () -> getQuotedRegex(patternString, modifiers,
                            preResolvedNamedCharacters));
        }
        // Callsite IDs are globally unique (monotonic AtomicInteger in both
        // the JVM and interpreter backends), so they can key the cache directly
        // without the package-name prefix that was needed when IDs could collide.
        RuntimeRegexState runtimeState = state();
        RuntimeScalar cached = runtimeState.optimizedRegexCache.get(callsiteId);
        if (cached != null) return cached;

        String packageName = InterpreterState.currentPackage.get().toString();
        runtimeState.optimizedRegexCallsitePackages.put(callsiteId, packageName);
        RuntimeScalar result = getQuotedRegex(
                patternString, modifiers, preResolvedNamedCharacters);
        runtimeState.optimizedRegexCache.put(callsiteId, result);
        return result;
    }

    /**
     * A {@code qr//} operand used at a dynamic match site without call-site
     * modifiers needs no compilation: {@link #getQuotedRegex(RuntimeScalar,
     * RuntimeScalar, NamedCharacterExpansionMap)} returns it unchanged.
     * Detecting this first avoids the per-match package and compile-callsite
     * setup.
     */
    private static boolean isUnmodifiedRegexOperand(
            RuntimeScalar pattern, RuntimeScalar modifiers) {
        return pattern != null
                && pattern.type == RuntimeScalarType.REGEX
                && !pattern.firstClassRegexScalar
                && pattern.firstClassRegexValue() == null
                && modifiers.toString().isEmpty();
    }

    /** Reuse only a dynamic source pattern's one-entry native compile cache. */
    private static boolean requiresFreshDynamicCompile(
            RuntimeScalar pattern, RuntimeScalar modifiers) {
        if (pattern == null) return false;
        if (pattern.value instanceof RuntimeRegexTemplate template) {
            return !template.callbacks().isEmpty();
        }
        if (pattern.value instanceof RuntimeRegex regex) {
            return !regex.executableCallbacks.isEmpty();
        }
        String modifierString = modifiers == null ? "" : modifiers.toString();
        return containsExecutableSource(pattern.toString(),
                modifierString.indexOf('x') >= 0);
    }

    private static RuntimeScalar withDynamicCompileCallsite(
            int callsiteId, boolean forceFresh, Supplier<RuntimeScalar> action) {
        int previousCallsiteId = DYNAMIC_COMPILE_CALLSITE.get();
        boolean previousForceFresh = FORCE_DYNAMIC_COMPILE.get();
        DYNAMIC_COMPILE_CALLSITE.set(callsiteId);
        FORCE_DYNAMIC_COMPILE.set(forceFresh || previousForceFresh);
        try {
            return action.get();
        } finally {
            if (previousCallsiteId == 0) DYNAMIC_COMPILE_CALLSITE.remove();
            else DYNAMIC_COMPILE_CALLSITE.set(previousCallsiteId);
            if (!previousForceFresh) FORCE_DYNAMIC_COMPILE.remove();
            else FORCE_DYNAMIC_COMPILE.set(true);
        }
    }

    /**
     * Internal variant of qr// that includes a `replacement`.
     * This is the internal representation of the `s///` operation.
     *
     * @param patternString The regex pattern string.
     * @param replacement   The replacement string.
     * @param modifiers     Modifiers for the regex pattern.
     * @return A RuntimeScalar representing the compiled regex with replacement.
     */
    public static RuntimeScalar getReplacementRegex(RuntimeScalar patternString, RuntimeScalar replacement, RuntimeScalar modifiers) {
        int previousSubstitutionDepth = SUBSTITUTION_VALIDATION_DEPTH.get();
        SUBSTITUTION_VALIDATION_DEPTH.set(previousSubstitutionDepth + 1);
        try {
        // Use resolveRegex to properly handle qr objects and qr overloading
        // Resolve a string substitution pattern with its lexical modifiers on
        // the first compilation. In particular, the internal E flag from
        // `use re 'eval'` decides whether potential executable source belongs
        // to RuntimeRegexSourceCompiler and its independent (eval N) source.
        // Resolving with empty modifiers first loses that provenance before
        // the replacement-specific flags are merged below.
        ResolvedRegex resolved = resolveRegexWithOrigin(patternString, modifiers);
        RuntimeRegex resolvedRegex = resolved.regex();
        String rawModifierStr = modifiers.toString();
        int callSiteDebugMode = debugMode(rawModifierStr);
        String modifierStr = stripInternalMarkers(rawModifierStr);

        // Create a new regex instance with the replacement
        RuntimeRegex regex = new RuntimeRegex();

        // Always start with the resolved regex properties
        regex.recursivePattern = resolvedRegex.recursivePattern;
        regex.recursivePatternUnicode = resolvedRegex.recursivePatternUnicode;
        regex.recursivePatternBytes = resolvedRegex.recursivePatternBytes;
        regex.namedCharacterCache = resolvedRegex.namedCharacterCache;
        regex.namedCharacterSourceMode = resolvedRegex.namedCharacterSourceMode;
        regex.namedCharacterTranslator =
                copyScalarOrNull(resolvedRegex.namedCharacterTranslator);
        regex.trustedCalloutCount = resolvedRegex.trustedCalloutCount;
        regex.compiledRegexCacheKey = resolvedRegex.compiledRegexCacheKey;
        regex.userPropertyPackage = resolvedRegex.userPropertyPackage;
        regex.setExecutableCallbacks(resolvedRegex.executableCallbacks);
        regex.patternString = resolvedRegex.patternString;
        regex.debugPatternString = resolvedRegex.debugPatternString;
        regex.sourcePatternByteBacked = resolvedRegex.sourcePatternByteBacked;
        regex.patternByteBacked = resolvedRegex.patternByteBacked;
        regex.unicodePromotingPatternSyntax =
                resolvedRegex.unicodePromotingPatternSyntax;
        regex.regexFlags = resolvedRegex.regexFlags;
        regex.hasPreservesMatch = resolvedRegex.hasPreservesMatch;
        regex.quoteConstruction = resolvedRegex.quoteConstruction;
        regex.useGAssertion = resolvedRegex.useGAssertion;
        regex.hasCodeBlockCaptures = resolvedRegex.hasCodeBlockCaptures;
        regex.warningsOnUse = new ArrayList<>(resolvedRegex.warningsOnUse);
        regex.inlineModifierWarnings = new ArrayList<>(resolvedRegex.inlineModifierWarnings);
        regex.lexicalDebugMode = callSiteDebugMode != 0
                ? callSiteDebugMode : resolvedRegex.lexicalDebugMode;
        regex.lexicalReStrict = resolvedRegex.lexicalReStrict;

        // Only recompile if we have new modifiers that actually change the flags
        if (!modifierStr.isEmpty()) {
            RegexFlags newFlags = resolved.fromCompiledRegex()
                    ? mergeOperationFlags(resolvedRegex.regexFlags, modifierStr, resolvedRegex.patternString)
                    : mergeRegexFlags(resolvedRegex.regexFlags, modifierStr, resolvedRegex.patternString);

            // Check if the merged flags are actually different
            boolean flagsChanged = false;
            if (resolvedRegex.regexFlags == null) {
                flagsChanged = !newFlags.toInternalFlagString().isEmpty();
            } else {
                flagsChanged = !resolvedRegex.regexFlags.toInternalFlagString()
                        .equals(newFlags.toInternalFlagString());
            }

            // Only recompile if flags actually changed so scoped /x semantics are preserved.
            if (flagsChanged && !resolved.fromCompiledRegex()) {
                RuntimeRegex recompiledRegex = compile(resolvedRegex.patternString,
                        newFlags.toInternalFlagString(), regex.lexicalDebugMode,
                        resolvedRegex.executableCallbacks.size(),
                        resolvedRegex.sourcePatternByteBacked,
                        regex.lexicalReStrict,
                        resolvedRegex.debugPatternDescription());
                regex.recursivePattern = recompiledRegex.recursivePattern;
                regex.recursivePatternUnicode = recompiledRegex.recursivePatternUnicode;
                regex.recursivePatternBytes = recompiledRegex.recursivePatternBytes;
                regex.namedCharacterCache = recompiledRegex.namedCharacterCache;
                regex.namedCharacterSourceMode = recompiledRegex.namedCharacterSourceMode;
                regex.namedCharacterTranslator =
                        copyScalarOrNull(recompiledRegex.namedCharacterTranslator);
                regex.trustedCalloutCount = recompiledRegex.trustedCalloutCount;
                regex.compiledRegexCacheKey = recompiledRegex.compiledRegexCacheKey;
                regex.userPropertyPackage = recompiledRegex.userPropertyPackage;
                regex.setExecutableCallbacks(resolvedRegex.executableCallbacks);
                regex.patternString = recompiledRegex.patternString;
                regex.debugPatternString = recompiledRegex.debugPatternString;
                regex.sourcePatternByteBacked =
                        recompiledRegex.sourcePatternByteBacked;
                regex.patternByteBacked = recompiledRegex.patternByteBacked;
                regex.unicodePromotingPatternSyntax =
                        recompiledRegex.unicodePromotingPatternSyntax;
                regex.regexFlags = recompiledRegex.regexFlags;
                regex.hasPreservesMatch = recompiledRegex.hasPreservesMatch;
                regex.useGAssertion = recompiledRegex.useGAssertion;
                regex.hasCodeBlockCaptures = recompiledRegex.hasCodeBlockCaptures;
                regex.warningsOnUse = new ArrayList<>(recompiledRegex.warningsOnUse);
                regex.inlineModifierWarnings = new ArrayList<>(
                        recompiledRegex.inlineModifierWarnings);
            } else {
                // Just update the flags without recompiling.  A compiled qr// used
                // as the whole substitution pattern keeps its own pattern flags;
                // outer s/// flags like /x or /i must not reinterpret its source.
                regex.regexFlags = newFlags;
                regex.hasPreservesMatch = regex.hasPreservesMatch || newFlags.preservesMatch();
                regex.useGAssertion = newFlags.useGAssertion();
            }
        }

        regex.replacement = replacement;
        return new RuntimeScalar(regex).propagateTaint(patternString);
        } finally {
            SUBSTITUTION_VALIDATION_DEPTH.set(previousSubstitutionDepth);
        }
    }

    /**
     * Internal variant of qr// that includes a `replacement` and caller's @_.
     * This overload passes the caller's @_ so that $_[0] etc. work in s/// replacement.
     *
     * @param patternString The regex pattern string.
     * @param replacement   The replacement string.
     * @param modifiers     Modifiers for the regex pattern.
     * @param callerArgs    The caller's @_ array for replacement code evaluation.
     * @return A RuntimeScalar representing the compiled regex with replacement.
     */
    public static RuntimeScalar getReplacementRegex(RuntimeScalar patternString, RuntimeScalar replacement, RuntimeScalar modifiers, RuntimeArray callerArgs) {
        RuntimeScalar result = getReplacementRegex(patternString, replacement, modifiers);
        RuntimeRegex regex = (RuntimeRegex) result.value;
        regex.callerArgs = callerArgs;
        return result;
    }

    /** Compile a JVM-emitted substitution under its lexical package for user properties. */
    public static RuntimeScalar getReplacementRegexInPackage(RuntimeScalar patternString,
                                                              RuntimeScalar replacement,
                                                              RuntimeScalar modifiers,
                                                              RuntimeArray callerArgs,
                                                              String lexicalPackage,
                                                              boolean bytesMode) {
        RuntimeScalar currentPackage = InterpreterState.currentPackage.get();
        String previousPackage = currentPackage.toString();
        currentPackage.set(lexicalPackage);
        try {
            return bytesMode
                    ? getBytesReplacementRegex(patternString, replacement, modifiers, callerArgs)
                    : getReplacementRegex(patternString, replacement, modifiers, callerArgs);
        } finally {
            currentPackage.set(previousPackage);
        }
    }

    /** Create a replacement regex whose target and captures are viewed as UTF-8 octets. */
    public static RuntimeScalar getBytesReplacementRegex(RuntimeScalar patternString,
                                                         RuntimeScalar replacement,
                                                         RuntimeScalar modifiers,
                                                         RuntimeArray callerArgs) {
        RuntimeScalar result = getReplacementRegex(patternString, replacement, modifiers, callerArgs);
        RuntimeRegex regex = (RuntimeRegex) result.value;
        regex.bytesSubstitution = true;
        String sourcePattern = patternString.type == RuntimeScalarType.REGEX
                ? regex.patternString : patternString.toString();
        if (regex.recursivePattern != null && containsNonAscii(sourcePattern)) {
            boolean byteBackedPattern = patternString.type == RuntimeScalarType.REGEX
                    ? regex.patternByteBacked
                    : patternString.type == RuntimeScalarType.BYTE_STRING;
            regex.recursivePatternBytes = new JoniRegexPattern(sourcePattern,
                    regex.regexFlags, regex.executableCallbacks.size(), true,
                    true, byteBackedPattern, regex.namedCharacterCache,
                    regex.lexicalReStrict);
        }
        return result;
    }

    private static boolean containsNonAscii(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (value.charAt(i) > 0x7f) return true;
        }
        return false;
    }

    /**
     * Applies a Perl "qr" object on a string; returns true/false or a list,
     * and produces side-effects.
     * `my $v =~ /$qr/;`
     *
     * @param quotedRegex The regex pattern object, created by getQuotedRegex().
     * @param string      The string to be matched.
     * @param ctx         The context LIST, SCALAR, VOID.
     * @return A RuntimeScalar or RuntimeList.
     */
    public static RuntimeBase matchRegex(RuntimeScalar quotedRegex, RuntimeScalar string, int ctx) {
        if (string.type == RuntimeScalarType.UNDEF) {
            String lexicalName = RegexQuoteMeta.getMatchTargetName();
            if (lexicalName == null) {
                lexicalName = RuntimeCode.findActiveLexicalName(string);
            }
            String message = "Use of uninitialized value"
                    + (lexicalName == null ? "" : " " + lexicalName)
                    + " in pattern match (m//)";
            WarnDie.warnWithCategory(new RuntimeScalar(message),
                    RuntimeScalarCache.scalarEmptyString, "uninitialized");
        }
        // Inline fast resolution for pre-compiled REGEX type (avoids ResolvedRegex record)
        RuntimeScalar resolvedQuotedRegex = quotedRegex.type == RuntimeScalarType.READONLY_SCALAR
                ? (RuntimeScalar) quotedRegex.value : quotedRegex;
        RuntimeRegex regex;
        if (resolvedQuotedRegex.type == RuntimeScalarType.REGEX) {
            regex = (RuntimeRegex) resolvedQuotedRegex.value;
        } else {
            regex = resolveRegex(quotedRegex);
        }
        if (regex.replacement != null) {
            if (regex.bytesSubstitution) {
                return replaceRegexBytes(quotedRegex, string, ctx);
            }
            return replaceRegex(quotedRegex, string, ctx);
        }

        // Ultra-fast path: pure literal pattern in scalar/void context
        regex.ensureLiteralFastPathChecked();
        String literal = regex.literalFastPathString;
        if (literal != null && ctx != RuntimeContextType.LIST) {
            return matchLiteralScalar(regex, literal, string);
        }

        // Check if alarm is active - if so, use timeout wrapper to prevent catastrophic backtracking
        if (Time.hasActiveAlarm()) {
            int timeoutSeconds = Time.getAlarmRemainingSeconds();
            if (timeoutSeconds > 0) {
                return matchRegexWithTimeout(quotedRegex, string, ctx, timeoutSeconds + 1);
            }
        }

        // Fast path: no alarm active, use direct matching
        return matchRegexDirect(quotedRegex, string, ctx, false, regex);
    }

    /** Apply a regex under lexical {@code use bytes} while preserving an s/// lvalue. */
    public static RuntimeBase matchRegexBytes(RuntimeScalar quotedRegex, RuntimeScalar string, int ctx) {
        RuntimeScalar byteView = StringOperators.toBytesString(string);
        if (byteView == string) {
            return matchRegex(quotedRegex, string, ctx);
        }

        RuntimeRegex regex = resolveRegex(quotedRegex);
        boolean destructiveReplacement = regex.replacement != null
                && (regex.regexFlags == null || !regex.regexFlags.isNonDestructive());
        if (!destructiveReplacement) {
            RuntimePosLvalue.copyPositionState(string, byteView);
        }
        RuntimeBase result = matchRegex(quotedRegex, byteView, ctx);
        if (destructiveReplacement && result.scalar().getBoolean()) {
            string.set(byteView);
        } else if (!destructiveReplacement) {
            RuntimePosLvalue.copyPositionState(byteView, string);
        }
        return result;
    }

    private static void updateLastNamedCaptureGroups(RegexMatcher matcher,
                                                     RuntimeRegexState regexState) {
        regexState.provisionalNamedCaptureGroups = null;
        Map<String, Integer> namedGroups = matcher.namedGroups();
        Map<String, List<String>> byPerlName = new LinkedHashMap<>();
        if (namedGroups == null || namedGroups.isEmpty()) {
            regexState.lastNamedCaptureGroups = byPerlName;
            return;
        }

        Map<String, List<String>> javaNamesByPerlName = new LinkedHashMap<>();
        for (String javaName : namedGroups.keySet()) {
            if (CaptureNameEncoder.isInternalCapture(javaName)) {
                continue;
            }
            String perlName = CaptureNameEncoder.decodeGroupName(javaName);
            javaNamesByPerlName.computeIfAbsent(perlName, k -> new ArrayList<>()).add(javaName);
        }

        for (List<String> javaNames : javaNamesByPerlName.values()) {
            javaNames.sort(java.util.Comparator.comparingInt(namedGroups::get));
        }

        for (Map.Entry<String, List<String>> entry : javaNamesByPerlName.entrySet()) {
            List<String> values = new ArrayList<>();
            for (String javaName : entry.getValue()) {
                values.add(matcher.group(javaName));
            }
            byPerlName.put(entry.getKey(), values);
        }
        regexState.lastNamedCaptureGroups = byPerlName;
    }

    /** Populate Perl's numbered capture state from the backend-neutral view. */
    private static void updateNumberedCaptureGroups(RegexMatcher matcher,
                                                    RuntimeRegexState regexState) {
        regexState.lastParenMatchOverrideActive = false;
        regexState.lastParenMatchOverride = null;
        regexState.manualCaptureStarts = null;
        regexState.manualCaptureEnds = null;
        regexState.provisionalCaptureResolver = null;
        regexState.provisionalNamedCaptureGroups = null;
        int captureCount = matcher.groupCount();
        int lastClosedCapture = matcher.lastClosedCapture();
        regexState.lastClosedCapture = lastClosedCapture > 0
                && lastClosedCapture <= captureCount ? matcher.group(lastClosedCapture) : null;
        if (captureCount == 0) {
            regexState.lastCaptureGroups = null;
            return;
        }

        regexState.lastCaptureGroups = new String[captureCount];
        for (int group = 1; group <= captureCount; group++) {
            regexState.lastCaptureGroups[group - 1] = matcher.group(group);
        }
    }

    /**
     * Direct regex matching without timeout wrapper (fast path).
     */
    /**
     * Resolve Perl's empty-pattern reuse without retaining Java matcher state.
     * A changed modifier set needs a complete native recompilation; otherwise a
     * tracked wrapper around the last native compiled form is sufficient.
     */
    private static RuntimeRegex emptyPatternReuse(RuntimeRegex previous,
                                                  RegexFlags flags,
                                                  int lexicalDebugMode,
                                                  boolean lexicalReStrict,
                                                  RuntimeScalar replacement) {
        RuntimeRegex reused;
        if (previous != null && (flags == null || flags.equals(previous.regexFlags)
                // Runtime executable callbacks are compiled into the native
                // program, not recoverable from the marker-bearing source.
                // Empty-pattern reuse must therefore retain that program even
                // when the new operation supplies modifiers.
                || !previous.executableCallbacks.isEmpty())) {
            reused = previous.cloneTracked();
        } else {
            String source = previous == null ? "" : previous.patternString;
            String modifiers = flags == null ? "" : flags.toInternalFlagString();
            int debugMode = lexicalDebugMode != 0
                    ? lexicalDebugMode
                    : (previous == null ? 0 : previous.lexicalDebugMode);
            int previousSubstitutionDepth = SUBSTITUTION_VALIDATION_DEPTH.get();
            if (replacement != null) {
                SUBSTITUTION_VALIDATION_DEPTH.set(previousSubstitutionDepth + 1);
            }
            try {
                reused = compile(source, modifiers, debugMode, 0,
                        previous != null && previous.patternByteBacked,
                        lexicalReStrict || (previous != null && previous.lexicalReStrict));
            } finally {
                if (replacement != null) {
                    SUBSTITUTION_VALIDATION_DEPTH.set(previousSubstitutionDepth);
                }
            }
        }
        reused.regexFlags = flags == null ? reused.regexFlags : flags;
        reused.hasPreservesMatch = reused.hasPreservesMatch
                || (flags != null && flags.preservesMatch());
        reused.lexicalDebugMode = lexicalDebugMode != 0 ? lexicalDebugMode : reused.lexicalDebugMode;
        reused.lexicalReStrict = lexicalReStrict || reused.lexicalReStrict;
        reused.useGAssertion = flags != null && flags.useGAssertion();
        reused.replacement = replacement;
        return reused;
    }

    private static RuntimeBase matchRegexDirect(RuntimeScalar quotedRegex, RuntimeScalar string,
                                                int ctx, boolean alarmInterruptMode) {
        return matchRegexDirect(quotedRegex, string, ctx, alarmInterruptMode, null);
    }

    private static RuntimeBase matchRegexDirect(RuntimeScalar quotedRegex, RuntimeScalar string,
                                                int ctx, boolean alarmInterruptMode,
                                                RuntimeRegex preResolved) {
        PerlRuntime runtime = PerlRuntime.current();
        RuntimeRegexState regexState = runtime.regexState;
        RuntimeRegex regex = preResolved != null ? preResolved : resolveRegex(quotedRegex);
        
        // Save original flags before potentially changing regex
        RegexFlags originalFlags = regex.regexFlags;
        // Empty-pattern reuse may replace this wrapper with a clone of the
        // preceding successful pattern.  Match-once state belongs to the
        // current m?PAT? callsite wrapper, not to that transient clone.
        RuntimeRegex matchOnceState = regex;

        // Handle empty pattern - reuse last successful pattern or use empty pattern
        if (!regex.quoteConstruction
                && (regex.patternString == null || regex.patternString.isEmpty())) {
            if (regexState.lastSuccessfulPattern != null) {
                // Use the pattern from last successful match
                // But keep the current flags (especially /g and /i)
                regex = emptyPatternReuse(regexState.lastSuccessfulPattern, originalFlags,
                        regex.lexicalDebugMode, regex.lexicalReStrict, null);
            } else {
                regex = emptyPatternReuse(null, originalFlags,
                        regex.lexicalDebugMode, regex.lexicalReStrict, null);
            }
        }

        if (!regex.warningsOnUse.isEmpty()) regex.emitWarningsOnUse();

        if (originalFlags.isMatchExactlyOnce() && matchOnceState.matched) {
            // m?PAT? already matched once; now return false
            // This is still a failed /g match for pos() semantics: clear the
            // published position unless /c requested that it be retained.
            if (originalFlags.isGlobalMatch() && !originalFlags.keepCurrentPosition()) {
                RuntimePosLvalue.publishMatchPosition(string, scalarUndef);
            }
            if (ctx == RuntimeContextType.LIST) {
                return new RuntimeList();
            } else if (ctx == RuntimeContextType.SCALAR) {
                return RuntimeScalarCache.scalarFalse;
            } else {
                return scalarUndef;
            }
        }

        // Stringify an overloaded subject once and retain that scalar's byte/UTF-8
        // provenance for native variant selection.  Match state and callbacks stay
        // attached to the original subject scalar, as Perl's pos()/taint identity does.
        RuntimeScalar inputValue = RuntimeScalarType.blessedId(string) != 0
                ? Overload.stringify(string) : string;
        String inputStr = inputValue.toString();
        // Overloaded stringification may return Java null for a Perl undef-like
        // value. Regex matching on undef uses the empty string, just as ordinary
        // scalar stringification does.
        if (inputStr == null) inputStr = "";
        if (DEBUG_REGEX) {
            String description = regex.recursivePattern.patternDescription();
            System.err.println("matchRegexDirect: pattern=" + description
                    + " input=" + inputStr + " ctx=" + ctx);
        }
        regex.emitExecutionDebugTrace(inputStr);
        JoniRegexPattern selectedPattern = regex.selectRecursivePattern(inputValue);
        boolean localeResultsTainted = selectedPattern.usesLocaleSemantics();
        RegexMatcher matcher = selectedPattern.matcher(
                inputStr, regex.executableCallbacks, string,
                        regex::emitResolvedDeferredDebugTrace,
                        regex::emitNonUnicodePropertyWarning,
                        alarmInterruptMode);

        // hexPrinter(inputStr);

        // Look up pos() for /g matches and for non-/g matches that use \G.
        // In Perl, \G anchors at pos() even in non-/g matches (e.g. $str =~ /\Gfoo/).
        RuntimeScalar posScalar = null;
        boolean isPosDefined = false;
        int startPos = 0;
        int globalAnchorPosition = 0;
        boolean bumpedAfterEmptyRetry = false;
        boolean positionPublishedByMatcher = false;
        boolean nativeGlobalPosition = false;
        // Flag to skip the first find() when the notempty variant already found a match
        boolean skipFirstFind = false;
        
        if (regex.regexFlags.isGlobalMatch() || regex.useGAssertion) {
            // Use RuntimePosLvalue to get the current position
            posScalar = RuntimePosLvalue.pos(string);
            isPosDefined = posScalar.getDefinedBoolean();
            positionPublishedByMatcher = isPosDefined
                    && RuntimePosLvalue.wasPublishedByMatcher(string);
            startPos = isPosDefined
                    ? RuntimePosLvalue.toMatcherOffset(
                            inputValue, inputStr, posScalar.getInt())
                    : 0;
            globalAnchorPosition = startPos;

            // Check if previous call had zero-length match at this position (for SCALAR/VOID context)
            // This prevents infinite loops in: while ($str =~ /pat/g)
            // In Perl, after a zero-length match, the next attempt stays at the same position
            // but uses NOTEMPTY (forbidding zero-length results). Java lacks NOTEMPTY, so we
            // use a precompiled "notempty" variant that converts ?? to ? (lazy→greedy) and
            // adds (?=[\s\S]) to prevent matching at end of string.
            if (regex.regexFlags.isGlobalMatch()
                    && (ctx == RuntimeContextType.SCALAR || ctx == RuntimeContextType.VOID)) {
                String patternKey = regex.patternString;
                if (RuntimePosLvalue.hadZeroLengthMatchAt(
                        string, posScalar.getInt(), patternKey)) {
                    // First, try the notempty variant at the SAME position (Perl behavior)
                    RegexMatcher notemptyMatcher = findNonEmptyGlobalRetry(
                            regex, inputValue, string, inputStr, startPos);
                    boolean notemptySucceeded = notemptyMatcher != null;
                    if (notemptySucceeded) {
                        matcher = notemptyMatcher;
                        skipFirstFind = true;
                        RuntimePosLvalue.recordNonZeroLengthMatch(string);
                    }
                    
                    if (!notemptySucceeded) {
                        // Notempty variant didn't find a match; fall back to bumpalong
                        startPos = bumpGlobalMatchPosition(inputStr, startPos);
                        if (startPos > inputStr.length()) {
                            // Past end of string, fail
                            if (!regex.regexFlags.keepCurrentPosition()) {
                                RuntimePosLvalue.publishMatchPosition(string, scalarUndef);
                            }
                            return ctx == RuntimeContextType.VOID
                                    ? RuntimeScalarCache.scalarUndef
                                    : RuntimeScalarCache.scalarFalse;
                        }
                        // Keep Perl's published pos at the preceding empty
                        // match until this bumped search actually succeeds.
                        // In particular, /gc must preserve the old pos when
                        // an anchored retry fails.
                        isPosDefined = true;
                        bumpedAfterEmptyRetry = true;
                    }
                }
            }
        }

        if (regex.useGAssertion) {
            // A failed NOTEMPTY retry bumps the search cursor, but Perl keeps
            // \G at the preceding pos() for that one attempt. This allows the
            // newly reached offset to publish its zero-width alternative
            // before the following call retries non-empty at that offset.
            nativeGlobalPosition = matcher.setGlobalPosition(globalAnchorPosition);
            if (nativeGlobalPosition && !bumpedAfterEmptyRetry
                    && !positionPublishedByMatcher) {
                matcher.allowSearchBeforeGlobalPosition();
            }
        }

        // Start matching from the current position if defined
        // (skip if notempty variant already found a match - region() would reset the matcher)
        if (isPosDefined && !skipFirstFind) {
            // The native \G position and search start are distinct Joni
            // inputs. Perl permits an ordinary search to begin before \G and
            // finish at pos(); after a failed zero-width retry, however, only
            // the search cursor bumps forward while \G retains the old pos().
            matcher.region(startPos, inputStr.length());
            // Disable anchoring bounds so ^ and $ in /m mode anchor only at real
            // line breaks in the input, not at the artificial region boundary.
            // Java's default useAnchoringBounds(true) would let ^ match at startPos
            // even when startPos is not preceded by \n, producing spurious matches
            // for patterns like /^(.*)/mg.
            matcher.useAnchoringBounds(false);
        }

        boolean found = false;
        RuntimeList result = null;
        List<RuntimeBase> matchedGroups = null;

        int capture = 1;
        int previousPos = startPos; // Track the previous position  
        int previousZeroLengthStart = -1;
        boolean previousMatchUsedPFlag = regexState.lastMatchUsedPFlag;
        // Inline /p is Perl match-variable policy rather than a Joni option.
        // Publish it while callouts execute; restore the preceding successful
        // match's policy if this matcher ultimately fails.
        regexState.lastMatchUsedPFlag = regex.hasPreservesMatch;
        // NOTE: Do NOT clear global match variables here.
        //
        // Perl preserves $1, @-, @+, $&, etc. from the last *successful* match even if a
        // subsequent regex operation fails. Test libraries (notably Test::Builder/Test2)
        // frequently run internal regexes (some of which fail) between user assertions.
        // Clearing these variables would incorrectly erase the previous successful capture
        // state and break tests that rely on @-/@+.

        int previousActiveDebugMode = 0;
        boolean debugModeChanged = regex.lexicalDebugMode != 0;
        if (debugModeChanged) {
            previousActiveDebugMode = ACTIVE_DEBUG_MODE.get();
            ACTIVE_DEBUG_MODE.set(regex.lexicalDebugMode);
        }
        try {
            while (skipFirstFind || matcher.find()) {
                skipFirstFind = false;
                // If \G is used, ensure the match starts at the expected position.
                // When pos() is undefined, \G anchors at 0 (the default startPos).
                if (regex.useGAssertion && !nativeGlobalPosition
                        && matcher.consumedStart() != startPos) {
                    break;
                }

                found = true;
                regexState.lastMatchResultsTainted = runtime.executionState.taintMode
                        && (quotedRegex.isTainted()
                        || localeResultsTainted
                        || (regex.regexFlags.taintResults() && string.isTainted()));
                regexState.lastMatchWasByteString =
                        inputValue.type == RuntimeScalarType.BYTE_STRING;
                int captureCount = matcher.groupCount();

                // Always initialize $1, $2, @+, @-, $`, $&, $' for every successful match
                regexState.globalMatcher = matcher;
                regexState.globalMatchString = inputStr;
                regexState.lastMatchUsedBackslashK = false;
                updateLastNamedCaptureGroups(matcher, regexState);
                updateNumberedCaptureGroups(matcher, regexState);

                regexState.lastMatchedString = matcher.group(0);
                regexState.lastMatchStart = matcher.start();
                regexState.lastMatchEnd = matcher.end();

                if (regex.regexFlags.isGlobalMatch() && captureCount < 1 && ctx == RuntimeContextType.LIST) {
                    if (result == null) { result = new RuntimeList(); matchedGroups = result.elements; }
                    matchedGroups.add(makeMatchResultScalar(matcher.group(0)));
                } else {
                    if (ctx == RuntimeContextType.LIST) {
                        if (result == null) { result = new RuntimeList(); matchedGroups = result.elements; }
                        for (int i = 1; i <= captureCount; i++) {
                            String matchedStr = matcher.group(i);
                            matchedGroups.add(makeMatchResultScalar(matchedStr));
                        }
                    }
                }

                if (regex.regexFlags.isGlobalMatch()) {
                    // Update the position for the next match
                    int matchStart = matcher.start();
                    int consumedStart = matcher.consumedStart();
                    int matchEnd = matcher.end();
                    boolean zeroLengthMatch = matchEnd == consumedStart;
                    boolean forcedAdvance = false;

                    // Detect zero-length match that would cause infinite loop
                    if (zeroLengthMatch && matchStart == previousZeroLengthStart) {
                        // Consecutive zero-length match at same position - advance by 1 or stop
                        if (matchEnd >= inputStr.length()) {
                            // At end of string, stop matching
                            break;
                        }
                        // In middle of string, advance by 1 to avoid infinite loop
                        matchEnd = bumpGlobalMatchPosition(inputStr, matchStart);
                        forcedAdvance = true;
                    }

                    previousZeroLengthStart = zeroLengthMatch ? matchStart : -1;

                    if (ctx == RuntimeContextType.SCALAR || ctx == RuntimeContextType.VOID) {
                        // Set pos to the end of the current match to prepare for the next search
                        // (only for global matches - posScalar is null for non-global)
                        if (posScalar != null) {
                            int perlMatchEnd = RuntimePosLvalue.fromMatcherOffset(
                                    inputValue, inputStr, matchEnd);
                            RuntimePosLvalue.publishMatchPosition(string, perlMatchEnd);
                            // Record zero-length match for cross-call tracking
                            if (matchEnd == matchStart) {
                                RuntimePosLvalue.recordZeroLengthMatch(
                                        string, perlMatchEnd, regex.patternString);
                            } else {
                                RuntimePosLvalue.recordNonZeroLengthMatch(string);
                            }
                        }
                        break; // Break out of the loop after the first match in SCALAR context
                    } else {
                        startPos = matchEnd;
                        if (nativeGlobalPosition) matcher.setGlobalPosition(startPos);
                        if (posScalar != null) {
                            RuntimePosLvalue.publishMatchPosition(string,
                                    RuntimePosLvalue.fromMatcherOffset(
                                            inputValue, inputStr, startPos));
                        }
                        // Only redirect the matcher when we forcibly advanced past
                        // a zero-length match. In every other case Java's find()
                        // already continues from matcher.end() naturally, and
                        // calling region() here would (a) re-enable anchoring
                        // bounds at an arbitrary offset (breaking ^/$ semantics
                        // under /m -- e.g. "ab\ncd\n" =~ /^(.*)/mg producing
                        // spurious empty matches) and (b) reset internal state.
                        if (forcedAdvance) {
                            matcher.region(startPos, inputStr.length());
                            matcher.useAnchoringBounds(false);
                        }
                        if (zeroLengthMatch) {
                            RegexMatcher notemptyMatcher = findNonEmptyGlobalRetry(
                                    regex, inputValue, string, inputStr, startPos);
                            if (notemptyMatcher != null) {
                                matcher = notemptyMatcher;
                                skipFirstFind = true;
                                nativeGlobalPosition = regex.useGAssertion
                                        && matcher.setGlobalPosition(startPos);
                            }
                        }
                    }
                }

                if (!regex.regexFlags.isGlobalMatch()) {
                    break;
                }
            }
        } catch (StackOverflowError e) {
            // Joni uses the native stack for some nested quantifiers. Perl
            // reports an unsuccessful match when its own
            // recursion ceiling is reached; do not let the JVM error abort the
            // whole program for the equivalent pathological failure case.
            found = false;
        } finally {
            if (debugModeChanged) {
                ACTIVE_DEBUG_MODE.set(previousActiveDebugMode);
            }
        }

        if (!found) {
            regexState.lastMatchUsedPFlag = previousMatchUsedPFlag;
        }

        // Reset pos() on failed match with /g, unless /c is set
        if (!found && regex.regexFlags.isGlobalMatch() && !regex.regexFlags.keepCurrentPosition() && posScalar != null) {
            RuntimePosLvalue.publishMatchPosition(string, scalarUndef);
        }

        // Debug logging
        if (DEBUG_REGEX) {
            System.err.println("  match result: found=" + found);
        }

        // A failed match preserves all match variables from the preceding
        // successful match, including $&, $`, $', and numbered captures.

        if (found) {
            if (regex.regexFlags.isMatchExactlyOnce()) {
                regex.matched = true; // m?PAT? — remember we consumed the one allowed match
                matchOnceState.matched = true;
            }
            regexState.lastMatchUsedPFlag = regex.hasPreservesMatch;
            regexState.lastSuccessfulPattern = regex;
            // Store last successful match information (persists across failed matches)
            regexState.lastSuccessfulMatchedString = regexState.lastMatchedString;
            regexState.lastSuccessfulMatchStart = regexState.lastMatchStart;
            regexState.lastSuccessfulMatchEnd = regexState.lastMatchEnd;
            regexState.lastSuccessfulMatchString = regexState.globalMatchString;

            // Update $^R if this regex has code block captures (performance optimization)
            if (regex.hasCodeBlockCaptures) {
                RuntimeScalar codeBlockResult = regex.getLastCodeBlockResult();
                // Set $^R to the code block result (or undef if no code blocks matched)
                GlobalVariable.getGlobalVariable(GlobalContext.encodeSpecialVar("R"))
                        .set(codeBlockResult != null ? codeBlockResult : RuntimeScalarCache.scalarUndef);
            }

            // Reset pos() after global match in LIST context (matches Perl behavior),
            // unless /c is set. The /c flag means "keep current position" and
            // applies to both scalar and list-context /g matches.
            if (regex.regexFlags.isGlobalMatch()
                    && ctx == RuntimeContextType.LIST
                    && !regex.regexFlags.keepCurrentPosition()
                    && posScalar != null) {
                RuntimePosLvalue.publishMatchPosition(string, scalarUndef);
            }
            // System.err.println("DEBUG: Match completed, regexState.globalMatcher is " + (regexState.globalMatcher == null ? "null" : "set"));
        } else {
            // System.err.println("DEBUG: No match found, regexState.globalMatcher is " + (regexState.globalMatcher == null ? "null" : "set"));
        }

        if (ctx == RuntimeContextType.LIST) {
            if (result == null) result = new RuntimeList();
            if (found && result.elements.isEmpty() && !regex.regexFlags.isGlobalMatch()) {
                result.elements.add(RuntimeScalarCache.getScalarInt(1));
            }
            return result;
        } else if (ctx == RuntimeContextType.SCALAR) {
            return RuntimeScalarCache.getScalarBoolean(found);
        } else {
            return scalarUndef;
        }
    }

    /**
     * Regex matching with timeout wrapper to handle catastrophic backtracking.
     * Runs the regex in a separate thread with a timeout.
     *
     * @param quotedRegex    The regex pattern object
     * @param string         The string to match against
     * @param ctx            The context (LIST, SCALAR, VOID)
     * @param timeoutSeconds Maximum seconds to allow for matching
     * @return Match result, or throws exception if timeout
     */
    private static RuntimeBase matchRegexWithTimeout(RuntimeScalar quotedRegex, RuntimeScalar string, int ctx, int timeoutSeconds) {
        PerlRuntime owner = PerlRuntime.current();
        int callerDebugMode = ACTIVE_DEBUG_MODE.get();
        java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor(task -> {
            Thread worker = new Thread(task, "PerlRegexTimeout");
            worker.setDaemon(true);
            return worker;
        });
        java.util.concurrent.Future<RuntimeBase> future = executor.submit(() -> {
            try (PerlRuntime.Binding ignored = owner.bind()) {
                int previousDebugMode = ACTIVE_DEBUG_MODE.get();
                ACTIVE_DEBUG_MODE.set(callerDebugMode);
                try {
                    // Perl's alarm semantics depend on the matcher remaining in
                    // interruptible backtracking instead of rejecting the input
                    // through a candidate-search shortcut.
                    return matchRegexDirect(quotedRegex, string, ctx, true);
                } finally {
                    ACTIVE_DEBUG_MODE.set(previousDebugMode);
                }
            }
        });

        try {
            // Wait for result with timeout
            RuntimeBase result = future.get(timeoutSeconds, java.util.concurrent.TimeUnit.SECONDS);
            return result;
        } catch (java.util.concurrent.TimeoutException e) {
            // Regex timed out - cancel it and process alarm signal
            future.cancel(true);
            // Check for pending signals - alarm handler will fire here
            PerlSignalQueue.checkPendingSignals();
            // If we get here, no alarm handler or it didn't die - return false
            if (ctx == RuntimeContextType.LIST) {
                return new RuntimeList();
            } else {
                return RuntimeScalarCache.scalarFalse;
            }
        } catch (java.util.concurrent.ExecutionException e) {
            // Exception thrown during regex matching - unwrap and rethrow
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            throw new PerlCompilerException("Regex matching failed: " + cause.getMessage());
        } catch (InterruptedException e) {
            // The alarm owner was interrupted after its signal was queued. Deliver
            // that signal before cancelling the regex worker: cancellation also
            // interrupts the worker, and a callback blocked in select/sleep could
            // otherwise consume the owner's queued ALRM and strand its exception
            // inside this already-cancelled Future. The finally block owns worker
            // cancellation for both normal-returning and throwing handlers.
            PerlSignalQueue.checkPendingSignals();
            if (ctx == RuntimeContextType.LIST) {
                return new RuntimeList();
            } else {
                return RuntimeScalarCache.scalarFalse;
            }
        } finally {
            future.cancel(true);
            executor.shutdownNow();
            try {
                executor.awaitTermination(100, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Applies a Perl "s///" substitution on a string.
     * `my $v =~ s/$pattern/$replacement/;`
     *
     * @param quotedRegex The regex pattern object, created by getReplacementRegex().
     * @param string      The string to be modified.
     * @param ctx         The context LIST, SCALAR, VOID.
     * @return A RuntimeScalar or RuntimeList.
     */
    private static int bumpGlobalMatchPosition(String inputStr, int offset) {
        if (offset >= inputStr.length()) {
            return inputStr.length() + 1;
        }
        return offset + Character.charCount(inputStr.codePointAt(offset));
    }

    private static RegexMatcher findNonEmptyGlobalRetry(RuntimeRegex regex,
                                                         RuntimeScalar inputValue,
                                                         RuntimeScalar subject,
                                                         String inputStr,
                                                         int startPos) {
        RegexMatcher retryMatcher = regex.selectRecursivePattern(inputValue)
                .matcher(inputStr, regex.executableCallbacks, subject,
                        regex::emitResolvedDeferredDebugTrace,
                        regex::emitNonUnicodePropertyWarning);

        retryMatcher.region(startPos, inputStr.length());
        retryMatcher.useAnchoringBounds(false);
        if (regex.useGAssertion) {
            retryMatcher.setGlobalPosition(startPos);
        }
        boolean found = retryMatcher.findNotEmpty();
        return found
                && retryMatcher.consumedStart() == startPos
                && retryMatcher.end() > startPos
                ? retryMatcher : null;
    }

    private static void setSubstitutionRegion(RegexMatcher matcher, int start, int end, boolean transparentBounds) {
        matcher.region(start, end);
        // The substitution loop drives the matcher by changing regions. Keep
        // ^/$ anchored to the real input, not to each artificial region start.
        matcher.useAnchoringBounds(false);
        // Lookbehind/lookahead assertions should still inspect the full input
        // around the current search start, matching Perl's pos()-style scan.
        matcher.useTransparentBounds(transparentBounds);
    }

    /**
     * Run a substitution against Perl's byte view without losing the bound
     * scalar. Destructive substitutions copy the byte result back through the
     * original lvalue; {@code /r} is handled by {@link #replaceRegex} and
     * leaves the original untouched.
     */
    private static RuntimeBase replaceRegexBytes(RuntimeScalar quotedRegex,
                                                 RuntimeScalar original,
                                                 int ctx) {
        RuntimeScalar byteView = StringOperators.toBytesString(original);
        RuntimeBase result = replaceRegex(quotedRegex, byteView, ctx);

        RuntimeRegex regex = resolveRegex(quotedRegex);
        boolean nonDestructive = regex.regexFlags != null && regex.regexFlags.isNonDestructive();
        if (!nonDestructive && byteView != original && result.getBoolean()) {
            original.set(byteView);
        }
        return result;
    }

    private static void updateReplacementMatchState(RuntimeRegex regex, RegexMatcher matcher,
                                                    String inputStr, RuntimeScalar string,
                                                    boolean resultsTainted) {
        RuntimeRegexState regexState = state();
        regexState.lastMatchWasByteString = (string.type == RuntimeScalarType.BYTE_STRING);
        regexState.lastMatchResultsTainted = resultsTainted;

        regexState.globalMatcher = matcher;
        regexState.globalMatchString = inputStr;
        regexState.lastMatchUsedBackslashK = false;
        updateLastNamedCaptureGroups(matcher, regexState);
        updateNumberedCaptureGroups(matcher, regexState);

        regexState.lastMatchStart = matcher.start();
        regexState.lastMatchedString = matcher.group(0);
        regexState.lastMatchEnd = matcher.end();
    }

    public static RuntimeBase replaceRegex(RuntimeScalar quotedRegex, RuntimeScalar string, int ctx) {
        // Resolve a tied target exactly once for all reads.  Keep `string` as
        // the lvalue used for STORE after the substitution.
        RuntimeScalar inputValue = string.type == RuntimeScalarType.TIED_SCALAR
                ? string.tiedFetch() : string;
        String inputStr = inputValue.toString();
        boolean wasByteString = (inputValue.type == RuntimeScalarType.BYTE_STRING);
        boolean taintMode = GlobalContext.isTaintModeActive();
        boolean inputTainted = taintMode && inputValue.isTainted();
        boolean patternTainted = taintMode && quotedRegex.isTainted();
        boolean resultNeedsUtf8 = !wasByteString;

        // Extract the regex pattern from the quotedRegex object
        RuntimeRegex regex = resolveRegex(quotedRegex);

        // Save the original replacement and flags before potentially changing regex
        RuntimeScalar replacement = regex.replacement;
        RuntimeArray callerArgs = regex.callerArgs;
        RegexFlags originalFlags = regex.regexFlags;

        // Clear the replacement and callerArgs from the regex object to release closure
        // references. The replacement code reference may capture lexical variables from
        // the calling scope; holding it in the persistent regex object would prevent those
        // variables (and any tracked objects they reference) from being freed at scope exit.
        // The local variables above hold the references for the duration of this method.
        regex.replacement = null;
        regex.callerArgs = null;

        // Handle empty pattern - reuse last successful pattern or use empty pattern
        if (!regex.quoteConstruction
                && (regex.patternString == null || regex.patternString.isEmpty())) {
            if (state().lastSuccessfulPattern != null) {
                // Use the pattern from last successful match
                // But keep the current replacement and flags (especially /g and /i)
                regex = emptyPatternReuse(state().lastSuccessfulPattern, originalFlags,
                        regex.lexicalDebugMode, regex.lexicalReStrict, replacement);
            } else {
                // No previous regex - use empty pattern (matches empty string at start)
                // This matches Perl's behavior: s//x/ inserts 'x' at the beginning
                regex = emptyPatternReuse(null, originalFlags,
                        regex.lexicalDebugMode, regex.lexicalReStrict, replacement);
            }
        }

        if (!regex.warningsOnUse.isEmpty()) regex.emitWarningsOnUse();
        regex.emitExecutionDebugTrace(inputStr);

        JoniRegexPattern selectedPattern = regex.selectRecursivePattern(inputValue);
        boolean localeResultsTainted = selectedPattern.usesLocaleSemantics();
        RegexMatcher matcher = selectedPattern.matcher(
                inputStr, regex.executableCallbacks, inputValue,
                        regex::emitResolvedDeferredDebugTrace,
                        regex::emitNonUnicodePropertyWarning);
        int searchStart = 0;
        int globalPosition = 0;
        boolean nativeGlobalPosition = false;

        // Honor pos() when \G is used. `s/\G.../.../` should anchor at
        // pos($string) so a substitution inserted right after a previous /g
        // match takes effect at the right offset (e.g. the
        // DateTime::Format::Natural rewrite idiom: `$s =~ /pat/g; $s =~ s/\G/:00/`).
        // Without setting region(), Java's matcher would scan from offset 0
        // and \G would anchor at 0, prepending the replacement.
        if (regex.useGAssertion) {
            RuntimeScalar posScalar = RuntimePosLvalue.pos(string);
            if (posScalar.getDefinedBoolean()) {
                int startPos = RuntimePosLvalue.toMatcherOffset(
                        string, inputStr, posScalar.getInt());
                if (startPos >= 0 && startPos <= inputStr.length()) {
                    globalPosition = startPos;
                }
            }
            nativeGlobalPosition = matcher.setGlobalPosition(globalPosition);
            if (!nativeGlobalPosition) searchStart = globalPosition;
        }

        // The result string after substitutions
        StringBuilder resultBuffer = new StringBuilder();
        int found = 0;
        boolean previousMatchUsedPFlag = state().lastMatchUsedPFlag;
        state().lastMatchUsedPFlag = regex.hasPreservesMatch;

        // Unwrap readonly scalar
        if (replacement.type == RuntimeScalarType.READONLY_SCALAR) replacement = (RuntimeScalar) replacement.value;

        // Determine if the replacement is a code that needs to be evaluated
        boolean replacementIsCode = (replacement.type == RuntimeScalarType.CODE);
        boolean replacementResultTainted = false;
        boolean captureResultsTainted = patternTainted
                || taintMode && localeResultsTainted
                || (regex.regexFlags.taintResults() && inputTainted);
        boolean destructiveReplacement = !regex.regexFlags.isNonDestructive();

        if (destructiveReplacement && isReadOnlySubstitutionTarget(string)) {
            throw new PerlCompilerException("Modification of a read-only value attempted");
        }

        if (!destructiveReplacement && ctx == RuntimeContextType.VOID) {
            Warnings.emitCategoryWarning(
                    "void", "Useless use of non-destructive substitution (s///r)");
        }

        // Don't reset state().globalMatcher here - only reset it if we actually find a match
        // This preserves capture variables from previous matches when substitution doesn't match

        int lastAppendEnd = 0;

        // Perform the substitution. Java's Matcher.find() skips ahead after a
        // zero-length match; Perl's global substitution first retries at the
        // same offset with a non-empty match. Track append/search positions
        // explicitly so nullable patterns like /(.*?)(x)?/g behave like Perl.
        while (searchStart <= inputStr.length()) {
            setSubstitutionRegion(matcher, searchStart, inputStr.length(), true);
            if (nativeGlobalPosition) matcher.setGlobalPosition(globalPosition);
            if (!matcher.find()) {
                break;
            }

            found++;
            updateReplacementMatchState(regex, matcher, inputStr, inputValue, captureResultsTainted);

            String replacementStr;
            if (replacementIsCode) {
                // Evaluate the replacement as code
                // During a destructive s///e, Perl exposes the current
                // match start through pos($target) to replacement code.
                // The final string mutation invalidates pos again. A
                // non-destructive /r substitution leaves the target's
                // original pos untouched.
                if (destructiveReplacement) {
                    RuntimePosLvalue.publishMatchPosition(string,
                            RuntimePosLvalue.fromMatcherOffset(
                                    string, inputStr, matcher.start()));
                }
                // Use callerArgs (the enclosing subroutine's @_) so $_[0] etc. work
                RuntimeArray args = (callerArgs != null) ? callerArgs : new RuntimeArray();
                RuntimeList result = RuntimeCode.apply(replacement, args, RuntimeContextType.SCALAR);
                RuntimeScalar replacementValue = stringifyReplacementValue(result.scalar());
                if (Utf8.isUtf8(replacementValue)) {
                    resultNeedsUtf8 = true;
                }
                replacementResultTainted |= taintMode && replacementValue.isTainted();
                replacementStr = replacementValue.toString();
            } else {
                // Replace the match with the replacement string
                RuntimeScalar replacementValue = stringifyReplacementValue(replacement);
                if (Utf8.isUtf8(replacementValue)) {
                    resultNeedsUtf8 = true;
                }
                replacementResultTainted |= taintMode && replacementValue.isTainted();
                replacementStr = replacementValue.toString();
            }

            if (destructiveReplacement
                    && (inputTainted || patternTainted || replacementResultTainted)) {
                string.tainted = true;
            }

            if (replacementStr != null) {
                resultBuffer.append(inputStr, lastAppendEnd, matcher.start());
                resultBuffer.append(replacementStr);
                lastAppendEnd = matcher.end();
            }

            // If not a global match, break after the first replacement
            if (!regex.regexFlags.isGlobalMatch()) {
                break;
            }

            if (matcher.end() > matcher.consumedStart()) {
                searchStart = matcher.end();
                globalPosition = searchStart;
                continue;
            }

            int zeroLengthOffset = matcher.end();
            boolean consumedNonEmptyRetry = false;
            if (zeroLengthOffset <= inputStr.length()) {
                RegexMatcher retryMatcher = regex.selectRecursivePattern(inputValue)
                        .matcher(inputStr, regex.executableCallbacks, inputValue,
                                regex::emitResolvedDeferredDebugTrace,
                                regex::emitNonUnicodePropertyWarning);
                // The synthetic (?<=[\s\S]) suffix relies on opaque bounds
                // so a zero-length match at the region start is rejected.
                setSubstitutionRegion(retryMatcher, zeroLengthOffset, inputStr.length(), false);
                if (nativeGlobalPosition) retryMatcher.setGlobalPosition(zeroLengthOffset);
                boolean retryFound = retryMatcher.findNotEmpty();
                if (retryFound
                        && retryMatcher.start() == zeroLengthOffset
                        && retryMatcher.end() > zeroLengthOffset) {
                    found++;
                    updateReplacementMatchState(regex, retryMatcher, inputStr, inputValue, captureResultsTainted);

                    String retryReplacementStr;
                    if (replacementIsCode) {
                        if (destructiveReplacement) {
                            RuntimePosLvalue.publishMatchPosition(string,
                                    RuntimePosLvalue.fromMatcherOffset(
                                            string, inputStr, retryMatcher.start()));
                        }
                        RuntimeArray args = (callerArgs != null) ? callerArgs : new RuntimeArray();
                        RuntimeList result = RuntimeCode.apply(replacement, args, RuntimeContextType.SCALAR);
                        RuntimeScalar replacementValue = stringifyReplacementValue(result.scalar());
                        if (Utf8.isUtf8(replacementValue)) {
                            resultNeedsUtf8 = true;
                        }
                        replacementResultTainted |= taintMode && replacementValue.isTainted();
                        retryReplacementStr = replacementValue.toString();
                    } else {
                        RuntimeScalar replacementValue = stringifyReplacementValue(replacement);
                        if (Utf8.isUtf8(replacementValue)) {
                            resultNeedsUtf8 = true;
                        }
                        replacementResultTainted |= taintMode && replacementValue.isTainted();
                        retryReplacementStr = replacementValue.toString();
                    }

                    if (destructiveReplacement
                            && (inputTainted || patternTainted || replacementResultTainted)) {
                        string.tainted = true;
                    }

                    if (retryReplacementStr != null) {
                        resultBuffer.append(inputStr, lastAppendEnd, retryMatcher.start());
                        resultBuffer.append(retryReplacementStr);
                        lastAppendEnd = retryMatcher.end();
                    }
                    searchStart = retryMatcher.end();
                    globalPosition = searchStart;
                    consumedNonEmptyRetry = true;
                }
            }

            if (!consumedNonEmptyRetry) {
                searchStart = bumpGlobalMatchPosition(inputStr, zeroLengthOffset);
                globalPosition = searchStart;
            }
        }
        if (found == 0) {
            state().lastMatchUsedPFlag = previousMatchUsedPFlag;
        }
        // Append the remaining text after the last match to the result buffer
        resultBuffer.append(inputStr, lastAppendEnd, inputStr.length());

        // Release captures from the replacement closure to unblock DESTROY.
        // The s///eg replacement is compiled as an anonymous sub that captures
        // lexical variables from the enclosing scope (incrementing their captureCount).
        // Since this closure is a JVM stack temporary (not a Perl 'my' variable),
        // scopeExitCleanup is never called for it, so releaseCaptures() would never
        // fire. Without this, captured variables' captureCount stays elevated,
        // preventing refCount decrement at scope exit, and DESTROY never fires.
        if (replacementIsCode && replacement.value instanceof RuntimeCode code) {
            code.releaseCaptures();
        }

        if (found > 0) {
            String finalResult = resultBuffer.toString();

            // Store as last successful pattern for empty pattern reuse
            state().lastMatchUsedPFlag = regex.hasPreservesMatch;
            state().lastSuccessfulPattern = regex;

            if (regex.regexFlags.isNonDestructive()) {
                // /r modifier: return the modified string
                RuntimeScalar rv = new RuntimeScalar(finalResult);
                rv.tainted = inputTainted || patternTainted || replacementResultTainted;
                if (wasByteString && !resultNeedsUtf8 && !containsWideChars(finalResult)) {
                    rv.type = RuntimeScalarType.BYTE_STRING;
                }
                return rv;
            } else {
                // Save the modified string back to the original scalar
                RuntimeScalar substitutedValue = new RuntimeScalar(finalResult);
                substitutedValue.tainted = inputTainted || patternTainted || replacementResultTainted;
                if (wasByteString && !resultNeedsUtf8 && !containsWideChars(finalResult)) {
                    substitutedValue.type = RuntimeScalarType.BYTE_STRING;
                }
                string.set(substitutedValue);
                string.tainted = substitutedValue.tainted;
                // Return the number of substitutions made
                RuntimeScalar count = RuntimeScalarCache.getScalarInt(found);
                if (regex.regexFlags.isGlobalMatch() && (inputTainted || patternTainted)) {
                    count = count.propagateTaint(inputValue, quotedRegex);
                }
                return count;
            }
        } else {
            if (regex.regexFlags.isNonDestructive()) {
                // /r modifier with no matches: return the original string
                return string;
            } else {
                // Perl returns a defined false value for a destructive s/// that
                // does not match.  This is a false scalar, rather than an
                // ordinary empty string: it stringifies to "" but numifies to
                // zero without an "isn't numeric" warning.
                return scalarFalse;
            }
        }
    }

    private static RuntimeScalar stringifyReplacementValue(RuntimeScalar value) {
        return RuntimeScalarType.blessedId(value) != 0 ? Overload.stringify(value) : value;
    }

    private static boolean isReadOnlySubstitutionTarget(RuntimeScalar target) {
        if (target instanceof RuntimeBaseProxy proxy) {
            target = proxy.resolveLvalue();
        }
        return target instanceof RuntimeScalarReadOnly
                || target.type == RuntimeScalarType.READONLY_SCALAR
                || target instanceof RuntimeStashEntry;
    }

    /**
     * Method to implement Perl's reset() function.
     * Resets the `matched` flag for each cached regex.
     */
    public static void reset() {
        // Iterate over the state().compiledRegexCache and reset the `matched` flag for each cached regex
        for (Map.Entry<String, RuntimeRegex> entry : state().compiledRegexCache.entrySet()) {
            RuntimeRegex regex = entry.getValue();
            regex.matched = false; // Reset the matched field
        }
        // Also reset m?PAT? patterns cached per-callsite in state().optimizedRegexCache
        for (Map.Entry<Integer, RuntimeScalar> entry : state().optimizedRegexCache.entrySet()) {
            RuntimeScalar scalar = entry.getValue();
            if (scalar.value instanceof RuntimeRegex regex) {
                regex.matched = false;
            }
        }
    }

    /** Reset match-once state for static regex callsites in one package. */
    public static void reset(String packageName) {
        String normalizedPackage = packageName == null ? "main" : packageName;
        while (normalizedPackage.endsWith("::")) {
            normalizedPackage = normalizedPackage.substring(0, normalizedPackage.length() - 2);
        }
        RuntimeRegexState runtimeState = state();
        for (Map.Entry<Integer, RuntimeScalar> entry : runtimeState.optimizedRegexCache.entrySet()) {
            if (!normalizedPackage.equals(runtimeState.optimizedRegexCallsitePackages.get(entry.getKey()))) continue;
            RuntimeScalar scalar = entry.getValue();
            if (scalar.value instanceof RuntimeRegex regex) {
                regex.matched = false;
            }
        }
    }

    /**
     * Initialize/reset all regex state including special variables.
     * This should be called at the start of each script execution to ensure clean state.
     */
    public static void initialize() {
        state().clearMatchState();

        // Reset regex cache matched flags
        reset();
    }

    public static String matchString() {
        if (state().lastMatchedString != null) {
            // Current match data available
            return state().lastMatchedString;
        }
        return null;
    }

    public static String preMatchString() {
        if (state().globalMatchString != null && state().lastMatchStart != -1) {
            // Current match data available
            String result = state().globalMatchString.substring(0, state().lastMatchStart);
            return result;
        }
        return null;
    }

    public static String postMatchString() {
        if (state().globalMatchString != null && state().lastMatchEnd != -1) {
            // Current match data available
            String result = state().globalMatchString.substring(state().lastMatchEnd);
            return result;
        }
        return null;
    }

    public static String captureString(int group) {
        if (group <= 0) {
            return state().lastMatchedString;
        }
        if (state().lastCaptureGroups == null || group > state().lastCaptureGroups.length) {
            return null;
        }
        materializeProvisionalCapture(group);
        return state().lastCaptureGroups[group - 1];
    }

    public static String lastCaptureString() {
        if (state().lastCaptureGroups == null || state().lastCaptureGroups.length == 0) {
            return null;
        }
        // $+ returns the highest-numbered capture group that actually participated
        // in the match (i.e., is non-null). Non-participating groups in alternations
        // have null values from Java's Matcher.group().
        for (int i = state().lastCaptureGroups.length - 1; i >= 0; i--) {
            materializeProvisionalCapture(i + 1);
            if (state().lastCaptureGroups[i] != null) {
                return state().lastCaptureGroups[i];
            }
        }
        return null;
    }

    /**
     * Creates a RuntimeScalar from a regex match result string, preserving
     * BYTE_STRING type if the matched input was a byte string.
     */
    public static RuntimeScalar makeMatchResultScalar(String value) {
        if (value == null) {
            return RuntimeScalarCache.scalarUndef;
        }
        RuntimeScalar scalar = new RuntimeScalar(value);
        if (state().lastMatchWasByteString) {
            scalar.type = RuntimeScalarType.BYTE_STRING;
        }
        scalar.tainted = state().lastMatchResultsTainted;
        return scalar;
    }

    public static RuntimeScalar matcherStart(int group) {
        if (group == 0) {
            return publicMatcherOffset(state().lastMatchStart);
        }
        if (state().manualCaptureStarts != null && group > 0 && group <= state().manualCaptureStarts.length) {
            materializeProvisionalCapture(group);
            return publicMatcherOffset(state().manualCaptureStarts[group - 1]);
        }
        if (state().globalMatcher == null) {
            return scalarUndef;
        }
        try {
            if (group < 0 || group > state().globalMatcher.groupCount()) {
                return scalarUndef;
            }
            int start = state().globalMatcher.start(group);
            if (start == -1) {
                return scalarUndef;
            }
            return publicMatcherOffset(start);
        } catch (IllegalStateException e) {
            return scalarUndef;
        }
    }

    public static RuntimeScalar matcherEnd(int group) {
        if (group == 0) {
            return publicMatcherOffset(state().lastMatchEnd);
        }
        if (state().manualCaptureEnds != null && group > 0 && group <= state().manualCaptureEnds.length) {
            materializeProvisionalCapture(group);
            return publicMatcherOffset(state().manualCaptureEnds[group - 1]);
        }
        if (state().globalMatcher == null) {
            return scalarUndef;
        }
        try {
            if (group < 0 || group > state().globalMatcher.groupCount()) {
                return scalarUndef;
            }
            int end = state().globalMatcher.end(group);
            if (end == -1) {
                return scalarUndef;
            }
            return publicMatcherOffset(end);
        } catch (IllegalStateException e) {
            return scalarUndef;
        }
    }

    private static RuntimeScalar publicMatcherOffset(int matcherOffset) {
        RuntimeRegexState regexState = state();
        if (matcherOffset < 0) {
            return scalarUndef;
        }
        if (regexState.lastMatchWasByteString || regexState.globalMatchString == null) {
            return getScalarInt(matcherOffset);
        }
        return getScalarInt(PerlUtfString.perlOffsetForJavaIndex(
                regexState.globalMatchString, matcherOffset));
    }

    public static int matcherSize() {
        if (state().manualCaptureStarts != null) {
            return state().manualCaptureStarts.length + 1;
        }
        if (state().globalMatcher == null) {
            return 0;
        }
        int size = state().globalMatcher.groupCount();
        // +1 because groupCount is zero-based, and we include the entire match
        return size + 1;
    }

    private static void materializeProvisionalCapture(int group) {
        RuntimeRegexState regexState = state();
        RuntimeRegexState.ProvisionalCaptureResolver resolver =
                regexState.provisionalCaptureResolver;
        if (resolver == null || regexState.manualCaptureStarts == null
                || group <= 0 || group > regexState.manualCaptureStarts.length
                || regexState.manualCaptureStarts[group - 1] != Integer.MIN_VALUE) {
            return;
        }
        RuntimeRegexState.ProvisionalCapture capture = resolver.resolve(group);
        regexState.lastCaptureGroups[group - 1] = capture.value();
        regexState.manualCaptureStarts[group - 1] = capture.start();
        regexState.manualCaptureEnds[group - 1] = capture.end();
    }

    /** Perl trims trailing non-participating captures from {@code @-}, but not {@code @+}. */
    public static int matcherStartSize() {
        int size = matcherSize();
        while (size > 1 && !matcherStart(size - 1).getDefinedBoolean()) {
            size--;
        }
        return size;
    }

    /** Perl trims trailing non-participating buffers from {@code @{^CAPTURE}}. */
    public static int matcherCaptureSize() {
        int size = Math.max(0, matcherSize() - 1);
        while (size > 0 && captureString(size) == null) {
            size--;
        }
        return size;
    }

    /**
     * Check if a string contains any non-ASCII characters (code point > 127).
     * Used to determine if Unicode matching should be used.
     * 
     * @param s The string to check
     * @return true if the string contains non-ASCII characters
     */
    private static boolean hasNonAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 127) {
                return true;  // Early exit at first non-ASCII
            }
        }
        return false;
    }

    /**
     * Check if a string contains any Unicode characters (code point > 255).
     * Characters 128-255 are extended ASCII and don't require Unicode semantics.
     * Characters > 255 are true Unicode and should trigger Unicode \w, \d, \s.
     * 
     * @param s The string to check
     * @return true if the string contains Unicode characters (> 255)
     */
    private static boolean hasUnicodeChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 255) {
                return true;  // Early exit at first Unicode char
            }
        }
        return false;
    }

    private record ResolvedRegex(RuntimeRegex regex, boolean fromCompiledRegex) {}

    private static RegexFlags mergeOperationFlags(RegexFlags baseFlags, String modifiers, String patternString) {
        RegexFlags base = baseFlags != null ? baseFlags : fromModifiers("", patternString);
        RegexFlags operation = fromModifiers(modifiers == null ? "" : modifiers, patternString);

        return new RegexFlags(
                base.isGlobalMatch() || operation.isGlobalMatch(),
                base.keepCurrentPosition() || operation.keepCurrentPosition(),
                base.isNonDestructive() || operation.isNonDestructive(),
                base.isMatchExactlyOnce() || operation.isMatchExactlyOnce(),
                base.useGAssertion(),
                base.isExtendedWhitespace(),
                base.isEnhancedExtendedWhitespace(),
                base.isNonCapturing(),
                base.isOptimized() || operation.isOptimized(),
                base.isCaseInsensitive(),
                base.isMultiLine(),
                base.isDotAll(),
                base.isExtended(),
                base.preservesMatch() || operation.preservesMatch(),
                base.isUnicode(),
                base.isAscii(),
                base.isAsciiStrict(),
                base.isLocale(),
                base.allowEvalGroup() || operation.allowEvalGroup(),
                base.taintResults() || operation.taintResults()
        );
    }

    /**
     * Resolves a scalar to a RuntimeRegex, handling qr overloading if necessary.
     *
     * @param quotedRegex The scalar that might be a regex or have qr overloading
     * @return The resolved RuntimeRegex
     * @throws PerlCompilerException if qr overload doesn't return proper regex
     */
    private static RuntimeRegex resolveRegex(RuntimeScalar quotedRegex) {
        return resolveRegexWithOrigin(
                quotedRegex, RuntimeScalarCache.scalarEmptyString).regex();
    }

    private static ResolvedRegex resolveRegexWithOrigin(RuntimeScalar quotedRegex) {
        return resolveRegexWithOrigin(
                quotedRegex, RuntimeScalarCache.scalarEmptyString);
    }

    private static ResolvedRegex resolveRegexWithOrigin(
            RuntimeScalar quotedRegex, RuntimeScalar modifiers) {
        // Unwrap readonly scalar
        if (quotedRegex.type == RuntimeScalarType.READONLY_SCALAR) quotedRegex = (RuntimeScalar) quotedRegex.value;

        if (quotedRegex.value instanceof RuntimeRegexTemplate) {
            RuntimeScalar compiled = getQuotedRegex(quotedRegex, modifiers);
            return new ResolvedRegex((RuntimeRegex) compiled.value, false);
        }

        if (quotedRegex.type == RuntimeScalarType.REGEX) {
            return new ResolvedRegex((RuntimeRegex) quotedRegex.value, true);
        }

        // Check if the object has qr overloading
        int blessId = RuntimeScalarType.blessedId(quotedRegex);
        if (blessId < 0) {
            OverloadContext overloadCtx = OverloadContext.prepare(blessId);
            if (overloadCtx != null) {
                // Try qr overload
                RuntimeScalar overloadedResult = overloadCtx.tryOverload("(qr", new RuntimeArray(quotedRegex));
                if (overloadedResult != null) {
                    // The result must be a compiled regex
                    if (overloadedResult.type == RuntimeScalarType.REGEX) {
                        return new ResolvedRegex((RuntimeRegex) overloadedResult.value, true);
                    }
                    throw new PerlCompilerException("Overloaded qr did not return a REGEXP");
                }

                // Try fallback to string conversion
                RuntimeScalar fallbackResult = overloadCtx.tryOverloadFallback(quotedRegex, "(\"\"");
                if (fallbackResult != null) {
                    if (fallbackResult.type == RuntimeScalarType.REGEX) {
                        return new ResolvedRegex(
                                (RuntimeRegex) fallbackResult.value, true);
                    }
                    RuntimeScalar compiled = getQuotedRegex(
                            fallbackResult, modifiers);
                    return new ResolvedRegex((RuntimeRegex) compiled.value, false);
                }
            }
        }

        // Default: compile as string
        RuntimeScalar compiled = getQuotedRegex(quotedRegex, modifiers);
        return new ResolvedRegex((RuntimeRegex) compiled.value, false);
    }

    @Override
    public String toString() {
        if (scalarized) {
            String className = blessId == 0 ? "Regexp" : NameNormalizer.getBlessStr(blessId);
            return className + "=" + toStringRef();
        }
        // Construct the Perl-like regex string with flags
        String displayPattern = executableCallbacks.isEmpty()
                ? patternString
                : RuntimeRegexTemplate.displayPattern(patternString, executableCallbacks);
        if (regexFlags.isExtended() && endsInExtendedModeComment(displayPattern)) {
            // Perl terminates a trailing /x comment before adding the synthetic
            // close parenthesis of the canonical (?^flags:pattern) wrapper.
            displayPattern += "\n";
        }
        return "(?^" + regexFlags.toFlagString() + ":" + displayPattern + ")";
    }

    private static boolean endsInExtendedModeComment(String pattern) {
        boolean escaped = false;
        boolean inClass = false;
        boolean inComment = false;
        for (int i = 0; i < pattern.length(); i++) {
            char ch = pattern.charAt(i);
            if (inComment) {
                if (ch == '\n' || ch == '\r') inComment = false;
                continue;
            }
            if (escaped) {
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (ch == '[') {
                inClass = true;
            } else if (ch == ']' && inClass) {
                inClass = false;
            } else if (ch == '(' && !inClass
                    && (pattern.startsWith("(?{", i) || pattern.startsWith("(??{", i))) {
                i = skipExecutableRegexBlock(pattern,
                        i + (pattern.startsWith("(??{", i) ? 3 : 2));
            } else if (ch == '(' && !inClass && i + 2 < pattern.length()
                    && pattern.charAt(i + 1) == '?' && pattern.charAt(i + 2) == '#') {
                i += 3;
                while (i < pattern.length() && pattern.charAt(i) != ')') {
                    if (pattern.charAt(i) == '\\' && i + 1 < pattern.length()) i++;
                    i++;
                }
            } else if (ch == '#' && !inClass) {
                inComment = true;
            }
        }
        return inComment;
    }

    private static int skipExecutableRegexBlock(String pattern, int braceIndex) {
        int depth = 1;
        char quote = 0;
        boolean escaped = false;
        for (int i = braceIndex + 1; i < pattern.length(); i++) {
            char ch = pattern.charAt(i);
            if (escaped) {
                escaped = false;
            } else if (ch == '\\') {
                escaped = true;
            } else if (quote != 0) {
                if (ch == quote) quote = 0;
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == '{') {
                depth++;
            } else if (ch == '}' && --depth == 0) {
                return i;
            }
        }
        return pattern.length() - 1;
    }

    String toExecutableString() {
        return "(?^" + regexFlags.toFlagString() + ":" + patternString + ")";
    }

    /**
     * Returns just the extended character class content if this is an extended character class,
     * otherwise returns the full stringified pattern. This is used when interpolating into
     * another extended character class.
     *
     * @return The extended character class content or full pattern
     */
    public String toExtendedCharClassString() {
        // Check if this is an extended character class pattern
        if (patternString != null && patternString.startsWith("(?[") && patternString.endsWith("])")) {
            // Return just the (?[...]) part without the outer (?^FLAGS:...)
            return patternString;
        }
        // Not an extended character class, return full stringified form
        return toString();
    }

    /**
     * Returns a string representation of the regex reference.
     *
     * @return A string representing the regex reference.
     */
    public String toStringRef() {
        if (scalarized) {
            return "SCALAR(0x" + referenceAddressHex() + ")";
        }
        return "REGEXP(0x" + Integer.toHexString(this.hashCode()) + ")";
    }

    /** Replace the scalar PV exposed by dereferencing a first-class qr value. */
    public void setScalarValue(String value) {
        scalarized = true;
        scalarizedValue = value;
    }

    public String scalarValueString() {
        return scalarized ? scalarizedValue == null ? "" : scalarizedValue : toString();
    }

    public boolean isScalarized() {
        return scalarized;
    }

    /**
     * Returns the integer representation of the regex reference.
     *
     * @return The hash code of the regex.
     */
    public int getIntRef() {
        return this.hashCode();
    }

    /**
     * Returns the double representation of the regex reference.
     *
     * @return The hash code of the regex.
     */
    public double getDoubleRef() {
        return this.hashCode();
    }

    /**
     * Evaluates the boolean representation of the regex reference.
     *
     * @return Always true for regex references.
     */
    public boolean getBooleanRef() {
        return true;
    }

    // Abstract methods from RuntimeBase that need to be implemented

    @Override
    public void addToArray(RuntimeArray array) {
        array.add(new RuntimeScalar(this));
    }

    @Override
    public RuntimeScalar scalar() {
        return new RuntimeScalar(this);
    }

    @Override
    public RuntimeList getList() {
        RuntimeList list = new RuntimeList();
        list.add(new RuntimeScalar(this));
        return list;
    }

    @Override
    public RuntimeArray setArrayOfAlias(RuntimeArray arr) {
        // For regex objects, we don't support array aliasing
        return arr;
    }

    @Override
    public int countElements() {
        return 1; // A regex object counts as 1 element
    }

    @Override
    public boolean getBoolean() {
        return true; // Regex objects are always true
    }

    @Override
    public boolean getDefinedBoolean() {
        return true; // Regex objects are always defined
    }

    @Override
    public RuntimeScalar createReference() {
        return new RuntimeScalar(this);
    }

    @Override
    public RuntimeBase undefine() {
        // Cannot undefine a regex object, return as-is
        return this;
    }

    @Override
    public RuntimeScalar addToScalar(RuntimeScalar scalar) {
        return scalar.addToScalar(new RuntimeScalar(this));
    }

    @Override
    public RuntimeArray setFromList(RuntimeList list) {
        // Regex objects don't support setting from list
        return new RuntimeArray();
    }

    @Override
    public RuntimeArray keys() {
        // Regex objects don't have keys
        return new RuntimeArray();
    }

    @Override
    public RuntimeArray values() {
        RuntimeArray arr = new RuntimeArray();
        arr.add(new RuntimeScalar(this));
        return arr;
    }

    @Override
    public RuntimeList each(int ctx) {
        // Regex objects don't support each operation
        return new RuntimeList();
    }

    @Override
    public RuntimeScalar chop() {
        // Cannot chop a regex object
        return scalarUndef;
    }

    @Override
    public RuntimeScalar chomp() {
        // Cannot chomp a regex object
        return scalarUndef;
    }

    @Override
    public Iterator<RuntimeScalar> iterator() {
        // Return a single-element iterator containing this regex as a scalar
        return new Iterator<RuntimeScalar>() {
            private boolean hasNext = true;

            @Override
            public boolean hasNext() {
                return hasNext;
            }

            @Override
            public RuntimeScalar next() {
                if (hasNext) {
                    hasNext = false;
                    return new RuntimeScalar(RuntimeRegex.this);
                }
                throw new java.util.NoSuchElementException();
            }
        };
    }

    // DynamicState interface methods

    @Override
    public void dynamicSaveState() {
        // For regex objects, we don't need to save state as they are immutable
        // The only mutable state is the 'matched' flag for match-once regexes
        // which is handled internally
    }

    @Override
    public void dynamicRestoreState() {
        // For regex objects, we don't need to restore state as they are immutable
        // The only mutable state is the 'matched' flag for match-once regexes
        // which is handled internally
    }

    /**
     * Gets the last matched code block constant value for $^R.
     * The value is encoded in the capture group name itself (e.g., cb00000340032).
     *
     * @return The constant value for $^R, or null if no code block was matched
     */
    public RuntimeScalar getLastCodeBlockResult() {
        RegexMatcher matcher = state().globalMatcher;
        if (matcher == null) {
            return null;
        }

        // Get named groups from the pattern (same as %CAPTURE does)
        Map<String, Integer> namedGroups = matcher.namedGroups();
        if (namedGroups == null) {
            return null;
        }

        // Find the code block capture with the HIGHEST counter that matched
        // For multiple code blocks like a(?{1})b(?{2})c, we want cb011 (counter 11), not cb010 (counter 10)
        String lastMatchedCapture = null;
        int maxCounter = -1;

        for (String groupName : namedGroups.keySet()) {
            if (CaptureNameEncoder.isCodeBlockCapture(groupName)) {
                try {
                    String value = matcher.group(groupName);
                    // If this group matched (even if empty string)
                    if (value != null) {
                        // Extract counter from name: cb010... -> 10
                        int counter = Integer.parseInt(groupName.substring(2, 5));
                        if (counter > maxCounter) {
                            maxCounter = counter;
                            lastMatchedCapture = groupName;
                        }
                    }
                } catch (Exception e) {
                    // Group doesn't exist or didn't match, or parse error
                }
            }
        }

        // Decode the value from the capture name using CaptureNameEncoder
        if (lastMatchedCapture != null) {
            return CaptureNameEncoder.decodeCodeBlockValue(lastMatchedCapture);
        }

        return null;
    }

    /**
     * Check if a string contains any characters with codepoints > 255.
     * Used to determine if a substitution result should be upgraded from
     * BYTE_STRING to STRING (e.g., when the replacement introduced wide characters).
     */
    private static boolean containsWideChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 255) {
                return true;
            }
        }
        return false;
    }

}
