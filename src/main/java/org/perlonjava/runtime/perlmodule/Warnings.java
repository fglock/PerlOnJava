package org.perlonjava.runtime.perlmodule;

import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.WarningBitsRegistry;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.*;

import java.util.HashSet;
import java.util.Set;

import org.perlonjava.frontend.parser.SpecialBlockParser;
import static org.perlonjava.frontend.parser.SpecialBlockParser.getCurrentScope;
import static org.perlonjava.frontend.parser.SpecialBlockParser.getCompileTimeMutationScope;

/**
 * The Warnings class provides functionalities similar to the Perl warnings module.
 * 
 * Key methods use caller()[9] to check the warning bits at the caller's scope,
 * enabling lexical warning control to work correctly across subroutine calls.
 */
public class Warnings extends PerlModuleBase {

    public static final WarningFlags warningManager = new WarningFlags();

    private static void updateImportingCallerBits(ScopedSymbolTable scope) {
        if (scope != null && !SpecialBlockParser.isCompileTimeCodeRunning()) {
            RuntimeCode.setImportingCallerWarningBits(scope.getWarningBitsString());
        }
    }

    private static ScopedSymbolTable pragmaMutationScope() {
        ScopedSymbolTable scope = getCurrentScope();
        if (SpecialBlockParser.isCompileTimeCodeRunning()) return scope;
        ScopedSymbolTable runtimeScope = scope != null ? scope.snapShot() : new ScopedSymbolTable();
        String bits = WarningBitsRegistry.getImportingCallerBits();
        if (bits != null) WarningFlags.setWarningBitsFromString(runtimeScope, bits);
        return runtimeScope;
    }

    private static void propagatePragmaFlags(ScopedSymbolTable source) {
        ScopedSymbolTable mutationScope = getCompileTimeMutationScope();
        if (source != null && mutationScope != null && mutationScope != source) {
            boolean utf8Enabled = mutationScope.isStrictOptionEnabled(Strict.HINT_UTF8);
            mutationScope.copyFlagsFrom(source);
            if (utf8Enabled != mutationScope.isStrictOptionEnabled(Strict.HINT_UTF8)) {
                if (utf8Enabled) mutationScope.enableStrictOption(Strict.HINT_UTF8);
                else mutationScope.disableStrictOption(Strict.HINT_UTF8);
            }
        }
    }

    /**
     * Resolve the package that invoked a native warnings::* routine. Native
     * registrations and interpreter wrappers can add more than one active-code
     * entry, so prefer the first warnings::register package on the active stack
     * and otherwise use the first frame outside warnings itself.
     */
    private static String invokingWarningPackage(String fallback) {
        String firstExternal = null;
        for (int depth = 1; depth < 32; depth++) {
            RuntimeCode code = RuntimeCode.getActiveCodeAt(depth);
            if (code == null) break;
            String pkg = code.packageName;
            if (pkg == null || pkg.isEmpty() || "warnings".equals(pkg)) continue;
            if (firstExternal == null) firstExternal = pkg;
            if (WarningFlags.isCustomCategory(pkg)) return pkg;
            if (code.sourcePackage != null
                    && WarningFlags.isCustomCategory(code.sourcePackage)) {
                return code.sourcePackage;
            }
        }
        return firstExternal != null ? firstExternal : fallback;
    }

    /**
     * Constructor for Warnings.
     * Initializes the module with the name "warnings".
     */
    public Warnings() {
        super("warnings", false);
    }

    /**
     * Static initializer to set up the Warnings module.
     */
    public static void initialize() {
        Warnings warnings = new Warnings();
        try {
            warnings.registerMethod("enabled", "enabled", ";$");
            warnings.registerMethod("fatal_enabled", "fatalEnabled", ";$");
            warnings.registerMethod("enabled_at_level", "enabledAtLevel", "$$");
            warnings.registerMethod("fatal_enabled_at_level", "fatalEnabledAtLevel", "$$");
            warnings.registerMethod("import", "useWarnings", ";$");
            warnings.registerMethod("unimport", "noWarnings", ";$");
            warnings.registerMethod("warn", "warn", "$;$");
            warnings.registerMethod("warnif", "warnIf", "$;$");
            warnings.registerMethod("warnif_at_level", "warnIfAtLevel", "$$$");
            warnings.registerMethod("register_categories", "registerCategories", ";@");
            // Set $VERSION so CPAN.pm can detect our bundled version
            GlobalVariable.getGlobalVariable("warnings::VERSION").set(new RuntimeScalar("1.74"));
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing Warnings method: " + e.getMessage());
        }
    }

    /**
     * Gets the warning bits string from caller() at the specified level.
     * Level 0 is the immediate caller of the warnings:: function.
     * 
     * @param level The stack level (0 = immediate caller)
     * @return The warning bits string, or null if not available
     */
    private static String getWarningBitsAtLevel(int level) {
        // Level 0 = the Perl code that called the warnings:: function.
        // Add one to skip this Java implementation frame in caller().
        RuntimeList caller = RuntimeCode.caller(
            new RuntimeList(RuntimeScalarCache.getScalarInt(level + 1)),
            RuntimeContextType.LIST
        );
        if (caller.size() > 9) {
            RuntimeBase bitsBase = caller.elements.get(9);
            if (bitsBase instanceof RuntimeScalar) {
                RuntimeScalar bits = (RuntimeScalar) bitsBase;
                if (bits.type != RuntimeScalarType.UNDEF) {
                    return bits.toString();
                }
            }
        }
        return null;
    }

