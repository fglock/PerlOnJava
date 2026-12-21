package org.perlonjava.runtime.perlmodule;

import com.ibm.icu.lang.UCharacter;
import com.ibm.icu.text.Normalizer2;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.text.Normalizer;
import java.text.Normalizer.Form;
import java.util.ArrayList;
import java.util.List;

/**
 * Utility class for Unicode::Normalize operations in Perl.
 *
 * <p>Extends {@link PerlModuleBase} to leverage module initialization and method registration.</p>
 */
public class UnicodeNormalize extends PerlModuleBase {

    /** Kept in sync with {@code Unicode/Normalize.pm} for {@code XSLoader::load} checks. */
    public static final String XS_VERSION = "1.32";

    /**
     * Constructor for UnicodeNormalize.
     * Initializes the module with the name "Unicode::Normalize".
     * Note: We pass false to allow the Perl module to also load, since it contains
     * utility functions and will create stubs for XS functions that we don't implement.
     */
    public UnicodeNormalize() {
        super("Unicode::Normalize", false);
    }

    /**
     * Static initializer to set up the Unicode::Normalize module.
     * This method initializes the exporter and defines the symbols that can be exported.
     * It also registers methods that can be called from the Perl environment.
     */
    public static void initialize() {
        UnicodeNormalize unicodeNormalize = new UnicodeNormalize();
        unicodeNormalize.initializeExporter();

        // Define @EXPORT - the functions exported by default
        unicodeNormalize.defineExport("EXPORT", "NFD", "NFC", "NFKD", "NFKC");

        // Define @EXPORT_OK - all functions that can be exported on request
        // This matches the full list from perl5/dist/Unicode-Normalize/Normalize.pm lines 14-22
        unicodeNormalize.defineExport("EXPORT_OK",
                "normalize", "decompose", "reorder", "compose",
                "checkNFD", "checkNFKD", "checkNFC", "checkNFKC", "check",
                "getCanon", "getCompat", "getComposite", "getCombinClass",
                "isExclusion", "isSingleton", "isNonStDecomp", "isComp2nd", "isComp_Ex",
                "isNFD_NO", "isNFC_NO", "isNFC_MAYBE", "isNFKD_NO", "isNFKC_NO", "isNFKC_MAYBE",
                "FCD", "checkFCD", "FCC", "checkFCC", "composeContiguous", "splitOnLastStarter",
                "normalize_partial", "NFC_partial", "NFD_partial", "NFKC_partial", "NFKD_partial"
        );

        // Define %EXPORT_TAGS - This matches perl5/dist/Unicode-Normalize/Normalize.pm lines 23-28
        // :all tag exports everything from @EXPORT and @EXPORT_OK
        unicodeNormalize.defineExportTag("all",
                "NFD", "NFC", "NFKD", "NFKC",  // @EXPORT
                "normalize", "decompose", "reorder", "compose",
                "checkNFD", "checkNFKD", "checkNFC", "checkNFKC", "check",
                "getCanon", "getCompat", "getComposite", "getCombinClass",
                "isExclusion", "isSingleton", "isNonStDecomp", "isComp2nd", "isComp_Ex",
                "isNFD_NO", "isNFC_NO", "isNFC_MAYBE", "isNFKD_NO", "isNFKC_NO", "isNFKC_MAYBE",
                "FCD", "checkFCD", "FCC", "checkFCC", "composeContiguous", "splitOnLastStarter",
                "normalize_partial", "NFC_partial", "NFD_partial", "NFKC_partial", "NFKD_partial"
        );

        // :normalize tag
        unicodeNormalize.defineExportTag("normalize",
                "NFD", "NFC", "NFKD", "NFKC", "normalize", "decompose", "reorder", "compose"
        );

        // :check tag
        unicodeNormalize.defineExportTag("check",
                "checkNFD", "checkNFKD", "checkNFC", "checkNFKC", "check"
        );

        // :fast tag
        unicodeNormalize.defineExportTag("fast",
                "FCD", "checkFCD", "FCC", "checkFCC", "composeContiguous"
        );

        try {
            unicodeNormalize.registerMethod("normalize", "$$");
            unicodeNormalize.registerMethod("NFD", "$");
            unicodeNormalize.registerMethod("NFC", "$");
            unicodeNormalize.registerMethod("NFKD", "$");
            unicodeNormalize.registerMethod("NFKC", "$");
            unicodeNormalize.registerMethod("decompose", "$;$");
            unicodeNormalize.registerMethod("reorder", "$");
            unicodeNormalize.registerMethod("compose", "$");
            unicodeNormalize.registerMethod("getCombinClass", "$");
            unicodeNormalize.registerMethod("getComposite", "$$");
            unicodeNormalize.registerMethod("checkFCD", "checkFCD", "$");
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing Unicode::Normalize method: " + e.getMessage());
        }
    }

    /** Return true when the input is in Fast C or D normalization form. */
    public static RuntimeList checkFCD(RuntimeArray args, int ctx) {
        String input = args.get(0).toString();
        Normalizer2 fcd = Normalizer2.getInstance(null, "nfc", Normalizer2.Mode.FCD);
        return new RuntimeScalar(fcd.isNormalized(input) ? 1 : "").getList();
    }

