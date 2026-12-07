package org.perlonjava.runtime.operators;

import org.perlonjava.runtime.operators.sprintf.FormatSpecifier;
import org.perlonjava.runtime.operators.sprintf.SprintfFormatParser;
import org.perlonjava.runtime.operators.sprintf.SprintfNumericFormatter;
import org.perlonjava.runtime.operators.sprintf.SprintfValueFormatter;
import org.perlonjava.runtime.regex.RuntimeRegex;
import org.perlonjava.runtime.runtimetypes.*;

import java.math.BigInteger;

/**
 * Implements Perl's sprintf operator for formatted string output.
 * <p>
 * This class serves as the main entry point for sprintf operations,
 * coordinating between the format parser and various formatters.
 *
 * @see SprintfFormatParser for format string parsing
 * @see SprintfValueFormatter for value formatting logic
 */
public class SprintfOperator {

    // Avoid allocating impractically large formatted fields while supporting
    // ordinary wide values such as table columns produced by Text::Diff.
    public static final int MAX_PRACTICAL_FORMAT_WIDTH = 1_000_000;
    // Maximum practical precision to prevent unexpectedly large numeric output
    public static final int MAX_PRACTICAL_PRECISION = 8192;
    /**
     * Formats the elements according to the specified format string.
     * <p>
     * This method implements Perl's sprintf function, supporting:
     * - Positional parameters (e.g., %2$d)
     * - Various conversion specifiers (d, s, f, x, etc.)
     * - Flags (-, +, space, #, 0)
     * - Width and precision specifications
     * - Vector formats (e.g., %vd)
     *
     * @param runtimeScalar The format string
     * @param list          The list of elements to be formatted
     * @return A RuntimeScalar containing the formatted string
     */
    public static RuntimeScalar sprintf(RuntimeScalar runtimeScalar, RuntimeList list) {
        return sprintfInternal(runtimeScalar, list, false);
    }

    public static RuntimeScalar sprintfBytes(RuntimeScalar runtimeScalar, RuntimeList list) {
        return sprintfInternal(runtimeScalar, list, true);
    }