    /**
     * Gets the package name from caller() at the specified level.
     * 
     * @param level The stack level (0 = immediate caller of the warnings:: function)
     * @return The package name, or null if not available
     */
    private static String getCallerPackageAtLevel(int level) {
        RuntimeList caller = RuntimeCode.caller(
            new RuntimeList(RuntimeScalarCache.getScalarInt(level + 1)),
            RuntimeContextType.LIST
        );
        if (caller.size() > 0) {
            return caller.elements.get(0).toString();
        }
        return null;
    }

    /**
     * Gets the caller location string (e.g., " at file.pl line 42") at the specified level.
     * Used by warnIf/warnIfAtLevel to append location info to warning messages.
     *
     * @param level The stack level (0 = immediate caller of the warnings:: function)
     * @return A RuntimeScalar containing the location string
     */
    private static RuntimeScalar getCallerLocation(int level) {
        RuntimeList callerInfo = RuntimeCode.caller(
            new RuntimeList(RuntimeScalarCache.getScalarInt(level + 1)),
            RuntimeContextType.LIST
        );
        if (callerInfo.size() >= 3) {
            String file = callerInfo.elements.get(1).toString();
            String line = callerInfo.elements.get(2).toString();
            return new RuntimeScalar(" at " + file + " line " + line);
        }
        return new RuntimeScalar("");
    }

    /**
     * Walks {@code caller()} until warning bits are found. Required when XS is implemented
     * in Java: several stack frames may be native with no ${^WARNING_BITS}.
     */
    private static String getWarningBitsForJavaNativeXs() {
        for (int level = 0; level < 25; level++) {
            String bits = getWarningBitsAtLevel(level);
            if (bits != null && !bits.isEmpty()) {
                return bits;
            }
        }
        return null;
    }

    /**
     * Lexical ${^WARNING_BITS} at the Perl call site of a Java-implemented XS routine.
     * Prefer the value saved by {@link RuntimeCode#apply} on {@link WarningBitsRegistry#callerBitsStack};
     * fall back to walking {@code caller()} like {@link #warnIf}.
     */
    public static String getJavaNativeXsCallSiteWarningBits() {
        String fromStack = WarningBitsRegistry.getCallerBitsAtFrame(0);
        if (fromStack != null && !fromStack.isEmpty()) {
            return fromStack;
        }
        return getWarningBitsForJavaNativeXs();
    }

    /**
     * True if {@code category} is FATAL on any {@code caller()} level (used by Java XS where
     * inner blocks use {@code use warnings FATAL => 'utf8'}).
     */
    public static boolean isCategoryFatalOnAnyCallerLevel(String category) {
        if (category == null) {
            return false;
        }
        if (WarningFlags.isWarningSuppressedAtRuntime(category)) {
            return false;
        }
        if (WarningFlags.isCustomCategory(category)) {
            String bits = findExternalCallerBits();
            return bits != null && WarningFlags.isFatalInBits(bits, category);
        }
        for (int level = 0; level < 25; level++) {
            String bits = getWarningBitsAtLevel(level);
            if (bits != null && WarningFlags.isFatalInBits(bits, category)) {
                return true;
            }
        }
        return false;
    }

    /**
     * True if {@code category} is FATAL in the first Perl caller's lexical warning bits
     * (used by Java-implemented XS, e.g. {@code Unicode::UTF8}).
     */
    public static boolean isCategoryFatalAtPerlXsCaller(String category) {
        if (category == null) {
            return false;
        }
        if (WarningFlags.isWarningSuppressedAtRuntime(category)) {
            return false;
        }
        String bits = WarningFlags.isCustomCategory(category)
                ? findExternalCallerBits()
                : getWarningBitsForJavaNativeXs();
        return bits != null && WarningFlags.isFatalInBits(bits, category);
    }

    /**
     * True if {@code category} is enabled in the first Perl caller's lexical warning bits
     * (or only via {@code $^W} when bits do not mention the category).
     */
    public static boolean isCategoryEnabledAtPerlXsCaller(String category) {
        if (category == null) {
            return false;
        }
        if (WarningFlags.isWarningSuppressedAtRuntime(category)) {
            return false;
        }
        String callSiteBits = WarningBitsRegistry.getCallSiteBits();
        if (callSiteBits != null && WarningFlags.isEnabledInBits(callSiteBits, category)) {
            return true;
        }
        String bits = WarningFlags.isCustomCategory(category)
                ? findExternalCallerBits()
                : getWarningBitsForJavaNativeXs();
        if (bits != null && WarningFlags.isEnabledInBits(bits, category)) {
            return true;
        }
        return isWarnFlagSet();
    }

    private record ExternalWarningContext(
            String bits,
            int locationDepth,
            Set<String> disabledCategories) {}

    private static boolean isWarningsWrapper(RuntimeCode code) {
        return "warnings".equals(code.packageName)
                || "warnings".equals(code.sourcePackage);
    }

    private static boolean isRegisteredWarningFrame(RuntimeCode code) {
        return (code.packageName != null
                    && WarningFlags.isCustomCategory(code.packageName))
                || (code.sourcePackage != null
                    && WarningFlags.isCustomCategory(code.sourcePackage));
    }

