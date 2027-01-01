package org.perlonjava.runtime.operators;

import org.perlonjava.backend.bytecode.InterpreterState;
import org.perlonjava.runtime.nativ.NativeUtils;
import org.perlonjava.runtime.nativ.ffm.FFMPosix;
import org.perlonjava.runtime.regex.RegexMatcher;
import org.perlonjava.runtime.regex.RuntimeRegex;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.frontend.parser.SpecialBlockParser;
import org.perlonjava.runtime.runtimetypes.*;
import org.perlonjava.runtime.io.ClosedIOHandle;
import org.perlonjava.runtime.WarningBitsRegistry;

import java.math.BigInteger;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeArray.*;
import static org.perlonjava.runtime.runtimetypes.RuntimeContextType.SCALAR;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.*;

public class Operator {

    public static RuntimeScalar xor(RuntimeScalar left, RuntimeScalar right) {
        return getScalarBoolean(left.getBoolean() ^ right.getBoolean());
    }

    /**
     * Changes file permissions.
     *
     * @param runtimeList The list containing mode and filenames
     * @return A RuntimeScalar with the number of files successfully changed
     */
    public static RuntimeScalar chmod(RuntimeList runtimeList) {
        // chmod MODE, LIST

        if (runtimeList.size() < 2) {
            // Not enough arguments - return 0 (compatible with Perl behavior)
            return new RuntimeScalar(0);
        }

        // Flatten remaining args into a list of scalars. Without this, an
        // unflattened RuntimeArray (e.g., `chmod $mode, @paths`) would end up
        // as a single element whose toString() looks like "ARRAY(0x...)".
        // UnlinkOperator/UtimeOperator do the same.
        int mode = RuntimeScalar.fetchTiedOnce(runtimeList.elements.getFirst().scalar()).getInt();
        RuntimeList fileList = new RuntimeList();
        for (int i = 1; i < runtimeList.elements.size(); i++) {
            runtimeList.elements.get(i).addToList(fileList);
        }
        int successCount = 0;

        // Detect platform
        boolean isWindows = NativeUtils.IS_WINDOWS;

        // Process each file in the flattened list
        for (RuntimeScalar fileScalar : fileList) {
            fileScalar = RuntimeScalar.dereferenceAndFetchOnce(fileScalar);
            RuntimeScalar.checkTaint(fileScalar, "chmod");
            RuntimeIO fileHandle = fileScalar.getRuntimeIO();
            if (fileHandle != null && fileHandle.ioHandle instanceof ClosedIOHandle) {
                GlobalVariable.getGlobalVariable("main::!").set("Bad file descriptor");
                continue;
            }
            Path resolved = fileHandle != null ? fileHandle.openedPath
                    : RuntimeIO.resolvePath(fileScalar.toString(), "chmod");
            if (resolved == null) {
                if (fileHandle != null) {
                    GlobalVariable.getGlobalVariable("main::!").set(9);
                }
                continue;
            }
            String path = resolved.toString();

            int result = FFMPosix.get().chmod(path, mode);
            boolean success = result == 0;
            if (success && isWindows) {
                Stat.rememberWindowsMode(resolved, mode);
            } else if (!success) {
                // Keep Perl's $! in sync with the failed chmod operation.
                // Callers rely on errno for why the path could not be changed.
                getGlobalVariable("main::!").set(FFMPosix.get().errno());
            }

            if (success) {
                successCount++;
            }
        }

        return new RuntimeScalar(successCount);
    }

    /**
     * Splits a string based on a regex pattern or a literal string, similar to Perl's split function.
     *
     * @param quotedRegex The regex pattern object, created by getQuotedRegex(), or a literal string.
     * @param args        Argument list.
     * @return A RuntimeList containing the split parts of the string.
     */
    public static RuntimeList split(RuntimeScalar quotedRegex, RuntimeList args, int ctx) {
        return split(quotedRegex, args, ctx, false, false);
    }

    public static RuntimeList split(RuntimeScalar quotedRegex, RuntimeList args, int ctx, boolean unicodeStrings) {
        return split(quotedRegex, args, ctx, unicodeStrings, false);
    }

