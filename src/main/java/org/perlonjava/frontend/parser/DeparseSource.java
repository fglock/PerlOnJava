package org.perlonjava.frontend.parser;

import org.perlonjava.frontend.analysis.CvOptree;
import org.perlonjava.frontend.astnode.AbstractNode;
import org.perlonjava.frontend.astnode.BinaryOperatorNode;
import org.perlonjava.frontend.astnode.IdentifierNode;
import org.perlonjava.frontend.astnode.ListNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.astnode.StringNode;
import org.perlonjava.frontend.lexer.LexerTokenType;
import org.perlonjava.runtime.runtimetypes.PerlRange;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.util.ArrayList;
import java.util.List;

/** Records canonical spellings whose meaning has already been resolved by the parser. */
final class DeparseSource {
    private static final String STRING_SPAN = "deparseStringSpan";
    private static final int MAX_EXPANDED_RANGE = 32;

    private record TokenSpan(int start, int end) {}

    private DeparseSource() {}

    static void noteStringSpan(Parser parser, StringNode literal, StringParser.ParsedString parsed) {
        if (parser.baseLineNumber <= 0) {
            literal.setAnnotation(STRING_SPAN, new TokenSpan(parsed.index, parsed.next));
        }
    }

    static void noteDiscardedCommaConstants(Parser parser, ListNode list) {
        if (parser.baseLineNumber > 0 || list.elements.size() < 2) return;
        for (Node operand : list.elements) {
            if (operand instanceof StringNode literal
                    && literal.getAnnotation(STRING_SPAN) instanceof TokenSpan span) {
                String original = TokenUtils.toText(parser.tokens, span.start, span.end - 1);
                CvOptree.clearSourceEdits(literal);
                CvOptree.attachSourceEdits(literal,
                        new CvOptree.TokenEdit(span.start, original, null, true));
            }
        }
    }

    static void noteEscapedDoubleQuotedLiteral(Parser parser, StringNode literal,
                                               StringParser.ParsedString parsed, String operator) {
        if (parser.baseLineNumber > 0) return;
        String value = literal.value;
        if (value.indexOf('"') < 0 || value.chars().noneMatch(DeparseSource::isEscapedWhitespace)
                || value.chars().anyMatch(ch -> !isEscapedWhitespace(ch)
                        && (ch < ' ' || ch > '~' || ch == '[' || ch == ']'
                            || ch == '$' || ch == '@' || ch == '\\'))) return;
        int start = operator.equals("qq") ? lastNonSpace(parser, parsed.index) : parsed.index;
        if (!canRecord(parser, start, operator)) return;
        String replacement = "qq[" + value.replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "]";
        CvOptree.attachSourceEdits(literal, edit(parser, start, parsed.next, replacement));
    }

    private static boolean isEscapedWhitespace(int value) {
        return value == '\n' || value == '\r' || value == '\t';
    }

    static void noteAssignment(Parser parser, BinaryOperatorNode assignment, int operatorToken) {
        if (!canRecord(parser, operatorToken, "=")) return;
        int previous = lastNonSpace(parser, operatorToken);
        int start = previous + 1;
        int end = operatorToken + 1;
        while (end < parser.tokens.size() && isHorizontalSpace(parser, end)) end++;

        if (assignment.left instanceof OperatorNode declaration && declaration.operator.equals("my")
                && declaration.operand instanceof OperatorNode aggregate
                && isAggregate(aggregate) && aggregate.operand instanceof IdentifierNode name
                && tokenIs(parser, previous, name.name) && tokenIs(parser, previous - 1, aggregate.operator)) {
            int keyword = lastNonSpace(parser, previous - 1);
            if (tokenIs(parser, keyword, "my")) {
                CvOptree.attachSourceEdits(assignment,
                        edit(parser, keyword, previous - 1, "my("),
                        edit(parser, start, end, ") = "));
                noteListRanges(parser, assignment.right, false);
                return;
            }
        }

        String before = TokenUtils.toText(parser.tokens, start, end - 1);
        if (!before.equals(" = ")) {
            CvOptree.attachSourceEdits(assignment, new CvOptree.TokenEdit(start, before, " = "));
        }
        if (isListTarget(assignment.left)) {
            noteListRanges(parser, assignment.right, false);
        }
    }