    private static Set<String> disabledWarningsThroughFrame(int frame) {
        Set<String> combined = new HashSet<>();
        boolean available = false;
        for (int index = 0; index <= frame; index++) {
            Set<String> categories =
                    WarningBitsRegistry.getCallerDisabledWarningsAtFrame(index);
            if (categories == null) break;
            available = true;
            combined.addAll(categories);
        }
        return available ? combined : null;
    }

    /**
     * Resolve the external caller from the logical active-code stack. Each
     * consecutive warnings-registered Perl frame consumes one saved caller-bits
     * entry; Java/native warnings wrappers consume neither a Perl caller frame
     * nor a caller-bits entry. This keeps JVM and interpreter physical stacks
     * from shifting the category mask independently of Perl's logical calls.
     *
     * <p>The caller() walk is retained only for execution paths where active
     * code provenance is unavailable.</p>
     */
    private static ExternalWarningContext findExternalWarningContext() {
        int registeredFrames = 0;
        boolean sawProvenance = false;
        RuntimeCode previous = null;
        for (int depth = 0; depth < 50; depth++) {
            RuntimeCode code = RuntimeCode.getActiveCodeAt(depth);
            if (code == null) break;
            if (isWarningsWrapper(code)) continue;
            if (RuntimeCode.isSameLogicalCallerFrame(code, previous)) continue;
            previous = code;
            boolean hasPackage = (code.packageName != null && !code.packageName.isEmpty())
                    || (code.sourcePackage != null && !code.sourcePackage.isEmpty());
            if (!hasPackage) continue;
            sawProvenance = true;
            if (isRegisteredWarningFrame(code)) {
                registeredFrames++;
                continue;
            }
            return new ExternalWarningContext(
                    WarningBitsRegistry.getCallerBitsAtFrame(registeredFrames),
                    registeredFrames,
                    disabledWarningsThroughFrame(registeredFrames));
        }
        if (sawProvenance) {
            return new ExternalWarningContext(
                    WarningBitsRegistry.getCallerBitsAtFrame(registeredFrames),
                    registeredFrames,
                    disabledWarningsThroughFrame(registeredFrames));
        }

        // Unavailable-provenance fallback: preserve the caller() behavior, but
        // return the exact external frame's location depth with its bits.
        for (int level = 0; level < 50; level++) {
            RuntimeList callerInfo = RuntimeCode.caller(
                new RuntimeList(RuntimeScalarCache.getScalarInt(level)),
                RuntimeContextType.LIST
            );
            if (callerInfo.size() <= 0) break;
            
            String pkg = callerInfo.elements.get(0).toString();
            // Skip warnings wrappers and frames in warnings-registered packages.
            if (!"warnings".equals(pkg) && !WarningFlags.isCustomCategory(pkg)) {
                // Found a caller outside registered packages
                if (callerInfo.size() > 9) {
                    RuntimeBase bitsBase = callerInfo.elements.get(9);
                    if (bitsBase instanceof RuntimeScalar) {
                        RuntimeScalar bitsScalar = (RuntimeScalar) bitsBase;
                        if (bitsScalar.type != RuntimeScalarType.UNDEF) {
                            return new ExternalWarningContext(
                                    bitsScalar.toString(), level, null);
                        }
                    }
                }
                return new ExternalWarningContext(null, level, null);
            }
        }
        return new ExternalWarningContext(null, 0, null);
    }

    private static String findExternalCallerBits() {
        return findExternalWarningContext().bits();
    }

    /**
     * Checks if the $^W global warning flag is set.
     * $^W is stored using Perl's internal encoding: "main::" + Character.toString('W' - 'A' + 1).
     * 
     * @return true if $^W is set to a true value, false otherwise
     */
    public static boolean isWarnFlagSet() {
        // $^W is stored as main:: + character code 23 (W - 'A' + 1 = 87 - 65 + 1 = 23)
        String varName = "main::" + Character.toString('W' - 'A' + 1);
        return GlobalVariable.getGlobalVariable(varName).getBoolean();
    }

    /** Whether $^W is currently under an explicit local() override. */
    public static boolean isWarnFlagLocalized() {
        String varName = "main::" + Character.toString('W' - 'A' + 1);
        return DynamicVariableManager.isGlobalScalarLocalized(varName);
    }

    /**
     * Checks if warnings should be emitted for a specific category at runtime.
     * This is used by warn methods (like getNumberWarn) to determine if warnings
     * are enabled either via lexical warnings or $^W.
     * 
     * @param category The warning category to check (e.g., "uninitialized")
     * @return true if warnings should be emitted, false otherwise
     */
    public static boolean shouldWarn(String category) {
        // First check lexical warnings
        String bits = getWarningBitsAtLevel(1);
        if (bits != null && WarningFlags.isEnabledInBits(bits, category)) {
            return true;
        }
        // Fall back to $^W
        return isWarnFlagSet();
    }

    /**
     * Registers custom warning categories (used by warnings::register).
     *
     * @param args The arguments - category names to register.
     * @param ctx  The context in which the method is called.
     * @return A RuntimeList.
     */
    public static RuntimeList registerCategories(RuntimeArray args, int ctx) {
        for (int i = 0; i < args.size(); i++) {
            String category = args.get(i).toString();
            WarningFlags.registerCategory(category);
        }
        return new RuntimeScalar().getList();
    }

