package org.perlonjava.runtime;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.Set;
import org.perlonjava.runtime.runtimetypes.GlobalContext;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.PerlRuntime;
import org.perlonjava.runtime.runtimetypes.RuntimeHash;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

/**
 * Registry for per-closure warning bits storage.
 * 
 * Each subroutine/closure stores its compile-time warning bits here,
 * allowing caller() to return accurate warning bits for any stack frame.
 * 
 * JVM Backend: Classes register their bits in static initializer.
 * Interpreter Backend: InterpretedCode registers bits in constructor.
 * 
 * At runtime, caller() looks up warning bits by class name.
 * 
 * Additionally, a ThreadLocal stack tracks the "current" warning bits
 * for runtime code that needs to check FATAL warnings.
 */
public class WarningBitsRegistry {
    
    private static CompilationRuntimeState state() {
        return PerlRuntime.current().compilationState;
    }
    
    /**
     * Registers the warning bits for a class.
     * Called at class load time (static initializer) for JVM backend,
     * or from InterpretedCode constructor for interpreter backend.
     *
     * @param className The fully-qualified class name
     * @param bits The Perl 5 compatible warning bits string
     */
    public static void register(String className, String bits) {
        if (className != null && bits != null) {
            CompilationRuntimeState state = state();
            state.warningBitsByClass.put(className, bits);
            state.warningBitsByClassVersion++;
        }
    }
    
    /**
     * Gets the warning bits for a class.
     * Called by caller() to retrieve warning bits for a stack frame.
     *
     * @param className The fully-qualified class name
     * @return The warning bits string, or null if not registered
     */
    public static String get(String className) {
        if (className == null) {
            return null;
        }
        return state().warningBitsByClass.get(className);
    }
    
    /**
     * Pushes warning bits onto the current context stack.
     * Called when entering a subroutine or code block with warning settings.
     *
     * @param bits The warning bits string
     */
    public static void pushCurrent(String bits) {
        pushCurrent(bits, state());
    }

    public static void pushCurrent(String bits, CompilationRuntimeState state) {
        if (bits != null) {
            state.currentWarningBitsStack.push(bits);
        }
    }
    
    /**
     * Pops warning bits from the current context stack.
     * Called when exiting a subroutine or code block.
     */
    public static void popCurrent() {
        popCurrent(state());
    }

    public static void popCurrent(CompilationRuntimeState state) {
        Deque<String> stack = state.currentWarningBitsStack;
        if (!stack.isEmpty()) {
            stack.pop();
        }
    }
    
    /**
     * Gets the current warning bits from the context stack.
     * Used by runtime code to check FATAL warnings.
     *
     * @return The current warning bits string, or null if stack is empty
     */
    public static String getCurrent() {
        Deque<String> stack = state().currentWarningBitsStack;
        return stack.isEmpty() ? null : stack.peek();
    }
    
    /**
     * Clears all registered warning bits and the current context stack.
     * Called by PerlLanguageProvider.resetAll() during reinitialization.
     */
    public static void clear() {
        state().clear();
    }
    
    /**
     * Sets the warning bits for the current call site.
     * Called at runtime when 'use warnings' / 'no warnings' pragmas are encountered.
     * This provides per-statement granularity for caller()[9].
     *
     * @param bits The warning bits string for the current call site
     */
    public static void setCallSiteBits(String bits) {
        state().callSiteWarningBits = bits;
    }

    /** Update the invoking Perl frame's warning bits from a runtime pragma import. */
    public static void setImportingCallerBits(String bits) {
        setImportingCallerBits(bits, 1);
    }

    public static void setImportingCallerBits(String bits, int physicalFrames) {
        CompilationRuntimeState state = state();
        int framesToUpdate = Math.min(Math.max(physicalFrames, 0),
                state.callerWarningBitsStack.size());
        if (framesToUpdate == 0) {
            state.callSiteWarningBits = bits;
        } else {
            for (int i = 0; i < framesToUpdate; i++) state.callerWarningBitsStack.pop();
            for (int i = 0; i < framesToUpdate; i++) {
                state.callerWarningBitsStack.push(bits != null ? bits : "");
            }
        }
    }

