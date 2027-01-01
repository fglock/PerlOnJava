package org.perlonjava.runtime.perlmodule;

import com.ibm.icu.lang.UCharacter;
import com.ibm.icu.lang.UCharacterCategory;
import com.ibm.icu.lang.UProperty;
import com.ibm.icu.lang.UScript;
import com.ibm.icu.text.Normalizer2;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeHash;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarCache;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

/**
 * Unicode::UCD module implementation using ICU4J.
 * Provides Unicode character database access functions.
 */
public class UnicodeUCD extends PerlModuleBase {

    public UnicodeUCD() {
        super("Unicode::UCD", true);
    }

    /**
     * Initialize the Unicode::UCD module.
     */
    public static void initialize() {
        UnicodeUCD unicodeUCD = new UnicodeUCD();
        unicodeUCD.initializeExporter();

        // Define exports - main function is prop_invmap
        unicodeUCD.defineExport("EXPORT_OK",
                "prop_invmap", "prop_invlist", "prop_aliases", "prop_values",
                "charinfo", "charblock", "charscript", "charprop",
                "num", "charnames", "casefold", "all_casefolds", "MAX_CP"
        );

        // The Java replacement owns module initialization and marks UCD.pm as
        // loaded, so publish the mutable package scalar that UCD.pm would set.
        // Perl defines MAX_CP as the platform's signed IV maximum, independent
        // of the Unicode data version or the U+10FFFF scalar limit.
        GlobalVariable.getGlobalVariable("Unicode::UCD::MAX_CP")
                .set(Long.MAX_VALUE);

        try {
            unicodeUCD.registerMethod("prop_invmap", null);
            unicodeUCD.registerMethod("prop_invlist", null);
            unicodeUCD.registerMethod("charinfo", null);
            unicodeUCD.registerMethod("casefold", null);
            unicodeUCD.registerMethod("all_casefolds", null);
            unicodeUCD.registerMethod("UnicodeVersion", null);
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing Unicode::UCD method: " + e.getMessage());
        }
    }

    /** Return the Unicode Character Database version supplied by ICU4J. */
    public static RuntimeList UnicodeVersion(RuntimeArray args, int ctx) {
        return new RuntimeScalar(UCharacter.getUnicodeVersion().toString()).getList();
    }

    /**
     * Get property inversion map for a Unicode property.
     * Returns a 4-element list: (invlist_ref, invmap_ref, format, default)
     *
     * @param args Property name
     * @param ctx  Context
     * @return RuntimeList with 4 elements
     */
    public static RuntimeList prop_invmap(RuntimeArray args, int ctx) {
        String propertyName = args.getFirst().toString();

        // Normalize property name (remove spaces, hyphens, underscores, case-insensitive)
        String normalizedProp = normalizePropertyName(propertyName);

        try {
            // Handle case mapping properties
            // Note: These use SIMPLE case mappings (single code point), not FULL mappings
            if (normalizedProp.equals("lowercasemapping") ||
                    normalizedProp.equals("lc")) {
                return buildSimpleCaseMappingInvmap(UProperty.SIMPLE_LOWERCASE_MAPPING);
            } else if (normalizedProp.equals("uppercasemapping") ||
                    normalizedProp.equals("uc")) {
                return buildSimpleCaseMappingInvmap(UProperty.SIMPLE_UPPERCASE_MAPPING);
            } else if (normalizedProp.equals("titlecasemapping") ||
                    normalizedProp.equals("tc")) {
                return buildSimpleCaseMappingInvmap(UProperty.SIMPLE_TITLECASE_MAPPING);
            } else if (normalizedProp.equals("casefolding") ||
                    normalizedProp.equals("cf")) {
                return buildSimpleCaseMappingInvmap(UProperty.SIMPLE_CASE_FOLDING);
            }
            // Handle general category
            else if (normalizedProp.equals("generalcategory") ||
                    normalizedProp.equals("gc")) {
                return buildGeneralCategoryInvmap();
            }
            // Add more properties as needed
            else {
                // Return empty invmap for unsupported properties
                RuntimeArray invlist = new RuntimeArray();
                RuntimeArray invmap = new RuntimeArray();
                RuntimeScalar format = new RuntimeScalar("s");
                RuntimeScalar defaultVal = new RuntimeScalar(0);

                return new RuntimeList(
                        invlist.createReference(),
                        invmap.createReference(),
                        format,
                        defaultVal
                );
            }
        } catch (Exception e) {
            System.err.println("Error in prop_invmap: " + e.getMessage());
            e.printStackTrace();
            return new RuntimeList();
        }
    }

