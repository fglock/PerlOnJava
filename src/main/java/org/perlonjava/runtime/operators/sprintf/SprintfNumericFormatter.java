package org.perlonjava.runtime.operators.sprintf;

import org.perlonjava.runtime.runtimetypes.PerlCompilerException;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.RuntimeScalarType;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/**
 * Handles numeric formatting for sprintf operations.
 *
 * <p>This class contains all the logic for formatting numeric values including:
 * <ul>
 *   <li>Integers (decimal, octal, hexadecimal, binary)</li>
 *   <li>Floating-point numbers (fixed, exponential, general)</li>
 *   <li>Special values (NaN, Infinity)</li>
 *   <li>Unsigned integers</li>
 * </ul>
 *
 * <p>The formatter handles various format flags and modifiers according to
 * Perl's sprintf semantics, including sign handling, alternate forms,
 * zero-padding, and precision.
 */
public class SprintfNumericFormatter {

    /**
     * Format special floating-point values (NaN, Inf).
     *
     * <p>Special values are formatted as:
     * <ul>
     *   <li>NaN for Not-a-Number</li>
     *   <li>Inf for positive infinity</li>
     *   <li>-Inf for negative infinity</li>
     * </ul>
     *
     * @param value      The double value to check and format
     * @param flags      Format flags (may include + for sign)
     * @param width      Field width for padding
     * @param conversion The conversion character (throws error for 'c')
     * @return The formatted special value string
     * @throws PerlCompilerException if trying to format special value with %c
     */
    public String formatSpecialValue(double value, String flags, int width, char conversion) {
        String result = Double.isNaN(value) ? "NaN" : (value > 0 ? "Inf" : "-Inf");

        // Special values with %c should throw an error
        if (conversion == 'c') {
            throw new PerlCompilerException("Cannot printf " + result + " with 'c'");
        }

        // Apply + flag for positive infinity
        if (flags.contains("+") && result.equals("Inf")) {
            result = "+" + result;
        }

        // Apply width formatting
        return SprintfPaddingHelper.applyWidth(result, width, flags);
    }

    /**
     * Format an integer value with specified base and flags.
     *
     * <p>This method handles the core integer formatting logic for all bases.
     * It applies precision (minimum digits), prefix (0 for octal, 0x for hex),
     * sign handling, and width formatting.
     *
     * @param value     The integer value to format
     * @param flags     Format flags (-, +, space, #, 0)
     * @param width     Field width
     * @param precision Precision (minimum digits)
     * @param base      Numeric base (8, 10, 16)
     * @param usePrefix Whether to use prefix (0 for octal, 0x for hex)
     * @return The formatted string
     */
    public String formatInteger(long value, String flags, int width, int precision,
                                int base, boolean usePrefix) {
        String result;
        boolean negative = value < 0 && base == 10;
        long absValue = negative && value != Long.MIN_VALUE ? -value : value;

        // For non-decimal bases, treat as unsigned
        if (base != 10 && value < 0) {
            // Convert to unsigned representation
            result = switch (base) {
                case 8 -> Long.toOctalString(value);
                case 16 -> Long.toHexString(value);
                default -> Long.toString(absValue, base);
            };
        } else {
            // Convert to string in the specified base
            if (negative && value == Long.MIN_VALUE) {
                result = "9223372036854775808";
            } else {
                result = switch (base) {
                    case 8 -> Long.toOctalString(absValue);
                    case 16 -> Long.toHexString(absValue);
                    default -> Long.toString(absValue);
                };
            }
        }

        // Store original flags
        String originalFlags = flags;

        // Apply precision FIRST
        if (precision >= 0) {
            if (precision == 0 && value == 0) {
                result = "";
                if (usePrefix && base == 8) {
                    result = "0";
                }
            } else if (result.length() < precision) {
                result = SprintfPaddingHelper.padLeft(result, precision, '0');
            }
        }

        // Add prefix if needed
        if (usePrefix && value != 0 && !result.isEmpty()) {
            if (base == 8 && !result.startsWith("0")) {
                result = "0" + result;
            } else if (base == 16) {
                result = "0x" + result;
            }
        }

        // Add sign
        if (base == 10) {
            if (negative) {
                result = "-" + result;
            } else if (flags.contains("+")) {
                result = "+" + result;
            } else if (flags.contains(" ")) {
                result = " " + result;
            }
        }

        // Apply width - if precision was specified, ignore the '0' flag
        if (precision >= 0) {
            flags = flags.replace("0", "");
        }

        return SprintfPaddingHelper.applyWidth(result, width, flags);
    }

