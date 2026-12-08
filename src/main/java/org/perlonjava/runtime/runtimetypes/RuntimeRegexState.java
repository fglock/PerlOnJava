package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.runtime.regex.RegexMatcher;
import org.perlonjava.runtime.regex.RuntimeRegex;

import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Mutable regular-expression state owned by one {@link PerlRuntime}.
 *
 * <p>Compiled patterns and Perl-visible match state live here so two runtimes
 * may match concurrently without sharing captures, {@code pos()}, match-once,
 * or {@code /o} state.</p>
 */
public final class RuntimeRegexState {
    /**
     * Resolves a capture while a regex callback is executing.  The matcher is
     * paused during that callback, so individual captures can be materialized
     * only when Perl code actually reads them.
     */
    public interface ProvisionalCaptureResolver {
        ProvisionalCapture resolve(int group);
    }

    public record ProvisionalCapture(String value, int start, int end) {}

    public static final int MAX_REGEX_CACHE_SIZE = 1000;
    static final int MAX_POSITION_CACHE_SIZE = 1000;

    public RegexMatcher globalMatcher;
    public String globalMatchString;
    public String lastMatchedString;
    public int lastMatchStart = -1;
    public int lastMatchEnd = -1;
    public String lastSuccessfulMatchedString;
    public int lastSuccessfulMatchStart = -1;
    public int lastSuccessfulMatchEnd = -1;
    public String lastSuccessfulMatchString;
    public RuntimeRegex lastSuccessfulPattern;
    public boolean lastMatchUsedPFlag;
    public boolean lastMatchUsedBackslashK;
    public String[] lastCaptureGroups;
    public String lastClosedCapture;
    public boolean lastParenMatchOverrideActive;
    public String lastParenMatchOverride;
    public Map<String, List<String>> lastNamedCaptureGroups;
    /** Named groups available from a paused callback matcher, by Perl name. */
    public Map<String, List<Integer>> provisionalNamedCaptureGroups;
    public boolean lastMatchWasByteString;
    public boolean lastMatchResultsTainted;
    public int[] manualCaptureStarts;
    public int[] manualCaptureEnds;
    public ProvisionalCaptureResolver provisionalCaptureResolver;

    /** Per-runtime locale publication used by matcher-time /l resolution. */
    public final RuntimeLocaleState localeState = new RuntimeLocaleState();

    /** Per-runtime callsite state for static matches, {@code /o}, and {@code m?PAT?}. */
    public final Map<Integer, RuntimeScalar> optimizedRegexCache = new LinkedHashMap<>();
    /** Last compiled dynamic regex at each match or qr// call site. */
    public final Map<Integer, String> dynamicRegexCompileKeys = new LinkedHashMap<>();
    public final Map<Integer, RuntimeRegex> dynamicRegexCompileCache = new LinkedHashMap<>();
    /** Package and stable numeric key for each compiled static-regex call site. */
    public final Map<String, Integer> optimizedRegexCallsiteIds = new LinkedHashMap<>();
    public final Map<Integer, String> optimizedRegexCallsitePackages = new LinkedHashMap<>();
    public int nextOptimizedRegexCallsiteId = 1;
    /** Stable scalar identities for literal regex targets, keyed by compiled call site. */
    public final Map<Integer, RuntimeScalar> literalRegexTargets = new LinkedHashMap<>();
    public final Map<String, String> userUnicodePropertyCache = new LinkedHashMap<>();
    public final Map<String, String> userUnicodePropertyFailureCache = new LinkedHashMap<>();