    private static RuntimeScalar sprintfInternal(RuntimeScalar runtimeScalar, RuntimeList list, boolean bytesMode) {
        runtimeScalar = RuntimeScalar.fetchTiedOnce(runtimeScalar);
        RuntimeScalar.checkTaint(runtimeScalar, "sprintf");
        int charsWritten = 0;
        // Expand the list to ensure all elements are available
        list = new RuntimeList((RuntimeBase) list);
        for (int i = 0; i < list.elements.size(); i++) {
            RuntimeBase element = list.elements.get(i);
            if (element instanceof RuntimeScalar scalar) {
                list.elements.set(i, RuntimeScalar.fetchTiedOnce(scalar));
            }
        }
        String format = runtimeScalar.toString();
        // A wide value emitted by %s upgrades the output even when the format
        // itself is byte-backed. Flagged values containing only byte-range
        // characters remain downgradeable, as in Perl.
        boolean hasUtf8Input = runtimeScalar.type == RuntimeScalarType.STRING;

        StringBuilder result = new StringBuilder();
        int argIndex = 0;  // Sequential argument index
        int maxArgIndexUsed = -1;  // Track highest argument index used
        boolean hasValidSpecifier = false;  // Track if we have any valid specifiers
        boolean hasPositionalParameter = false; // Track if any positional parameters are used
        boolean hasInvalidSpecifier = false; // Track if any invalid specifiers were found
        boolean hasTaintedArgument = false;

        // Parse the format string into literals and format specifiers
        SprintfFormatParser.ParseResult parsed = SprintfFormatParser.parse(format);

        // Create formatter instance for value formatting
        SprintfValueFormatter formatter = new SprintfValueFormatter();

        for (Object element : parsed.elements) {
            if (element instanceof String literal) {
                result.append(literal);
                charsWritten += literal.length();
            } else if (element instanceof FormatSpecifier spec) {
                if (spec.width != null && spec.width == Integer.MAX_VALUE) {
                    if ("aAeEfFgG".indexOf(spec.conversionChar) >= 0) {
                        throw new PerlCompilerException("Numeric format result too large");
                    }
                    throw new PerlCompilerException("Integer overflow in format string for sprintf ");
                }
                // Check for integer overflow FIRST
                if ((spec.width != null && spec.width > MAX_PRACTICAL_FORMAT_WIDTH) ||
                        (spec.precision != null && spec.precision > MAX_PRACTICAL_PRECISION) ||
                        (spec.parameterIndex != null && spec.parameterIndex == Integer.MAX_VALUE) ||
                        (spec.widthArgIndex != null && spec.widthArgIndex == Integer.MAX_VALUE) ||
                        (spec.precisionArgIndex != null && spec.precisionArgIndex == Integer.MAX_VALUE)) {
                    throw new PerlCompilerException("Integer overflow in format string for sprintf ");
                }

                // Check if this is an overlapping specifier (warning only, no output)
                if (spec.isOverlapping) {
                    // Only generate warning, don't add to output
                    if (!spec.isValid) {
                        // Just generate the warning, don't add to result
                        handleInvalidSpecifier(spec);
                        hasInvalidSpecifier = true;
                    }
                    continue; // Skip adding to result and updating argIndex
                }

                // Check if spec is invalid FIRST
                if (!spec.isValid) {
                    // Inf/NaN values take priority over format invalidity.
                    // In Perl, sprintf("%lld", Inf) returns "Inf" with no warning,
                    // even though %lld is invalid on 32-bit Perl.
                    if (argIndex < list.size()) {
                        RuntimeScalar value = (RuntimeScalar) list.elements.get(argIndex);
                        // Only check for Inf/NaN on numeric types or known Inf/NaN strings.
                        // Calling getDouble() on arbitrary strings would trigger a spurious
                        // "Argument isn't numeric" warning.
                        boolean isInfNan = false;
                        if (value.type == RuntimeScalarType.DOUBLE) {
                            double d = (double) value.value;
                            isInfNan = Double.isInfinite(d) || Double.isNaN(d);
                        } else if (value.type == RuntimeScalarType.STRING || value.type == RuntimeScalarType.BYTE_STRING) {
                            String s = value.toString().trim();
                            isInfNan = s.equalsIgnoreCase("inf") || s.equalsIgnoreCase("infinity")
                                    || s.equalsIgnoreCase("-inf") || s.equalsIgnoreCase("-infinity")
                                    || s.equalsIgnoreCase("nan");
                        }
                        if (isInfNan) {
                            double doubleValue = value.getDouble();
                            SprintfNumericFormatter numFmt = new SprintfNumericFormatter();
                            String formatted = numFmt.formatSpecialValue(doubleValue, spec.flags,
                                    spec.width != null ? spec.width : 0, spec.conversionChar);
                            result.append(formatted);
                            charsWritten += formatted.length();
                            // Track as valid to prevent "Redundant argument" warning
                            hasValidSpecifier = true;
                            maxArgIndexUsed = Math.max(maxArgIndexUsed, argIndex);
                            argIndex++; // Inf/NaN consumes the argument
                            continue;
                        }
                    }
                    String formatted = processFormatSpecifier(spec, list, argIndex, formatter, -1, bytesMode);
                    result.append(formatted);
                    charsWritten += formatted.length();
                    hasInvalidSpecifier = true;
                    // Invalid specifiers don't consume arguments
                    continue;
                }

                // Check for positional parameters
                if (spec.parameterIndex != null || spec.widthArgIndex != null || spec.precisionArgIndex != null) {
                    hasPositionalParameter = true;
                }

                // We have a valid specifier
                hasValidSpecifier = true;

                if (spec.conversionChar == 'n') {
                    // %n doesn't produce output, but does consume an argument
                    int targetIndex = spec.parameterIndex != null ? spec.parameterIndex - 1 : argIndex;
                    maxArgIndexUsed = Math.max(maxArgIndexUsed, targetIndex);
                    handlePercentN(spec, list, argIndex, charsWritten);

                    // Update sequential argument index for non-positional width/precision
                    if (spec.parameterIndex == null) {
                        argIndex++;  // %n does consume an argument
                    }
                    if (spec.widthFromArg && spec.widthArgIndex == null) {
                        argIndex++;
                    }
                    if (spec.precisionFromArg && spec.precisionArgIndex == null) {
                        argIndex++;
                    }

                    // Don't add anything to result or charsWritten
                    continue;  // Skip to next format element
                } else {
                    ProcessResult processResult = processFormatSpecifierTracked(spec, list, argIndex, formatter, bytesMode);
                    result.append(processResult.formatted);
                    charsWritten += processResult.formatted.length();
                    if (!bytesMode && spec.conversionChar == 's'
                            && processResult.formatted.codePoints().anyMatch(codePoint -> codePoint > 0xFF)) {
                        hasUtf8Input = true;
                    }
                    if (!bytesMode && spec.conversionChar == 's' && !spec.vectorFlag) {
                        int valueIndex = formattedValueIndex(spec, argIndex);
                        if (valueIndex >= 0 && valueIndex < list.size()
                                && list.elements.get(valueIndex) instanceof RuntimeScalar value
                                && value.type == RuntimeScalarType.REGEX
                                && value.value instanceof RuntimeRegex regex
                                && !regex.isPatternByteBacked()) {
                            // Stringifying a Unicode qr// contributes a UTF-8
                            // string even when other %s arguments stay byte-backed.
                            hasUtf8Input = true;
                        }
                    }
                    if (GlobalContext.isTaintModeActive()) {
                        hasTaintedArgument |= usedArgumentIsTainted(spec, list, argIndex);
                    }

                    // Only update maxArgIndexUsed if this specifier actually consumed arguments
                    if (spec.conversionChar != '%' || spec.widthFromArg) {
                        maxArgIndexUsed = Math.max(maxArgIndexUsed, processResult.maxArgIndexUsed);
                    }

                    // Special handling for %*v formats - they consume an extra argument for separator
                    if (spec.vectorFlag && spec.widthFromArg && spec.raw.matches(".*\\*v.*") && spec.parameterIndex == null) {
                        // %*v format consumes separator as first sequential argument
                        // The value argument is already counted in the normal flow
                        // So we need one extra increment for the separator
                        argIndex++;
                    }

                    // Update sequential argument index based on what was consumed
                    if (spec.parameterIndex == null && spec.conversionChar != '%') {
                        // Non-positional value argument advances the sequential index
                        argIndex++;
                    }

                    // Width/precision without explicit position also advance sequential index
                    if (spec.widthFromArg && spec.widthArgIndex == null) {
                        argIndex++;
                    }
                    if (spec.precisionFromArg && spec.precisionArgIndex == null) {
                        argIndex++;
                    }
                }
            }
        }

        // Only check for redundant arguments if:
        // 1. We had at least one valid specifier that consumed arguments
        // 2. No positional parameters were used
        // 3. No invalid specifiers were found
        // 4. There are unused arguments
        // OR special case: empty format with any arguments
        if (!hasPositionalParameter && !hasInvalidSpecifier && list.size() > 0 &&
                ((hasValidSpecifier && maxArgIndexUsed >= 0 && maxArgIndexUsed + 1 < list.size()) ||
                        (!hasValidSpecifier && maxArgIndexUsed == -1))) {
            WarnDie.warnWithCategory(new RuntimeScalar("Redundant argument in sprintf"), new RuntimeScalar(""), "printf");
        }

        RuntimeScalar res = new RuntimeScalar(result.toString());
        if (!hasUtf8Input) {
            res.type = RuntimeScalarType.BYTE_STRING;
        }
        if (hasTaintedArgument) {
            res.tainted = true;
        }
        return res;
    }