    /**
     * Build inversion map for case mapping properties using ICU4J.
     * Returns FULL case mappings (can be multiple code points).
     * <p>
     * Format "al" (adjustable list): invmap contains either:
     * - A scalar with the target code point (for simple 1-to-1 mappings)
     * - An array reference with multiple code points (for complex mappings)
     * For ranges with no change (mapped == cp), invmap is 0 (the default).
     */
    private static RuntimeList buildSimpleCaseMappingInvmap(int property) {
        RuntimeArray invlist = new RuntimeArray();
        RuntimeArray invmap = new RuntimeArray();

        // Track the last mapping to detect range boundaries
        String lastMappingKey = null;
        int rangeStart = -1;
        Object rangeStartMapping = null;

        // Determine which case mapping function to use
        FullCaseMapper mapper;
        switch (property) {
            case UProperty.SIMPLE_LOWERCASE_MAPPING:
                mapper = (cp) -> UCharacter.toLowerCase(String.valueOf(Character.toChars(cp)));
                break;
            case UProperty.SIMPLE_UPPERCASE_MAPPING:
                mapper = (cp) -> UCharacter.toUpperCase(String.valueOf(Character.toChars(cp)));
                break;
            case UProperty.SIMPLE_TITLECASE_MAPPING:
                mapper = (cp) -> {
                    int titleCp = UCharacter.toTitleCase(cp);
                    return String.valueOf(Character.toChars(titleCp));
                };
                break;
            case UProperty.SIMPLE_CASE_FOLDING:
                mapper = (cp) -> UCharacter.foldCase(String.valueOf(Character.toChars(cp)), true);
                break;
            default:
                mapper = (cp) -> String.valueOf(Character.toChars(cp));
        }

        // Scan all Unicode code points (BMP + supplementary)
        for (int cp = 0; cp <= 0x10FFFF; cp++) {
            // Skip surrogates
            if (cp >= 0xD800 && cp <= 0xDFFF) {
                continue;
            }

            String result = mapper.map(cp);
            int[] codePoints = result.codePoints().toArray();

            // Determine the mapping representation
            Object mapping;
            String mappingKey;

            if (codePoints.length == 1 && codePoints[0] == cp) {
                // No change - use default
                mapping = 0;
                mappingKey = "default";
            } else if (codePoints.length == 1) {
                // Simple 1-to-1 mapping
                int offset = codePoints[0] - cp;
                mapping = codePoints[0];
                mappingKey = "offset:" + offset;
            } else {
                // Complex mapping (multiple code points) - store as array ref
                RuntimeArray arr = new RuntimeArray();
                for (int codePoint : codePoints) {
                    arr.push(new RuntimeScalar(codePoint));
                }
                mapping = arr.createReference();
                mappingKey = "complex:" + cp; // Each complex mapping gets its own range
            }

            // Start new range if mapping pattern changes
            if (!mappingKey.equals(lastMappingKey)) {
                if (rangeStart >= 0) {
                    invlist.push(new RuntimeScalar(rangeStart));
                    if (rangeStartMapping instanceof Integer) {
                        invmap.push(new RuntimeScalar((Integer) rangeStartMapping));
                    } else {
                        invmap.push((RuntimeScalar) rangeStartMapping);
                    }
                }
                rangeStart = cp;
                rangeStartMapping = mapping;
                lastMappingKey = mappingKey;
            }
        }

        // Add final range
        if (rangeStart >= 0) {
            invlist.push(new RuntimeScalar(rangeStart));
            if (rangeStartMapping instanceof Integer) {
                invmap.push(new RuntimeScalar((Integer) rangeStartMapping));
            } else {
                invmap.push((RuntimeScalar) rangeStartMapping);
            }
        }

        // Add sentinel
        invlist.push(new RuntimeScalar(0x110000));

        // Format "al" means adjustable list - each element in range gets +1
        RuntimeScalar format = new RuntimeScalar("al");
        RuntimeScalar defaultVal = new RuntimeScalar(0);

        // Return array references, not wrapped in scalars
        return new RuntimeList(
                invlist.createReference(),
                invmap.createReference(),
                format,
                defaultVal
        );
    }

