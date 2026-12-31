package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.runtime.CompilationRuntimeState;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.perlonjava.frontend.parser.SpecialBlockParser.getCurrentScope;

/**
 * A class to control lexical warnings flags based on a hierarchy of categories.
 * Warning state is managed at compile time through the symbol table (like strict).
 * 
 * For runtime checking (e.g., warnif), we use a scope ID mechanism:
 * - Each block with "no warnings" gets a unique scope ID at compile time
 * - The disabled categories for each scope ID are stored in a static map
 * - At runtime, "local $^WARNING_SCOPE" tracks the current scope ID
 * - warnif() looks up the current scope's disabled categories
 */
public class WarningFlags {
    // A hierarchy of warning categories
    private static final Map<String, String[]> warningHierarchy = new HashMap<>();
    
    private static CompilationRuntimeState state() {
        return PerlRuntime.current().compilationState;
    }

    static {
        // Initialize the hierarchy of warning categories
        warningHierarchy.put("all", new String[]{"closure", "deprecated", "exiting", "experimental", "glob", "imprecision", "io", "locale", "misc", "missing", "missing_import", "numeric", "once", "overflow", "pack", "portable", "recursion", "redefine", "redundant", "regexp", "scalar", "severe", "shadow", "signal", "substr", "syntax", "taint", "threads", "uninitialized", "unpack", "untie", "utf8", "void", "__future_81", "__future_82", "__future_83"});
        warningHierarchy.put("deprecated", new String[]{"deprecated::apostrophe_as_package_separator", "deprecated::delimiter_will_be_paired", "deprecated::dot_in_inc", "deprecated::goto_construct", "deprecated::missing_import_called_with_args", "deprecated::smartmatch", "deprecated::subsequent_use_version", "deprecated::unicode_property_name", "deprecated::version_downgrade"});
        warningHierarchy.put("experimental", new String[]{"experimental::alpha_assertions", "experimental::args_array_with_signatures", "experimental::bitwise", "experimental::builtin", "experimental::class", "experimental::declared_refs", "experimental::defer", "experimental::enhanced_xx", "experimental::extra_paired_delimiters", "experimental::for_list", "experimental::isa", "experimental::postderef", "experimental::private_use", "experimental::re_strict", "experimental::refaliasing", "experimental::regex_sets", "experimental::script_run", "experimental::signatures", "experimental::smartmatch", "experimental::try", "experimental::uniprop_wildcards", "experimental::vlb", "experimental::keyword_any", "experimental::keyword_all", "experimental::lexical_subs", "experimental::signature_named_parameters", "experimental::equ"});
        warningHierarchy.put("io", new String[]{"io::closed", "io::exec", "io::layer", "io::newline", "io::pipe", "io::syscalls", "io::unopened"});
        warningHierarchy.put("severe", new String[]{"severe::debugging", "severe::inplace", "severe::internal", "severe::malloc"});
        warningHierarchy.put("syntax", new String[]{"syntax::ambiguous", "syntax::bareword", "syntax::digit", "syntax::illegalproto", "syntax::parenthesis", "syntax::precedence", "syntax::printf", "syntax::prototype", "syntax::qw", "syntax::reserved", "syntax::semicolon"});
        warningHierarchy.put("utf8", new String[]{"utf8::non_unicode", "utf8::nonchar", "utf8::surrogate"});
        warningHierarchy.put("layer", new String[]{"io::layer"});
        warningHierarchy.put("syscalls", new String[]{"io::syscalls"});
        warningHierarchy.put("pipe", new String[]{"io::pipe"});
        warningHierarchy.put("unopened", new String[]{"io::unopened"});
        warningHierarchy.put("FATAL", new String[]{});
        warningHierarchy.put("ambiguous", new String[]{"syntax::ambiguous"});
        warningHierarchy.put("bareword", new String[]{"syntax::bareword"});
        warningHierarchy.put("illegalproto", new String[]{"syntax::illegalproto"});
        warningHierarchy.put("digit", new String[]{"syntax::digit"});
        warningHierarchy.put("parenthesis", new String[]{"syntax::parenthesis"});
        warningHierarchy.put("precedence", new String[]{"syntax::precedence"});
        warningHierarchy.put("printf", new String[]{"syntax::printf"});
        warningHierarchy.put("reserved", new String[]{"syntax::reserved"});
        warningHierarchy.put("prototype", new String[]{"syntax::prototype"});
        warningHierarchy.put("qw", new String[]{"syntax::qw"});
        warningHierarchy.put("semicolon", new String[]{"syntax::semicolon"});
        warningHierarchy.put("closed", new String[]{"io::closed"});
        warningHierarchy.put("exec", new String[]{"io::exec"});
        warningHierarchy.put("newline", new String[]{"io::newline"});
        warningHierarchy.put("NONFATAL", new String[]{});
        warningHierarchy.put("non_unicode", new String[]{"utf8::non_unicode"});
        warningHierarchy.put("surrogate", new String[]{"utf8::surrogate"});
        warningHierarchy.put("nonchar", new String[]{"utf8::nonchar"});
        warningHierarchy.put("debugging", new String[]{"severe::debugging"});
        warningHierarchy.put("inplace", new String[]{"severe::inplace"});
        warningHierarchy.put("internal", new String[]{"severe::internal"});
        warningHierarchy.put("malloc", new String[]{"severe::malloc"});
    }
    