    /**
     * Format an unsigned integer value.
     *
     * <p>Treats the value as unsigned, using Long.toUnsignedString for conversion.
     * This is used for %u and %U format specifiers.
     *
     * @param value     The value to format as unsigned
     * @param flags     Format flags
     * @param width     Field width
     * @param precision Minimum digits
     * @return The formatted unsigned integer string
     */
    public String formatUnsigned(RuntimeScalar value, String flags, int width,
                                 int precision) {
        long longValue = value.getLong();
        String result = Long.toUnsignedString(longValue);

        // Apply precision (zero-padding)
        if (precision >= 0) {
            if (precision == 0 && longValue == 0) {
                result = "";
            } else if (result.length() < precision) {
                result = SprintfPaddingHelper.padLeft(result, precision, '0');
            }
        }

        // Apply width - if precision was specified, ignore the '0' flag
        if (precision >= 0) {
            String cleanFlags = flags.replace("0", "");
            return SprintfPaddingHelper.applyWidth(result, width, cleanFlags);
        }
        return SprintfPaddingHelper.applyWidth(result, width, flags);
    }

    /**
     * Format an octal value.
     *
     * <p>Formats the value in base 8. The + and space flags are removed
     * as they don't apply to octal formatting.
     *
     * @param value     The value to format as octal
     * @param flags     Format flags (+ and space are ignored)
     * @param width     Field width
     * @param precision Minimum digits
     * @return The formatted octal string
     */
    public String formatOctal(long value, String flags, int width, int precision) {
        // Remove + and space flags for octal (they don't apply)
        String cleanFlags = flags.replace("+", "").replace(" ", "");
        return formatInteger(value, cleanFlags, width, precision, 8, flags.contains("#"));
    }

    /**
     * Format a hexadecimal value.
     *
     * <p>Formats the value in base 16. The + and space flags are removed
     * as they don't apply to hexadecimal formatting. The uppercase parameter
     * determines whether to use uppercase letters (A-F) or lowercase (a-f).
     *
     * @param value     The value to format as hexadecimal
     * @param flags     Format flags (+ and space are ignored)
     * @param width     Field width
     * @param precision Minimum digits
     * @param uppercase Whether to use uppercase letters
     * @return The formatted hexadecimal string
     */
    public String formatHex(long value, String flags, int width, int precision, boolean uppercase) {
        // Remove + and space flags for hex
        String cleanFlags = flags.replace("+", "").replace(" ", "");
        String result = formatInteger(value, cleanFlags, width, precision, 16, flags.contains("#"));

        if (uppercase) {
            // Convert to uppercase, including the 0x prefix if present
            result = result.toUpperCase();
        }

        return result;
    }

    /**
     * Format a binary value.
     *
     * <p>Formats the value in base 2. The # flag adds a 0b or 0B prefix.
     *
     * @param value      The value to format as binary
     * @param flags      Format flags
     * @param width      Field width
     * @param precision  Minimum digits
     * @param conversion 'b' for lowercase prefix, 'B' for uppercase
     * @return The formatted binary string
     */
    public String formatBinary(long value, String flags, int width, int precision, char conversion) {
        String result;

        // For binary format, treat as unsigned
        if (value < 0) {
            result = Long.toBinaryString(value);
        } else {
            result = Long.toBinaryString(value);
        }

        // Apply precision (zero-padding)
        if (precision >= 0) {
            if (precision == 0 && value == 0) {
                result = "";
                // Note: # flag with binary does NOT show "0" (unlike octal)
            } else if (result.length() < precision) {
                result = SprintfPaddingHelper.padLeft(result, precision, '0');
            }
        }

        // Add prefix if needed
        if (flags.contains("#") && value != 0 && !result.isEmpty()) {
            String prefix = (conversion == 'B') ? "0B" : "0b";
            result = prefix + result;
        }

        // Apply width - if precision was specified, ignore the '0' flag
        if (precision >= 0) {
            String cleanFlags = flags.replace("0", "");
            return SprintfPaddingHelper.applyWidth(result, width, cleanFlags);
        }
        return SprintfPaddingHelper.applyWidth(result, width, flags);
    }