    private static boolean usedArgumentIsTainted(FormatSpecifier spec, RuntimeList list, int argIndex) {
        java.util.LinkedHashSet<Integer> used = new java.util.LinkedHashSet<>();
        int current = argIndex;

        if (spec.vectorFlag && spec.widthFromArg && spec.raw.matches(".*\\*v.*")) {
            used.add(current++); // vector separator
            if (spec.precisionFromArg) {
                used.add(current++); // vector element width
            }
            used.add(current); // vector value
        } else {
            if (spec.widthFromArg) {
                used.add(spec.widthArgIndex != null ? spec.widthArgIndex - 1 : current++);
            }
            if (spec.precisionFromArg) {
                used.add(spec.precisionArgIndex != null ? spec.precisionArgIndex - 1 : current++);
            }
            if (spec.conversionChar != '%') {
                used.add(spec.parameterIndex != null ? spec.parameterIndex - 1 : current);
            }
            if (spec.vectorFlag && spec.separatorArgIndex != null) {
                used.add(spec.separatorArgIndex - 1);
            }
        }

        for (int index : used) {
            if (index >= 0 && index < list.size()
                    && list.elements.get(index) instanceof RuntimeScalar scalar
                    && scalar.isTainted()) {
                return true;
            }
        }
        return false;
    }