    /**
     * Enables warning categories, with support for FATAL/NONFATAL modifiers.
     * 
     * Supported syntax:
     * - use warnings;                      - enable all warnings
     * - use warnings 'category';           - enable specific category
     * - use warnings FATAL => 'all';       - enable all as FATAL
     * - use warnings FATAL => 'category';  - enable category as FATAL
     * - use warnings NONFATAL => 'all';    - downgrade FATAL to warnings
     *
     * @param args The arguments passed to the method.
     * @param ctx  The context in which the method is called.
     * @return A RuntimeList.
     */
    public static RuntimeList useWarnings(RuntimeArray args, int ctx) {
        boolean compileTime = SpecialBlockParser.isCompileTimeCodeRunning();
        ScopedSymbolTable symbolTable = pragmaMutationScope();

        // If no arguments, enable all warnings (use warnings;)
        if (args.size() == 1) {
            warningManager.initializeEnabledWarnings();
            WarningFlags.registerScopeWarnings(symbolTable.getDisabledWarningCategories());
            if (compileTime) propagatePragmaFlags(symbolTable);
            updateImportingCallerBits(symbolTable);
            return new RuntimeScalar().getList();
        }

        // Track current modifier: null = normal, "FATAL" = make fatal, "NONFATAL" = make non-fatal
        String currentModifier = null;
        
        for (int i = 1; i < args.size(); i++) {
            String arg = args.get(i).toString();
            
            // Check for FATAL/NONFATAL modifiers
            if ("FATAL".equals(arg)) {
                currentModifier = "FATAL";
                continue;
            }
            if ("NONFATAL".equals(arg)) {
                currentModifier = "NONFATAL";
                continue;
            }
            
            // Handle disabled category (with - prefix)
            if (arg.startsWith("-")) {
                String category = arg.substring(1);
                if (!warningExists(category) && !"all".equals(category)) {
                    throw new PerlCompilerException("Unknown warnings category '" + category + "'");
                }
                warningManager.disableWarning(category);
                continue;
            }
            
            // Normal category
            String category = arg;
            if (!warningExists(category) && !"all".equals(category) && !"FATAL".equals(category) && !"NONFATAL".equals(category)) {
                throw new PerlCompilerException("Unknown warnings category '" + category + "'");
            }
            
            // Apply based on current modifier
            if ("FATAL".equals(currentModifier)) {
                // Enable as FATAL
                enableFatalCategory(symbolTable, category);
            } else if ("NONFATAL".equals(currentModifier)) {
                // Downgrade from FATAL to normal warning
                disableFatalCategory(symbolTable, category);
                warningManager.enableWarning(category);  // Still enable the warning
            } else {
                // Normal enable
                warningManager.enableWarning(category);
            }
            
        }

        WarningFlags.registerScopeWarnings(symbolTable.getDisabledWarningCategories());
        if (compileTime) propagatePragmaFlags(symbolTable);
        updateImportingCallerBits(symbolTable);
        return new RuntimeScalar().getList();
    }

    /**
     * Enables a warning category as FATAL (including subcategories).
     */
    private static void enableFatalCategory(ScopedSymbolTable symbolTable, String category) {
        // Enable the category
        symbolTable.enableWarningCategory(category);
        symbolTable.enableFatalWarningCategory(category);
        
        // Propagate to subcategories
        String[] subcategories = WarningFlags.getSubcategories(category);
        if (subcategories != null) {
            for (String sub : subcategories) {
                enableFatalCategory(symbolTable, sub);
            }
        }
    }

    /**
     * Disables FATAL mode for a warning category (including subcategories).
     */
    private static void disableFatalCategory(ScopedSymbolTable symbolTable, String category) {
        symbolTable.disableFatalWarningCategory(category);
        
        // Propagate to subcategories
        String[] subcategories = WarningFlags.getSubcategories(category);
        if (subcategories != null) {
            for (String sub : subcategories) {
                disableFatalCategory(symbolTable, sub);
            }
        }
    }

    /**
     * Disables a warning category.
     * This is called for "no warnings 'category'".
     * Warning state is handled at compile time via the symbol table (like strict).
     * Additionally, registers the disabled categories for runtime scope checking
     * via $^WARNING_SCOPE mechanism (see dev/design/warnings-scope.md).
     *
     * @param args The arguments passed to the method.
     * @param ctx  The context in which the method is called.
     * @return A RuntimeList.
     */
    public static RuntimeList noWarnings(RuntimeArray args, int ctx) {
        boolean compileTime = SpecialBlockParser.isCompileTimeCodeRunning();
        ScopedSymbolTable symbolTable = pragmaMutationScope();
        Set<String> categories = new HashSet<>();
        
        if (args.size() <= 1) {
            // no warnings; - suppress all warnings
            categories.add("all");
            warningManager.disableWarning("all");
        } else {
            for (int i = 1; i < args.size(); i++) {
                String category = args.get(i).toString();
                if (!warningExists(category)) {
                    throw new PerlCompilerException("Unknown warnings category '" + category + "'");
                }
                categories.add(category);
                warningManager.disableWarning(category);
            }
        }
        
        // Register the full current disabled set so consecutive warning pragmas
        // replace the runtime suppression scope instead of losing earlier changes.
        WarningFlags.registerScopeWarnings(
                symbolTable != null ? symbolTable.getDisabledWarningCategories() : categories);
        if (compileTime) propagatePragmaFlags(symbolTable);
        updateImportingCallerBits(symbolTable);
        
        return new RuntimeScalar().getList();
    }