    public static String getImportingCallerBits() {
        CompilationRuntimeState state = state();
        return state.callerWarningBitsStack.isEmpty()
                ? state.callSiteWarningBits
                : emptyToNull(state.callerWarningBitsStack.peek());
    }
    
    /**
     * Gets the warning bits for the current call site.
     *
     * @return The current call-site warning bits, or null if not set
     */
    public static String getCallSiteBits() {
        return state().callSiteWarningBits;
    }

    public static void setRuntimeWarningBits(String bits) {
        state().runtimeWarningBits = bits;
    }

    public static String getRuntimeWarningBits() {
        return state().runtimeWarningBits;
    }

    public static void setRuntimeDisabledWarningCategories(Set<String> categories) {
        state().runtimeDisabledWarningCategories = categories;
    }

    public static Set<String> getRuntimeDisabledWarningCategories() {
        return state().runtimeDisabledWarningCategories;
    }

    public static boolean isRuntimeWarningCategoryDisabled(String category) {
        Set<String> disabled = state().runtimeDisabledWarningCategories;
        return disabled != null && (disabled.contains("all") || disabled.contains(category));
    }
    
    /**
     * Saves the current call-site bits onto the caller stack.
     * Called by RuntimeCode.apply() before entering a subroutine.
     * This preserves the caller's warning bits so caller()[9] can retrieve them.
     */
    public static void pushCallerBits() {
        pushCallerBits(state());
    }

    public static void pushCallerBits(CompilationRuntimeState state) {
        pushCallerBits(state, state.runtimeDisabledWarningCategories);
    }

    public static void pushCallerBits(
            CompilationRuntimeState state,
            Set<String> callerDisabledWarningCategories) {
        String bits = state.callSiteWarningBits;
        // The interpreter has no emitted runtime instruction for every
        // compile-time pragma node. When no per-call-site value is available,
        // the active caller code's bits are the correct fallback for
        // caller()[9] and eval-generated warning restoration.
        if (bits == null) {
            Deque<String> current = state.currentWarningBitsStack;
            bits = current.isEmpty() ? null : current.peek();
        }
        state.callerWarningBitsStack.push(bits != null ? bits : "");
        state.callerDisabledWarningCategoriesStack.push(
                callerDisabledWarningCategories == null
                        || callerDisabledWarningCategories.isEmpty()
                        ? Collections.emptySet()
                        : Set.copyOf(callerDisabledWarningCategories));
    }
    
    /**
     * Restores the caller's call-site bits from the caller stack.
     * Called by RuntimeCode.apply() after a subroutine returns.
     */
    public static void popCallerBits() {
        popCallerBits(state());
    }

    public static void popCallerBits(CompilationRuntimeState state) {
        Deque<String> stack = state.callerWarningBitsStack;
        if (!stack.isEmpty()) {
            stack.pop();
        }
        Deque<Set<String>> disabledStack = state.callerDisabledWarningCategoriesStack;
        if (!disabledStack.isEmpty()) {
            disabledStack.pop();
        }
    }
    
    /**
     * Gets the caller's warning bits at a given frame depth.
     * Frame 0 = immediate caller, frame 1 = caller's caller, etc.
     * Used by caller()[9] for per-call-site warning bits.
     *
     * @param frame The frame depth (0 = immediate caller)
     * @return The warning bits string, or null if not available
     */
    public static String getCallerBitsAtFrame(int frame) {
        Deque<String> stack = state().callerWarningBitsStack;
        if (stack.isEmpty()) {
            return null;
        }
        // Stack is LIFO: top = most recent caller (frame 0)
        int index = 0;
        for (String bits : stack) {
            if (index == frame) {
                return bits.isEmpty() ? null : bits;
            }
            index++;
        }
        return null;
    }