    /**
     * Format a floating-point value.
     *
     * <p>Handles all floating-point format conversions including:
     * <ul>
     *   <li>%f, %F - Fixed-point notation</li>
     *   <li>%e, %E - Exponential notation</li>
     *   <li>%g, %G - General format (chooses between f and e)</li>
     *   <li>%a, %A - Hexadecimal floating-point</li>
     * </ul>
     *
     * @param value      The floating-point value to format
     * @param flags      Format flags
     * @param width      Field width
     * @param precision  Decimal places (default 6 if not specified)
     * @param conversion The conversion character
     * @return The formatted floating-point string
     */
    public String formatFloatingPoint(double value, String flags, int width,
                                      int precision, char conversion) {
        int requestedPrecision = precision;
        if (precision < 0) {
            precision = 6;  // Default precision for floating point
        }

        // Handle special case of -0 flag combination which is invalid in Java
        String cleanFlags = flags.replace("-0", "-").replace("0-", "-");
        if (cleanFlags.contains("-") && cleanFlags.contains("0")) {
            cleanFlags = cleanFlags.replace("0", "");
        }
        // Perl lets '+' win when both sign flags are present. Java rejects
        // the combination before formatting the value.
        if (cleanFlags.contains("+")) {
            cleanFlags = cleanFlags.replace(" ", "");
        }

        // Java requires width when using - flag, but Perl doesn't
        // Add a minimal width if - flag is present but width is 0
        if (cleanFlags.contains("-") && width == 0) {
            width = 1;  // Minimal width to satisfy Java's formatter
        }

        // Special handling for %g to remove trailing zeros
        if ((conversion == 'g' || conversion == 'G')) {
            return formatGFloatingPoint(value, cleanFlags, width, precision, conversion);
        }

        if (conversion == 'a' || conversion == 'A') {
            return formatHexFloatingPoint(value, cleanFlags, width,
                    requestedPrecision, precision, conversion);
        }

        // Perl delegates decimal floating-point formatting to printf, whose
        // default IEEE-754 rounding mode is ties-to-even. Java Formatter uses
        // half-up for decimal conversions instead (for example, %.0f formats
        // 2.5 as 3), which changes real calculations at exact half-way values.
        // Format %f/%F from the exact binary double so both ordinary rounding
        // and exact ties agree with Perl.
        if ((conversion == 'f' || conversion == 'F') && Double.isFinite(value)) {
            return formatFixedPoint(value, cleanFlags, width, precision);
        }

        // Build format string for String.format
        StringBuilder format = new StringBuilder("%");
        if (cleanFlags.contains("-")) format.append("-");
        if (cleanFlags.contains("+")) format.append("+");
        if (cleanFlags.contains(" ")) format.append(" ");
        // Only append '0' flag if width > 0, otherwise Java's formatter treats it as invalid
        if (cleanFlags.contains("0") && width > 0) format.append("0");
        if (cleanFlags.contains("#")) format.append("#");

        if (width > 0) format.append(width);
        // An omitted precision for %a asks for enough hexadecimal digits to
        // represent the value. Supplying Java's usual floating default of six
        // loses that distinction.
        if ((conversion == 'a' || conversion == 'A') && requestedPrecision < 0) {
            format.append(conversion);
        } else {
            format.append(".").append(precision).append(conversion);
        }

        Object formatValue = value;
        if ((conversion == 'e' || conversion == 'E') && Double.isFinite(value) && value != 0.0) {
            // String.format(double) starts from the shortest decimal spelling,
            // so 0.355 is treated as an exact decimal tie and rounds up. Perl's
            // printf rounds the actual binary double. Round that exact value to
            // the requested significant digits before handing it to Formatter;
            // the remaining formatting then only supplies the exponent and
            // requested trailing zeros.
            formatValue = new BigDecimal(value)
                    .round(new MathContext(precision + 1, RoundingMode.HALF_EVEN));
        }
        String result = String.format(format.toString(), formatValue);
        // Perl uses 'Inf' instead of Java's 'Infinity'
        result = result.replace("INFINITY", "Inf").replace("Infinity", "Inf");
        // Perl's %F conversion does not uppercase the NaN spelling.
        result = result.replace("NAN", "NaN");
        return result;
    }