    private static int formattedValueIndex(FormatSpecifier spec, int argIndex) {
        if (spec.parameterIndex != null) {
            return spec.parameterIndex - 1;
        }
        int valueIndex = argIndex;
        if (spec.widthFromArg && spec.widthArgIndex == null) valueIndex++;
        if (spec.precisionFromArg && spec.precisionArgIndex == null) valueIndex++;
        return valueIndex;
    }

    private static void handlePercentN(FormatSpecifier spec,
                                       RuntimeList list, int argIndex, int charsWritten) {
        int targetIndex = spec.parameterIndex != null ? spec.parameterIndex - 1 : argIndex;
        if (targetIndex >= list.size()) {
            // Missing argument for %n
            throw new PerlCompilerException("Missing argument for %n in sprintf");
        }
        RuntimeScalar target = (RuntimeScalar) list.elements.get(targetIndex);

        // Check if it's a reference
        if (target.type == RuntimeScalarType.REFERENCE) {
            // For references, dereference and modify
            RuntimeScalar deref = target.scalarDeref();
            if (deref != null) {
                deref.set(new RuntimeScalar(charsWritten));
            }
        } else {
            // For regular scalars, modify directly if not a constant
            // The set() method should handle the read-only check internally
            try {
                target.set(new RuntimeScalar(charsWritten));
            } catch (Exception e) {
                // Silently ignore if it's a read-only value
                // In Perl, %n with a constant just consumes the argument
            }
        }
    }

    /**
     * Process a single format specifier with tracking.
     */
    private static ProcessResult processFormatSpecifierTracked(
            FormatSpecifier spec,
            RuntimeList list,
            int sepArgIndex,
            SprintfValueFormatter formatter) {
        return processFormatSpecifierTracked(spec, list, sepArgIndex, formatter, false);
    }