    /** Explicit lexical warning suppressions saved for the same logical caller frame. */
    public static Set<String> getCallerDisabledWarningsAtFrame(int frame) {
        if (frame < 0) return null;
        int index = 0;
        for (Set<String> categories : state().callerDisabledWarningCategoriesStack) {
            if (index++ == frame) return categories;
        }
        return null;
    }
    
    /**
     * Returns the number of registered classes.
     * Useful for debugging and testing.
     *
     * @return The number of registered class → bits mappings
     */
    public static int size() {
        return state().warningBitsByClass.size();
    }
    
    // ===== $^H (hints) support for caller()[8] =====
    
    /**
     * Sets the compile-time $^H value for the current call site.
     * Called at runtime when pragmas (use strict, etc.) are encountered.
     *
     * @param hints The $^H bitmask
     */
    public static void setCallSiteHints(int hints) {
        state().callSiteHints = hints;
    }

    public static void setCallSiteHints(CompilationRuntimeState state, int hints) {
        state.callSiteHints = hints;
    }

    /** Set hints emitted from a compiled source location, separate from runtime imports. */
    public static void setCompiledCallSiteHints(int hints) {
        setCompiledCallSiteHints(state(), hints);
    }

    public static void setCompiledCallSiteHints(CompilationRuntimeState state, int hints) {
        state.callSiteHints = hints;
        state.lexicalCallSiteHints = hints;
    }
    
    /**
     * Gets the $^H value for the current call site.
     *
     * @return The current call-site $^H value
     */
    public static int getCallSiteHints() {
        return state().callSiteHints;
    }

    public static int getCallSiteHints(CompilationRuntimeState state) {
        return state.callSiteHints;
    }
    
    /**
     * Saves the current call-site $^H onto the caller stack.
     * Called by RuntimeCode.apply() before entering a subroutine.
     */
    public static void pushCallerHints() {
        pushCallerHints(state());
    }

    public static void pushCallerHints(CompilationRuntimeState state) {
        state.callerHintsStack.push(state.callSiteHints);
        state.callerLexicalHintsStack.push(state.lexicalCallSiteHints);
    }
    
    /**
     * Restores the caller's $^H from the caller stack.
     * Called by RuntimeCode.apply() after a subroutine returns.
     */
    public static void popCallerHints() {
        popCallerHints(state());
    }

    public static void popCallerHints(CompilationRuntimeState state) {
        Deque<Integer> stack = state.callerHintsStack;
        if (!stack.isEmpty()) {
            stack.pop();
        }
        if (!state.callerLexicalHintsStack.isEmpty()) {
            state.lexicalCallSiteHints = state.callerLexicalHintsStack.pop();
        }
    }
    
    /**
     * Gets the caller's $^H at a given frame depth.
     * Frame 0 = immediate caller, frame 1 = caller's caller, etc.
     * Used by caller()[8].
     *
     * @param frame The frame depth (0 = immediate caller)
     * @return The $^H value, or -1 if not available
     */
    public static int getCallerHintsAtFrame(int frame) {
        Deque<Integer> stack = state().callerHintsStack;
        if (stack.isEmpty()) {
            return -1;
        }
        int index = 0;
        for (int hints : stack) {
            if (index == frame) {
                return hints;
            }
            index++;
        }
        return -1;
    }

    /** Gets a caller's lexical hints before any runtime pragma import changed them. */
    public static int getCallerLexicalHintsAtFrame(int frame) {
        if (frame < 0) return -1;
        int index = 0;
        for (int hints : state().callerLexicalHintsStack) {
            if (index++ == frame) return hints;
        }
        return -1;
    }

    /** Update the invoking Perl frame's hints from a runtime pragma import. */
    public static void setImportingCallerHints(int hints) {
        setImportingCallerHints(hints, 1);
    }

