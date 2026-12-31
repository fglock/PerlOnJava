package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.operators.ReferenceOperators;
import org.perlonjava.runtime.operators.VersionHelper;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.*;

import java.math.BigInteger;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalCodeRef;
import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.*;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarType.*;

// TODO - create test cases
// $ perl -E ' use version; say version->declare("v1.2.3"); say version->declare("1.2.3"); say version->declare("1.2"); say version->declare("1.2.3.4"); say version->declare("1"); say version->declare(" 1.2.4 ")->normal; say version->new(1.2); say version->new(1.2)->normal; say version->new("1.200000"); say version->new("1.2"); '
// v1.2.3
// 1.2.3
// v1.2
// 1.2.3.4
// 1
// v1.2.4
// 1.2
// v1.200.0
// 1.200000
// 1.2

/**
 * The {@code Version} class provides methods for handling version objects
 * within a Perl-like runtime environment. It extends {@link PerlModuleBase} and
 * offers functionality to create, parse, and compare version numbers.
 */
public class Version extends PerlModuleBase {

    /**
     * Constructs a new {@code Version} instance and initializes the module with the name "version".
     */
    public Version() {
        super("version", false);
    }

    /**
     * Initializes the Version module by registering methods.
     */
    public static void initialize() {
        Version version = new Version();
        try {
            version.registerMethod("declare", "$");
            version.registerMethod("qv", "$");
            version.registerMethod("_VERSION", "VERSION", "$$");
            version.registerMethod("vcmp", "VCMP", "$$");
            version.registerMethod("numify", "$");
            version.registerMethod("normal", "$");
            version.registerMethod("to_decimal", "$");
            version.registerMethod("to_dotted_decimal", "$");
            version.registerMethod("tuple", "$");
            version.registerMethod("from_tuple", "@");
            version.registerMethod("stringify", "$");
            version.registerMethod("parse", "$");
            version.registerMethod("new", "declare", "$");
            registerOverload("((", "stringify");
            registerOverload("(\"\"", "stringify");
            registerOverload("(<=>", "vcmp");
            registerOverload("(cmp", "vcmp");
            NameNormalizer.invalidateBlessIdCache();
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing Version method: " + e.getMessage());
        }
    }

    private static void registerOverload(String overloadName, String methodName) {
        RuntimeScalar method = getGlobalCodeRef("version::" + methodName);
        getGlobalCodeRef("version::" + overloadName).set(method);
    }

    /**
     * Parses a version string into a version object.
     */
    public static RuntimeList parse(RuntimeArray args, int ctx) {
        return parseInternal(args, ctx, false);
    }

    /**
     * Materialize the value installed in {@code $PACKAGE::VERSION} by a
     * package declaration.  Perl stores a version object there, including for
     * a bare v-string: its overloaded string value compares equal to the
     * corresponding v-string while retaining the public {@code version} type.
     */
    public static RuntimeScalar packageDeclarationVersion(String source) {
        return packageDeclarationVersion(new RuntimeScalar(source));
    }

    /** Create the built-in {@code $^V} object from Perl's encoded version scalar. */
    public static RuntimeScalar packageDeclarationVersion(RuntimeScalar source) {
        RuntimeArray args = new RuntimeArray();
        args.push(new RuntimeScalar("version"));
        args.push(new RuntimeScalar(source));
        return parse(args, RuntimeContextType.SCALAR).scalar();
    }
    