    // ==================== Perl 5 Compatible Bit Offsets ====================
    // These match the offsets from Perl 5's warnings.h for caller()[9] compatibility.
    // Each category uses 2 bits: bit 0 = enabled, bit 1 = fatal.
    
    /**
     * Perl 5 compatible category offsets (from warnings.h).
     * These are used for caller()[9] return value compatibility.
     */
    private static final Map<String, Integer> PERL5_OFFSETS;
    
    /**
     * User-defined category offsets (dynamically assigned starting at 128).
     */
    /**
     * Size of warning bits string in bytes (Perl 5's WARNsize).
     */
    public static final int WARN_SIZE = 21;
    
    static {
        // Initialize Perl 5 compatible offsets
        Map<String, Integer> offsets = new HashMap<>();
        offsets.put("all", 0);
        offsets.put("closure", 1);
        offsets.put("deprecated", 2);
        offsets.put("exiting", 3);
        offsets.put("glob", 4);
        offsets.put("io", 5);
        offsets.put("closed", 6);
        offsets.put("io::closed", 6);  // Alias
        offsets.put("exec", 7);
        offsets.put("io::exec", 7);  // Alias
        offsets.put("layer", 8);
        offsets.put("io::layer", 8);  // Alias
        offsets.put("newline", 9);
        offsets.put("io::newline", 9);  // Alias
        offsets.put("pipe", 10);
        offsets.put("io::pipe", 10);  // Alias
        offsets.put("unopened", 11);
        offsets.put("io::unopened", 11);  // Alias
        offsets.put("misc", 12);
        offsets.put("numeric", 13);
        offsets.put("once", 14);
        offsets.put("overflow", 15);
        offsets.put("pack", 16);
        offsets.put("portable", 17);
        offsets.put("recursion", 18);
        offsets.put("redefine", 19);
        offsets.put("regexp", 20);
        offsets.put("severe", 21);
        offsets.put("debugging", 22);
        offsets.put("severe::debugging", 22);  // Alias
        offsets.put("inplace", 23);
        offsets.put("severe::inplace", 23);  // Alias
        offsets.put("internal", 24);
        offsets.put("severe::internal", 24);  // Alias
        offsets.put("malloc", 25);
        offsets.put("severe::malloc", 25);  // Alias
        offsets.put("signal", 26);
        offsets.put("substr", 27);
        offsets.put("syntax", 28);
        offsets.put("ambiguous", 29);
        offsets.put("syntax::ambiguous", 29);  // Alias
        offsets.put("bareword", 30);
        offsets.put("syntax::bareword", 30);  // Alias
        offsets.put("digit", 31);
        offsets.put("syntax::digit", 31);  // Alias
        offsets.put("parenthesis", 32);
        offsets.put("syntax::parenthesis", 32);  // Alias
        offsets.put("precedence", 33);
        offsets.put("syntax::precedence", 33);  // Alias
        offsets.put("printf", 34);
        offsets.put("syntax::printf", 34);  // Alias
        offsets.put("prototype", 35);
        offsets.put("syntax::prototype", 35);  // Alias
        offsets.put("qw", 36);
        offsets.put("syntax::qw", 36);  // Alias
        offsets.put("reserved", 37);
        offsets.put("syntax::reserved", 37);  // Alias
        offsets.put("semicolon", 38);
        offsets.put("syntax::semicolon", 38);  // Alias
        offsets.put("taint", 39);
        offsets.put("threads", 40);
        offsets.put("uninitialized", 41);
        offsets.put("unpack", 42);
        offsets.put("untie", 43);
        offsets.put("utf8", 44);
        offsets.put("void", 45);
        offsets.put("imprecision", 46);
        offsets.put("illegalproto", 47);
        offsets.put("syntax::illegalproto", 47);  // Alias
        // Perl 5.011003+
        offsets.put("deprecated::unicode_property_name", 48);
        // Perl 5.013+
        offsets.put("non_unicode", 49);
        offsets.put("utf8::non_unicode", 49);  // Alias
        offsets.put("nonchar", 50);
        offsets.put("utf8::nonchar", 50);  // Alias
        offsets.put("surrogate", 51);
        offsets.put("utf8::surrogate", 51);  // Alias
        // Perl 5.017+
        offsets.put("experimental", 52);
        offsets.put("experimental::regex_sets", 53);
        // Perl 5.019+
        offsets.put("syscalls", 54);
        offsets.put("io::syscalls", 54);  // Alias
        // Perl 5.021+
        offsets.put("experimental::re_strict", 55);
        offsets.put("experimental::refaliasing", 56);
        offsets.put("locale", 57);
        offsets.put("missing", 58);
        offsets.put("redundant", 59);
        // Perl 5.025+
        offsets.put("experimental::declared_refs", 60);
        offsets.put("deprecated::dot_in_inc", 61);
        // Perl 5.027+
        offsets.put("shadow", 62);
        // Perl 5.029+
        offsets.put("experimental::private_use", 63);
        offsets.put("experimental::uniprop_wildcards", 64);
        offsets.put("experimental::vlb", 65);
        // Perl 5.033+
        offsets.put("experimental::try", 66);
        // Perl 5.035+
        offsets.put("experimental::args_array_with_signatures", 67);
        offsets.put("experimental::builtin", 68);
        offsets.put("experimental::defer", 69);
        offsets.put("experimental::extra_paired_delimiters", 70);
        offsets.put("scalar", 71);
        offsets.put("deprecated::version_downgrade", 72);
        offsets.put("deprecated::delimiter_will_be_paired", 73);
        // Perl 5.037+
        offsets.put("experimental::class", 74);
        // Additional categories
        offsets.put("deprecated::subsequent_use_version", 75);
        offsets.put("experimental::keyword_all", 76);
        offsets.put("experimental::keyword_any", 77);
        // Perl 5.043+
        offsets.put("experimental::enhanced_xx", 78);
        offsets.put("experimental::signature_named_parameters", 79);
        offsets.put("missing_import", 80);
        offsets.put("deprecated::missing_import_called_with_args", 80);  // Alias
        // Placeholder offsets for future categories (needed for WARN_ALLstring compatibility)
        // Perl 5's WARN_ALLstring sets all 21 bytes to 0x55, covering offsets 0-83
        offsets.put("__future_81", 81);
        offsets.put("__future_82", 82);
        offsets.put("__future_83", 83);
        // Aliases for deprecated subcategories (use parent's offset since they don't have their own)
        offsets.put("deprecated::apostrophe_as_package_separator", 2);
        offsets.put("deprecated::goto_construct", 2);
        offsets.put("deprecated::smartmatch", 2);
        // Additional experimental aliases
        offsets.put("experimental::bitwise", 52);  // Use experimental's offset
        offsets.put("experimental::alpha_assertions", 52);  // Historical no-op compatibility category
        offsets.put("experimental::isa", 52);  // Compatibility alias retained after isa became stable
        offsets.put("experimental::lexical_subs", 52);  // Use experimental's offset
        offsets.put("experimental::signatures", 52);  // Compatibility alias retained after Perl 5.36
        offsets.put("experimental::postderef", 52);  // Historical category; feature is now stable
        offsets.put("experimental::script_run", 52);  // Historical no-op compatibility category
        offsets.put("experimental::smartmatch", 52);  // Use experimental's offset
        offsets.put("experimental::equ", 81);
        
        PERL5_OFFSETS = Collections.unmodifiableMap(offsets);
    }
    