    private static ProcessResult processFormatSpecifierTracked(
            FormatSpecifier spec,
            RuntimeList list,
            int sepArgIndex,
            SprintfValueFormatter formatter,
            boolean bytesMode) {
        String formatted = processFormatSpecifier(spec, list, sepArgIndex, formatter, -1, bytesMode);

        // Calculate max arg index used
        int maxUsed = -1;

        // Handle %% - literal percent sign
        if (spec.conversionChar == '%') {
            if (spec.widthFromArg) {
                // %*% consumes a width argument
                if (spec.widthArgIndex != null) {
                    maxUsed = Math.max(maxUsed, spec.widthArgIndex - 1);
                } else if (spec.parameterIndex == null) {
                    maxUsed = Math.max(maxUsed, sepArgIndex);
                }
            }
            return new ProcessResult(formatted, maxUsed);
        }

        // For invalid specifiers, don't track any arguments
        if (!spec.isValid) {
            return new ProcessResult(formatted, maxUsed);
        }

        // Special handling for %*v formats
        if (spec.vectorFlag && spec.widthFromArg && spec.raw.matches(".*\\*v.*")) {
            // %*v format - first arg is separator
            int currentIndex = sepArgIndex;

            // Track separator argument
            maxUsed = Math.max(maxUsed, currentIndex);
            currentIndex++;

            if (spec.precisionFromArg) {
                // %*v*d format - second arg is width
                maxUsed = Math.max(maxUsed, currentIndex);
                currentIndex++;
            }

            // Track value argument
            maxUsed = Math.max(maxUsed, currentIndex);

            return new ProcessResult(formatted, maxUsed);
        }

        // Track width argument if consumed
        if (spec.widthFromArg) {
            if (spec.widthArgIndex != null) {
                maxUsed = Math.max(maxUsed, spec.widthArgIndex - 1);
            } else {
                // Width from sequential position
                int widthPos = sepArgIndex;
                if (spec.parameterIndex != null) {
                    // For %2$*d, width comes from current sequential position
                    widthPos = sepArgIndex;
                }
                maxUsed = Math.max(maxUsed, widthPos);
            }
        }

        // Track precision argument if consumed
        if (spec.precisionFromArg) {
            if (spec.precisionArgIndex != null) {
                maxUsed = Math.max(maxUsed, spec.precisionArgIndex - 1);
            } else {
                // Precision from sequential position
                int precPos = sepArgIndex;
                if (spec.widthFromArg && spec.widthArgIndex == null) {
                    precPos++;  // After width
                }
                if (spec.parameterIndex != null && !spec.widthFromArg) {
                    // For %2$.*d, precision comes from current sequential position
                    precPos = sepArgIndex;
                }
                maxUsed = Math.max(maxUsed, precPos);
            }
        }

        // Track value argument
        if (spec.parameterIndex != null) {
            maxUsed = Math.max(maxUsed, spec.parameterIndex - 1);
        } else {
            int valuePos = sepArgIndex;
            if (spec.widthFromArg && spec.widthArgIndex == null) valuePos++;
            if (spec.precisionFromArg && spec.precisionArgIndex == null) valuePos++;
            maxUsed = Math.max(maxUsed, valuePos);
        }

        return new ProcessResult(formatted, maxUsed);
    }

