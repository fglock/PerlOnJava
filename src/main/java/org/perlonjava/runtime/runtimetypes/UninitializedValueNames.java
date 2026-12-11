package org.perlonjava.runtime.runtimetypes;

/**
 * Resolves the Perl spelling of a value named in an "uninitialized value"
 * warning, such as {@code $x}, {@code $a[0]} or {@code $h{"k"}}.
 *
 * <p>Perl derives the name from the op tree when the warning fires. Here the
 * operand object itself carries enough identity: lexical and package scalars
 * are found by cell identity, and element reads arrive as proxies (missing
 * elements) or as scalars that record their owning array. All lookups run on
 * the warning path only.</p>
 */
public final class UninitializedValueNames {
    /** Perl limits the quoted key in a diagnostic to 32 output characters. */
    private static final int MAX_KEY_DISPLAY = 32;

    private UninitializedValueNames() {
    }

    /** Return the Perl variable spelling for {@code value}, or {@code null} if unnamed. */
    public static String describe(RuntimeScalar value) {
        if (value == null) return null;
        String name = RuntimeCode.findActiveLexicalName(value);
        if (name != null) return name;
        name = GlobalVariable.findGlobalScalarName(value);
        if (name != null) return name;
        if (value instanceof RuntimeArrayProxyEntry arrayEntry) {
            return arrayElementName(arrayEntry.getParent(), arrayEntry.getDiagnosticKey());
        }
        if (value instanceof RuntimeHashProxyEntry hashEntry) {
            return hashElementName(hashEntry.getParent(), hashEntry.getKey());
        }
        RuntimeArray owner = value.localArrayOwner;
        if (owner != null) {
            int index = value.localArrayIndex;
            if (owner.elements != null && index >= 0 && index < owner.elements.size()
                    && owner.elements.get(index) == value) {
                return arrayElementName(owner, index);
            }
        }
        return null;
    }

    private static String aggregateBaseName(RuntimeBase aggregate) {
        if (aggregate == null) return null;
        String name = RuntimeCode.findActiveLexicalName(aggregate);
        if (name == null) name = GlobalVariable.findGlobalAggregateName(aggregate);
        if (name == null || name.length() < 2) return null;
        return "$" + name.substring(1);
    }

    private static String arrayElementName(RuntimeArray array, int index) {
        String base = aggregateBaseName(array);
        return base == null ? null : base + "[" + index + "]";
    }

    private static String hashElementName(RuntimeHash hash, String key) {
        if (key == null) return null;
        String base = aggregateBaseName(hash);
        return base == null ? null : base + "{" + quoteKey(key) + "}";
    }

    /**
     * Quote a key the way Perl's pv_pretty does for diagnostics: escape
     * {@code "} and {@code \}, use C escapes for common controls, octal for
     * other non-printable characters below 256, {@code \x{...}} above 255,
     * and truncate with {@code ...} after 32 output characters.
     */
    static String quoteKey(String key) {
        StringBuilder out = new StringBuilder(Math.min(key.length(), MAX_KEY_DISPLAY) + 8);
        out.append('"');
        int written = 0;
        boolean truncated = false;
        for (int i = 0; i < key.length(); ) {
            int c = key.codePointAt(i);
            i += Character.charCount(c);
            String piece;
            if (c > 255) {
                piece = "\\x{" + Integer.toHexString(c) + "}";
            } else if (c == '"' || c == '\\') {
                piece = "\\" + (char) c;
            } else if (c >= 0x20 && c < 0x7f) {
                piece = String.valueOf((char) c);
            } else {
                piece = switch (c) {
                    case '\t' -> "\\t";
                    case '\n' -> "\\n";
                    case '\r' -> "\\r";
                    case '\f' -> "\\f";
                    case 0x0b -> "\\v";
                    default -> {
                        boolean digitFollows = i < key.length()
                                && key.charAt(i) >= '0' && key.charAt(i) <= '9';
                        yield digitFollows
                                ? String.format("\\%03o", c)
                                : "\\" + Integer.toOctalString(c);
                    }
                };
            }
            if (written + piece.length() > MAX_KEY_DISPLAY) {
                truncated = true;
                break;
            }
            out.append(piece);
            written += piece.length();
        }
        out.append('"');
        if (truncated) out.append("...");
        return out.toString();
    }
}