    /**
     * Build inversion map for General Category property.
     */
    private static RuntimeList buildGeneralCategoryInvmap() {
        RuntimeArray invlist = new RuntimeArray();
        RuntimeArray invmap = new RuntimeArray();

        int lastCategory = -1;
        int rangeStart = 0;

        // Scan all Unicode code points
        for (int cp = 0; cp <= 0x10FFFF; cp++) {
            // Skip surrogates
            if (cp >= 0xD800 && cp <= 0xDFFF) {
                continue;
            }

            int category = UCharacter.getType(cp);

            // Start new range if category changes
            if (cp == 0 || category != lastCategory) {
                if (cp > 0) {
                    invlist.push(new RuntimeScalar(rangeStart));
                    invmap.push(new RuntimeScalar(getCategoryName(lastCategory)));
                }
                rangeStart = cp;
                lastCategory = category;
            }
        }

        // Add final range
        invlist.push(new RuntimeScalar(rangeStart));
        invmap.push(new RuntimeScalar(getCategoryName(lastCategory)));

        // Add sentinel
        invlist.push(new RuntimeScalar(0x110000));

        // Format "s" means string values
        RuntimeScalar format = new RuntimeScalar("s");
        RuntimeScalar defaultVal = new RuntimeScalar("Cn"); // Unassigned

        // Return array references, not wrapped in scalars
        return new RuntimeList(
                invlist.createReference(),
                invmap.createReference(),
                format,
                defaultVal
        );
    }

    /**
     * Get General Category name from ICU category constant.
     */
    private static String getCategoryName(int category) {
        return switch (category) {
            case UCharacter.UPPERCASE_LETTER -> "Lu";
            case UCharacter.LOWERCASE_LETTER -> "Ll";
            case UCharacter.TITLECASE_LETTER -> "Lt";
            case UCharacter.MODIFIER_LETTER -> "Lm";
            case UCharacter.OTHER_LETTER -> "Lo";
            case UCharacter.NON_SPACING_MARK -> "Mn";
            case UCharacter.ENCLOSING_MARK -> "Me";
            case UCharacter.COMBINING_SPACING_MARK -> "Mc";
            case UCharacter.DECIMAL_DIGIT_NUMBER -> "Nd";
            case UCharacter.LETTER_NUMBER -> "Nl";
            case UCharacter.OTHER_NUMBER -> "No";
            case UCharacter.SPACE_SEPARATOR -> "Zs";
            case UCharacter.LINE_SEPARATOR -> "Zl";
            case UCharacter.PARAGRAPH_SEPARATOR -> "Zp";
            case UCharacter.CONTROL -> "Cc";
            case UCharacter.FORMAT -> "Cf";
            case UCharacter.PRIVATE_USE -> "Co";
            case UCharacter.SURROGATE -> "Cs";
            case UCharacter.DASH_PUNCTUATION -> "Pd";
            case UCharacter.START_PUNCTUATION -> "Ps";
            case UCharacter.END_PUNCTUATION -> "Pe";
            case UCharacter.CONNECTOR_PUNCTUATION -> "Pc";
            case UCharacter.OTHER_PUNCTUATION -> "Po";
            case UCharacter.MATH_SYMBOL -> "Sm";
            case UCharacter.CURRENCY_SYMBOL -> "Sc";
            case UCharacter.MODIFIER_SYMBOL -> "Sk";
            case UCharacter.OTHER_SYMBOL -> "So";
            case UCharacter.INITIAL_PUNCTUATION -> "Pi";
            case UCharacter.FINAL_PUNCTUATION -> "Pf";
            default -> "Cn"; // Unassigned
        };
    }

    /**
     * Normalize property name for comparison.
     */
    private static String normalizePropertyName(String name) {
        return name.toLowerCase()
                .replaceAll("[\\s_-]", "")
                .replace(":", "");
    }