    /**
     * Process a single format specifier.
     *
     * @param spec            The parsed format specifier
     * @param list            The argument list
     * @param sepArgIndex     Current argument index
     * @param formatter       The value formatter instance
     * @param maxArgIndexUsed Maximum argument index used so far (for tracking)
     * @return The formatted string
     */
    private static String processFormatSpecifier(
            FormatSpecifier spec,
            RuntimeList list,
            int sepArgIndex,
            SprintfValueFormatter formatter,
            int maxArgIndexUsed,
            boolean bytesMode) {

        // Handle invalid specifiers FIRST (before %% check)
        if (!spec.isValid) {
            return handleInvalidSpecifier(spec);
        }

        // Handle %% - literal percent sign
        if (spec.conversionChar == '%') {
            if (spec.widthFromArg) {
                FormatArguments args = extractFormatArguments(spec, list, sepArgIndex);
                // Consume the width argument but still return %
            }
            return "%";
        }

        // Check if conversion character is missing
        if (spec.conversionChar == '\0') {
            return handleInvalidSpecifier(spec);
        }

        // Process width, precision, and value arguments
        FormatArguments args = extractFormatArguments(spec, list, sepArgIndex);

        // Check for missing value argument
        if (args.valueArgIndex >= list.size()) {
            return handleMissingArgument(spec, args);
        }

        // Get the value to format
        RuntimeScalar value = (RuntimeScalar) list.elements.get(args.valueArgIndex);

        // Special handling for %*v formats where * is the separator
        if (spec.vectorFlag) {
            // Check if we have a separator argument index
            if (spec.separatorArgIndex != null) {
                // Get separator from the specified argument
                String separator = ".";
                int sepIndex = spec.separatorArgIndex - 1;
                if (sepIndex < list.size()) {
                    separator = list.elements.get(sepIndex).toString();
                }

                if (bytesMode) {
                    return formatter.formatVectorStringBytes(value, spec.flags, args.width,
                            args.precision, spec.conversionChar, separator);
                }
                return formatter.formatVectorString(value, spec.flags, args.width,
                        args.precision, spec.conversionChar, separator);
            } else if (spec.widthFromArg && spec.raw.matches(".*\\*v.*")) {
                // %*v format - * is for separator
                String separator = ".";

                if (sepArgIndex < list.size()) {
                    separator = list.elements.get(sepArgIndex).toString();
                }

                int actualWidth = 0;
                int valueIndex;

                if (spec.precisionFromArg) {
                    // %*v*d format - second * is for width
                    int widthArgIndex = sepArgIndex + 1;
                    if (widthArgIndex < list.size()) {
                        actualWidth = ((RuntimeScalar) list.elements.get(widthArgIndex)).getInt();
                    }
                    valueIndex = widthArgIndex + 1;
                } else {
                    // %*vd or %*v2d format
                    actualWidth = spec.width != null ? spec.width : 0;
                    valueIndex = sepArgIndex + 1;
                }

                if (valueIndex >= list.size()) {
                    return handleMissingArgument(spec, args);
                }
                value = (RuntimeScalar) list.elements.get(valueIndex);

                if (bytesMode) {
                    return formatter.formatVectorStringBytes(value, spec.flags, actualWidth,
                            args.precision, spec.conversionChar, separator);
                }
                return formatter.formatVectorString(value, spec.flags, actualWidth,
                        args.precision, spec.conversionChar, separator);
            } else if (spec.widthFromArg) {
                // %v*d format - * is for width, not separator
                // Use default separator and get width from args
                if (bytesMode) {
                    return formatter.formatVectorStringBytes(value, spec.flags, args.width,
                            args.precision, spec.conversionChar);
                }
                return formatter.formatVectorString(value, spec.flags, args.width,
                        args.precision, spec.conversionChar);
            } else {
                // Regular vector format
                if (bytesMode) {
                    return formatter.formatVectorStringBytes(value, spec.flags, args.width,
                            args.precision, spec.conversionChar);
                }
                return formatter.formatVectorString(value, spec.flags, args.width,
                        args.precision, spec.conversionChar);
            }
        } else {
            // Non-vector format
            return formatter.formatValue(value, spec.flags, args.width,
                    args.precision, spec.conversionChar);
        }
    }

    /**
     * Process without tracking (for compatibility).
     */
    private static String processFormatSpecifier(
            FormatSpecifier spec,
            RuntimeList list,
            int sepArgIndex,
            SprintfValueFormatter formatter) {
        return processFormatSpecifier(spec, list, sepArgIndex, formatter, -1, false);
    }

    private static String processFormatSpecifier(
            FormatSpecifier spec,
            RuntimeList list,
            int sepArgIndex,
            SprintfValueFormatter formatter,
            int maxArgIndexUsed) {
        return processFormatSpecifier(spec, list, sepArgIndex, formatter, maxArgIndexUsed, false);
    }