    static void noteImplicitArrayBuiltin(Parser parser, OperatorNode builtin, int argumentToken) {
        int operatorToken = lastNonSpace(parser, argumentToken);
        if (canRecord(parser, operatorToken, builtin.operator)) {
            CvOptree.attachSourceEdits(builtin, new CvOptree.TokenEdit(
                    operatorToken, builtin.operator, builtin.operator + "()"));
        }
    }

    static void noteJoin(Parser parser, BinaryOperatorNode node, int operatorToken, int firstArg, int end) {
        if (!canRecord(parser, operatorToken, "join") || tokenIs(parser, firstArg, "(")) return;
        int lastArgument = lastNonSpace(parser, end);
        if (lastArgument < firstArg || lastArgument + 1 >= parser.tokens.size()) return;
        // The enclosing punctuation remains owned by the caller.
        CvOptree.attachSourceEdits(node, edit(parser, operatorToken, firstArg, "join("),
                new CvOptree.TokenEdit(lastArgument + 1, "", ")"));
    }

    static void noteStatementBoundary(Parser parser, AbstractNode statement, int previous, int start) {
        if (parser.baseLineNumber > 0 || previous < 0 || start <= previous) return;
        int separator = lastNonSpace(parser, start);
        if (!tokenIs(parser, separator, ";") || separator < previous) return;
        String whitespace = TokenUtils.toText(parser.tokens, separator + 1, start - 1);
        if (whitespace.indexOf('\n') >= 0 || whitespace.indexOf('\r') >= 0) return;
        String indent = TokenUtils.toText(parser.tokens, lastNonSpace(parser, previous) + 1, previous - 1);
        CvOptree.attachSourceEdits(statement, new CvOptree.TokenEdit(
                separator + 1, whitespace, "\n" + indent));
    }

    private static boolean isListTarget(Node node) {
        if (node instanceof ListNode) return true;
        if (!(node instanceof OperatorNode operator)) return false;
        if (isAggregate(operator)) return true;
        return switch (operator.operator) {
            case "my", "our", "local" -> isListTarget(operator.operand);
            default -> false;
        };
    }

    private static boolean isAggregate(OperatorNode operator) {
        return operator.operator.equals("@") || operator.operator.equals("%");
    }

    private static void noteListRanges(Parser parser, Node node, boolean enclosed) {
        if (node instanceof ListNode list) {
            boolean singleEnclosed = list.parenthesized && list.elements.size() == 1;
            for (Node element : list.elements) {
                noteListRanges(parser, element, singleEnclosed);
            }
            return;
        }
        if (!(node instanceof BinaryOperatorNode range)
                || !range.operator.equals("..") || !(range.left instanceof StringNode first)
                || !(range.right instanceof StringNode last)
                || !(first.getAnnotation(STRING_SPAN) instanceof TokenSpan firstSpan)
                || !(last.getAnnotation(STRING_SPAN) instanceof TokenSpan lastSpan)
                || !first.value.matches("[A-Za-z][A-Za-z0-9]*")
                || !last.value.matches("[A-Za-z][A-Za-z0-9]*")) return;

        List<String> values = new ArrayList<>();
        for (RuntimeScalar value : new PerlRange(new RuntimeScalar(first.value), new RuntimeScalar(last.value))) {
            if (values.size() == MAX_EXPANDED_RANGE) return;
            values.add("'" + value + "'");
        }
        String expanded = String.join(", ", values);
        if (!enclosed) expanded = "(" + expanded + ")";
        CvOptree.clearSourceEdits(first);
        CvOptree.clearSourceEdits(last);
        CvOptree.attachSourceEdits(range, edit(parser, firstSpan.start, lastSpan.end, expanded));
    }

    private static CvOptree.TokenEdit edit(Parser parser, int start, int end, String replacement) {
        return new CvOptree.TokenEdit(start, TokenUtils.toText(parser.tokens, start, end - 1), replacement);
    }

    private static int lastNonSpace(Parser parser, int before) {
        int token = before - 1;
        while (token >= 0 && isHorizontalSpace(parser, token)) token--;
        return token;
    }

    private static boolean canRecord(Parser parser, int token, String expected) {
        return parser.baseLineNumber <= 0 && tokenIs(parser, token, expected);
    }

    private static boolean isHorizontalSpace(Parser parser, int index) {
        return parser.tokens.get(index).type == LexerTokenType.WHITESPACE;
    }

    private static boolean tokenIs(Parser parser, int index, String expected) {
        return index >= 0 && index < parser.tokens.size() && parser.tokens.get(index).text.equals(expected);
    }
}