    private String formatFixedPoint(double value, String flags, int width, int precision) {
        boolean negative = Double.doubleToRawLongBits(value) < 0;
        BigDecimal magnitude = new BigDecimal(Math.abs(value));
        String result = magnitude.setScale(precision, RoundingMode.HALF_EVEN).toPlainString();

        if (precision == 0 && flags.contains("#")) {
            result += ".";
        }

        if (negative) {
            result = "-" + result;
        } else if (flags.contains("+")) {
            result = "+" + result;
        } else if (flags.contains(" ")) {
            result = " " + result;
        }

        return SprintfPaddingHelper.applyWidth(result, width, flags);
    }

    private String formatHexFloatingPoint(double value, String flags, int width,
                                          int requestedPrecision, int precision,
                                          char conversion) {
        StringBuilder format = new StringBuilder("%");
        if (flags.contains("+")) format.append('+');
        else if (flags.contains(" ")) format.append(' ');
        if (flags.contains("#")) format.append('#');
        if (requestedPrecision >= 0) {
            format.append('.').append(precision);
        }
        format.append(conversion);

        String result = String.format(format.toString(), value);
        result = result.replace("Infinity", "Inf");
        if (Double.isFinite(value)) {
            int exponent = Math.max(result.lastIndexOf('p'), result.lastIndexOf('P'));
            if (exponent >= 0 && exponent + 1 < result.length()
                    && result.charAt(exponent + 1) != '-'
                    && result.charAt(exponent + 1) != '+') {
                result = result.substring(0, exponent + 1) + "+"
                        + result.substring(exponent + 1);
            }

            if (requestedPrecision < 0 && exponent >= 2
                    && result.substring(0, exponent).endsWith(".0")) {
                int dot = exponent - 2;
                String replacement = flags.contains("#") ? "." : "";
                result = result.substring(0, dot) + replacement + result.substring(exponent);
            }
        }

        if (flags.contains("0") && !flags.contains("-")) {
            return SprintfPaddingHelper.applyZeroPadding(result, width);
        }
        return SprintfPaddingHelper.applyWidth(result, width, flags);
    }

    public String formatFloatingPoint(RuntimeScalar value, String flags, int width,
                                      int precision, char conversion) {
        if (conversion == 'g' || conversion == 'G') {
            String decimalResult = formatDecimalTextGFloatingPoint(value, flags, width, precision, conversion);
            if (decimalResult != null) {
                return decimalResult;
            }
        }

        return formatFloatingPoint(value.getDouble(), flags, width, precision, conversion);
    }