    /**
     * Checks if a warning category exists.
     *
     * @param category The name of the warning category to check.
     * @return True if the warning category exists, false otherwise.
     */
    public static boolean warningExists(String category) {
        return WarningFlags.getWarningList().contains(category);
    }

    /**
     * Checks if a warning category is enabled at the caller's scope.
     * Uses caller()[9] to get the warning bits from the calling scope.
     *
     * @param args The arguments passed to the method (optional category).
     * @param ctx  The context in which the method is called.
     * @return A RuntimeList containing a boolean value.
     */
    public static RuntimeList enabled(RuntimeArray args, int ctx) {
        String category;
        if (args.size() > 0) {
            category = args.get(0).toString();
        } else {
            category = invokingWarningPackage("all");
        }
        
        // For custom (registered) categories, walk past the registered package
        // to find the external caller's warning bits
        String bits;
        Set<String> disabledCategories = null;
        if (WarningFlags.isCustomCategory(category)) {
            ExternalWarningContext external = findExternalWarningContext();
            bits = external.bits();
            disabledCategories = external.disabledCategories();
        } else {
            bits = getWarningBitsAtLevel(0);
        }
        // The parser scope stands in for the caller only while BEGIN or an
        // import runs (for example use constant calling warnings::warnif);
        // at run time it is the file's last scope and would override an
        // explicit "no warnings" at the call site.
        if (bits == null || (!WarningFlags.isEnabledInBits(bits, category)
                && SpecialBlockParser.isCompileTimeCodeRunning())) {
            ScopedSymbolTable compileScope = getCurrentScope();
            if (compileScope != null) {
                String compileBits = compileScope.getWarningBitsString();
                if (compileBits != null && WarningFlags.isEnabledInBits(compileBits, category)) {
                    bits = compileBits;
                }
                if (disabledCategories == null) {
                    disabledCategories = compileScope.getDisabledWarningCategories();
                }
            }
        }
        // Check scope-based runtime suppression first (from "no warnings 'category'" blocks)
        if (WarningFlags.isWarningSuppressedAtRuntime(category)) {
            return new RuntimeScalar(false).getList();
        }
        boolean inheritsAll = WarningFlags.isCustomCategory(category)
                && bits != null
                && (disabledCategories == null
                    || (!disabledCategories.contains("all")
                        && !disabledCategories.contains(category)))
                && WarningFlags.isEnabledInBits(bits, "all");
        boolean isEnabled = bits != null
                && (WarningFlags.isEnabledInBits(bits, category) || inheritsAll);
        return new RuntimeScalar(isEnabled).getList();
    }

    /**
     * Checks if a warning category is enabled at the specified stack level.
     *
     * @param args The arguments: level, category
     * @param ctx  The context in which the method is called.
     * @return A RuntimeList containing a boolean value.
     */
    public static RuntimeList enabledAtLevel(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            throw new IllegalStateException("Usage: warnings::enabled_at_level(level, category)");
        }
        int level = args.get(0).getInt();
        String category = args.get(1).toString();
        