    /**
     * Get property inversion list (just the code point ranges).
     */
    public static RuntimeList prop_invlist(RuntimeArray args, int ctx) {
        RuntimeList fullResult = prop_invmap(args, ctx);
        // Return just the first element (invlist)
        return new RuntimeList(fullResult.elements.get(0));
    }

    /**
     * Returns all case folding mappings as a hash reference.
     * <p>
     * Returns a hash where keys are decimal code points and values are hash refs with:
     * - code: hex string of the code point (e.g., "0041")
     * - status: "C" (common), "F" (full), "S" (simple), "T" (turkic)
     * - simple: hex string of simple case fold (empty if none)
     * - full: hex string(s) of full case fold (space-separated if multiple)
     * - mapping: same as full
     * - turkic: hex string of turkic-specific fold (empty if none)
     *
     * @param args Unused
     * @param ctx  Context
     * @return RuntimeList containing hash reference
     */
    public static RuntimeList casefold(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeList(RuntimeScalarCache.scalarUndef);
        }
        RuntimeScalar arg = args.get(0);
        int cp = parseCodePoint("casefold", arg);
        if (cp < 0 || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
            return new RuntimeList(RuntimeScalarCache.scalarUndef);
        }

        String folded = UCharacter.foldCase(String.valueOf(Character.toChars(cp)), true);
        int[] foldedCodePoints = folded.codePoints().toArray();
        if (foldedCodePoints.length == 1 && foldedCodePoints[0] == cp) {
            return new RuntimeList(RuntimeScalarCache.scalarUndef);
        }

