# XS Module Compatibility

This document tracks XS modules and their compatibility with PerlOnJava.

## How XS Modules Work in PerlOnJava

When a module calls `XSLoader::load()`:

1. **Java XS available**: PerlOnJava loads its Java implementation (fast path)
2. **No Java XS**: XSLoader returns an error matching `/loadable object/`
3. **Module has PP fallback**: Module catches error and loads pure Perl version
4. **No fallback**: Module fails to load

## Modules with Java XS Implementations

These modules have optimized Java implementations built into PerlOnJava:

| Module | Java Class | XS_VERSION | Notes |
|--------|------------|------------|-------|
| JSON | _(Perl)_ | 4.11 | Delegates to the bundled pure-Perl `JSON::PP` |
| DateTime | DateTime.java | 1.65 | Uses java.time APIs, JulianFields.RATA_DIE |
| Digest::MD5 | DigestMD5.java | - | Uses Java MessageDigest |
| Digest::SHA | DigestSHA.java | - | Uses Java MessageDigest |
| CryptX | CryptX.java | 0.091 | Functional binary/base64url helpers, selected digests, and HMAC; OO and other XS APIs remain incomplete |
| Time::HiRes | TimeHiRes.java | - | Uses System.nanoTime() |
| DBI | Dbi.java | - | JDBC backend |
| Exporter::Lexical | ExporterLexical.java | 0.02 | Installs lexical subs into the enclosing compile-time scope |
| HTML::Content::Extractor | HTMLContentExtractor.java | 0.17 | Uses jsoup's HTML5 parser with a small legacy tree-compatibility layer |
| XML::LibXML | XMLLibXML.java | 2.0210 | JDK-backed DOM implementation; `XML::LibXML::Devel` supports opaque node tokens, not native libxml2 pointers |
| Crypt::Twofish2 | CryptTwofish2.java | 1.03 | Uses BouncyCastle Twofish; ECB, stateful zero-IV CBC, and CFB1 |
| Math::Cephes | MathCephes.java | 0.5308 | Implements the normal and chi-square distribution functions used by CPAN statistics modules |
| Text::QRCode | TextQRCode.java | 0.05 | Uses ZXing in forced byte mode with libqrencode-compatible mask selection |
| Text::Levenshtein::XS | TextLevenshteinXS.java | 0.503 | Unicode code-point edit distance with optional maximum-distance threshold |

## Modules with PP Fallbacks or Shims

These modules either fall back to pure Perl when XS is unavailable, or are
replaced by a bundled PerlOnJava shim:

| Module | Fallback Module | Detection Pattern | Notes |
|--------|-----------------|-------------------|-------|
| DateTime | DateTime::PP | `/loadable object/` | Bundled PP implementation |
| JSON::XS | JSON::PP | `/loadable object/` | Separate CPAN module |
| Cpanel::JSON::XS | JSON::PP | `/loadable object/` | Bundled shim inherits `JSON::PP` (same stack as `JSON`) |
| List::Util | List::Util::PP | varies | Some functions only |
| Params::Util | Params::Util::PP | varies | Separate distribution |
| Class::XSAccessor | bundled Perl shim | n/a | Pure-Perl hash/array accessors; XS entersub optimizer disabled |
| B::Flags | bundled Perl shim | n/a | Reads PerlOnJava's portable `B` objects instead of Perl C structs |

## Modules Requiring Java XS Implementation

These modules have no PP fallback and need Java implementations to work:

| Module | Status | Priority | Notes |
|--------|--------|----------|-------|
| Mouse | Not implemented | Medium | Use Moo instead |
| Moose (XS parts) | Partial | Medium | Core works, some optimizations missing |

## Adding Java XS Implementations

To add a Java XS implementation for a module:

1. Create `src/main/java/org/perlonjava/runtime/perlmodule/ModuleName.java`
2. Extend `PerlModuleBase`
3. Add `public static final String XS_VERSION = "x.y"` for version checking
4. Implement the XS functions as static methods
5. Register methods in `initialize()`

Example structure:
```java
public class ModuleName extends PerlModuleBase {
    public static final String XS_VERSION = "1.00";
    
    public ModuleName() {
        super("Module::Name", false);
    }
    
    public static void initialize() {
        ModuleName module = new ModuleName();
        try {
            module.registerMethod("xs_function", null);
        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing method: " + e.getMessage());
        }
    }
    
    public static RuntimeList xs_function(RuntimeArray args, int ctx) {
        // Implementation
        return new RuntimeScalar(result).getList();
    }
}
```

## Testing XS Compatibility

```bash
# Check if module loads
./jperl -e 'use Module::Name; print "OK\n"'

# Check if using XS or PP
./jperl -e 'use Module::Name; print Module::Name->can("is_xs") ? "XS" : "PP"'

# Test with version
./jperl -e 'use XSLoader; XSLoader::load("Module::Name", "1.00")'
```

## See Also

- [Using CPAN Modules](../guides/using-cpan-modules.md) - Installing and using CPAN modules
- [Module Porting Guide](../guides/module-porting.md) - How to port Perl modules to PerlOnJava
- [Feature Matrix](feature-matrix.md) - Complete Perl feature compatibility
- [Architecture](architecture.md) - How PerlOnJava works internally