    /**
     * Extract width, precision, and value index from the format specifier.
     */
    private static FormatArguments extractFormatArguments(
            FormatSpecifier spec,
            RuntimeList list,
            int argIndex) {

        FormatArguments args = new FormatArguments();
        int currentArgIndex = argIndex;

        // Process width
        if (spec.widthFromArg) {
            int widthArgIndex;
            if (spec.widthArgIndex != null) {
                // Explicit index like %*2$d - positional parameter
                widthArgIndex = spec.widthArgIndex - 1;
                // DON'T increment currentArgIndex or consumedArgs for positional
                // because it's not consuming from the sequential stream
            } else if (spec.parameterIndex != null) {
                // When we have %2$*d, the width comes from the current position
                widthArgIndex = currentArgIndex;
                currentArgIndex++;
                args.consumedArgs++;
            } else {
                // Regular %*d - width comes from current position
                widthArgIndex = currentArgIndex;
                currentArgIndex++;
                args.consumedArgs++;
            }

            if (widthArgIndex < list.size()) {
                BigInteger widthValue = ((RuntimeScalar) list.elements.get(widthArgIndex)).getSignedBigint();

                // Check for overflow when converting to int
                if (widthValue.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0
                        || widthValue.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) <= 0) {
                    throw new PerlCompilerException("Integer overflow in format string for sprintf ");
                }

                args.width = widthValue.intValue();
                if (args.width < 0) {
                    spec.flags += "-";
                    args.width = -args.width;
                    // After negation, check again for overflow
                    if (args.width < 0 || args.width > MAX_PRACTICAL_FORMAT_WIDTH) {
                        throw new PerlCompilerException("Integer overflow in format string for sprintf ");
                    }
                } else if (args.width > MAX_PRACTICAL_FORMAT_WIDTH) {
                    throw new PerlCompilerException("Integer overflow in format string for sprintf ");
                }
            } else {
                WarnDie.warnWithCategory(new RuntimeScalar("Missing argument in sprintf"),
                        new RuntimeScalar(""), "printf");
            }
        } else if (spec.width != null) {
            args.width = spec.width;
        }

