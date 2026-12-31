package org.perlonjava.frontend.parser;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@Tag("unit")
class SafeSourceScannerTest {
    @Test
    void omitsOnlyVerifiedInertSpans() {
        String source = """
                my $text = qq{about open and $label};
                # chdir is text in the comment
                $text;
                """;
        String masked = SafeSourceScanner.maskText(source);
        assertEquals(source.length(), masked.length());
        assertFalse(masked.contains("open"));
        assertFalse(masked.contains("chdir"));
        assertEquals("my $text = qq", masked.substring(0, 13));
    }

    @Test
    void preservesOriginalSourceWhenSyntaxIsUncertain() {
        for (String source : new String[] {
                "my $text = q#open#; $text;",
                "my $text = qr{chdir}; $text;",
                "my $text = \"open ${1 + 2}\"; $text;",
                "my $text = \"open $values[0]\"; $text;",
                "my $text = \"open $package'array[0]\"; $text;",
                "my $text = <>; # chdir is text",
                "my $glob = *$name; # open is text",
                "use feature 'say'; my $text = 'chdir'; $text;",
                "my $text = method('open'); $text;",
                "my $text = 'open;"
        }) {
            assertEquals(source, SafeSourceScanner.maskText(source), source);
        }
    }
}