    /**
     * Internal parse method with option to force qv mode.
     * @param args The arguments array
     * @param ctx The runtime context
     * @param forceQv If true, always set qv=true (used by qv() function)
     */
    private static RuntimeList parseInternal(RuntimeArray args, int ctx, boolean forceQv) {
        if (args.size() < 2) {
            throw new IllegalStateException("version->parse() requires an argument");
        }

        RuntimeScalar versionStr = args.get(1);
        String version;
        
        // Preserve the original version string before any modifications
        RuntimeScalar originalVersionStr;
        
        // Track whether the original input was a v-string
        boolean isVString = false;
        
        // Handle undef - treat as version 0 (Perl behavior)
        if (versionStr.type == UNDEF) {
            version = "0";
            originalVersionStr = new RuntimeScalar("0");
        }
        // Handle VSTRING type (bare v-strings like v1.2.3)
        else if (versionStr.type == VSTRING) {
            isVString = true;
            // Convert VSTRING to dotted format
            String vstringValue = versionStr.value.toString();
            StringBuilder dotted = new StringBuilder("v");
            for (int i = 0; i < vstringValue.length(); i++) {
                if (i > 0) dotted.append(".");
                dotted.append((int) vstringValue.charAt(i));
            }
            version = dotted.toString();
            originalVersionStr = new RuntimeScalar(version);
        } else {
            version = versionStr.toString().trim();
            
            // Handle literal string "undef" - treat as version 0 (Perl behavior)
            if (version.equals("undef")) {
                version = "0";
                originalVersionStr = new RuntimeScalar("0");
            } else {
                if (version.isEmpty()) {
                    throw new PerlCompilerException("Invalid version format (version required)");
                }

                validateVersionSyntax(version);
            
                // Check if original starts with 'v'
                isVString = version.startsWith("v");
            
                // Validate version format - check for multiple underscores
                int underscoreCount = 0;
                for (char c : version.toCharArray()) {
                    if (c == '_') underscoreCount++;
                }
                if (underscoreCount > 1) {
                    throw new PerlCompilerException("Invalid version format (multiple underscores)");
                }

                // version->new accepts a few lax decimal spellings that are
                // intentionally forbidden in package declarations.  A
                // non-numeric fractional part, however, has Perl's specific
                // "fractional part required" diagnostic.
                if (version.matches("\\d+\\.[^\\d].*")) {
                    throw new PerlCompilerException("Invalid version format (fractional part required)");
                }
            
                // Validate version format - must contain at least one digit
                // and be a valid version pattern (digits, dots, underscores, optional v prefix)
                String checkVersion = isVString ? version.substring(1) : version;
                checkVersion = checkVersion.replace("_", "");
            
                // Version must start with a digit and only contain digits and dots
                // (after removing v prefix and underscores)
                boolean laxDecimal = version.matches("\\.\\d+(?:\\.\\d+)*")
                        || version.matches("\\d+\\.");
                if (!laxDecimal && !checkVersion.matches("\\d+(\\.\\d+)*")) {
                    throw new PerlCompilerException("Invalid version format (non-numeric data)");
                }
            
                if (versionStr.type == DOUBLE) {
                    // Format with enough precision but strip trailing zeros
                    version = String.format("%.6f", versionStr.getDouble());
                    // Remove trailing zeros after decimal point
                    if (version.contains(".")) {
                        version = version.replaceAll("0+$", "");
                        // Remove trailing dot if all decimals were zeros (e.g., "1." -> "1")
                        if (version.endsWith(".")) {
                            version = version.substring(0, version.length() - 1);
                        }
                    }
                    originalVersionStr = new RuntimeScalar(version);
                } else {
                    originalVersionStr = versionStr;
                }
            }
        }
        
        // For qv(), the internal version is dotted decimal while stringification
        // retains the caller's spelling, as in the core version module.
        if (forceQv) {
            isVString = true;
            if (!version.startsWith("v")) {
                version = "v" + version;
            }
        } else if (!version.startsWith("v")) {
            // A lax leading-dot multi-part value is a dotted decimal with an
            // implicit zero major component.  Keep it out of the decimal
            // normalizer, which cannot represent an empty first component.
            if (version.matches("\\.\\d+(?:\\.\\d+)+")) {
                isVString = true;
                version = "v0" + version;
            } else {
                // Count the number of dots
                long dotCount = version.chars().filter(ch -> ch == '.').count();

                if (dotCount >= 2) {
                    // Two or more dots means dotted-decimal format (e.g., "0.1.2", "1.2.3")
                    // Perl 5 treats these as v-strings with is_qv=true
                    isVString = true;
                    version = "v" + version;
                }
            }
        }

        // Create a blessed version object
        RuntimeHash versionObj = new RuntimeHash();

        // Parse the version string
        if (version.startsWith("v")) {
            // v-string format (either originally or for internal processing)
            versionObj.put("alpha", scalarFalse);
            versionObj.put("qv", getScalarBoolean(isVString));

            // Parse components
            String normalized = normalizeDottedVersion(version);
            versionObj.put("version", new RuntimeScalar(normalized));
            if (normalized.contains("Inf")) {
                originalVersionStr = new RuntimeScalar("v.Inf");
            }
        } else {
            // Decimal format
            boolean isAlpha = version.contains("_");
            String cleanVersion = version.replace("_", "");

            versionObj.put("alpha", getScalarBoolean(isAlpha));
            versionObj.put("qv", scalarFalse);

            // Normalize the version
            if (cleanVersion.startsWith(".")) {
                cleanVersion = "0" + cleanVersion;
            }
            String normalized = VersionHelper.normalizeVersion(new RuntimeScalar(cleanVersion));
            versionObj.put("version", new RuntimeScalar(normalized));
        }

        versionObj.put("original", originalVersionStr);

        // Bless the object
        RuntimeScalar blessed = versionObj.createReference();
        ReferenceOperators.bless(blessed, new RuntimeScalar("version"));

        return blessed.getList();
    }