    // ==================== Warning Bits String Methods ====================
    
    /**
     * Gets the Perl 5 compatible bit offset for a category.
     * Returns -1 if the category is not known.
     *
     * @param category The warning category name
     * @return The bit offset, or -1 if unknown
     */
    public static int getPerl5Offset(String category) {
        Integer offset = PERL5_OFFSETS.get(category);
        if (offset != null) {
            return offset;
        }
        // Check user-defined categories
        offset = state().userWarningCategoryOffsets.get(category);
        return offset != null ? offset : -1;
    }
    
    /**
     * Registers a user-defined category and returns its bit offset.
     * If already registered, returns the existing offset.
     *
     * @param category The category name to register
     * @return The assigned bit offset
     */
    public static int registerUserCategoryOffset(String category) {
        // Check if already in built-in offsets
        Integer existing = PERL5_OFFSETS.get(category);
        if (existing != null) {
            return existing;
        }
        // Check or assign user category offset
        CompilationRuntimeState state = state();
        return state.userWarningCategoryOffsets.computeIfAbsent(category,
            k -> state.nextUserWarningOffset.getAndIncrement());
    }
    
    /**
     * Converts BitSets to a Perl 5 compatible warning bits string.
     * Each category uses 2 bits: bit 0 = enabled, bit 1 = fatal.
     *
     * @param enabled BitSet of enabled warning categories (by internal bit position)
     * @param fatal BitSet of fatal warning categories (by internal bit position), may be null
     * @param categoryToInternalBit Map from category name to internal bit position
     * @return The Perl 5 compatible warning bits string
     */
    private static BitSet cachedEnabled;
    private static BitSet cachedFatal;
    private static int cachedMapSize;
    private static int cachedUserOffsetsSize;
    private static String cachedResult;