    /**
     * Special formatting for %g and %G conversions.
     *
     * <p>The %g format chooses between fixed and exponential notation based on
     * the magnitude and precision. It also removes trailing zeros unless the
     * # flag is specified. With the # flag, trailing zeros are kept and a
     * decimal point is always included.
     *
     * @param value      The value to format
     * @param flags      Format flags (# flag handled specially)
     * @param width      Field width
     * @param precision  Significant digits
     * @param conversion 'g' or 'G'
     * @return The formatted string
     */
    private String formatGFloatingPoint(double value, String flags, int width,
                                        int precision, char conversion) {
        boolean useAlternateForm = flags.contains("#");
        String cleanFlags = flags.replace("#", ""); // Remove # flag for Java's formatter

        // Java's Formatter first converts a double to its shortest decimal
        // spelling.  At precisions beyond a double's usual 17 significant
        // digits that loses the binary value which Perl exposes (for example,
        // %.54g of 0.3).  Start from the exact binary value in that case.
        if (precision > 17 && Double.isFinite(value) && value != 0.0) {
            BigDecimal exact = new BigDecimal(value)
                    .round(new MathContext(precision, RoundingMode.HALF_UP));
            int decimalExponent = exact.precision() - exact.scale() - 1;
            if (decimalExponent >= -4 && decimalExponent < precision) {
                String result = exact.toPlainString();
                if (!useAlternateForm) {
                    result = removeTrailingZeros(result);
                }
                if (value >= 0) {
                    if (cleanFlags.contains("+")) result = "+" + result;
                    else if (cleanFlags.contains(" ")) result = " " + result;
                }
                return SprintfPaddingHelper.applyWidth(result, width, cleanFlags);
            }
        }

        // Build the format string
        StringBuilder format = new StringBuilder("%");
        if (cleanFlags.contains("-")) format.append("-");
        if (cleanFlags.contains("+")) format.append("+");
        if (cleanFlags.contains(" ")) format.append(" ");
        // Only append '0' flag if width > 0, otherwise Java's formatter treats it as invalid
        if (cleanFlags.contains("0") && width > 0) format.append("0");

        if (width > 0) format.append(width);
        format.append(".").append(precision).append(conversion);

        String result = String.format(format.toString(), value);
        result = result.replace("Infinity", "Inf");

        // Handle the # flag behavior for %g
        if (useAlternateForm) {
            // With #, we keep trailing zeros and ensure decimal point
            result = ensureAlternateForm(result, precision);
        } else {
            // Without # flag, remove trailing zeros for %g (normal behavior)
            result = removeTrailingZeros(result);
        }

        return result;
    }

    /**
     * Ensure alternate form formatting for %g with # flag.
     *
     * <p>This method ensures that:
     * <ul>
     *   <li>A decimal point is always present</li>
     *   <li>Trailing zeros are added to match the precision</li>
     * </ul>
     *
     * @param result    The initial formatted string
     * @param precision The desired precision
     * @return The string with alternate form applied
     */
    private String ensureAlternateForm(String result, int precision) {
        // Check if result has 'e' or 'E' (exponential notation)
        int eIndex = result.indexOf('e');
        if (eIndex == -1) eIndex = result.indexOf('E');

        if (eIndex != -1) {
            // Exponential notation - ensure decimal point before 'e'
            String mantissa = result.substring(0, eIndex);
            String exponent = result.substring(eIndex);

            if (!mantissa.contains(".")) {
                // Add decimal point and zeros
                mantissa += ".";
                // Add zeros to match precision
                int digitCount = mantissa.replaceAll("[^0-9]", "").length();
                if (digitCount < precision) {
                    mantissa += "0".repeat(precision - digitCount);
                }
            } else {
                // Ensure we have enough decimal places
                int totalDigits = mantissa.replaceAll("[^0-9]", "").length();
                if (totalDigits < precision) {
                    mantissa += "0".repeat(precision - totalDigits);
                }
            }
            result = mantissa + exponent;
        } else {
            // Regular notation
            if (!result.contains(".")) {
                // Add decimal point
                result += ".";
            }

            // Count significant digits
            String cleanResult = result.replaceAll("[^0-9.]", ""); // Remove sign
            int significantDigits = cleanResult.replace(".", "").length();

            // Add trailing zeros to reach precision
            if (significantDigits < precision) {
                result += "0".repeat(precision - significantDigits);
            }
        }

        return result;
    }

    /**
     * Remove trailing zeros from a formatted floating-point number.
     *
     * <p>This is the normal behavior for %g format without the # flag.
     * Trailing zeros after the decimal point are removed, and the decimal
     * point itself is removed if no fractional part remains.
     *
     * @param result The formatted string
     * @return The string with trailing zeros removed
     */
    private String removeTrailingZeros(String result) {
        // Handle exponential notation separately
        int eIndex = result.toLowerCase().indexOf('e');

        if (eIndex != -1) {
            // Split into mantissa and exponent
            String mantissa = result.substring(0, eIndex);
            String exponent = result.substring(eIndex);

            // Remove trailing zeros from mantissa only
            mantissa = mantissa.replaceAll("(\\.\\d*?)0+$", "$1");
            // Remove trailing decimal point if no fractional part
            mantissa = mantissa.replaceAll("\\.$", "");

            return mantissa + exponent;
        } else {
            // Non-exponential: remove trailing zeros and decimal point
            result = result.replaceAll("(\\.\\d*?)0+$", "$1");
            result = result.replaceAll("\\.$", "");
            return result;
        }
    }