    public static RuntimeList split(RuntimeScalar quotedRegex, RuntimeList args, int ctx,
                                    boolean unicodeStrings, boolean bytesMode) {
        Iterator<RuntimeScalar> iterator = args.iterator();
        RuntimeScalar string = iterator.hasNext() ? iterator.next() : getGlobalVariable("main::_");
        RuntimeScalar limitArg = iterator.hasNext() ? iterator.next() : new RuntimeScalar(0);

        if (bytesMode) {
            string = StringOperators.toBytesString(string);
        }

        int limit = limitArg.getInt();
        String inputStr = string.toString();
        RuntimeList result = new RuntimeList();
        List<RuntimeBase> splitElements = result.elements;

        // Special case: splitting an empty string always returns an empty list
        if (inputStr.isEmpty()) {
            if (ctx == SCALAR) {
                return getScalarInt(0).getList();
            }
            return result;
        }

        if (quotedRegex.type != RuntimeScalarType.REGEX) {
            String patternStr = quotedRegex.toString();
            if (patternStr.equals(" ")) {
                quotedRegex = RuntimeRegex.getQuotedRegex(new RuntimeScalar("\\s+"), new RuntimeScalar(unicodeStrings ? "u" : ""));
                RuntimeRegex whitespaceRegex = (RuntimeRegex) quotedRegex.value;
                if (RuntimeRegex.activeDebugMode() != 0
                        || (SpecialBlockParser.getCurrentScope() != null
                        && SpecialBlockParser.getCurrentScope().isStrictOptionEnabled(Strict.HINT_RE_DEBUG))) {
                    whitespaceRegex.markSplitWhitespaceDebug();
                    whitespaceRegex.emitCompileDebugTraceForSplit();
                }
                RegexMatcher leadingMatcher = whitespaceRegex.matcher(string, inputStr);
                if (leadingMatcher.find() && leadingMatcher.start() == 0) {
                    inputStr = inputStr.substring(leadingMatcher.end());
                }
            } else {
                quotedRegex = RuntimeRegex.getQuotedRegex(quotedRegex, new RuntimeScalar(""));
            }
        }

        if (quotedRegex.type == RuntimeScalarType.REGEX) {
            RuntimeRegex regex = (RuntimeRegex) quotedRegex.value;
            regex.emitExecutionDebugTrace(inputStr);

            // Special case: if the pattern is "/^/", treat it as if it used the multiline modifier
            if (regex.sourcePattern().equals("^")) {
                quotedRegex = RuntimeRegex.getQuotedRegex(
                        new RuntimeScalar("^"), new RuntimeScalar("m"));
                regex = (RuntimeRegex) quotedRegex.value;
            }

            if (regex.sourcePattern().isEmpty()) {
                // Special case: if the pattern matches the empty string, split between characters
                splitIntoCharacters(inputStr, limit, splitElements, true);
            } else {
                RegexMatcher matcher = regex.matcher(string, inputStr);
                int lastEnd = 0;
                int splitCount = 0;

                while (matcher.find() && (limit <= 0 || splitCount < limit - 1)) {
                    int matchStart = matcher.start();
                    int matchEnd = matcher.end();

                    // Add the part before the match

                    // System.out.println("matcher lastend " + lastEnd + " start " + matchStart + " end " + matchEnd + " length " + inputStr.length());
                    if (lastEnd == 0 && matchEnd == 0) {
                        // A zero-width match at the beginning of EXPR never produces an empty field
                        // and does not consume one of split's LIMIT slots.
                        continue;
                    } else if (matchStart == matchEnd && matchStart == lastEnd) {
                        // Skip consecutive zero-width matches at the same position
                        // This handles patterns like / */ that can match zero spaces
                        continue;
                    } else {
                        splitElements.add(new RuntimeScalar(inputStr.substring(lastEnd, matchStart)));
                    }

                    // Add captured groups if any (but skip code block captures)
                    Map<String, Integer> namedGroups = matcher.namedGroups();
                    for (int i = 1; i <= matcher.groupCount(); i++) {
                        // Check if this is a code block capture (starts with "cb")
                        boolean isCodeBlockCapture = false;
                        if (namedGroups != null) {
                            for (Map.Entry<String, Integer> entry : namedGroups.entrySet()) {
                                if (entry.getValue() == i && entry.getKey().startsWith("cb")) {
                                    isCodeBlockCapture = true;
                                    break;
                                }
                            }
                        }

                        // Only add non-code-block captures to split results
                        if (!isCodeBlockCapture) {
                            String group = matcher.group(i);
                            splitElements.add(group != null ? new RuntimeScalar(group) : scalarUndef);
                        }
                    }

                    lastEnd = matchEnd;
                    splitCount++;

                    // Perl's split re-runs the regex at matchEnd with
                    // REG_NOTEMPTY_ATSTART after a zero-width match, so a
                    // consuming alternative at the same position counts as an
                    // additional separator (producing an empty field between
                    // the two separators). Without this, e.g.
                    // `split /(?:\b|\s)/, "Lorem ipsum"` loses the empty field
                    // that should appear between the `\b` and `\s` matches at
                    // offset 5, and the space leaks into the next field when
                    // Java's matcher auto-advances.
                    //
                    // The native matcher tries alternation left-to-right, so a
                    // pattern like `(?:\b|\s)` returns the zero-width `\b`
                    // match even when `\s` could have consumed a character.
                    // To find a consuming alternative we use `matches()` on
                    // progressively larger regions starting at matchEnd: the
                    // shortest region the whole pattern consumes is the
                    // length of the consuming alternative.
                    if (matchStart == matchEnd
                            && matchEnd < inputStr.length()
                            && (limit <= 0 || splitCount < limit - 1)) {
                        int consumedEnd = findConsumingMatch(regex, string, inputStr, matchEnd);
                        if (consumedEnd > matchEnd) {
                            // Emit the (empty) field between the two separators
                            splitElements.add(new RuntimeScalar(""));
                            lastEnd = consumedEnd;
                            splitCount++;
                            // Advance the primary matcher past the consumed
                            // region so its next find() doesn't re-match inside.
                            matcher.region(lastEnd, inputStr.length());
                        }
                    }
                }

                // Add the remaining part of the string
                if (lastEnd <= inputStr.length()) {
                    splitElements.add(new RuntimeScalar(inputStr.substring(lastEnd)));
                }

                // Handle trailing empty strings based on limit:
                // - limit > 0: keep all fields (including trailing empty ones)
                // - limit == 0: remove trailing empty fields
                // - limit < 0: keep all fields (including trailing empty ones)
                if (limit == 0) {
                    while (!splitElements.isEmpty() && splitElements.getLast().toString().isEmpty()) {
                        splitElements.removeLast();
                    }
                }
            }
        } else {
            // Treat quotedRegex as a literal string
            String literalPattern = quotedRegex.toString();

            if (literalPattern.isEmpty()) {
                // Special case: if the pattern is an empty string, split between characters
                splitIntoCharacters(inputStr, limit, splitElements, false);
            } else {
                String[] parts = inputStr.split(Pattern.quote(literalPattern), limit);
                for (String part : parts) {
                    splitElements.add(new RuntimeScalar(part));
                }
            }
        }

        // Preserve UTF-8 flag semantics: split results should only have the UTF-8 flag
        // (STRING type) if the input string had it. When input is BYTE_STRING, INTEGER,
        // DOUBLE, UNDEF, etc., the results should be BYTE_STRING (no UTF-8 flag).
        // This matches Perl's behavior where split doesn't spontaneously add UTF-8 flag.
        if (string.type != RuntimeScalarType.STRING) {
            for (RuntimeBase element : splitElements) {
                if (element instanceof RuntimeScalar rs && rs.type == RuntimeScalarType.STRING) {
                    rs.type = RuntimeScalarType.BYTE_STRING;
                }
            }
        }

        if (GlobalContext.isTaintModeActive() && string.isTainted()) {
            for (RuntimeBase element : splitElements) {
                if (element instanceof RuntimeScalar scalar) {
                    scalar.tainted = true;
                }
            }
        }

        if (ctx == SCALAR) {
            int size = result.elements.size();
            return getScalarInt(size).propagateTaint(string).getList();
        }
        return result;
    }