    public static String toWarningBitsString(BitSet enabled, BitSet fatal,
                                              Map<String, Integer> categoryToInternalBit) {
        int mapSize = categoryToInternalBit != null ? categoryToInternalBit.size() : 0;
        int userSize = state().userWarningCategoryOffsets.size();
        if (cachedResult != null
                && mapSize == cachedMapSize
                && userSize == cachedUserOffsetsSize
                && enabled.equals(cachedEnabled)
                && (fatal == null ? cachedFatal == null : fatal.equals(cachedFatal))) {
            return cachedResult;
        }

        // Calculate required size
        int maxOffset = WARN_SIZE * 4; // Default Perl 5 size in categories
        for (String category : state().userWarningCategoryOffsets.keySet()) {
            int offset = state().userWarningCategoryOffsets.get(category);
            if (offset >= maxOffset) {
                maxOffset = offset + 1;
            }
        }
        
        // Calculate bytes needed (2 bits per category)
        int numBytes = Math.max(WARN_SIZE, (maxOffset * 2 + 7) / 8);
        byte[] bytes = new byte[numBytes];
        
        if (enabled != null && categoryToInternalBit != null) {
            for (Map.Entry<String, Integer> entry : categoryToInternalBit.entrySet()) {
                String category = entry.getKey();
                int internalBit = entry.getValue();
                
                if (internalBit >= 0 && enabled.get(internalBit)) {
                    int perl5Offset = getPerl5Offset(category);
                    if (perl5Offset >= 0) {
                        // Set enabled bit (offset * 2)
                        int bitPos = perl5Offset * 2;
                        int byteIndex = bitPos / 8;
                        int bitInByte = bitPos % 8;
                        if (byteIndex < numBytes) {
                            bytes[byteIndex] |= (1 << bitInByte);
                        }
                    }
                }
            }
        }
        
        if (fatal != null && categoryToInternalBit != null) {
            for (Map.Entry<String, Integer> entry : categoryToInternalBit.entrySet()) {
                String category = entry.getKey();
                int internalBit = entry.getValue();
                
                if (internalBit >= 0 && fatal.get(internalBit)) {
                    int perl5Offset = getPerl5Offset(category);
                    if (perl5Offset >= 0) {
                        // Set fatal bit (offset * 2 + 1)
                        int bitPos = perl5Offset * 2 + 1;
                        int byteIndex = bitPos / 8;
                        int bitInByte = bitPos % 8;
                        if (byteIndex < numBytes) {
                            bytes[byteIndex] |= (1 << bitInByte);
                        }
                    }
                }
            }
        }
        
        String result = new String(bytes, StandardCharsets.ISO_8859_1);
        cachedEnabled = (BitSet) enabled.clone();
        cachedFatal = fatal != null ? (BitSet) fatal.clone() : null;
        cachedMapSize = mapSize;
        cachedUserOffsetsSize = userSize;
        cachedResult = result;
        return result;
    }

