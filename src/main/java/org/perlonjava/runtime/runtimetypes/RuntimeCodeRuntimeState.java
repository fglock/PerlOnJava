package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.frontend.astnode.OperatorNode;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Runtime-owned compilation handoff, eval, and method-dispatch cache state. */
public final class RuntimeCodeRuntimeState {
    static final int METHOD_CALL_CACHE_SIZE = 4096;
    private static final int EVAL_CACHE_SIZE = 100;
    private static final int METHOD_HANDLE_CACHE_SIZE = 100;

    final IdentityHashMap<OperatorNode, Integer> evalBeginIds = new IdentityHashMap<>();
    final Map<String, Class<?>> evalCache = lruMap(EVAL_CACHE_SIZE);
    final Map<Class<?>, Constructor<?>> evalConstructorCache = lruMap(EVAL_CACHE_SIZE);
    final Map<Class<?>, RuntimeCode.EvalClassMeta> evalClassMetaCache = lruMap(EVAL_CACHE_SIZE);
    final Map<Class<?>, MethodHandle> methodHandleCache = lruMap(METHOD_HANDLE_CACHE_SIZE);
    final HashMap<String, Class<?>> anonymousSubs = new HashMap<>();
    RuntimeCode mainCode;
    final HashMap<String, String> deparseSourceTextsByClassName = new HashMap<>();
    final HashMap<String, Object> interpretedSubs = new HashMap<>();
    final HashMap<String, EmitterContext> evalContexts = new HashMap<>();
    final ConcurrentHashMap<String, RuntimeBase[]> padConstantsByClassName =
            new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, String[]> stableHashMutationMethodKeysByClassName =
            new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Map<String, RuntimeBase[]>> embeddedPadConstantsByClassName =
            new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Map<String, Set<String>>> embeddedPadConstantDescendantsByClassName =
            new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Set<String>> disabledWarningsByClassName =
            new ConcurrentHashMap<>();

    final long[] inlineCacheKey = new long[METHOD_CALL_CACHE_SIZE];
    final RuntimeCode[] inlineCacheCode = new RuntimeCode[METHOD_CALL_CACHE_SIZE];
    // Class-name invocant cache. A hit must match the invocant string, the
    // method name and the caller package, because those determine both the
    // filehandle probe and the resolved class.
    final String[] classMethodCacheInvocant = new String[METHOD_CALL_CACHE_SIZE];
    final String[] classMethodCacheMethod = new String[METHOD_CALL_CACHE_SIZE];
    final String[] classMethodCachePackage = new String[METHOD_CALL_CACHE_SIZE];
    final String[] classMethodCacheGlobName = new String[METHOD_CALL_CACHE_SIZE];
    final RuntimeCode[] classMethodCacheCode = new RuntimeCode[METHOD_CALL_CACHE_SIZE];

    private int nextMethodCallsiteId;
    private int nextRuntimeEvalId = 1;
    private int lastStableHashMethodBlessId;
    private boolean lastStableHashMethodBlessIdCached;
    private boolean lastStableHashMethodHashDereferenceAllowed;
    private final Map<String, Integer> nextRuntimeEvalIdsBySource = new HashMap<>();
    boolean disassemble = System.getenv("JPERL_DISASSEMBLE") != null;
    boolean useInterpreter = System.getenv("JPERL_INTERPRETER") != null;
    boolean lexicalAliasSupportEnabled;
    /** Whether string evals need operation metadata for runtime inspection. */
    boolean inspectStringEvalOptrees;