        RuntimeHash entry = new RuntimeHash();
        entry.put("code", new RuntimeScalar(String.format("%04X", cp)));
        String fullFold = formatCodePoints(foldedCodePoints);
        String simpleFold;
        String status;
        if (foldedCodePoints.length == 1) {
            simpleFold = fullFold;
            status = "C";
        } else {
            simpleFold = "";
            status = "F";
        }
        entry.put("status", new RuntimeScalar(status));
        entry.put("simple", new RuntimeScalar(simpleFold));
        entry.put("full", new RuntimeScalar(fullFold));
        entry.put("mapping", new RuntimeScalar(fullFold));
        entry.put("turkic", new RuntimeScalar(""));
        return new RuntimeList(entry.createReference());
    }

    private static int parseCodePoint(String method, RuntimeScalar arg) {
        if (arg == null || arg.type == RuntimeScalarType.UNDEF) {
            throw new org.perlonjava.runtime.runtimetypes.PerlCompilerException(
                    "Unicode::UCD::" + method + ": unknown code 'undef'");
        }
        if (arg.type == RuntimeScalarType.INTEGER) {
            return arg.getInt();
        }
        String s = arg.toString();
        if (s.matches("^(?:0|[1-9]\\d*)$")) {
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        String hex = null;
        if (s.matches("^(?:0[xX]|[Uu]\\+)([0-9a-fA-F]+)$")) {
            hex = s.substring(2);
        } else if (s.matches("^[0-9a-fA-F]+$")) {
            hex = s;
        }
        if (hex != null) {
            try {
                return Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        throw new org.perlonjava.runtime.runtimetypes.PerlCompilerException(
                "Unicode::UCD::" + method + ": unknown code '" + s + "'");
    }

    public static RuntimeList all_casefolds(RuntimeArray args, int ctx) {
        RuntimeHash result = new RuntimeHash();

        // Scan all Unicode code points
        for (int cp = 0; cp <= 0x10FFFF; cp++) {
            // Skip surrogates
            if (cp >= 0xD800 && cp <= 0xDFFF) {
                continue;
            }

            // Get case folding for this code point
            String folded = UCharacter.foldCase(String.valueOf(Character.toChars(cp)), true);
            int[] foldedCodePoints = folded.codePoints().toArray();

            // Skip if it folds to itself (no case folding)
            if (foldedCodePoints.length == 1 && foldedCodePoints[0] == cp) {
                continue;
            }

            // Create entry for this code point
            RuntimeHash entry = new RuntimeHash();

            // code: hex string of original code point
            entry.put("code", new RuntimeScalar(String.format("%04X", cp)));

            // Determine status and create fold strings
            String fullFold = formatCodePoints(foldedCodePoints);
            String simpleFold = "";
            String status;

            if (foldedCodePoints.length == 1) {
                // Simple case folding (1-to-1 mapping)
                simpleFold = fullFold;
                status = "C"; // Common
            } else {
                // Full case folding (1-to-many mapping)
                simpleFold = ""; // No simple fold for multi-char results
                status = "F"; // Full
            }

            entry.put("status", new RuntimeScalar(status));
            entry.put("simple", new RuntimeScalar(simpleFold));
            entry.put("full", new RuntimeScalar(fullFold));
            entry.put("mapping", new RuntimeScalar(fullFold));

            // Turkic-specific folding (for Turkish/Azeri)
            // ICU4J doesn't expose turkic-specific folding directly, so we leave it empty
            entry.put("turkic", new RuntimeScalar(""));

            // Add to result hash with decimal code point as key
            result.put(String.valueOf(cp), entry.createReference());
        }

        return new RuntimeList(result.createReference());
    }

    /**
     * Format an array of code points as space-separated hex strings.
     */
    private static String formatCodePoints(int[] codePoints) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < codePoints.length; i++) {
            if (i > 0) sb.append(" ");
            sb.append(String.format("%04X", codePoints[i]));
        }
        return sb.toString();
    }

    /**
     * Get Unicode character database information for a code point.
     *
     * @param args Code point (integer, decimal string, "0x...", "U+...", or hex string)
     * @param ctx  Context
     * @return RuntimeList containing hash reference or undef
     */
    public static RuntimeList charinfo(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeList(RuntimeScalarCache.scalarUndef);
        }
        int cp = parseCodePoint("charinfo", args.get(0));
        if (cp < 0 || cp > 0x10FFFF || !UCharacter.isDefined(cp)) {
            return new RuntimeList(RuntimeScalarCache.scalarUndef);
        }

        int catType = UCharacter.getType(cp);
        String category = getCategoryName(catType);
        String name = UCharacter.getName(cp);
        if (name == null) {
            name = (catType == UCharacterCategory.CONTROL) ? "<control>" : "";
        }

        String bidi = UCharacter.getPropertyValueName(
                UProperty.BIDI_CLASS,
                UCharacter.getDirection(cp),
                UProperty.NameChoice.SHORT);
        if (bidi == null) {
            bidi = "";
        }

        int combining = UCharacter.getCombiningClass(cp);
        String decomposition = getDecompositionString(cp);

        String decimal = "";
        String digit = "";
        String numeric = "";
        int numType = UCharacter.getIntPropertyValue(cp, UProperty.NUMERIC_TYPE);
        if (numType == UCharacter.NumericType.DECIMAL) {
            int val = UCharacter.getNumericValue(cp);
            String s = String.valueOf(val);
            decimal = s;
            digit = s;
            numeric = s;
        } else if (numType == UCharacter.NumericType.DIGIT) {
            int val = UCharacter.getNumericValue(cp);
            String s = String.valueOf(val);
            digit = s;
            numeric = s;
        } else if (numType == UCharacter.NumericType.NUMERIC) {
            double nv = UCharacter.getUnicodeNumericValue(cp);
            if (nv != UCharacter.NO_NUMERIC_VALUE) {
                numeric = formatNumericValue(nv);
            }
        }

        String mirrored = UCharacter.isMirrored(cp) ? "Y" : "N";
        String unicode10 = UCharacter.getName1_0(cp);
        if (unicode10 == null) {
            unicode10 = "";
        }
        String comment = UCharacter.getISOComment(cp);
        if (comment == null) {
            comment = "";
        }

        int up = UCharacter.toUpperCase(cp);
        String upper = (up != cp) ? String.format("%04X", up) : "";
        int lo = UCharacter.toLowerCase(cp);
        String lower = (lo != cp) ? String.format("%04X", lo) : "";
        int ti = UCharacter.toTitleCase(cp);
        String title = (ti != cp) ? String.format("%04X", ti) : "";

        String block = UCharacter.getPropertyValueName(
                UProperty.BLOCK,
                UCharacter.getIntPropertyValue(cp, UProperty.BLOCK),
                UProperty.NameChoice.LONG);
        block = (block == null) ? "" : block.replace('_', ' ');
        String script = UScript.getName(UScript.getScript(cp));
        if (script == null) {
            script = "";
        }

        RuntimeHash info = new RuntimeHash();
        info.put("code", new RuntimeScalar(String.format("%04X", cp)));
        info.put("name", new RuntimeScalar(name));
        info.put("category", new RuntimeScalar(category));
        info.put("combining", new RuntimeScalar(combining));
        info.put("bidi", new RuntimeScalar(bidi));
        info.put("decomposition", new RuntimeScalar(decomposition));
        info.put("decimal", decimal.isEmpty() ? new RuntimeScalar("") : new RuntimeScalar(Integer.parseInt(decimal)));
        info.put("digit", digit.isEmpty() ? new RuntimeScalar("") : new RuntimeScalar(Integer.parseInt(digit)));
        info.put("numeric", numeric.isEmpty() ? new RuntimeScalar("") :
                (numeric.matches("^-?\\d+$") ? new RuntimeScalar(Long.parseLong(numeric)) : new RuntimeScalar(numeric)));
        info.put("mirrored", new RuntimeScalar(mirrored));
        info.put("unicode10", new RuntimeScalar(unicode10));
        info.put("comment", new RuntimeScalar(comment));
        info.put("upper", new RuntimeScalar(upper));
        info.put("lower", new RuntimeScalar(lower));
        info.put("title", new RuntimeScalar(title));
        info.put("block", new RuntimeScalar(block));
        info.put("script", new RuntimeScalar(script));

        return new RuntimeList(info.createReference());
    }

    private static String getDecompositionString(int cp) {
        int dt = UCharacter.getIntPropertyValue(cp, UProperty.DECOMPOSITION_TYPE);
        if (dt == UCharacter.DecompositionType.NONE) {
            return "";
        }
        String decomp = (dt == UCharacter.DecompositionType.CANONICAL)
                ? Normalizer2.getNFDInstance().getDecomposition(cp)
                : Normalizer2.getNFKDInstance().getDecomposition(cp);
        if (decomp == null || decomp.isEmpty()) {
            return "";
        }
        String tag = getDecompositionTag(dt);
        String hex = formatCodePoints(decomp.codePoints().toArray());
        return tag.isEmpty() ? hex : tag + " " + hex;
    }

    private static String getDecompositionTag(int dt) {
        return switch (dt) {
            case UCharacter.DecompositionType.CANONICAL -> "";
            case UCharacter.DecompositionType.COMPAT -> "<compat>";
            case UCharacter.DecompositionType.CIRCLE -> "<circle>";
            case UCharacter.DecompositionType.FINAL -> "<final>";
            case UCharacter.DecompositionType.FONT -> "<font>";
            case UCharacter.DecompositionType.FRACTION -> "<fraction>";
            case UCharacter.DecompositionType.INITIAL -> "<initial>";
            case UCharacter.DecompositionType.ISOLATED -> "<isolated>";
            case UCharacter.DecompositionType.MEDIAL -> "<medial>";
            case UCharacter.DecompositionType.NARROW -> "<narrow>";
            case UCharacter.DecompositionType.NOBREAK -> "<noBreak>";
            case UCharacter.DecompositionType.SMALL -> "<small>";
            case UCharacter.DecompositionType.SQUARE -> "<square>";
            case UCharacter.DecompositionType.SUB -> "<sub>";
            case UCharacter.DecompositionType.SUPER -> "<super>";
            case UCharacter.DecompositionType.VERTICAL -> "<vertical>";
            case UCharacter.DecompositionType.WIDE -> "<wide>";
            default -> "";
        };
    }

    private static String formatNumericValue(double nv) {
        if (nv == Math.rint(nv) && Math.abs(nv) <= Long.MAX_VALUE) {
            return String.valueOf((long) nv);
        }
        for (int denom = 2; denom <= 10000; denom++) {
            double num = nv * denom;
            long rounded = Math.round(num);
            if (Math.abs(num - rounded) < 1e-9) {
                return rounded + "/" + denom;
            }
        }
        return String.valueOf(nv);
    }

    /**
     * Functional interface for full case mapping (can return multiple code points).
     */
    @FunctionalInterface
    private interface FullCaseMapper {
        String map(int codePoint);
    }
}