    private static void splitIntoCharacters(String input, int limit,
                                            List<RuntimeBase> output,
                                            boolean retainNegativeLimitTail) {
        int offset = 0;
        int length = input.length();
        while (offset < length && (limit <= 0 || output.size() < limit - 1)) {
            int next = offset + Character.charCount(input.codePointAt(offset));
            output.add(new RuntimeScalar(input.substring(offset, next)));
            offset = next;
        }
        if (limit > 0 && output.size() < limit) {
            output.add(new RuntimeScalar(input.substring(offset)));
        } else if (limit < 0 && retainNegativeLimitTail) {
            output.add(new RuntimeScalar(""));
        }
    }

    /**
     * After a zero-width match at {@code pos}, return the end offset of the
     * shortest non-zero-width match of {@code pattern} starting exactly at
     * {@code pos}, or {@code pos} if no consuming match exists there.
     *
     * Java's Matcher always tries alternation left-to-right, so a pattern like
     * {@code (?:\b|\s)} returns the zero-width {@code \b} branch even when
     * {@code \s} could have consumed a character at the same position. We use
     * {@link Matcher#matches()} on progressively larger regions starting at
     * {@code pos}: the pattern matches the whole region only when some
     * alternative consumes exactly that many characters. This approximates
     * perl's {@code REG_NOTEMPTY_ATSTART} retry that split uses after each
     * zero-width match.
     */
    private static int findConsumingMatch(RuntimeRegex regex, RuntimeScalar inputValue,
                                          String input, int pos) {
        int max = Math.min(input.length() - pos, 64);
        for (int len = 1; len <= max; len++) {
            RegexMatcher probe = regex.matcher(inputValue, input);
            probe.region(pos, pos + len);
            if (probe.find() && probe.start() == pos && probe.end() == pos + len) {
                return pos + len;
            }
        }
        return pos;
    }

    /**
     * Extracts a substring from a given RuntimeScalar based on the provided offset and length.
     * This method mimics Perl's substr function, handling negative offsets and lengths.
     * Warns when offset is outside of string (when warnings enabled at compile time).
     *
     * @param ctx  The context of the operation.
     * @param args The original string, the offset and optionally the length.
     * @return A RuntimeSubstrLvalue representing the extracted substring, which can be used for further operations.
     */
    public static RuntimeScalar substr(int ctx, RuntimeBase... args) {
        return substrImpl(ctx, true, args);
    }

    /**
     * Extracts a substring without warnings (for when 'no warnings "substr"' is in effect).
     *
     * @param ctx  The context of the operation.
     * @param args The original string, the offset and optionally the length.
     * @return A RuntimeSubstrLvalue representing the extracted substring.
     */
    public static RuntimeScalar substrNoWarn(int ctx, RuntimeBase... args) {
        return substrImpl(ctx, false, args);
    }

    /**
     * Internal implementation of substr with configurable warning behavior.
     */
    private static RuntimeScalar substrImpl(int ctx, boolean warnEnabled, RuntimeBase... args) {
        RuntimeScalar target = (RuntimeScalar) args[0];
        RuntimeScalar fetchedTarget = RuntimeScalar.fetchTiedOnce(target);
        String str = fetchedTarget.toString();
        boolean bytesMode = (WarningBitsRegistry.getCallSiteHints() & Strict.HINT_BYTES) != 0;
        if (bytesMode) {
            str = StringOperators.toBytesString(fetchedTarget).toString();
        }
        int strLength = PerlUtfString.codePointCountPerl(str);

        int size = args.length;
        BigInteger offsetValue = ((RuntimeScalar) args[1]).getNumberWarn("substr").getSignedBigint();
        // If length is not provided, use the rest of the string
        boolean hasExplicitLength = size > 2;
        boolean hasReplacement = size > 3;
        if ((hasReplacement || ctx == RuntimeContextType.LVALUE)
                && RuntimeScalarType.isReference(target)) {
            WarnDie.warnWithCategory(
                    new RuntimeScalar("Attempt to use reference as lvalue in substr"),
                    RuntimeScalarCache.scalarEmptyString, "substr");
        }
        BigInteger lengthValue = hasExplicitLength
                ? ((RuntimeScalar) args[2]).getNumberWarn("substr").getSignedBigint() : null;
        String replacement = hasReplacement ? args[3].toString() : null;
        RuntimeScalar replacementScalar = hasReplacement ? (RuntimeScalar) args[3] : null;

        // Preserve the full IV/UV before narrowing to Java string indexes.
        // A huge read offset warns and yields undef; four-argument substr
        // throws without modifying its target. Huge positive lengths simply
        // consume the remainder of the string.
        if (offsetValue.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0
                || offsetValue.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) < 0) {
            if (hasReplacement) {
                throw new PerlCompilerException("substr outside of string");
            }
            if (warnEnabled && ctx != RuntimeContextType.LVALUE) {
                WarnDie.warn(new RuntimeScalar("substr outside of string"),
                        RuntimeScalarCache.scalarEmptyString);
            }
            var lvalue = new RuntimeSubstrLvalue((RuntimeScalar) args[0], "", 0, 0);
            lvalue.setOutOfBounds();
            lvalue.type = RuntimeScalarType.UNDEF;
            lvalue.value = null;
            return lvalue;
        }

