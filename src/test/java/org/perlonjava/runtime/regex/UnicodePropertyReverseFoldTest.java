package org.perlonjava.runtime.regex;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("unit")
class UnicodePropertyReverseFoldTest {
    private static final RegexFlags FLAGS = RegexFlags.fromModifiers("", "");

    @Test
    void propertyClassSequenceDoesNotExpandAFullFoldAcrossClassBoundaries() {
        JoniRegexPattern sensitive = new JoniRegexPattern(
                "^\\p{Lu}\\p{Ll}$", FLAGS);
        assertFalse(sensitive.matcher("ssp", List.of()).find());
        assertTrue(sensitive.matcher("Pa", List.of()).find());

        JoniRegexPattern insensitive = new JoniRegexPattern(
                "(?i:^\\p{Lu}\\p{Ll}$)", FLAGS);
        assertFalse(insensitive.matcher("ssp", List.of()).find());
        assertTrue(insensitive.matcher("pa", List.of()).find());
        assertTrue(insensitive.matcher("\u00dfp", List.of()).find());
    }
}