    private static <K, V> Map<K, V> lruMap(int maximumSize) {
        return new LinkedHashMap<K, V>(maximumSize, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<K, V> eldest) {
                return size() > maximumSize;
            }
        };
    }

    synchronized int allocateMethodCallsiteId() {
        return nextMethodCallsiteId++ % METHOD_CALL_CACHE_SIZE;
    }

    synchronized String nextEvalFilename() {
        return "(eval " + nextRuntimeEvalId++ + ")";
    }

    /**
     * Allocate an eval filename in the calling source's namespace.  Perl's
     * {@code (eval N)} labels are local to the file that executes eval STRING:
     * evals run while loading another module must not advance the caller's
     * visible sequence.
     */
    synchronized String nextEvalFilename(String sourceName) {
        String source = sourceName == null || sourceName.isEmpty() ? "-" : sourceName;
        int nextId = nextRuntimeEvalIdsBySource.getOrDefault(source, 1);
        nextRuntimeEvalIdsBySource.put(source, nextId + 1);
        return "(eval " + nextId + ")";
    }

    /**
     * Copy immutable compile-time descriptors referenced by cloned CODE objects.
     * Runtime eval results, generated-class caches, inline caches, and allocation
     * counters deliberately remain private to the fresh child runtime.
     */
    void snapshotCompiledMetadataInto(RuntimeCodeRuntimeState child) {
        child.evalContexts.putAll(evalContexts);
        stableHashMutationMethodKeysByClassName.forEach((name, keys) ->
                child.stableHashMutationMethodKeysByClassName.put(name, keys.clone()));
        disabledWarningsByClassName.forEach((name, categories) ->
                child.disabledWarningsByClassName.put(name, Set.copyOf(categories)));
        // A child inherits the parent's loaded-module/runtime feature surface.
        // PadWalker, Devel::LexAlias, and runtime regex source all depend on
        // live lexical registration after the snapshot; leaving this false in
        // the child silently replaced those captures with undef.
        child.lexicalAliasSupportEnabled = lexicalAliasSupportEnabled;
        child.inspectStringEvalOptrees = inspectStringEvalOptrees;
    }

    RuntimeCode cachedInlineMethod(int callsiteId, int blessId, int methodHash) {
        int index = callsiteId & (METHOD_CALL_CACHE_SIZE - 1);
        return inlineCacheKey[index] == inlineMethodCacheKey(blessId, methodHash)
                ? inlineCacheCode[index]
                : null;
    }

    void cacheInlineMethod(int callsiteId, int blessId, int methodHash, RuntimeCode code) {
        int index = callsiteId & (METHOD_CALL_CACHE_SIZE - 1);
        inlineCacheKey[index] = inlineMethodCacheKey(blessId, methodHash);
        inlineCacheCode[index] = code;
    }

    /**
     * Returns the cached method for a class-name invocant, or null. The caller
     * still has to prove that the returned glob name does not name an open
     * filehandle, since opening one does not invalidate method caches.
     */
    int cachedClassMethodIndex(int callsiteId, String invocant, String method, String pkg) {
        int index = callsiteId & (METHOD_CALL_CACHE_SIZE - 1);
        String cachedInvocant = classMethodCacheInvocant[index];
        if (cachedInvocant == null || classMethodCacheCode[index] == null) return -1;
        if (cachedInvocant != invocant && !cachedInvocant.equals(invocant)) return -1;
        String cachedMethod = classMethodCacheMethod[index];
        if (cachedMethod != method && !cachedMethod.equals(method)) return -1;
        String cachedPackage = classMethodCachePackage[index];
        if (cachedPackage != pkg && !cachedPackage.equals(pkg)) return -1;
        return index;
    }

    void cacheClassMethod(int callsiteId, String invocant, String method, String pkg,
                          String globName, RuntimeCode code) {
        int index = callsiteId & (METHOD_CALL_CACHE_SIZE - 1);
        classMethodCacheInvocant[index] = invocant;
        classMethodCacheMethod[index] = method;
        classMethodCachePackage[index] = pkg;
        classMethodCacheGlobName[index] = globName;
        classMethodCacheCode[index] = code;
    }

    private static long inlineMethodCacheKey(int blessId, int methodHash) {
        return ((long) blessId << Integer.SIZE) | (methodHash & 0xffff_ffffL);
    }

    void clearInlineMethodCache() {
        Arrays.fill(inlineCacheKey, 0L);
        Arrays.fill(inlineCacheCode, null);
        Arrays.fill(classMethodCacheCode, null);
        Arrays.fill(classMethodCacheInvocant, null);
        clearStableHashMethodBlessIdCache();
    }

    boolean stableHashMethodHashDereferenceAllowed(RuntimeScalar invocant) {
        int blessId = ((RuntimeBase) invocant.value).blessId;
        if (lastStableHashMethodBlessIdCached
                && lastStableHashMethodBlessId == blessId) {
            return lastStableHashMethodHashDereferenceAllowed;
        }
        int effectiveBlessId = NameNormalizer.getEffectiveBlessId(blessId);
        boolean allowed = effectiveBlessId >= 0
                || !OverloadContext.hasDirectOverload(invocant, "(%{}");
        lastStableHashMethodBlessId = blessId;
        lastStableHashMethodBlessIdCached = true;
        lastStableHashMethodHashDereferenceAllowed = allowed;
        return allowed;
    }

    void clearStableHashMethodBlessIdCache() {
        lastStableHashMethodBlessIdCached = false;
    }

    void clearCaches() {
        evalBeginIds.clear();
        evalCache.clear();
        evalConstructorCache.clear();
        evalClassMetaCache.clear();
        methodHandleCache.clear();
        anonymousSubs.clear();
        mainCode = null;
        deparseSourceTextsByClassName.clear();
        interpretedSubs.clear();
        evalContexts.clear();
        padConstantsByClassName.clear();
        stableHashMutationMethodKeysByClassName.clear();
        embeddedPadConstantsByClassName.clear();
        embeddedPadConstantDescendantsByClassName.clear();
        disabledWarningsByClassName.clear();
        nextMethodCallsiteId = 0;
        clearInlineMethodCache();
    }
}