        int offset = offsetValue.intValue();
        int length;
        if (!hasExplicitLength) {
            length = offset < 0 ? strLength : strLength - offset;
        } else if (lengthValue.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
            length = Integer.MAX_VALUE;
        } else if (lengthValue.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) < 0) {
            length = Integer.MIN_VALUE;
        } else {
            length = lengthValue.intValue();
        }
        int lvalueOffset = offset;
        int lvalueLength = length;
        // Only a proxy that can outlive this expression must follow later
        // parent assignments: lvalue and list contexts (foreach and call
        // argument aliases, lvalue-sub returns).  Scalar rvalue results are
        // consumed immediately; references register on creation.
        boolean observeParent = !hasReplacement
                && ctx != RuntimeContextType.SCALAR
                && ctx != RuntimeContextType.VOID;

        // Handle negative offsets (count from the end of the string)
        if (offset < 0) {
            offset = strLength + offset;
            // When computed offset goes negative (before string start):
            // - If adjusted length is negative, warn and return undef (too much overshoot)
            // - If adjusted length is >= 0, clip offset to 0 and return substring (no warning)
            // Example: substr("hello", -10, 1) -> offset=-5, adjustedLen=-4 -> warn + undef
            // Example: substr("a", -2, 1) -> offset=-1, adjustedLen=0 -> "" (no warning)
            // Example: substr("a", -2, 2) -> offset=-1, adjustedLen=1, returns "a" (no warning)
            if (offset < 0) {
                // Adjust length by the overshoot (negative offset value)
                int adjustedLength = !hasExplicitLength
                        ? strLength
                        : length < 0 ? strLength + length : length + offset;
                if (adjustedLength < 0) {
                    // Adjusted length is negative - warn and return undef
                    if (warnEnabled && ctx != RuntimeContextType.LVALUE && !hasReplacement) {
                        WarnDie.warn(new RuntimeScalar("substr outside of string"),
                                RuntimeScalarCache.scalarEmptyString);
                    }
                    if (hasReplacement) {
                        throw new PerlCompilerException("substr outside of string");
                    }
                    var lvalue = new RuntimeSubstrLvalue((RuntimeScalar) args[0], "", 0, 0);
                    lvalue.setOutOfBounds();
                    lvalue.type = RuntimeScalarType.UNDEF;
                    lvalue.value = null;
                    return lvalue;
                }
                if (adjustedLength == 0) {
                    // Adjusted length is exactly zero - return empty string (defined), no warning
                    if (hasReplacement) {
                        var lvalue = new RuntimeSubstrLvalue(target, "", 0, 0, false, false);
                        lvalue.setUsingParentSnapshot(replacementScalar, str);
                        return new RuntimeScalar("");
                    }
                    return new RuntimeSubstrLvalue(
                            (RuntimeScalar) args[0], "", 0, 0, false, observeParent);
                }
                // Reduce length by the overshoot, no warning
                if (length >= 0) length = adjustedLength;
                offset = 0;
            }
        }

        // Only warn/error for positive offsets that exceed string length
        if (offset > strLength) {
            if (warnEnabled && ctx != RuntimeContextType.LVALUE && !hasReplacement) {
                WarnDie.warn(new RuntimeScalar("substr outside of string"),
                        RuntimeScalarCache.scalarEmptyString);
            }
            if (hasReplacement) {
                throw new PerlCompilerException("substr outside of string");
            }
            var lvalue = new RuntimeSubstrLvalue((RuntimeScalar) args[0], "", offset, length);
            lvalue.setOutOfBounds();
            lvalue.type = RuntimeScalarType.UNDEF;
            lvalue.value = null;
            return lvalue;
        }

        // Ensure offset is within bounds
        offset = Math.max(0, Math.min(offset, strLength));

        // Handle negative lengths (count from the end of the string)
        if (length < 0) {
            length = strLength + length - offset;
        }

        // Ensure length is non-negative and within bounds
        length = Math.max(0, Math.min(length, strLength - offset));

        // If length is zero or negative after all adjustments, return empty string
        if (length <= 0) {
            if (hasReplacement) {
                // With replacement, still need to handle the replacement at position 0
                var lvalue = new RuntimeSubstrLvalue(
                        (RuntimeScalar) args[0], "", offset, 0, false, false);
                lvalue.setUsingParentSnapshot(replacementScalar, str);
                RuntimeScalar retVal = new RuntimeScalar("");
                if (((RuntimeScalar) args[0]).type == RuntimeScalarType.BYTE_STRING) {
                    retVal.type = RuntimeScalarType.BYTE_STRING;
                }
                return retVal;
            }
            return new RuntimeSubstrLvalue(
                    (RuntimeScalar) args[0], "", offset, 0, false, observeParent);
        }

        // Extract the substring (offset/length are in Perl logical characters)
        int startIndex = PerlUtfString.offsetByPerlCodePoints(str, 0, offset);
        int endIndex = PerlUtfString.offsetByPerlCodePoints(str, startIndex, length);
        String result = str.substring(startIndex, endIndex);

        // Return an LValue "RuntimeSubstrLvalue" that can be used to assign to the original string
        // This allows for in-place modification of the original string if needed
        // Pass the adjusted offset and length, not the originals
        // Keep the caller's signed offset/length in the lvalue proxy.  Perl's
        // alias remains live: a negative offset is re-evaluated if the parent
        // scalar is replaced while the alias is still in scope.
        var lvalue = new RuntimeSubstrLvalue(
                target, result, lvalueOffset, lvalueLength, !hasExplicitLength,
                observeParent);
        if (bytesMode) {
            lvalue.type = RuntimeScalarType.BYTE_STRING;
        }

        if (hasReplacement) {
            // When replacement is provided, save the extracted substring before modifying
            String extractedSubstring = result;
            lvalue.setUsingParentSnapshot(replacementScalar, str);
            // Return the extracted substring, not the lvalue (which now contains the replacement)
            RuntimeScalar retVal = new RuntimeScalar(extractedSubstring);
            // Preserve BYTE_STRING type from parent
            if (((RuntimeScalar) args[0]).type == RuntimeScalarType.BYTE_STRING) {
                retVal.type = RuntimeScalarType.BYTE_STRING;
            }
            return retVal;
        }

        return lvalue;
    }

    /**
     * Splices the array based on the parameters provided in the RuntimeList.
     * The RuntimeList should contain the following elements in order:
     * - OFFSET: The starting position for the splice operation (int).
     * - LENGTH: The number of elements to be removed (int).
     * - LIST: The list of elements to be inserted at the splice position (RuntimeList).
     * <p>
     * If OFFSET is not provided, it defaults to 0.
     * If LENGTH is not provided, it defaults to the size of the array.
     * If LIST is not provided, no elements are inserted.
     *
     * @param runtimeArray
     * @param list         the RuntimeList containing the splice parameters and elements
     * @return a RuntimeList containing the elements that were removed
     */
    public static RuntimeList splice(RuntimeArray runtimeArray, RuntimeList list) {
        return splice(runtimeArray, list, RuntimeContextType.LIST);
    }

    /**
     * Context-aware splice. Context only matters for tied arrays, where the
     * user-defined SPLICE method's return value differs between scalar and
     * list context.
     */
    public static RuntimeList splice(RuntimeArray runtimeArray, RuntimeList list, int ctx) {
        if (runtimeArray.threadShared) {
            throw new IllegalStateException("Splice not implemented for shared arrays");
        }
        return switch (runtimeArray.type) {
            case PLAIN_ARRAY -> {
                RuntimeList removedElements = new RuntimeList();

                int size = runtimeArray.elements.size();

                long requestedOffset = list.isEmpty() ? 0 : spliceArgument(list);
                long adjustedOffset = requestedOffset < 0 ? requestedOffset + size : requestedOffset;
                if (adjustedOffset < 0) {
                    yield WarnDie.die(new RuntimeScalar("Modification of non-creatable array value attempted, subscript "
                            + requestedOffset), scalarEmptyString).getList();
                }

                boolean hasLength = !list.isEmpty();
                long requestedLength = hasLength ? spliceArgument(list) : size;
                if (adjustedOffset > size && hasLength) {
                    WarnDie.warnWithCategory(new RuntimeScalar("splice() offset past end of array"),
                            scalarEmptyString, "misc");
                }
                int offset = (int) Math.min(adjustedOffset, size);
                int remaining = size - offset;
                int length = requestedLength < 0 ? (int) Math.max(remaining + requestedLength, 0)
                        : (int) Math.min(requestedLength, remaining);

                // Remove elements — defer refCount decrement for tracked blessed refs.
                // Only decrement if the array owns the elements' refCounts
                // (elementsOwned == true). For @_ arrays (populated via setArrayOfAlias),
                // elementsOwned is false because the elements are aliases to the caller's
                // variables. Decrementing their refCounts would incorrectly destroy the
                // caller's objects. This matches the guard used by shift() and pop().
                for (int i = 0; i < length && offset < runtimeArray.size(); i++) {
                    RuntimeBase removed = runtimeArray.elements.remove(offset);
                    if (removed != null) {
                        if (removed instanceof RuntimeScalar rs && runtimeArray.ownsElement(rs)) {
                            MortalList.deferDecrementIfTracked(rs);
                            runtimeArray.forgetOwnedAliasElement(rs);
                        }
                        removedElements.elements.add(removed);
                    } else {
                        removedElements.elements.add(new RuntimeScalar());
                    }
                }

                // Add new elements. For @_ arrays, keep caller aliases
                // non-owning while recording only the inserted elements as
                // owned by this array.
                if (!list.elements.isEmpty()) {
                    boolean wasAliased = runtimeArray.elementsAliased;
                    RuntimeArray arr = new RuntimeArray();
                    RuntimeArray.push(arr, list);
                    runtimeArray.elements.addAll(offset, arr.elements);
                    if (wasAliased) {
                        for (RuntimeScalar elem : arr.elements) {
                            runtimeArray.markOwnedAliasElement(elem);
                        }
                        runtimeArray.elementsAliased = true;
                    }
                }

                yield removedElements;
            }
            case AUTOVIVIFY_ARRAY -> {
                AutovivificationArray.vivify(runtimeArray);
                yield splice(runtimeArray, list, ctx); // Recursive call after vivification
            }
            case TIED_ARRAY -> TieArray.tiedSplice(runtimeArray, list, ctx);
            case READONLY_ARRAY -> throw new PerlCompilerException(
                    "Modification of a read-only value attempted");
            default -> throw new IllegalStateException("Unknown array type: " + runtimeArray.type);
        };


    }

    private static long spliceArgument(RuntimeList list) {
        RuntimeScalar argument = RuntimeScalar.fetchTiedOnce(list.elements.removeFirst().scalar());
        if (WarnDie.isUndefinedOperand(argument)) {
            WarnDie.warnUninitialized(argument, "splice");
        }
        return argument.getLong();
    }

    public static RuntimeBase reverse(int ctx, RuntimeBase... args) {
        // CRITICAL: Check for control flow markers FIRST before any processing
        // If any argument is a RuntimeControlFlowList, it's a non-local control flow that should propagate
        for (RuntimeBase arg : args) {
            if (arg instanceof RuntimeControlFlowList) {
                return arg;  // Propagate control flow marker immediately
            }
        }

        if (ctx == SCALAR) {
            StringBuilder sb = new StringBuilder();
            boolean isByteString = false;
            if (args.length == 0) {
                // In scalar context, reverse($_) if no arguments are provided.
                RuntimeScalar defaultVar = GlobalVariable.getGlobalVariable("main::_");
                sb.append(defaultVar);
                isByteString = (defaultVar.type == RuntimeScalarType.BYTE_STRING);
            } else {
                isByteString = true;
                for (RuntimeBase arg : args) {
                    sb.append(arg.toString());
                    if (arg instanceof RuntimeScalar rs && rs.type != RuntimeScalarType.BYTE_STRING) {
                        isByteString = false;
                    }
                }
            }
            RuntimeScalar result = new RuntimeScalar(sb.reverse().toString());
            if (isByteString) {
                result.type = RuntimeScalarType.BYTE_STRING;
            }
            return result;
        }

        // List context - avoid unnecessary copying to preserve element references

        // Create a RuntimeList from args to validate autovivification (like sort does)
        RuntimeList argsList = new RuntimeList();
        for (RuntimeBase arg : args) {
            argsList.add(arg);
        }

        // Check for autovivification arrays that should throw errors (like sort does)
        argsList.validateNoAutovivification();

        // An array evaluated in list context carries a value copy for most
        // consumers, but reverse must retain its slot structure and cells.
        if (args.length == 1 && args[0] instanceof RuntimeList list
                && list.getReverseSourceArray() != null) {
            return reversePlainArray(list.getReverseSourceArray());
        }

        // Handle single PerlRange argument (e.g., from 1..5)
        if (args.length == 1 && args[0] instanceof PerlRange range) {
            RuntimeList list = range.getList();
            List<RuntimeBase> listElements = new ArrayList<>();
            for (RuntimeScalar scalar : list) {
                listElements.add(scalar);
            }
            Collections.reverse(listElements);
            return new RuntimeList(listElements.toArray(new RuntimeBase[0]));
        }

        // Handle single RuntimeList argument (e.g., from range operator)
        if (args.length == 1 && args[0] instanceof RuntimeList list) {
            List<RuntimeBase> listElements = new ArrayList<>();
            for (RuntimeScalar scalar : list) {
                listElements.add(scalar);
            }
            Collections.reverse(listElements);
            return new RuntimeList(listElements.toArray(new RuntimeBase[0]));
        }

        // Handle single RuntimeHash argument (e.g., from %hash expansion)
        if (args.length == 1 && args[0] instanceof RuntimeHash hash) {
            RuntimeList hashList = hash.getList(); // Get key-value pairs as RuntimeList
            List<RuntimeBase> listElements = new ArrayList<>();
            for (RuntimeScalar scalar : hashList) {
                listElements.add(scalar);
            }
            Collections.reverse(listElements);
            return new RuntimeList(listElements.toArray(new RuntimeBase[0]));
        }

        // Handle single RuntimeArray argument
        if (args.length == 1 && args[0] instanceof RuntimeArray array) {
            if (array.type == TIED_ARRAY) {
                return reverseTiedArray(array);
            } else {
                return reversePlainArray(array);
            }
        }

        // For multiple arguments or other cases, flatten any RuntimeList/RuntimeArray/PerlRange arguments first
        // This handles cases like: reverse(1, ('A', 'B', 'C')) or reverse(1, @array) or reverse(1..3, @array)
        // where ('A', 'B', 'C') becomes a RuntimeList, @array is a RuntimeArray, and 1..3 is a PerlRange
        List<RuntimeBase> flattenedArgs = new ArrayList<>();
        for (RuntimeBase arg : args) {
            if (arg instanceof PerlRange range) {
                // Flatten PerlRange into individual elements
                RuntimeList rangeList = range.getList();
                for (RuntimeScalar scalar : rangeList) {
                    flattenedArgs.add(scalar);
                }
            } else if (arg instanceof RuntimeList list) {
                // Flatten RuntimeList into individual elements
                for (RuntimeScalar scalar : list) {
                    flattenedArgs.add(scalar);
                }
            } else if (arg instanceof RuntimeHash hash) {
                for (RuntimeScalar scalar : hash) {
                    flattenedArgs.add(scalar);
                }
            } else if (arg instanceof RuntimeArray array) {
                // Flatten RuntimeArray into individual elements
                for (int i = 0; i < array.elements.size(); i++) {
                    RuntimeBase element = array.elements.get(i);
                    // Handle null elements (deleted array elements)
                    if (element != null) {
                        if (element instanceof RuntimeArrayProxyEntry proxy
                                && proxy.isUnmaterializedHole()) {
                            flattenedArgs.add(new RuntimeArrayReverseHoleProxy(
                                    proxy.getParent(), proxy.getSourceIndex()));
                        } else {
                            flattenedArgs.add(element);
                        }
                    } else {
                        flattenedArgs.add(new RuntimeArrayReverseHoleProxy(array, i));
                    }
                }
            } else if (arg instanceof RuntimeArrayProxyEntry proxy
                    && proxy.isUnmaterializedHole()) {
                // The compiler may expand `reverse @array` into scalar
                // arguments before this operator receives them.
                flattenedArgs.add(new RuntimeArrayReverseHoleProxy(
                        proxy.getParent(), proxy.getSourceIndex()));
            } else {
                flattenedArgs.add(arg);
            }
        }

        // Now reverse the flattened list
        Collections.reverse(flattenedArgs);
        return new RuntimeList(flattenedArgs.toArray(new RuntimeBase[0]));
    }

    private static RuntimeList reverseTiedArray(RuntimeArray tiedArray) {
        int size = TieArray.tiedFetchSize(tiedArray).getInt();
        List<RuntimeBase> reversedElements = new ArrayList<>(Collections.nCopies(size, null));
        int targetIndex = size - 1;
        for (int i = 0; i < size; i++) {
            if (TieArray.tiedExists(tiedArray, getScalarInt(i)).getBoolean()) {
                reversedElements.set(targetIndex, TieArray.tiedFetch(tiedArray, getScalarInt(i)));
            } else {
                // Preserve deleted slots through list assignment so the tied
                // destination receives DELETE instead of STORE(undef).
                reversedElements.set(targetIndex, new RuntimeTiedArrayHole());
            }
            targetIndex--;
        }
        return new RuntimeList(reversedElements.toArray(new RuntimeBase[0]));
    }

    private static RuntimeList reversePlainArray(RuntimeArray array) {
        // Preserve null elements (deleted array elements) so that
        // @a = reverse @a maintains sparse array structure.
        // null = deleted (exists returns false), undef = defined but undef
        //
        // Keep the same RuntimeScalar (or other RuntimeBase) instances as the
        // source array — Perl's list-context reverse only reverses order; it does
        // not copy SVs. This matters for foreach: `for my $x (reverse @a) { ... }`
        // aliases $x to each original slot so mutations (e.g. substr four-arg
        // prepend on split whitespace chunks) update @a in place.
        RuntimeArray result = new RuntimeArray();
        for (int i = 0; i < array.elements.size(); i++) {
            RuntimeScalar element = array.elements.get(i);
            // Plain-array slots are RuntimeScalar or null (sparse hole).
            // A foreach over reverse aliases the list elements, so keep a
            // lazy array-slot proxy for holes that can be assigned in place.
            if (element == null) {
                result.elements.add(new RuntimeArrayReverseHoleProxy(array, i));
            } else if (element instanceof RuntimeArrayProxyEntry proxy
                    && proxy.isUnmaterializedHole()) {
                result.elements.add(new RuntimeArrayReverseHoleProxy(
                        proxy.getParent(), proxy.getSourceIndex()));
            } else {
                result.elements.add(element);
            }
        }
        Collections.reverse(result.elements);
        RuntimeList list = new RuntimeList();
        list.add(result);
        return list;
    }

    public static RuntimeBase repeat(RuntimeBase value, RuntimeScalar timesScalar, int ctx) {
        if (ctx == RuntimeContextType.VOID && value instanceof RuntimeScalar scalarValue
                && scalarValue.type == RuntimeScalarType.TIED_SCALAR) {
            return new RuntimeScalar();
        }
        if (value instanceof RuntimeScalar scalarValue) {
            value = RuntimeScalar.fetchTiedOnce(scalarValue);
        }
        timesScalar = RuntimeScalar.fetchTiedOnce(timesScalar);
        // Check for overloaded `x` operator (only when left operand is a blessed scalar)
        if (value instanceof RuntimeScalar valScalar) {
            int blessId = org.perlonjava.runtime.runtimetypes.RuntimeScalarType.blessedId(valScalar);
            if (blessId < 0) {
                RuntimeScalar result = org.perlonjava.runtime.runtimetypes.OverloadContext
                        .tryTwoArgumentOverloadDirect(valScalar, timesScalar, blessId, 0, "(x");
                if (result != null) return result;
                // Try nomethod fallback (may throw if fallback=0)
                result = org.perlonjava.runtime.runtimetypes.OverloadContext
                        .tryTwoArgumentNomethod(valScalar, timesScalar, blessId, 0, "x");
                if (result != null) return result;
            }
        }

        // Check for uninitialized values and generate warnings
        // Use getDefinedBoolean() to handle tied scalars correctly
        if (value instanceof RuntimeScalar && !value.getDefinedBoolean()) {
            WarnDie.warnUninitialized((RuntimeScalar) value, "repeat (x)");
        }
        if (!timesScalar.getDefinedBoolean()) {
            WarnDie.warnUninitialized(timesScalar, "repeat (x)");
        }

        // Check the numeric value, rather than only the physical scalar type:
        // arithmetic can preserve Inf/NaN in a non-DOUBLE scalar representation.
        double repeatCount = timesScalar.getDouble();
        if (Double.isInfinite(repeatCount) || Double.isNaN(repeatCount)) {
            // Return empty string in scalar context or empty list in list context
            if (ctx == SCALAR || value instanceof RuntimeScalar) {
                return new RuntimeScalar("");
            } else {
                return new RuntimeList();
            }
        }

        // Do not narrow Perl's unsigned bitwise results through intValue().
        // For example, `~1` is a very large positive count on a 64-bit Perl;
        // list repetition must fail with Perl's allocation error rather than
        // wrap to -2 and silently return an empty list.
        if (timesScalar.getBigint().compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
            throw new PerlCompilerException("Out of memory");
        }

        int times = timesScalar.getInt();
        if (ctx == SCALAR || value instanceof RuntimeScalar) {
            // In scalar context, convert value to scalar first
            RuntimeScalar scalarValue;
            if (value instanceof RuntimeScalar) {
                scalarValue = (RuntimeScalar) value;
            } else {
                // Convert to scalar (gets count for arrays, etc.)
                scalarValue = value.scalar();
            }
            RuntimeScalar rv = new RuntimeScalar(scalarValue.toString().repeat(Math.max(0, times)));
            rv.formatPictureTainted = GlobalContext.isTaintModeActive() && timesScalar.isTainted();
            if (scalarValue.type == RuntimeScalarType.BYTE_STRING) {
                rv.type = RuntimeScalarType.BYTE_STRING;
            }
            return rv;
        } else {
            RuntimeList result = new RuntimeList();
            List<RuntimeBase> outElements = result.elements;
            for (int i = 0; i < times; i++) {
                for (RuntimeScalar runtimeScalar : value) {
                    outElements.add(runtimeScalar);
                }
            }
            return result;
        }
    }

    public static RuntimeScalar undef() {
        return scalarUndef;
    }

    public static RuntimeScalar wantarray(int ctx) {
        return ctx == RuntimeContextType.VOID ? scalarUndef : new RuntimeScalar(RuntimeContextType.isListLike(ctx) ? scalarTrue : scalarFalse);
    }

    // Process-related operators
    public static RuntimeScalar getppid(int ctx) {
        // Delegate to NativeUtils which has the platform-specific implementation
        return NativeUtils.getppid(ctx);
    }

    public static RuntimeScalar getpgrp(int ctx, RuntimeBase... args) {
        // getpgrp([PID]) - get process group
        // If no PID given, returns process group of current process
        int pid = 0;
        if (args.length > 0 && args[0] != null) {
            pid = ((RuntimeScalar) args[0]).getInt();
        }
        // For now, return a stub value
        // TODO: Implement proper getpgrp via JNA/JNI
        return new RuntimeScalar(0);
    }

    public static RuntimeScalar setpgrp(int ctx, RuntimeBase... args) {
        // setpgrp(PID, PGRP) - set process group
        // For now, return 0 (failure) as this requires native implementation
        // TODO: Implement proper setpgrp via JNA/JNI
        return new RuntimeScalar(0);
    }

    public static RuntimeScalar getpriority(int ctx, RuntimeBase... args) {
        // getpriority(WHICH, WHO) - get process priority
        // For now, return 0 as this requires native implementation
        // TODO: Implement proper getpriority via JNA/JNI
        return new RuntimeScalar(0);
    }

    public static RuntimeScalar setpriority(int ctx, RuntimeBase... args) {
        // setpriority(WHICH, WHO, PRIORITY) - set process priority
        // Not available on the JVM; return false and set $!
        GlobalVariable.setGlobalVariable("main::!", "setpriority() not supported on this platform (Java/JVM)");
        return RuntimeScalarCache.scalarUndef;
    }

    public static RuntimeList reset(RuntimeList args, int ctx) {
        // The interpreter tracks package-block scope dynamically.  The active
        // RuntimeCode package is only the enclosing CV's package, which can be
        // stale for a top-level `package Foo { reset ... }` block in code that
        // fell back to the interpreter.  JVM-emitted reset sites pass their
        // lexical package directly through resetInPackage().
        String activePackage = InterpreterState.currentPackage.get().toString();
        if (activePackage == null || activePackage.isEmpty()) {
            activePackage = RuntimeCode.getActivePackageName();
        }
        return resetInPackage(args, ctx, activePackage);
    }

    /** Execute {@code reset} using the package that owns its compiled call site. */
    public static RuntimeList resetInPackage(RuntimeList args, int ctx, String packageName) {
        String currentPackage = packageName;
        if (currentPackage == null || currentPackage.isEmpty()) {
            currentPackage = "main";
        }
        while (currentPackage.endsWith("::")) {
            currentPackage = currentPackage.substring(0, currentPackage.length() - 2);
        }
        if (currentPackage.length() > 6 && currentPackage.startsWith("main::")) {
            currentPackage = currentPackage.substring(6);
        }
        if (args.isEmpty()) {
            RuntimeRegex.reset(currentPackage);
        } else {
            // Parse the character range expression
            String expr = args.getFirst().toString();
            Set<Character> resetChars = parseResetExpression(expr);

            if (!currentPackage.endsWith("::")) currentPackage += "::";

            // Reset global variables that start with matching characters
            GlobalVariable.resetGlobalVariables(resetChars, currentPackage);
        }
        return getScalarInt(1).getList();
    }

    /**
     * Parses a reset expression like "a-z" or "XYZ" into a set of characters
     *
     * @param expr The reset expression
     * @return Set of characters that variables should start with to be reset
     */
    private static Set<Character> parseResetExpression(String expr) {
        Set<Character> chars = new HashSet<>();

        for (int i = 0; i < expr.length(); i++) {
            char start = expr.charAt(i);

            // Check for range pattern like "a-z"
            if (i + 2 < expr.length() && expr.charAt(i + 1) == '-') {
                char end = expr.charAt(i + 2);

                // Add all characters in the range
                for (char ch = start; ch <= end; ch++) {
                    chars.add(ch);
                }
                i += 2; // Skip the '-' and end character
            } else {
                // Single character
                chars.add(start);
            }
        }

        return chars;
    }

    public static RuntimeScalar repeat(RuntimeScalar runtimeScalar, RuntimeScalar arg) {
        return (RuntimeScalar) repeat(runtimeScalar, arg, SCALAR);
    }

    /** Implements scalar {@code x=} assignment, including its mutator overload. */
    public static RuntimeScalar repeatAssign(RuntimeScalar target, RuntimeScalar times) {
        int blessId = RuntimeScalarType.blessedId(target);
        if (blessId < 0) {
            RuntimeScalar overloaded = OverloadContext.tryTwoArgumentAssignmentOverloadDirect(
                    target, times, blessId, "(x=");
            if (overloaded != null) {
                return target.set(overloaded);
            }
        }
        RuntimeScalar result = (RuntimeScalar) repeat(target, times, SCALAR);
        return target.set(result);
    }

    /**
     * Read the value of a symbolic link
     *
     * @param args RuntimeBase array: [filename] or empty (uses $_)
     * @return RuntimeScalar with link target or undef on error
     */
    public static RuntimeScalar readlink(int ctx, RuntimeBase... args) {
        String path = args.length > 0
                ? args[0].getFirst().toString()
                : getGlobalVariable("main::_").toString();
        try {
            Path linkPath = RuntimeIO.resolvePath(path);

            if (linkPath == null || !Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS)) {
                // Set $! to "No such file or directory"
                getGlobalVariable("main::!").set("No such file or directory");
                return RuntimeScalar.undef();
            }

            if (Files.isSymbolicLink(linkPath)) {
                Path targetPath = Files.readSymbolicLink(linkPath);
                return new RuntimeScalar(targetPath.toString()).taintFromExternalInput();
            } else {
                getGlobalVariable("main::!").set("Invalid argument");
                return RuntimeScalar.undef();
            }
        } catch (UnsupportedOperationException e) {
            // Symbolic links not supported on this platform
            throw new RuntimeException("Symbolic links are not implemented on this platform");
        } catch (IOException e) {
            // Set $! based on the specific IOException
            String errorMessage = e.getMessage();
            if (errorMessage != null && errorMessage.contains("Access is denied")) {
                getGlobalVariable("main::!").set("Permission denied");
            } else {
                getGlobalVariable("main::!").set(errorMessage != null ? errorMessage : "I/O error");
            }
            return RuntimeScalar.undef();
        } catch (Exception e) {
            // Generic error - set $!
            getGlobalVariable("main::!").set(e.getMessage() != null ? e.getMessage() : "Unknown error");
            return RuntimeScalar.undef();
        }
    }

    /**
     * Rename a file (Perl's rename operator)
     *
     * @param args RuntimeBase array: [oldname, newname]
     * @return RuntimeScalar with 1 on success, 0 on failure
     */
    public static RuntimeScalar rename(int ctx, RuntimeBase... args) {
        if (args.length < 2) {
            throw new PerlCompilerException("Not enough arguments for rename");
        }

        RuntimeScalar oldNameScalar = args[0].getFirst();
        RuntimeScalar newNameScalar = args[1].getFirst();
        RuntimeScalar.checkTaint(oldNameScalar, "rename");
        RuntimeScalar.checkTaint(newNameScalar, "rename");
        String oldName = oldNameScalar.toString();
        String newName = newNameScalar.toString();

        try {
            Path oldPath = RuntimeIO.resolvePath(oldName);
            Path newPath = RuntimeIO.resolvePath(newName);

            // Check if source file exists (without following symlinks, so dangling symlinks can be renamed)
            if (!Files.exists(oldPath, LinkOption.NOFOLLOW_LINKS)) {
                getGlobalVariable("main::!").set(2); // ENOENT
                return scalarFalse;
            }

            // Perform the rename/move operation
            Files.move(oldPath, newPath, StandardCopyOption.REPLACE_EXISTING);

            // Success
            return scalarTrue;

        } catch (AccessDeniedException e) {
            getGlobalVariable("main::!").set(13); // EACCES
            return scalarFalse;
        } catch (FileAlreadyExistsException e) {
            getGlobalVariable("main::!").set(17); // EEXIST
            return scalarFalse;
        } catch (NoSuchFileException e) {
            getGlobalVariable("main::!").set(2); // ENOENT
            return scalarFalse;
        } catch (DirectoryNotEmptyException e) {
            getGlobalVariable("main::!").set(39); // ENOTEMPTY
            return scalarFalse;
        } catch (IOException e) {
            // Handle other IO errors
            String errorMessage = e.getMessage();
            if (errorMessage != null) {
                if (errorMessage.contains("cross-device link")) {
                    getGlobalVariable("main::!").set(18); // EXDEV
                } else if (errorMessage.contains("directory not empty")) {
                    getGlobalVariable("main::!").set(39); // ENOTEMPTY
                } else {
                    getGlobalVariable("main::!").set(5); // EIO
                }
            } else {
                getGlobalVariable("main::!").set(5); // EIO
            }
            return scalarFalse;
        } catch (Exception e) {
            // Generic error
            getGlobalVariable("main::!").set(5); // EIO
            return scalarFalse;
        }
    }
}