        String bits = getWarningBitsAtLevel(level);
        boolean isEnabled = bits != null && WarningFlags.isEnabledInBits(bits, category);
        return new RuntimeScalar(isEnabled).getList();
    }

    /**
     * Checks if a warning category is FATAL at the caller's scope.
     *
     * @param args The arguments passed to the method (optional category).
     * @param ctx  The context in which the method is called.
     * @return A RuntimeList containing a boolean value.
     */
    public static RuntimeList fatalEnabled(RuntimeArray args, int ctx) {
        String category;
        if (args.size() > 0) {
            category = args.get(0).toString();
        } else {
            category = invokingWarningPackage("all");
        }
        
        // For custom categories, walk past the registered package
        String bits;
        Set<String> disabledCategories = null;
        if (WarningFlags.isCustomCategory(category)) {
            ExternalWarningContext external = findExternalWarningContext();
            bits = external.bits();
            disabledCategories = external.disabledCategories();
        } else {
            bits = getWarningBitsAtLevel(0);
        }
        // The parser scope stands in for the caller only while BEGIN or an
        // import runs (for example use constant calling warnings::warnif);
        // at run time it is the file's last scope and would override an
        // explicit "no warnings" at the call site.
        if (bits == null || (!WarningFlags.isFatalInBits(bits, category)
                && SpecialBlockParser.isCompileTimeCodeRunning())) {
            ScopedSymbolTable compileScope = getCurrentScope();
            if (compileScope != null) {
                String compileBits = compileScope.getWarningBitsString();
                if (compileBits != null && WarningFlags.isFatalInBits(compileBits, category)) {
                    bits = compileBits;
                }
                if (disabledCategories == null) {
                    disabledCategories = compileScope.getDisabledWarningCategories();
                }
            }
        }
        // Check scope-based runtime suppression first
        if (WarningFlags.isWarningSuppressedAtRuntime(category)) {
            return new RuntimeScalar(false).getList();
        }
        boolean inheritsFatalAll = WarningFlags.isCustomCategory(category)
                && bits != null
                && (disabledCategories == null
                    || (!disabledCategories.contains("all")
                        && !disabledCategories.contains(category)))
                && WarningFlags.isFatalInBits(bits, "all");
        boolean isFatal = bits != null
                && (WarningFlags.isFatalInBits(bits, category) || inheritsFatalAll);
        return new RuntimeScalar(isFatal).getList();
    }

    /**
     * Checks if a warning category is FATAL at the specified stack level.
     *
     * @param args The arguments: level, category
     * @param ctx  The context in which the method is called.
     * @return A RuntimeList containing a boolean value.
     */
    public static RuntimeList fatalEnabledAtLevel(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            throw new IllegalStateException("Usage: warnings::fatal_enabled_at_level(level, category)");
        }
        int level = args.get(0).getInt();
        String category = args.get(1).toString();
        
        String bits = getWarningBitsAtLevel(level);
        boolean isFatal = bits != null && WarningFlags.isFatalInBits(bits, category);
        return new RuntimeScalar(isFatal).getList();
    }

    /**
     * Issues a warning.
     *
     * @param args The arguments passed to the method.
     * @param ctx  The context in which the method is called.
     * @return A RuntimeList.
     */
    public static RuntimeList warn(RuntimeArray args, int ctx) {
        if (args.size() < 1 || args.size() > 2) {
            throw new PerlCompilerException("Usage: warnings::warn([category,] 'message')");
        }
        RuntimeScalar message = args.get(0);
        if (args.size() == 2) {
            RuntimeScalar categoryArgument = args.get(0);
            int blessId = RuntimeScalarType.blessedId(categoryArgument);
            if (blessId == 0 && RuntimeScalarType.isReference(categoryArgument)) {
                throw new PerlCompilerException("not an object");
            }
            String category = blessId == 0
                    ? categoryArgument.toString()
                    : NameNormalizer.getBlessStr(blessId);
            if (!warningExists(category)) {
                throw new PerlCompilerException("Unknown warnings category '" + category + "'");
            }
            message = args.get(1);
        }
        WarnDie.warn(message, getCallerLocation(0));
        return new RuntimeScalar().getList();
    }

    /**
     * Issues a warning if the category is enabled at the caller's scope.
     * Uses caller()[9] to check warning bits from the calling scope.
     * If the category is FATAL, dies instead of warning.
     *
     * @param args The arguments: category, message OR just message
     * @param ctx  The context in which the method is called.
     * @return A RuntimeList.
     */
    public static RuntimeList warnIf(RuntimeArray args, int ctx) {
        if (args.size() < 1) {
            throw new IllegalStateException("Bad number of arguments for warnIf()");
        }
        
        String category;
        RuntimeScalar message;
        
        if (args.size() > 1) {
            // warnif(category, message)
            RuntimeScalar categoryArgument = args.get(0);
            int blessId = RuntimeScalarType.blessedId(categoryArgument);
            String blessedPackage = blessId == 0 ? null : NameNormalizer.getBlessStr(blessId);
            category = blessedPackage != null ? blessedPackage : categoryArgument.toString();
            message = args.get(1);
        } else {
            // warnif(message) - use calling package as category.
            message = args.get(0);
            category = invokingWarningPackage("main");
        }
        
        // Check scope-based runtime suppression first (from "no warnings 'category'" blocks)
        if (WarningFlags.isWarningSuppressedAtRuntime(category)) {
            return new RuntimeScalar().getList();
        }

        // For custom (registered) categories, walk past the registered package
        // to find the external caller's warning bits
        String bits;
        int bitsLevel = 0; // track which level the bits came from (for location info)
        Set<String> externalDisabledCategories = null;
        if (WarningFlags.isCustomCategory(category)) {
            ExternalWarningContext external = findExternalWarningContext();
            bits = external.bits();
            bitsLevel = external.locationDepth();
            externalDisabledCategories = external.disabledCategories();
            if (externalDisabledCategories == null) {
                externalDisabledCategories =
                        WarningBitsRegistry.getRuntimeDisabledWarningCategories();
            }
        } else {
            // Built-in warnings::warnif reports and checks the caller of the
            // routine that called warnif(), e.g. File::pushd reports the user's
            // pushd() call site rather than File/pushd.pm's warnif line.
            bitsLevel = 1;
            // Walk up the call stack to find the first caller NOT in an internal
            // package (attributes, warnings). This is the "responsible caller"
            // whose location should be reported. This approximates Perl 5's
            // _error_loc() behavior.
            String pkg0 = getCallerPackageAtLevel(0);
            boolean isInternalPkg = "attributes".equals(pkg0) || "warnings".equals(pkg0);
            if (isInternalPkg) {
                for (int level = 1; level < 50; level++) {
                    String pkg = getCallerPackageAtLevel(level);
                    if (pkg == null) break; // ran out of callers
                    if (!"attributes".equals(pkg) && !"warnings".equals(pkg)) {
                        bitsLevel = level;
                        break;
                    }
                }
            }
            // RuntimeCode preserves exact call-site bits independently of the
            // backend's physical caller-frame layout. Prefer that stack for
            // warnings::warnif; interpreter frames in particular need not map
            // one-for-one onto the JVM-oriented caller() walk.
            bits = WarningBitsRegistry.getCallerBitsAtFrame(bitsLevel);
            if (bits == null) {
                bits = getWarningBitsAtLevel(bitsLevel);
            }
            // If bits are null at external caller level (e.g., eval STRING doesn't
            // propagate ${^WARNING_BITS}), continue searching up the stack for bits
            if (bits == null) {
                for (int level = bitsLevel + 1; level < 50; level++) {
                    String candidateBits = WarningBitsRegistry.getCallerBitsAtFrame(level);
                    if (candidateBits == null) {
                        candidateBits = getWarningBitsAtLevel(level);
                    }
                    if (candidateBits != null && WarningFlags.isEnabledInBits(candidateBits, category)) {
                        bits = candidateBits;
                        break;
                    }
                    // Stop if we've run out of callers
                    String pkg = getCallerPackageAtLevel(level);
                    if (pkg == null) break;
                }
            }
        }
        
        // Check if category is enabled in lexical warnings
        if (!WarningFlags.areWarningsForcedOn()
                && externalDisabledCategories != null
                && (externalDisabledCategories.contains("all")
                    || externalDisabledCategories.contains(category))) {
            return new RuntimeScalar().getList();
        }
        boolean categoryEnabled = bits != null && WarningFlags.isEnabledInBits(bits, category);
        boolean inheritsAll = WarningFlags.isCustomCategory(category)
                && bits != null
                && (externalDisabledCategories == null
                    || (!externalDisabledCategories.contains("all")
                        && !externalDisabledCategories.contains(category)))
                && WarningFlags.isEnabledInBits(bits, "all");
        if (!categoryEnabled && inheritsAll) {
            // The caller's `use warnings` can predate registration performed
            // in a separately compiled required module. Its serialized mask
            // then has `all` enabled but a zero-filled slot for the later
            // category. The parallel exact-frame disabled-category provenance
            // keeps an explicit `no warnings 'Category'` authoritative.
            categoryEnabled = true;
        }
        if (WarningFlags.areWarningsForcedOn()) {
            categoryEnabled = true;
        }
        
        // Get caller location from the level where warning bits were found
        RuntimeScalar where = getCallerLocation(bitsLevel);
        
        if (!categoryEnabled) {
            // A zero-filled caller mask can mean there is no lexical pragma.
            // Its suppression metadata distinguishes that case from no warnings.
            boolean implicitMask = bits == null || bits.chars().allMatch(bit -> bit == 0);
            if (implicitMask && isWarnFlagSet()) {
                Set<String> disabled = externalDisabledCategories != null ? externalDisabledCategories
                        : WarningBitsRegistry.getCallerDisabledWarningsAtFrame(bitsLevel);
                if (disabled == null || (!disabled.contains("all") && !disabled.contains(category))) {
                    WarnDie.warn(message, where);
                }
            }
            return new RuntimeScalar().getList();
        }
        
        // Category is enabled via lexical warnings
        // Check if FATAL - if so, die instead of warn
        if (WarningFlags.isFatalInBits(bits, category)
                || (inheritsAll && WarningFlags.isFatalInBits(bits, "all"))) {
            WarnDie.die(message, where);
        } else {
            WarnDie.warn(message, where);
        }
        
        return new RuntimeScalar().getList();
    }

    /**
     * Issues a warning if the category is enabled at the specified stack level.
     * If the category is FATAL at that level, dies instead of warning.
     *
     * @param args The arguments: level, category, message
     * @param ctx  The context in which the method is called.
     * @return A RuntimeList.
     */
    public static RuntimeList warnIfAtLevel(RuntimeArray args, int ctx) {
        if (args.size() < 3) {
            throw new IllegalStateException("Usage: warnings::warnif_at_level(level, category, message)");
        }
        
        int level = args.get(0).getInt();
        String category = args.get(1).toString();
        RuntimeScalar message = args.get(2);
        
        // Check warning bits at specified level
        String bits = getWarningBitsAtLevel(level);
        
        // Check if category is enabled in lexical warnings
        boolean categoryEnabled = bits != null && WarningFlags.isEnabledInBits(bits, category);
        if (WarningFlags.isWarningSuppressedAtRuntime(category)) {
            return new RuntimeScalar().getList();
        }
        
        // Get caller location for warning/error messages
        RuntimeScalar where = getCallerLocation(level);
        
        if (!categoryEnabled) {
            // Category not enabled via lexical warnings - fall back to $^W
            if (isWarnFlagSet()) {
                WarnDie.warn(message, where);
            }
            return new RuntimeScalar().getList();
        }
        
        // Category is enabled via lexical warnings
        // Check if FATAL - if so, die instead of warn
        if (WarningFlags.isFatalInBits(bits, category)) {
            WarnDie.die(message, where);
        } else {
            WarnDie.warn(message, where);
        }
        
        return new RuntimeScalar().getList();
    }

    /**
     * Convenience method to emit a warning under a specific warning category.
     * Used by the parser for compile-time warnings (e.g., illegalproto).
     *
     * @param category The warning category (e.g., "illegalproto")
     * @param message  The warning message text
     * @param location The location suffix (e.g., " at file.pl line 42")
     */
    public static void warnWithCategory(String category, String message, String location) {
        WarnDie.warnWithCategory(
                new RuntimeScalar(message),
                new RuntimeScalar(location),
                category);
    }

    /**
     * Emit a warning with category checking, using the Perl caller stack.
     *
     * <p>This is designed for Java code (like {@link Attributes}) that needs to emit
     * categorized warnings respecting the lexical warning context of the Perl caller.
     * It walks past {@code attributes} and {@code warnings} package frames to find
     * the "responsible caller" whose warning bits should be checked.
     *
     * <p>Unlike {@link org.perlonjava.runtime.operators.WarnDie#warnWithCategory},
     * which scans the Java call stack, this method uses {@code caller()} to walk the
     * Perl call stack, ensuring correct behavior when Java-implemented modules
     * (like {@code attributes::_modify_attrs}) are called from Perl code with
     * {@code use warnings}.
     *
     * @param category The warning category (e.g., "illegalproto", "prototype")
     * @param message  The warning message text (without location suffix)
     */
    public static void emitCategoryWarning(String category, String message) {
        // Check scope-based runtime suppression first
        if (WarningFlags.hasRuntimeWarningScope()
                ? WarningFlags.isWarningSuppressedAtRuntime(category)
                : WarningBitsRegistry.isRuntimeWarningCategoryDisabled(category)) {
            return;
        }

        // attributes.pm can invoke this Java helper while an eval/use block is
        // still compiling.  Its responsible lexical scope is more precise than
        // the surrounding runtime caller bits, especially for an explicit
        // `no warnings 'illegalproto'` inside that eval.
        try {
            ScopedSymbolTable compileScope =
                    org.perlonjava.frontend.parser.SpecialBlockParser.getCurrentScope();
            if (compileScope != null) {
                Set<String> disabled = compileScope.getDisabledWarningCategories();
                if (disabled != null
                        && (disabled.contains("all") || disabled.contains(category))) {
                    return;
                }
            }
        } catch (Exception ignored) {
            // Continue with caller provenance when no compile scope is active.
        }

        // Walk up the Perl call stack past internal frames (attributes, warnings,
        // and Java-implemented module frames that have empty package names)
        int locationLevel = 0;
        for (int level = 0; level < 50; level++) {
            String pkg = getCallerPackageAtLevel(level);
            if (pkg == null) break;
            if (!pkg.isEmpty() && !"attributes".equals(pkg) && !"warnings".equals(pkg)) {
                locationLevel = level;
                break;
            }
        }

        // Get warning bits from the external caller level
        String bits = getWarningBitsAtLevel(locationLevel);

        // If bits are null at the immediate caller, prefer the compile-time scope
        // (this happens during BEGIN/use processing inside eval, where runtime
        // warning bits are not propagated but the parser's symbol table has them)
        boolean compileTimeScopeDecided = false;
        if (bits == null) {
            try {
                ScopedSymbolTable scope = org.perlonjava.frontend.parser.SpecialBlockParser.getCurrentScope();
                if (scope != null) {
                    // Use the Perl5-format bits string for the check, because
                    // it correctly maps aliases (e.g., "illegalproto" and
                    // "syntax::illegalproto" both map to Perl5 offset 47).
                    // The internal BitSet positions in ScopedSymbolTable assign
                    // separate positions to these, so isWarningCategoryEnabled()
                    // would fail when the qualified form is enabled but the
                    // bare form is checked (or vice versa).
                    String compileBits = scope.getWarningBitsString();
                    if (compileBits != null && WarningFlags.isEnabledInBits(compileBits, category)) {
                        bits = compileBits;
                    }
                    // The compile-time scope is the authoritative source during
                    // BEGIN/use processing. Don't search further up the runtime stack.
                    compileTimeScopeDecided = true;
                }
            } catch (Exception ignored) {
                // If compilation scope isn't available, continue with runtime bits
            }
        }

        // If still no bits found and compile-time scope didn't decide,
        // search up the runtime stack as a last resort
        if (!compileTimeScopeDecided && bits == null) {
            for (int level = locationLevel + 1; level < 50; level++) {
                String candidateBits = getWarningBitsAtLevel(level);
                if (candidateBits != null && WarningFlags.isEnabledInBits(candidateBits, category)) {
                    bits = candidateBits;
                    break;
                }
                String pkg = getCallerPackageAtLevel(level);
                if (pkg == null) break;
            }
        }

        boolean categoryEnabled = bits != null && WarningFlags.isEnabledInBits(bits, category);
        RuntimeScalar where = getCallerLocation(locationLevel);

        if (!categoryEnabled) {
            // Dynamic $^W enables warnings even when the inherited lexical
            // mask has no enabled category bits. Explicit lexical suppression
            // remains authoritative through the runtime and compile-scope
            // checks above.
            if (isWarnFlagSet()) {
                WarnDie.warn(new RuntimeScalar(message), where);
            }
            return;
        }

        // Category enabled -- check FATAL
        if (WarningFlags.isFatalInBits(bits, category)) {
            WarnDie.die(new RuntimeScalar(message), where);
        } else {
            WarnDie.warn(new RuntimeScalar(message), where);
        }
    }

    /**
     * Emit a warning using the Perl caller stack for location info.
     *
     * <p>This is for unconditional (default-on) warnings emitted by Java code.
     * It walks past {@code attributes} and {@code warnings} package frames
     * to find the right caller location.
     *
     * @param message The warning message text (without location suffix)
     */
    public static void emitWarningFromCaller(String message) {
        // Walk past internal frames for location (attributes, warnings,
        // and Java-implemented module frames that have empty package names)
        int locationLevel = 0;
        for (int level = 0; level < 50; level++) {
            String pkg = getCallerPackageAtLevel(level);
            if (pkg == null) break;
            if (!pkg.isEmpty() && !"attributes".equals(pkg) && !"warnings".equals(pkg)) {
                locationLevel = level;
                break;
            }
        }
        RuntimeScalar where = getCallerLocation(locationLevel);
        WarnDie.warn(new RuntimeScalar(message), where);
    }
}