    public static void setImportingCallerHints(int hints, int physicalFrames) {
        CompilationRuntimeState state = state();
        int framesToUpdate = Math.min(Math.max(physicalFrames, 0), state.callerHintsStack.size());
        if (framesToUpdate == 0) {
            state.callSiteHints = hints;
        } else {
            for (int i = 0; i < framesToUpdate; i++) state.callerHintsStack.pop();
            for (int i = 0; i < framesToUpdate; i++) state.callerHintsStack.push(hints);
        }
    }

    public static int getImportingCallerHints() {
        CompilationRuntimeState state = state();
        return state.callerHintsStack.isEmpty()
                ? state.callSiteHints : state.callerHintsStack.peek();
    }

    private static String emptyToNull(String bits) {
        return bits == null || bits.isEmpty() ? null : bits;
    }
    
    // ===== %^H (hints hash) support for caller()[10] =====
    
    /**
     * Sets the compile-time %^H snapshot for the current call site.
     * Called at runtime when pragmas modify %^H.
     *
     * @param hintHash A snapshot of the %^H hash elements
     */
    public static void setCallSiteHintHash(java.util.Map<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar> hintHash) {
        java.util.Map<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar> snapshot =
                new java.util.HashMap<>();
        if (hintHash != null) {
            for (java.util.Map.Entry<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar> entry
                    : hintHash.entrySet()) {
                snapshot.put(entry.getKey(),
                        new org.perlonjava.runtime.runtimetypes.RuntimeScalar(entry.getValue()));
            }
        }
        state().callSiteHintHash = snapshot;
    }
    
    /**
     * Snapshots the current global %^H hash into callSiteHintHash.
     * Called from emitted bytecode when pragmas change.
     */
    public static void snapshotCurrentHintHash() {
        RuntimeHash hintHash = GlobalVariable.getGlobalHash(GlobalContext.encodeSpecialVar("H"));
        setCallSiteHintHash(hintHash.elements);
    }
    
    /**
     * Saves the current call-site %^H onto the caller stack.
     * Called by RuntimeCode.apply() before entering a subroutine.
     */
    public static void pushCallerHintHash() {
        CompilationRuntimeState state = state();
        state.callerHintHashStack.push(copyHintHash(state.callSiteHintHash));
    }

    private static java.util.Map<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar> copyHintHash(
            java.util.Map<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar> source) {
        java.util.Map<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar> copy =
                new java.util.HashMap<>();
        for (java.util.Map.Entry<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar> entry
                : source.entrySet()) {
            copy.put(entry.getKey(),
                    new org.perlonjava.runtime.runtimetypes.RuntimeScalar(entry.getValue()));
        }
        return copy;
    }

    /**
     * Restores the caller's %^H from the caller stack.
     * Called by RuntimeCode.apply() after a subroutine returns.
     */
    public static void popCallerHintHash() {
        Deque<java.util.Map<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar>> stack = state().callerHintHashStack;
        if (!stack.isEmpty()) {
            stack.pop();
        }
    }
    
    /**
     * Gets the caller's %^H at a given frame depth.
     * Frame 0 = immediate caller, frame 1 = caller's caller, etc.
     * Used by caller()[10].
     *
     * @param frame The frame depth (0 = immediate caller)
     * @return A copy of the %^H hash elements, or null if not available
     */
    public static java.util.Map<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar> getCallerHintHashAtFrame(int frame) {
        Deque<java.util.Map<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar>> stack = state().callerHintHashStack;
        if (stack.isEmpty()) {
            return null;
        }
        int index = 0;
        for (java.util.Map<String, org.perlonjava.runtime.runtimetypes.RuntimeScalar> hash : stack) {
            if (index == frame) {
                return hash.isEmpty() ? null : hash;
            }
            index++;
        }
        return null;
    }
}