        // Process precision (similar logic)
        if (spec.precisionFromArg) {
            int precArgIndex;
            if (spec.precisionArgIndex != null) {
                // Explicit index like %.*2$d - positional parameter
                precArgIndex = spec.precisionArgIndex - 1;
                // DON'T increment currentArgIndex or consumedArgs for positional
            } else if (spec.parameterIndex != null) {
                // When we have %2$.*d, precision comes from current position
                precArgIndex = currentArgIndex;
                currentArgIndex++;
                args.consumedArgs++;
            } else {
                // Regular %.*d - precision comes from current position
                precArgIndex = currentArgIndex;
                currentArgIndex++;
                args.consumedArgs++;
            }

            if (precArgIndex < list.size()) {
                BigInteger precisionValue = ((RuntimeScalar) list.elements.get(precArgIndex)).getSignedBigint();

                // Check for overflow - including extreme negative values
                if (precisionValue.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0
                        || precisionValue.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) <= 0) {
                    throw new PerlCompilerException("Integer overflow in format string for sprintf ");
                }

                args.precision = precisionValue.intValue();
                if (args.precision < 0) {
                    // For precision, check if negating would cause issues
                    if (args.precision < -MAX_PRACTICAL_PRECISION) {
                        throw new PerlCompilerException("Integer overflow in format string for sprintf ");
                    }
                    args.precision = -1;  // Negative precision is ignored
                } else if (args.precision > MAX_PRACTICAL_PRECISION) {
                    throw new PerlCompilerException("Integer overflow in format string for sprintf ");
                }
            } else {
                WarnDie.warnWithCategory(new RuntimeScalar("Missing argument in sprintf"),
                        new RuntimeScalar(""), "printf");
            }
        } else if (spec.precision != null) {
            args.precision = spec.precision;
        }

        // Determine value argument index
        if (spec.parameterIndex != null) {
            args.valueArgIndex = spec.parameterIndex - 1;
        } else {
            args.valueArgIndex = argIndex + args.consumedArgs;
        }

        return args;
    }

    /**
     * Determine the actual argument index for width/precision arguments.
     */
    private static int determineArgIndex(Integer specifiedIndex,
                                         Integer parameterIndex, int currentArgIndex) {
        if (specifiedIndex != null) {
            return specifiedIndex - 1;  // Convert to 0-based
        } else if (parameterIndex != null) {
            return currentArgIndex;  // Use current position
        } else {
            return currentArgIndex;
        }
    }

    /**
     * Update argument index after processing a format specifier.
     */
    private static int updateArgIndex(FormatSpecifier spec,
                                      int currentIndex) {
        int consumed = 1;  // The value argument

        if (spec.widthFromArg && spec.widthArgIndex == null) {
            consumed++;
        }
        if (spec.precisionFromArg && spec.precisionArgIndex == null) {
            consumed++;
        }

        return currentIndex + consumed;
    }

    /**
     * Handle invalid format specifiers.
     */
    private static String handleInvalidSpecifier(FormatSpecifier spec) {
        //

        String formatOnly = spec.raw;
        String trailing = "";

        // Check for trailing non-format characters
        if (spec.errorMessage != null && spec.errorMessage.equals("INVALID")) {
            // Find where the actual format ends
            int formatEnd = spec.raw.length();
            for (int i = 1; i < spec.raw.length(); i++) {
                char c = spec.raw.charAt(i);
                if (Character.isLetter(c) && "diouxXeEfFgGaAbBcspn%".indexOf(c) == -1) {
                    formatEnd = i;
                    formatOnly = spec.raw.substring(0, formatEnd);
                    trailing = spec.raw.substring(formatEnd);
                    break;
                }
            }
        }

        // Generate warning
        if (spec.errorMessage != null) {
            String formatForWarning = spec.raw;
            if (spec.raw.contains(" ")) {
                int spaceIndex = spec.raw.indexOf(" ");
                formatForWarning = spec.raw.substring(0, spaceIndex + 1);
            }

            String warningMessage = "Invalid conversion in sprintf: \"" + formatForWarning + "\"";
            //
            WarnDie.warnWithCategory(new RuntimeScalar(warningMessage), new RuntimeScalar(""), "printf");
        }

        // Don't consume any arguments for invalid specifiers
        //
        return formatOnly + trailing;
    }

    /**
     * Handle missing argument for a format specifier.
     */
    private static String handleMissingArgument(FormatSpecifier spec,
                                                FormatArguments args) {
        // Generate warning
        WarnDie.warnWithCategory(new RuntimeScalar("Missing argument in sprintf"), new RuntimeScalar(""), "printf");

        // Special handling for vector formats
        if (spec.vectorFlag) {
            return "";  // Vector formats with missing argument output nothing
            // The warning handler will add " MISSING" with space
        }

        // Return appropriate default value based on conversion type
        return switch (spec.conversionChar) {
            case 'f', 'F' -> {
                int prec = args.precision >= 0 ? args.precision : 6;
                yield String.format("%." + prec + "f", 0.0);
            }
            case 'g', 'G' -> "0";
            case 'd', 'i', 'u', 'o', 'x', 'X' -> {
                int digits = args.precision > 0 ? args.precision : 1;
                String zeros = "0".repeat(digits);
                if (args.width > zeros.length()) {
                    // Respect the '0' flag for zero-padding (e.g., %03d should produce "000", not "  0")
                    String padChar = spec.flags.contains("0") ? "0" : " ";
                    zeros = padChar.repeat(args.width - zeros.length()) + zeros;
                }
                yield zeros;
            }
            case 's' -> "";
            case 'c' -> "\0";
            default -> "";
        };
    }

    private static class ProcessResult {
        String formatted;
        int maxArgIndexUsed;

        ProcessResult(String formatted, int maxArgIndexUsed) {
            this.formatted = formatted;
            this.maxArgIndexUsed = maxArgIndexUsed;
        }
    }

    /**
     * Container for format arguments (width, precision, value index).
     */
    private static class FormatArguments {
        int width = 0;
        int precision = -1;
        int valueArgIndex;
        int consumedArgs = 0;
    }
}