    /**
     * Perl compile-time {@code ckWARN}-style check: honor {@code no warnings 'category'},
     * then {@code $^W (-w)}, then the category's enabled bit in the scope's
     * {@code ${^WARNING_BITS}} string.
     *
     * <p>Do not use {@link #warningManager}{@code .isWarningEnabled()} for compile-time
     * diagnostics: when global warnings are enabled (after a bare {@code use warnings}
     * anywhere in the process), that helper incorrectly treats almost every category as on unless
     * explicitly disabled, which breaks modules that set warning state only via
     * {@code ${^WARNING_BITS}} (e.g. AnyEvent's generated {@code AnyEvent::common_sense}).
     */
    public static boolean ckWarnForScope(ScopedSymbolTable scope, String category) {
        if (state().commandLineWarningOverride < 0) {
            return false;
        }
        if (state().commandLineWarningOverride > 0) {
            return true;
        }
        if (scope != null && scope.isWarningCategoryDisabled(category)) {
            return false;
        }
        if (GlobalVariable.getGlobalVariable("main::" + Character.toString('W' - 'A' + 1))
                .getBoolean()) {
            return true;
        }
        if (scope == null) {
            return false;
        }
        return isEnabledInBits(scope.getWarningBitsString(), category);
    }
    
    /**
     * Checks if a category is enabled in a warning bits string.
     *
     * @param bits The warning bits string (from caller()[9])
     * @param category The category to check
     * @return true if the category is enabled
     */
    public static boolean isEnabledInBits(String bits, String category) {
        if (bits == null || category == null) {
            return false;
        }
        
        int offset = getPerl5Offset(category);
        if (offset < 0) {
            // Unknown category - check if it might be a registered user category
            offset = state().userWarningCategoryOffsets.get(category) != null ?
                     state().userWarningCategoryOffsets.get(category) : -1;
            if (offset < 0) {
                return false;
            }
        }
        
        int bitPos = offset * 2; // Enabled bit
        int byteIndex = bitPos / 8;
        int bitInByte = bitPos % 8;
        
        // If the mask is long enough to contain the registered category then
        // its bit is authoritative.  A clear bit can be an explicit
        // `no warnings 'Category'` and must not be re-enabled by the broader
        // `all` bit below.
        if (byteIndex < bits.length()) {
            return (bits.charAt(byteIndex) & (1 << bitInByte)) != 0;
        }
        
        // For custom categories, fall back to checking if "all" is enabled.
        // Custom categories may not have their specific bit set in the bits string
        // because they were registered (via warnings::register) after the scope's
        // "use warnings" was compiled. In Perl 5, "use warnings" (which enables "all")
        // implicitly enables all custom categories registered later.
        if (state().customWarningCategories.contains(category)) {
            int allOffset = PERL5_OFFSETS.get("all");
            int allBitPos = allOffset * 2;
            int allByteIndex = allBitPos / 8;
            int allBitInByte = allBitPos % 8;
            if (allByteIndex < bits.length()) {
                return (bits.charAt(allByteIndex) & (1 << allBitInByte)) != 0;
            }
        }
        
        return false;
    }
    
    /**
     * Checks if a category is fatal in a warning bits string.
     *
     * @param bits The warning bits string (from caller()[9])
     * @param category The category to check
     * @return true if the category is fatal
     */
    public static boolean isFatalInBits(String bits, String category) {
        if (bits == null || category == null) {
            return false;
        }
        
        int offset = getPerl5Offset(category);
        if (offset < 0) {
            offset = state().userWarningCategoryOffsets.get(category) != null ?
                     state().userWarningCategoryOffsets.get(category) : -1;
            if (offset < 0) {
                return false;
            }
        }
        
        int bitPos = offset * 2 + 1; // Fatal bit
        int byteIndex = bitPos / 8;
        int bitInByte = bitPos % 8;
        
        // As for the enabled bit, an in-range clear fatal bit is explicit.
        if (byteIndex < bits.length()) {
            return (bits.charAt(byteIndex) & (1 << bitInByte)) != 0;
        }
        
        // For custom categories, fall back to checking if "all" is fatal
        if (state().customWarningCategories.contains(category)) {
            int allOffset = PERL5_OFFSETS.get("all");
            int allBitPos = allOffset * 2 + 1; // Fatal bit for "all"
            int allByteIndex = allBitPos / 8;
            int allBitInByte = allBitPos % 8;
            if (allByteIndex < bits.length()) {
                return (bits.charAt(allByteIndex) & (1 << allBitInByte)) != 0;
            }
        }
        
        return false;
    }