    /** Validate diagnostics that Perl exposes for malformed version strings. */
    private static void validateVersionSyntax(String version) {
        if (version.startsWith("v")) {
            // version->new accepts abbreviated v-strings (v1 and v1.2),
            // unlike a package declaration.  A bare v or a missing initial
            // component is not a v-string at all.
            if (version.equals("v") || version.startsWith("v.")) {
                throw new PerlCompilerException("Invalid version format (dotted-decimal versions require at least three parts)");
            }
            return;
        }
        if (version.matches("\\d+\\.[^\\d].*")) {
            throw new PerlCompilerException("Invalid version format (fractional part required)");
        }
        if (version.matches("\\d.*") && (version.endsWith("_") || version.contains("_."))) {
            throw new PerlCompilerException("Invalid version format (underscore)");
        }
    }

    private static String normalizeDottedVersion(String version) {
        String normalized = version.startsWith("v") ? version.substring(1) : version;
        normalized = normalized.replace("_", "");
        String[] parts = normalized.split("\\.");
        StringBuilder dotted = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) dotted.append(".");
            BigInteger component = new BigInteger(parts[i]);
            if (component.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
                WarnDie.warn(new RuntimeScalar("Integer overflow in version"),
                        RuntimeScalarCache.scalarEmptyString);
                return "Inf";
            } else {
                dotted.append(component.intValue());
            }
        }
        return dotted.toString();
    }

    /**
     * Creates a dotted-decimal version object.
     * This is a method that expects to be called as version->declare()
     */
    public static RuntimeList declare(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            throw new IllegalStateException("version->declare() requires an argument");
        }

        // Create version object via parse
        RuntimeArray parseArgs = new RuntimeArray();
        parseArgs.push(args.get(0));  // class name
        parseArgs.push(RuntimeArray.pop(args));
        return parse(parseArgs, ctx);
    }

    /**
     * qv() - creates a dotted-decimal version object.
     * Always receives class name as first argument due to how it's exported.
     * qv() always sets is_qv to true, ensuring the version is treated as a v-string.
     */
    public static RuntimeList qv(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            throw new IllegalStateException("qv() requires an argument");
        }

        // Create version object via parseInternal with forceQv=true
        RuntimeArray parseArgs = new RuntimeArray();
        parseArgs.push(new RuntimeScalar("version"));  // class name
        parseArgs.push(RuntimeArray.pop(args));
        return parseInternal(parseArgs, ctx, true);  // forceQv=true
    }

    /**
     * Returns the numified representation of the version.
     * Each sub-version is zero-padded to 3 digits to preserve precision.
     * For example: version->new("5.42.0")->numify returns "5.042000"
     */
    public static RuntimeList numify(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            throw new IllegalStateException("numify requires an argument");
        }

        RuntimeScalar self = args.get(0);
        RuntimeHash versionObj = self.hashDeref();

        String version = versionObj.get("version").toString();
        if (!versionObj.get("qv").getBoolean()) {
            String original = versionObj.get("original").toString().replace("_", "");
            return new RuntimeScalar(numifyDecimalVersion(original)).getList();
        }

        String[] parts = version.split("\\.");

        if (parts.length == 0) {
            return new RuntimeScalar(0.0).getList();
        }

        // Build numified string with 3-digit zero-padded groups
        // e.g., "5.42.0" -> "5.042000", "1.2.3" -> "1.002003"
        StringBuilder numified = new StringBuilder();
        numified.append(parts[0]);
        numified.append(".");

        // Ensure at least 2 sub-version groups (minor, patch) for proper padding
        int numGroups = Math.max(parts.length - 1, 2);
        for (int i = 0; i < numGroups; i++) {
            int val = (i + 1 < parts.length) ? Integer.parseInt(parts[i + 1]) : 0;
            numified.append(String.format("%03d", val));
        }

        return new RuntimeScalar(numified.toString()).getList();
    }

    private static String numifyDecimalVersion(String version) {
        String clean = version.trim();
        if (clean.startsWith("v")) {
            clean = clean.substring(1);
        }
        int dot = clean.indexOf('.');
        if (dot < 0) {
            return clean + ".000";
        }

        String major = clean.substring(0, dot);
        String decimal = clean.substring(dot + 1);
        if (major.isEmpty()) {
            major = "0";
        }
        BigInteger majorValue = new BigInteger(major);
        if (majorValue.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
            major = Integer.toString(Integer.MAX_VALUE);
        }
        if (decimal.isEmpty()) {
            decimal = "0";
        }
        int width = ((decimal.length() + 2) / 3) * 3;
        StringBuilder padded = new StringBuilder(decimal);
        while (padded.length() < width) {
            padded.append("0");
        }
        return major + "." + padded;
    }

    /**
     * Returns the normalized dotted-decimal form with leading v.
     */
    public static RuntimeList normal(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            throw new IllegalStateException("normal requires an argument");
        }

        RuntimeScalar self = args.get(0);
        RuntimeHash versionObj = self.hashDeref();

        String version = versionObj.get("version").toString();
        String[] parts = version.split("\\.");

        // Ensure at least 3 components
        StringBuilder normal = new StringBuilder("v");
        for (int i = 0; i < 3; i++) {
            if (i > 0) normal.append(".");
            if (i < parts.length) {
                normal.append(parts[i]);
            } else {
                normal.append("0");
            }
        }

        return new RuntimeScalar(normal.toString()).getList();
    }

    /**
     * Converts to decimal version object.
     */
    public static RuntimeList to_decimal(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            throw new IllegalStateException("to_decimal requires an argument");
        }

        // Get numified version
        RuntimeList numified = numify(args, ctx);

        // Parse it as a new version object
        RuntimeArray parseArgs = new RuntimeArray();
        parseArgs.push(new RuntimeScalar("version"));
        parseArgs.push(numified.elements.getFirst());

        return parse(parseArgs, ctx);
    }

    /**
     * Converts to dotted decimal version object.
     */
    public static RuntimeList to_dotted_decimal(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            throw new IllegalStateException("to_dotted_decimal requires an argument");
        }

        // Get normalized version
        RuntimeList normalized = normal(args, ctx);

        // Parse it as a new version object
        RuntimeArray parseArgs = new RuntimeArray();
        parseArgs.push(new RuntimeScalar("version"));
        parseArgs.push(normalized.elements.getFirst());

        return parse(parseArgs, ctx);
    }

    /**
     * Returns version components as a list.
     */
    public static RuntimeList tuple(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            throw new IllegalStateException("tuple requires an argument");
        }

        RuntimeScalar self = args.get(0);
        RuntimeHash versionObj = self.hashDeref();

        String version = versionObj.get("version").toString();
        String[] parts = version.split("\\.");

        RuntimeArray result = new RuntimeArray();
        for (String part : parts) {
            result.push(new RuntimeScalar(Integer.parseInt(part)));
        }

        return result.getList();
    }

    /**
     * Creates a version object from a list of components.
     */
    public static RuntimeList from_tuple(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            throw new IllegalStateException("from_tuple requires at least one component");
        }

        StringBuilder version = new StringBuilder("v");
        for (int i = 1; i < args.size(); i++) {
            if (i > 1) version.append(".");
            version.append(args.get(i).toString());
        }

        RuntimeArray parseArgs = new RuntimeArray();
        parseArgs.push(args.get(0)); // class name
        parseArgs.push(new RuntimeScalar(version.toString()));

        return parse(parseArgs, ctx);
    }

    /**
     * Returns string representation of the version.
     */
    public static RuntimeList stringify(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            throw new IllegalStateException("stringify requires an argument");
        }

        RuntimeScalar self = args.get(0);
        RuntimeHash versionObj = self.hashDeref();

        // Return the original representation
        return versionObj.get("original").getList();
    }

    /**
     * Compares two version objects.
     */
    public static RuntimeList VCMP(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            throw new IllegalStateException("vcmp requires two arguments");
        }

        RuntimeScalar v1 = args.get(0);
        RuntimeScalar v2 = args.get(1);

        // Check if arguments were swapped (third argument from overload)
        boolean swapped = args.size() > 2 && args.get(2).getBoolean();

        // Perl's version XS normalizes any overflowing dotted component to
        // v.Inf. Overload dispatch may pass the peer either as the original
        // version object or as its stringified "v.Inf" value, so handle the
        // sentinel before attempting ordinary numeric version parsing.
        boolean v1Infinite = isInfiniteVersion(v1);
        boolean v2Infinite = isInfiniteVersion(v2);
        if (v1Infinite || v2Infinite) {
            int cmp = v1Infinite == v2Infinite ? 0 : (v1Infinite ? 1 : -1);
            return new RuntimeScalar(swapped ? -cmp : cmp).getList();
        }

        // Handle non-version objects - treat undef/empty as version 0.
        // Do not stringify a bare v-string first: its Perl string value is
        // the component-byte sequence, while parse() needs its VSTRING type
        // to reconstruct v1.2.3. This is reached through the (cmp overload
        // used to autogenerate eq/ne for package declaration version objects.
        if (!v1.isBlessed() || !NameNormalizer.getBlessStr(v1.blessId).equals("version")) {
            v1 = coerceComparisonVersion(v1);
        }

        if (!v2.isBlessed() || !NameNormalizer.getBlessStr(v2.blessId).equals("version")) {
            v2 = coerceComparisonVersion(v2);
        }

        // Get normalized versions
        RuntimeHash obj1 = v1.hashDeref();
        RuntimeHash obj2 = v2.hashDeref();

        String ver1 = obj1.get("version").toString();
        String ver2 = obj2.get("version").toString();

        // Compare versions
        String[] v1Parts = ver1.split("\\.");
        String[] v2Parts = ver2.split("\\.");
        int length = Math.max(v1Parts.length, v2Parts.length);
        int cmp = 0;
        for (int i = 0; i < length; i++) {
            int v1Part = i < v1Parts.length ? Integer.parseInt(v1Parts[i]) : 0;
            int v2Part = i < v2Parts.length ? Integer.parseInt(v2Parts[i]) : 0;
            if (v1Part != v2Part) {
                cmp = v1Part - v2Part;
                break;
            }
        }

        // If arguments were swapped, negate the result
        if (swapped) {
            cmp = -cmp;
        }

        return new RuntimeScalar(cmp).getList();
    }

    private static RuntimeScalar coerceComparisonVersion(RuntimeScalar value) {
        RuntimeScalar source = value;
        if (source.type != VSTRING) {
            String text = source.toString().trim();
            source = new RuntimeScalar(text.isEmpty() ? "0" : text);
        }
        RuntimeArray parseArgs = new RuntimeArray();
        parseArgs.push(new RuntimeScalar("version"));
        parseArgs.push(source);
        return parse(parseArgs, RuntimeContextType.SCALAR).scalar();
    }

    private static boolean isInfiniteVersion(RuntimeScalar value) {
        if (value.isBlessed() && "version".equals(NameNormalizer.getBlessStr(value.blessId))) {
            return "Inf".equals(value.hashDeref().get("version").toString());
        }
        String stringValue = value.toString().trim();
        return "v.Inf".equals(stringValue) || "Inf".equals(stringValue);
    }

    /**
     * Implementation of UNIVERSAL::VERSION.
     */
    public static RuntimeList VERSION(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            throw new IllegalStateException("VERSION requires at least one argument");
        }

        RuntimeScalar pkg = args.get(0);
        String packageName;

        // Handle blessed references: extract class name like ref($pkg) || $pkg
        switch (pkg.type) {
            case REFERENCE:
            case ARRAYREFERENCE:
            case HASHREFERENCE:
                int blessId = ((RuntimeBase) pkg.value).blessId;
                if (blessId != 0) {
                    packageName = NameNormalizer.getBlessStr(blessId);
                } else {
                    packageName = pkg.toString();
                }
                break;
            default:
                packageName = pkg.toString();
        }

        // Get the package's $VERSION
        RuntimeScalar hasVersion = getGlobalVariable(packageName + "::VERSION");

        if (args.size() == 1) {
            // Just return the version
            return hasVersion.getList();
        }

        // Check version requirement
        RuntimeScalar wantVersion = args.get(1);
        RuntimeScalar result = VersionHelper.compareVersion(hasVersion, wantVersion, packageName);
        return result.getList();
    }
}