    /**
     * Per-runtime compiled templates. Some templates support deferred runtime
     * properties, so keeping the cache local also prevents cross-runtime
     * recompilation and invalidation.
     */
    public final Map<String, RuntimeRegex> compiledRegexCache =
            new LinkedHashMap<String, RuntimeRegex>(MAX_REGEX_CACHE_SIZE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, RuntimeRegex> eldest) {
                    return size() > MAX_REGEX_CACHE_SIZE;
                }
            };

    /** Regex objects whose lexical debug lifecycle is active in this runtime. */
    public final List<RuntimeRegex> activeDebugRegexes = new ArrayList<>();
    /**
     * Successful literal-validation traces awaiting their corresponding
     * runtime constructions. Counts preserve distinct same-source call sites.
     */
    private final Map<String, Integer> pendingLiteralDebugCompilations =
            new LinkedHashMap<>();
    /** Failed top-level CLI regexes whose free follows the fatal diagnostic. */
    public final List<RuntimeRegex> pendingFailedCompileDebugFrees =
            new ArrayList<>();

    /** Per-runtime {@code pos()} values and zero-length-match bookkeeping. */
    final Map<RuntimeScalar, RuntimePosLvalue.CacheEntry> positionCache =
            new LinkedHashMap<RuntimeScalar, RuntimePosLvalue.CacheEntry>(
                    MAX_POSITION_CACHE_SIZE, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(
                        Map.Entry<RuntimeScalar, RuntimePosLvalue.CacheEntry> eldest) {
                    return size() > MAX_POSITION_CACHE_SIZE;
                }
            };

    public void clearMatchState() {
        globalMatcher = null;
        globalMatchString = null;
        lastMatchedString = null;
        lastMatchStart = -1;
        lastMatchEnd = -1;
        lastSuccessfulMatchedString = null;
        lastSuccessfulMatchStart = -1;
        lastSuccessfulMatchEnd = -1;
        lastSuccessfulMatchString = null;
        lastSuccessfulPattern = null;
        lastMatchUsedPFlag = false;
        lastMatchUsedBackslashK = false;
        lastCaptureGroups = null;
        lastClosedCapture = null;
        lastParenMatchOverrideActive = false;
        lastParenMatchOverride = null;
        lastNamedCaptureGroups = null;
        provisionalNamedCaptureGroups = null;
        lastMatchWasByteString = false;
        lastMatchResultsTainted = false;
        manualCaptureStarts = null;
        manualCaptureEnds = null;
        provisionalCaptureResolver = null;
    }

    /**
     * Start a new top-level script in the same managed runtime.
     *
     * <p>User-property results are deliberately retained: they can be seeded
     * before lazy initialization and are the only regex metadata inherited by
     * an ithread snapshot. Callsite identities, match/pos state, compiled
     * programs, and debug lifecycle records belong to one top-level script
     * and must not collide with the next script's reused integer IDs.</p>
     */
    public void resetForTopLevel() {
        compiledRegexCache.clear();
        optimizedRegexCache.clear();
        dynamicRegexCompileKeys.clear();
        dynamicRegexCompileCache.clear();
        optimizedRegexCallsiteIds.clear();
        optimizedRegexCallsitePackages.clear();
        nextOptimizedRegexCallsiteId = 1;
        literalRegexTargets.clear();
        positionCache.clear();
        activeDebugRegexes.clear();
        if (PerlRuntime.current().perlThreadId() == 0) {
            PerlRuntime.current().threadRegistry()
                    .regexDebugCompileReports().clear();
        }
        pendingLiteralDebugCompilations.clear();
        pendingFailedCompileDebugFrees.clear();
        clearMatchState();
    }

    public void recordLiteralDebugCompilation(String key) {
        pendingLiteralDebugCompilations.merge(key, 1, Integer::sum);
    }

    public Set<String> reportedDebugCompilations() {
        return PerlRuntime.current().threadRegistry().regexDebugCompileReports();
    }

    public boolean consumeLiteralDebugCompilation(String key) {
        Integer count = pendingLiteralDebugCompilations.get(key);
        if (count == null) return false;
        if (count == 1) {
            pendingLiteralDebugCompilations.remove(key);
        } else {
            pendingLiteralDebugCompilations.put(key, count - 1);
        }
        return true;
    }

    /** Copy immutable regex metadata that Perl ithreads inherit at creation. */
    void snapshotInto(RuntimeRegexState target) {
        target.userUnicodePropertyCache.putAll(userUnicodePropertyCache);
        // Compile-report deduplication is held by the shared thread registry,
        // so it also covers lazy literal validation that happens after this
        // snapshot. The per-runtime pending lifecycle counts are copied below.
        // Literal validation happens while the parent compiles the source, but
        // the matching RuntimeRegex is constructed lazily when the call site
        // executes.  A child created between those two points inherits the
        // compiled literal and must also inherit its pending debug transcript;
        // otherwise it reports compilation again inside the child trace.
        target.pendingLiteralDebugCompilations.putAll(
                pendingLiteralDebugCompilations);
        localeState.snapshotInto(target.localeState);
    }
}