    /**
     * Canonical combining class (UCD) for a single code point.
     * {@link Unicode::Collate} calls this with numeric code points from {@code unpack_U}.
     */
    public static RuntimeList getCombinClass(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeList(new RuntimeScalar(0));
        }
        int cp = args.get(0).getInt();
        if (cp < 0 || cp > Character.MAX_CODE_POINT) {
            return new RuntimeList(new RuntimeScalar(0));
        }
        int cc = UCharacter.getCombiningClass(cp);
        return new RuntimeList(new RuntimeScalar(cc));
    }

    /** Return the Unicode canonical composite of two code points, if any. */
    public static RuntimeList getComposite(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            return org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef.getList();
        }
        int first = args.get(0).getInt();
        int second = args.get(1).getInt();
        if (!Character.isValidCodePoint(first) || !Character.isValidCodePoint(second)) {
            return org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef.getList();
        }
        String pair = new String(Character.toChars(first)) + new String(Character.toChars(second));
        String composite = Normalizer.normalize(pair, Form.NFC);
        if (composite.codePointCount(0, composite.length()) != 1) {
            return org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef.getList();
        }
        return new RuntimeScalar(composite.codePointAt(0)).getList();
    }

    // Normalization Form D
    public static RuntimeList NFD(RuntimeArray args, int ctx) {
        RuntimeScalar arg = args.get(0);
        return new RuntimeList(new RuntimeScalar(
                Normalizer.normalize(arg.toString(), Form.NFD)
        ));
    }

    // Normalization Form C
    public static RuntimeList NFC(RuntimeArray args, int ctx) {
        RuntimeScalar arg = args.get(0);
        return new RuntimeList(new RuntimeScalar(
                Normalizer.normalize(arg.toString(), Form.NFC)
        ));
    }

    // Normalization Form KD
    public static RuntimeList NFKD(RuntimeArray args, int ctx) {
        RuntimeScalar arg = args.get(0);
        return new RuntimeList(new RuntimeScalar(
                Normalizer.normalize(arg.toString(), Form.NFKD)
        ));
    }

    // Normalization Form KC
    public static RuntimeList NFKC(RuntimeArray args, int ctx) {
        RuntimeScalar arg = args.get(0);
        return new RuntimeList(new RuntimeScalar(
                Normalizer.normalize(arg.toString(), Form.NFKC)
        ));
    }

    /** Canonically decompose, optionally applying compatibility mappings. */
    public static RuntimeList decompose(RuntimeArray args, int ctx) {
        String input = args.get(0).toString();
        boolean compatibility = args.size() > 1 && args.get(1).getBoolean();
        return new RuntimeScalar(Normalizer.normalize(
                input, compatibility ? Form.NFKD : Form.NFD)).getList();
    }

    /** Reorder combining marks by canonical combining class without decomposing. */
    public static RuntimeList reorder(RuntimeArray args, int ctx) {
        String input = args.get(0).toString();
        StringBuilder output = new StringBuilder(input.length());
        List<Integer> marks = new ArrayList<>();
        List<Integer> classes = new ArrayList<>();

        input.codePoints().forEach(codePoint -> {
            int combiningClass = UCharacter.getCombiningClass(codePoint);
            if (combiningClass == 0) {
                appendCodePoints(output, marks);
                marks.clear();
                classes.clear();
                output.appendCodePoint(codePoint);
                return;
            }

            int insertion = classes.size();
            while (insertion > 0 && classes.get(insertion - 1) > combiningClass) {
                insertion--;
            }
            marks.add(insertion, codePoint);
            classes.add(insertion, combiningClass);
        });
        appendCodePoints(output, marks);
        return new RuntimeScalar(output.toString()).getList();
    }

    /** Canonically compose an already-decomposed string. */
    public static RuntimeList compose(RuntimeArray args, int ctx) {
        return new RuntimeScalar(Normalizer.normalize(args.get(0).toString(), Form.NFC)).getList();
    }

    private static void appendCodePoints(StringBuilder output, List<Integer> codePoints) {
        for (int codePoint : codePoints) output.appendCodePoint(codePoint);
    }

    // Normalize based on the form specified
    public static RuntimeList normalize(RuntimeArray args, int ctx) {
        RuntimeScalar formArg = args.get(0);
        RuntimeScalar inputArg = args.get(1);

        String form = formArg.toString().toUpperCase();
        // Perl Unicode::Normalize accepts both short names (D, C, …) and long (NFD, NFC, …).
        return switch (form) {
            case "D", "NFD" -> NFD(new RuntimeArray(inputArg), ctx);
            case "C", "NFC" -> NFC(new RuntimeArray(inputArg), ctx);
            case "KD", "NFKD" -> NFKD(new RuntimeArray(inputArg), ctx);
            case "KC", "NFKC" -> NFKC(new RuntimeArray(inputArg), ctx);
            default -> throw new IllegalArgumentException("Invalid normalization form: " + form);
        };
    }
}