    /**
     * Sets the warning flags in a ScopedSymbolTable from a warning bits string.
     * This is the reverse of toWarningBitsString - it parses the Perl 5 compatible
     * warning bits string and sets the corresponding flags in the symbol table.
     *
     * @param symbolTable The symbol table to update
     * @param bits The warning bits string (format used by ${^WARNING_BITS})
     */
    public static void setWarningBitsFromString(ScopedSymbolTable symbolTable, String bits) {
        if (symbolTable == null || bits == null) {
            return;
        }
        
        // Clear all warning flags first
        symbolTable.invalidateWarningBitsCache();
        symbolTable.warningFlagsStack.peek().clear();
        symbolTable.warningFatalStack.peek().clear();
        
        // For each known category, check if it's enabled/fatal in the bits string
        for (String category : getWarningList()) {
            int offset = getPerl5Offset(category);
            if (offset >= 0) {
                // Check enabled bit (offset * 2)
                int enabledBitPos = offset * 2;
                int enabledByteIndex = enabledBitPos / 8;
                int enabledBitInByte = enabledBitPos % 8;
                
                if (enabledByteIndex < bits.length() && 
                    (bits.charAt(enabledByteIndex) & (1 << enabledBitInByte)) != 0) {
                    symbolTable.enableWarningCategory(category);
                }
                
                // Check fatal bit (offset * 2 + 1)
                int fatalBitPos = offset * 2 + 1;
                int fatalByteIndex = fatalBitPos / 8;
                int fatalBitInByte = fatalBitPos % 8;
                
                if (fatalByteIndex < bits.length() && 
                    (bits.charAt(fatalByteIndex) & (1 << fatalBitInByte)) != 0) {
                    symbolTable.enableFatalWarningCategory(category);
                }
            }
        }
    }

    /**
     * Constructs a WarningFlags object associated with a ScopedSymbolTable.
     */
    public WarningFlags() {
    }

    /**
     * Returns a list of all warning categories and subcategories.
     *
     * @return A list of all warning categories.
     */
    public static List<String> getWarningList() {
        Set<String> warningSet = new HashSet<>(getBuiltinWarningList());
        // Include custom categories registered via warnings::register
        warningSet.addAll(state().customWarningCategories);
        List<String> sorted = new ArrayList<>(warningSet);
        Collections.sort(sorted);
        return sorted;
    }

    /** Stable built-in category names, independent of the current runtime. */
    public static List<String> getBuiltinWarningList() {
        Set<String> warningSet = new HashSet<>();
        for (Map.Entry<String, String[]> entry : warningHierarchy.entrySet()) {
            warningSet.add(entry.getKey());
            warningSet.addAll(Arrays.asList(entry.getValue()));
        }
        List<String> sorted = new ArrayList<>(warningSet);
        Collections.sort(sorted);
        return sorted;
    }

    /**
     * Gets the subcategories of a warning category.
     *
     * @param category The parent category
     * @return Array of subcategory names, or null if none
     */
    public static String[] getSubcategories(String category) {
        if ("all".equals(category) && !state().customWarningCategories.isEmpty()) {
            String[] builtins = warningHierarchy.get("all");
            String[] result = Arrays.copyOf(
                    builtins, builtins.length + state().customWarningCategories.size());
            int index = builtins.length;
            for (String custom : state().customWarningCategories) result[index++] = custom;
            return result;
        }
        return warningHierarchy.get(category);
    }

    /**
     * Registers a custom warning category (used by warnings::register).
     * If "all" warnings are already enabled in the current scope, also enables this category.
     *
     * @param category The name of the custom warning category to register.
     */
    public static void registerCategory(String category) {
        state().customWarningCategories.add(category);
        // Assign a Perl5 bit offset so the category can be serialized
        // to/from warning bits strings (caller()[9])
        registerUserCategoryOffset(category);
        // Register in the symbol table so it gets an internal bit position
        ScopedSymbolTable.registerCustomWarningCategory(category);
        
        // If "all" warnings are already enabled, enable this new category too
        ScopedSymbolTable symbolTable = getCurrentScope();
        if (symbolTable != null) {
            symbolTable.inheritAllWarningsForRegisteredCategory(category);
        }
    }

    /**
     * Checks if a category is a registered custom warning category.
     *
     * @param category The name of the category to check.
     * @return True if it's a registered custom category.
     */
    public static boolean isCustomCategory(String category) {
        return state().customWarningCategories.contains(category);
    }

    /** Runtime-owned custom categories visible to lexical warning serialization. */
    public static Set<String> getCustomWarningCategories() {
        return Set.copyOf(state().customWarningCategories);
    }
    
    /**
     * Checks if warnings have been globally enabled via "use warnings".
     * This is used for runtime warning checks where lexical scope isn't available.
     *
     * @return True if "use warnings" has been called.
     */
    public static boolean isGlobalWarningsEnabled() {
        return state().globalWarningsEnabled;
    }

