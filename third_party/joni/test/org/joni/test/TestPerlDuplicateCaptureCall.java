/*
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to
 * use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies
 * of the Software, and to permit persons to whom the Software is furnished to do
 * so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package org.joni.test;

import static org.joni.constants.SyntaxProperties.ALLOW_MULTIPLEX_DEFINITION_NAME_CALL;
import static org.joni.constants.SyntaxProperties.OP2_OPTION_PERL;
import static org.joni.constants.SyntaxProperties.OP2_OPTION_RUBY;
import static org.junit.Assert.assertEquals;

import java.nio.charset.StandardCharsets;

import org.jcodings.specific.UTF8Encoding;
import org.joni.Matcher;
import org.joni.Option;
import org.joni.Regex;
import org.joni.Region;
import org.joni.Syntax;
import org.junit.Test;

public class TestPerlDuplicateCaptureCall {
    private static final Syntax SYNTAX = new Syntax(
            "PERLONJAVA", Syntax.RUBY.op,
            (Syntax.RUBY.op2 & ~OP2_OPTION_RUBY) | OP2_OPTION_PERL,
            Syntax.RUBY.op3,
            Syntax.RUBY.behavior | ALLOW_MULTIPLEX_DEFINITION_NAME_CALL,
            Syntax.RUBY.options, Syntax.RUBY.metaCharTable);

    private static Matcher matcher(String source, String subject) {
        byte[] pattern = source.getBytes(StandardCharsets.UTF_8);
        byte[] bytes = subject.getBytes(StandardCharsets.UTF_8);
        return new Regex(pattern, 0, pattern.length,
                Option.CAPTURE_GROUP, UTF8Encoding.INSTANCE, SYNTAX).matcher(bytes);
    }

    private static void assertSpan(Region region, int group, int begin, int end) {
        assertEquals(begin, region.getBeg(group));
        assertEquals(end, region.getEnd(group));
    }

    @Test
    public void preservesAnOpenDuplicateCaptureAroundTheCall() {
        String pattern = "\\A(?(DEFINE)(?<a>a))(?:(?<x>(?&a))|(?<x>b))\\z";

        Matcher first = matcher(pattern, "a");
        assertEquals(0, first.search(0, 1, Option.NONE));
        assertSpan(first.getRegion(), 1, -1, -1);
        assertSpan(first.getRegion(), 2, 0, 1);
        assertSpan(first.getRegion(), 3, -1, -1);

        Matcher second = matcher(pattern, "b");
        assertEquals(0, second.search(0, 1, Option.NONE));
        assertSpan(second.getRegion(), 1, -1, -1);
        assertSpan(second.getRegion(), 2, -1, -1);
        assertSpan(second.getRegion(), 3, 0, 1);
        assertEquals(-1, matcher(pattern, "c").search(0, 1, Option.NONE));
    }

    @Test
    public void leavesCalleeOnlyDuplicateCapturesUnavailableToCallerBackreferences() {
        String pattern = "\\A(?(DEFINE)(?<a>(?<x>a)))(?&a)(?<x>b)?\\k<x>\\z";

        Matcher present = matcher(pattern, "abb");
        assertEquals(0, present.search(0, 3, Option.NONE));
        assertSpan(present.getRegion(), 2, -1, -1);
        assertSpan(present.getRegion(), 3, 1, 2);
        assertEquals(-1, matcher(pattern, "aa").search(0, 2, Option.NONE));
        assertEquals(-1, matcher(pattern, "aba").search(0, 3, Option.NONE));
    }
}