    private String formatDecimalTextGFloatingPoint(RuntimeScalar value, String flags, int width,
                                                   int precision, char conversion) {
        int effectivePrecision = precision < 0 ? 6 : precision;
        if (effectivePrecision == 0) {
            effectivePrecision = 1;
        }

        String decimalText = value.numericLiteralText;
        if (decimalText == null && (value.type == RuntimeScalarType.STRING || value.type == RuntimeScalarType.BYTE_STRING)) {
            decimalText = value.toString();
        }
        if (decimalText == null) {
            return null;
        }

        String normalized = decimalText.trim().replace("_", "");
        if (normalized.isEmpty()) {
            return null;
        }

        int sourceSignificantDigits = countSignificantDigits(normalized);
        if (sourceSignificantDigits < 16 || sourceSignificantDigits < effectivePrecision) {
            return null;
        }

        BigDecimal decimalValue;
        try {
            decimalValue = new BigDecimal(normalized);
        } catch (NumberFormatException e) {
            return null;
        }
        if (decimalValue.signum() == 0) {
            return null;
        }

        BigDecimal rounded = decimalValue.round(new MathContext(effectivePrecision, RoundingMode.HALF_UP));
        String result = formatRoundedBigDecimalG(rounded.abs(), flags.contains("#"), effectivePrecision, conversion);
        if (rounded.signum() < 0) {
            result = "-" + result;
        } else if (flags.contains("+")) {
            result = "+" + result;
        } else if (flags.contains(" ")) {
            result = " " + result;
        }

        return SprintfPaddingHelper.applyWidth(result, width, flags);
    }

    private int countSignificantDigits(String decimalText) {
        String coefficient = decimalText;
        int exponentIndex = Math.max(coefficient.indexOf('e'), coefficient.indexOf('E'));
        if (exponentIndex >= 0) {
            coefficient = coefficient.substring(0, exponentIndex);
        }
        if (coefficient.startsWith("+") || coefficient.startsWith("-")) {
            coefficient = coefficient.substring(1);
        }

        String digits = coefficient.replace(".", "").replaceFirst("^0+", "");
        return digits.isEmpty() ? 1 : digits.length();
    }

    private String formatRoundedBigDecimalG(BigDecimal value, boolean alternateForm,
                                            int precision, char conversion) {
        int exponent = adjustedExponent(value);
        boolean exponential = exponent < -4 || exponent >= precision;
        String result;

        if (exponential) {
            String digits = value.unscaledValue().abs().toString();
            if (alternateForm && digits.length() < precision) {
                digits = digits + "0".repeat(precision - digits.length());
            }

            String mantissa;
            if (digits.length() == 1) {
                mantissa = digits;
            } else {
                mantissa = digits.charAt(0) + "." + digits.substring(1);
            }

            if (alternateForm && !mantissa.contains(".")) {
                mantissa += ".";
            }
            if (!alternateForm) {
                mantissa = stripTrailingFractionZeros(mantissa);
            }

            String exponentMarker = conversion == 'G' ? "E" : "e";
            String exponentSign = exponent >= 0 ? "+" : "-";
            String exponentDigits = String.format("%02d", Math.abs(exponent));
            result = mantissa + exponentMarker + exponentSign + exponentDigits;
        } else {
            int decimalPlaces = Math.max(0, precision - (exponent + 1));
            result = value.setScale(decimalPlaces, RoundingMode.UNNECESSARY).toPlainString();
            if (!alternateForm) {
                result = stripTrailingFractionZeros(result);
            } else if (!result.contains(".")) {
                result += ".";
            }
        }

        return result;
    }

    private int adjustedExponent(BigDecimal value) {
        return value.precision() - value.scale() - 1;
    }

    private String stripTrailingFractionZeros(String result) {
        if (!result.contains(".")) {
            return result;
        }
        result = result.replaceAll("(\\.\\d*?)0+$", "$1");
        return result.replaceAll("\\.$", "");
    }
}