    /** Clear warning state that belongs to one top-level compilation. */
    public static void resetRuntimeState() {
        CompilationRuntimeState state = state();
        state.globalWarningsEnabled = false;
        state.scopeDisabledWarnings.clear();
        state.scopeDisabledWarningsChanged();
        state.warningScopeIdCounter.set(0);
        state.lastWarningScopeId = 0;
    }
    
    // ==================== Scope-based Warning Suppression ====================
    // These methods support lexical "no warnings" that propagates through calls.
    // At compile time, registerScopeWarnings() is called to get a scope ID.
    // At runtime, the scope ID is set via "local $^WARNING_SCOPE".
    // warnif() checks isWarningDisabledInScope() using the current scope ID.
    
    /**
     * Registers disabled warning categories for a new scope.
     * Called at compile time when "no warnings 'category'" is encountered.
     * Also sets lastScopeId so StatementParser can emit the local assignment.
     *
     * @param categories The set of warning categories to disable in this scope.
     * @return The unique scope ID for this block.
     */
    public static int registerScopeWarnings(Set<String> categories) {
        int scopeId = state().warningScopeIdCounter.incrementAndGet();
        
        // Callers pass the current disabled bitset from ScopedSymbolTable, where
        // parent categories have already been propagated to subcategories and
        // later use-warnings pragmas have cleared re-enabled categories.
        Set<String> expanded = new HashSet<>(categories);

        state().scopeDisabledWarnings.put(scopeId, expanded);
        state().scopeDisabledWarningsChanged();
        
        // Set lastScopeId for StatementParser to read
        state().lastWarningScopeId = scopeId;
        
        return scopeId;
    }
    
    /**
     * Registers disabled warning categories for a single category.
     *
     * @param category The warning category to disable.
     * @return The unique scope ID for this block.
     */
    public static int registerScopeWarnings(String category) {
        Set<String> categories = new HashSet<>();
        categories.add(category);
        return registerScopeWarnings(categories);
    }
    
    /**
     * Checks if a warning category is disabled in the given scope.
     *
     * @param scopeId The scope ID to check (from $^WARNING_SCOPE).
     * @param category The warning category to check.
     * @return True if the category is disabled in this scope.
     */
    public static boolean isWarningDisabledInScope(int scopeId, String category) {
        Set<String> disabled = state().disabledWarningsInScope(scopeId);
        if (disabled != null) {
            return disabled.contains(category);
        }
        return false;
    }

    /** Return the categories disabled by a previously registered lexical scope. */
    public static Set<String> getDisabledWarningsInScope(int scopeId) {
        Set<String> disabled = state().scopeDisabledWarnings.get(scopeId);
        return disabled == null ? java.util.Collections.emptySet() : Set.copyOf(disabled);
    }
    
    /**
     * Checks if a warning category is suppressed at runtime via ${^WARNING_SCOPE}.
     * This is a convenience method for checking runtime suppression without
     * needing to access GlobalVariable directly.
     *
     * @param category The warning category to check.
     * @return True if the category is suppressed in the current runtime scope.
     */
    public static boolean isWarningSuppressedAtRuntime(String category) {
        if (state().commandLineWarningOverride > 0) {
            return false;
        }
        if (state().commandLineWarningOverride < 0) {
            return true;
        }
        RuntimeScalar scopeVar = GlobalVariable.getGlobalVariable(GlobalContext.WARNING_SCOPE);
        int scopeId = scopeVar.getInt();
        return scopeId > 0 && isWarningDisabledInScope(scopeId, category);
    }

    public static boolean hasRuntimeWarningScope() {
        return GlobalVariable.getGlobalVariable(GlobalContext.WARNING_SCOPE).getInt() > 0;
    }

    public static void setCommandLineWarningOverride(int override) {
        state().commandLineWarningOverride = override;
    }

    public static boolean areWarningsForcedOn() {
        return state().commandLineWarningOverride > 0;
    }

    public static boolean areWarningsForcedOff() {
        return state().commandLineWarningOverride < 0;
    }

    /** Whether Perl's package-global {@code $^W} warning switch is active. */
    public static boolean isGlobalWarningVariableEnabled() {
        return GlobalVariable.getGlobalVariable(
                "main::" + Character.toString('W' - 'A' + 1)).getBoolean();
    }
    
    /**
     * Expands a warning category to include all its subcategories.
     *
     * @param category The category to expand.
     * @param result   The set to add expanded categories to.
     */
    private static void expandCategory(String category, Set<String> result) {
        String[] subcategories = getSubcategories(category);
        if (subcategories != null) {
            for (String sub : subcategories) {
                result.add(sub);
                expandCategory(sub, result);
            }
        }
    }
    
    /**
     * Gets the scope ID from the last noWarnings() call.
     * Called by StatementParser after processing "no warnings".
     *
     * @return The last scope ID, or 0 if no scope was registered.
     */
    public static int getLastScopeId() {
        return state().lastWarningScopeId;
    }
    
    /**
     * Clears the last scope ID (called after StatementParser reads it).
     */
    public static void clearLastScopeId() {
        state().lastWarningScopeId = 0;
    }

    public void initializeEnabledWarnings() {
        // Set global flag for runtime checks
        state().globalWarningsEnabled = true;
        
        // Enable all warnings by enabling the "all" category
        enableWarning("all");
        
        // Enable deprecated warnings
        enableWarning("deprecated");
        enableWarning("deprecated::apostrophe_as_package_separator");
        enableWarning("deprecated::delimiter_will_be_paired");
        enableWarning("deprecated::dot_in_inc");
        enableWarning("deprecated::goto_construct");
        enableWarning("deprecated::smartmatch");
        enableWarning("deprecated::unicode_property_name");
        enableWarning("deprecated::version_downgrade");

        // Enable experimental warnings
        enableWarning("experimental::args_array_with_signatures");
        enableWarning("experimental::bitwise");
        enableWarning("experimental::builtin");
        enableWarning("experimental::class");
        enableWarning("experimental::declared_refs");
        enableWarning("experimental::defer");
        enableWarning("experimental::extra_paired_delimiters");
        enableWarning("experimental::private_use");
        enableWarning("experimental::re_strict");
        enableWarning("experimental::refaliasing");
        enableWarning("experimental::try");
        enableWarning("experimental::uniprop_wildcards");
        enableWarning("experimental::vlb");

        // Enable IO warnings
        enableWarning("io");

        // Enable other warnings
        enableWarning("glob");
        enableWarning("locale");
        enableWarning("substr");
        
        // Enable all custom categories that have been registered
        for (String customCategory : state().customWarningCategories) {
            enableWarning(customCategory);
        }
    }

    /**
     * Enables a warning category and its subcategories.
     *
     * @param category The name of the warning category to enable.
     */
    public void enableWarning(String category) {
        setWarningState(category, true);
    }

    /**
     * Disables a warning category and its subcategories.
     *
     * @param category The name of the warning category to disable.
     */
    public void disableWarning(String category) {
        setWarningState(category, false);
    }

    /**
     * Sets the state of a warning category and its subcategories.
     *
     * @param category The name of the warning category.
     * @param state    The state to set (true for enabled, false for disabled).
     */
    public void setWarningState(String category, boolean state) {
        ScopedSymbolTable symbolTable = getCurrentScope();
        if (state) {
            symbolTable.enableWarningCategory(category);
        } else {
            symbolTable.disableWarningCategory(category);
        }
        // Propagate the state to subcategories if necessary
        String[] subcategories = getSubcategories(category);
        if (subcategories != null) {
            for (String subcategory : subcategories) {
                setWarningState(subcategory, state);
            }
        }
    }

    /**
     * Checks if a warning category is enabled.
     * First checks the lexical scope, then falls back to global warnings flag.
     *
     * @param category The name of the warning category to check.
     * @return True if the category is enabled, false otherwise.
     */
    public boolean isWarningEnabled(String category) {
        if (state().commandLineWarningOverride < 0) {
            return false;
        }
        if (state().commandLineWarningOverride > 0) {
            return true;
        }
        ScopedSymbolTable scope = getCurrentScope();
        if (scope != null && scope.isWarningCategoryEnabled(category)) {
            return true;
        }
        // Fall back to global flag for runtime checks
        // If warnings are globally enabled and this isn't a disabled category, return true
        if (state().globalWarningsEnabled) {
            // Check if this specific category was explicitly disabled
            if (scope != null && scope.isWarningCategoryDisabled(category)) {
                return false;
            }
            // Built-in categories or custom categories are enabled when global warnings are on
            return true;
        }
        return false;
    }

    /**
     * Checks if a warning category was explicitly disabled via 'no warnings'.
     * This is used to determine if $^W should be overridden.
     *
     * @param category The name of the warning category to check.
     * @return True if the category was explicitly disabled, false otherwise.
     */
    public boolean isWarningDisabled(String category) {
        if (state().commandLineWarningOverride < 0) {
            return true;
        }
        if (state().commandLineWarningOverride > 0) {
            return false;
        }
        return getCurrentScope().isWarningCategoryDisabled(category);
    }
}
