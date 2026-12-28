package org.perlonjava.frontend.analysis;

import org.perlonjava.frontend.astnode.*;
import org.perlonjava.runtime.runtimetypes.ErrorMessageUtil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** A structural projection of a compiled CV's Perl operations, shared by both backends. */
public record CvOptree(List<Operation> operations, int start, boolean linear, long identityBase,
                       List<CaptureSource> captureSources, Map<Integer, CallSite> callSites,
                       Set<String> packageAliasCaptures, List<List<SourceEdit>> sourceEditGroups) {
    private static final AtomicLong NEXT_IDENTITY = new AtomicLong();
    private static final Map<Class<?>, CvOptree> COMPILED_TREES =
            Collections.synchronizedMap(new WeakHashMap<>());

    /** Links are one-based indices in the tree. Zero denotes the missing operation. */
    public record Operation(String name, String lexical, int privateFlags, int first,
                            int sibling, int next, int other, String file, int line) {}

    /** Source coordinates of a parsed identifier and its resolved lexical declaration. */
    public record LexicalOccurrence(String name, int token, int offsetInToken, int declarationToken) {}

    /** Character offset of a capture name within the source of the compiled CV. */
    public record CaptureSource(String name, int offset) {}

    /** A parser-confirmed replacement at an original source token. */
    public record TokenEdit(int token, String original, String replacement, boolean discardedConstant) {
        public TokenEdit(int token, String original, String replacement) {
            this(token, original, replacement, false);
        }
    }

    /** A source edit in the same character coordinates as a captured identifier. */
    public record SourceEdit(int offset, String original, String replacement, boolean discardedConstant) {}

    /** Attach a replacement to the AST node that established its meaning. */
    public static void attachSourceEdits(AbstractNode node, TokenEdit... edits) {
        TokenEdit[][] groups;
        if (node.getAnnotation("deparseSourceEdits") instanceof TokenEdit[][] previous) {
            groups = Arrays.copyOf(previous, previous.length + 1);
            groups[previous.length] = edits;
        } else {
            groups = new TokenEdit[][] {edits};
        }
        node.setAnnotation("deparseSourceEdits", groups);
    }

    /** A canonical enclosing span replaces the original child spellings. */
    public static void clearSourceEdits(AbstractNode node) {
        node.setAnnotation("deparseSourceEdits", null);
    }

    /** Statement COP and entersub indices for a source-level call. */
    public record CallSite(int statement, int entersub) {}

    public static CvOptree fromBody(Node body, ErrorMessageUtil locations) {
        return fromBody(body, locations, Set.of());
    }

    public static CvOptree fromBody(Node body, ErrorMessageUtil locations,
                                    Set<String> packageAliasCaptures) {
        return body == null ? null
                : new Projector(locations).project(body, "leavesub", packageAliasCaptures);
    }

    public static CvOptree fromMainBody(Node body, ErrorMessageUtil locations) {
        return body == null ? null : new Projector(locations).project(body, "leave", Set.of());
    }

    public static void registerClass(Class<?> owner, Node body, ErrorMessageUtil locations) {
        registerClass(owner, body, locations, Set.of());
    }

    public static void registerClass(Class<?> owner, Node body, ErrorMessageUtil locations,
                                     Set<String> packageAliasCaptures) {
        if (body != null) {
            COMPILED_TREES.put(owner, fromBody(body, locations, packageAliasCaptures));
        }
    }

    public static CvOptree forClass(Class<?> owner) {
        return COMPILED_TREES.get(owner);
    }

    public long sourceStartIdentity() {
        return identityBase + operations.size() + 1;
    }

    private static final class Projector {
        private final ArrayList<Operation> operations = new ArrayList<>();
        private final ArrayList<Integer> evaluationOrder = new ArrayList<>();
        private final ArrayList<CaptureSource> captureSources = new ArrayList<>();
        private final Map<Integer, CallSite> callSites = new HashMap<>();
        private final ErrorMessageUtil locations;
        private ArrayList<TokenEdit[]> sourceEditGroups;
        private boolean branching;
        private boolean unsupportedFlow;
        private int bodyToken;
        private int statementCop;

        private Projector(ErrorMessageUtil locations) {
            this.locations = locations;
        }

        private CvOptree project(Node body, String root, Set<String> packageAliasCaptures) {
            bodyToken = body.getIndex();
            int rootIndex = add(root, null, 0, body, List.of(body));
            // Some control operations have no projected execution links yet.
            // Leave their CV's structural tree available without guessing.
            int start = unsupportedFlow ? evaluationOrder.getFirst() : link(rootIndex, 0);

            return new CvOptree(List.copyOf(operations), start, !branching,
                    NEXT_IDENTITY.getAndAdd(operations.size() + 1L), List.copyOf(captureSources),
                    Map.copyOf(callSites), Set.copyOf(packageAliasCaptures), resolveSourceEditGroups());
        }

        private int emit(Node node, int privateFlags) {
            if (locations != null && node instanceof AbstractNode parsed
                    && parsed.getAnnotation("deparseSourceEdits") instanceof TokenEdit[][] groups) {
                if (sourceEditGroups == null) sourceEditGroups = new ArrayList<>();
                Collections.addAll(sourceEditGroups, groups);
            }
            return switch (node) {
                case BlockNode block -> emitBlock(block);
                case SubroutineNode sub -> sub.useTryCatch
                        ? add("leavetry", null, 0, sub, List.of(sub.block))
                        : add("anoncode", null, 0, sub, List.of());
                case OperatorNode unary -> emitUnary(unary, privateFlags);
                case BinaryOperatorNode binary -> emitBinary(binary);
                case ListNode list -> emitList(list, privateFlags);
                case ArrayLiteralNode array -> add("anonlist", null, 0, array, array.elements);
                case HashLiteralNode hash -> add("anonhash", null, 0, hash, hash.elements);
                case NumberNode number -> add("const", null, 0, number, List.of());
                case StringNode string -> add("const", null, 0, string, List.of());
                case IdentifierNode identifier -> add("const", null, 0, identifier, List.of());
                case IfNode branch -> emitIf(branch);
                case TernaryOperatorNode conditional -> emitBranch(conditional, "cond_expr",
                        conditional.condition, conditional.trueExpr, conditional.falseExpr);
                case For1Node loop -> emitUnsupportedFlow(loop, "leaveloop", loop.variable,
                        loop.list, loop.body, loop.continueBlock);
                case For3Node loop -> emitUnsupportedFlow(loop, "leaveloop", loop.initialization,
                        loop.condition, loop.body, loop.increment, loop.continueBlock);
                case TryNode attempt -> emitUnsupportedFlow(attempt, "entertrycatch", attempt.tryBlock,
                        attempt.catchParameter, attempt.catchBlock, attempt.finallyBlock);
                case DeferNode defer -> emitUnsupportedFlow(defer, "defer", defer.block);
                default -> add("custom", null, 0, node, List.of());
            };
        }

        private List<List<SourceEdit>> resolveSourceEditGroups() {
            if (sourceEditGroups == null) return List.of();
            int[] tokens = sourceEditGroups.stream().flatMap(Arrays::stream)
                    .mapToInt(TokenEdit::token).distinct().sorted().toArray();
            int[] offsets = locations.getSortedSourceOffsets(tokens);
            ArrayList<List<SourceEdit>> groups = new ArrayList<>(sourceEditGroups.size());
            for (TokenEdit[] group : sourceEditGroups) {
                ArrayList<SourceEdit> resolved = new ArrayList<>(group.length);
                for (TokenEdit edit : group) {
                    int offset = offsets[Arrays.binarySearch(tokens, edit.token())];
                    resolved.add(new SourceEdit(offset, edit.original(), edit.replacement(), edit.discardedConstant()));
                }
                groups.add(List.copyOf(resolved));
            }
            return List.copyOf(groups);
        }

        private int emitBlock(BlockNode block) {
            int index = reserve();
            ArrayList<Integer> children = new ArrayList<>();
            int containingCop = statementCop;
            for (Node child : block.elements) {
                if (child == null || child instanceof CompilerFlagNode
                        || child instanceof AbstractNode statement && statement.getBooleanAnnotation("compileTimeOnly")) {
                    continue;
                }
                if (!(child instanceof OperatorNode operator && operator.operator.equals("package"))
                        && !(child instanceof AbstractNode statement && statement.getBooleanAnnotation("skipDebug"))) {
                    statementCop = add("nextstate", null, 0, child, List.of());
                    children.add(statementCop);
                }
                children.add(emit(child, 0));
            }
            statementCop = containingCop;
            return complete(index, "lineseq", null, 0, block, children);
        }

        private int emitUnary(OperatorNode op, int privateFlags) {
            if (privateFlags == 0) noteCaptureSource(op);
            if ((op.operator.equals("my") || op.operator.equals("state")) && op.operand != null) {
                return emit(op.operand, 128);
            }
            if (op.operand instanceof IdentifierNode identifier) {
                String lexical = switch (op.operator) {
                    case "$", "@", "%" -> op.operator + identifier.name;
                    default -> null;
                };
                if (lexical != null) {
                    return add("variable", lexical, privateFlags, op, List.of());
                }
            }
            String name = switch (op.operator) {
                case "\\" -> "srefgen";
                case "!", "not" -> "not";
                case "-" -> "negate";
                case "+" -> "null";
                case "return", "print", "shift", "pop", "push", "unshift", "die", "eval", "scalar",
                     "defined", "exists", "delete", "keys", "values", "length", "ref" -> op.operator;
                default -> "custom";
            };
            return add(name, null, privateFlags, op,
                    op.operand == null ? List.of() : List.of(op.operand));
        }

        private void noteCaptureSource(OperatorNode op) {
            if (locations == null || !(op.getAnnotation("lexicalSource") instanceof LexicalOccurrence source)
                    || source.declarationToken >= bodyToken || source.token < bodyToken) return;
            int start = locations.getSourceOffset(source.token);
            if (start >= 0) {
                captureSources.add(new CaptureSource(source.name, start + source.offsetInToken));
            }
        }

        private int emitList(ListNode list, int privateFlags) {
            int index = reserve();
            ArrayList<Integer> children = new ArrayList<>();
            for (Node child : list.elements) {
                if (child != null) children.add(emit(child, privateFlags));
            }
            return complete(index, "list", null, 0, list, children);
        }

        private int emitBinary(BinaryOperatorNode op) {
            if (op.operator.equals("(") || op.operator.equals("()")
                    || op.operator.equals("->") && op.right instanceof ListNode) {
                return emitCall(op);
            }
            String name = switch (op.operator) {
                case "+" -> "add";
                case "-" -> "subtract";
                case "*" -> "multiply";
                case "/" -> "divide";
                case "%" -> "modulo";
                case "**" -> "pow";
                case "." -> "concat";
                case "=" -> "sassign";
                case "[" -> "aelem";
                case "{" -> "helem";
                case "&&", "and" -> "and";
                case "||", "or" -> "or";
                case "//" -> "dor";
                default -> "custom";
            };
            if (name.equals("and") || name.equals("or") || name.equals("dor")) {
                return emitBranch(op, name, op.left, op.right);
            }
            if ((name.equals("aelem") || name.equals("helem"))
                    && op.left instanceof OperatorNode variable
                    && "$".equals(variable.operator)
                    && variable.operand instanceof IdentifierNode identifier
                    && op.right != null) {
                int index = reserve();
                String lexical = (name.equals("aelem") ? "@" : "%") + identifier.name;
                noteCaptureSource(variable);
                int aggregate = add("variable", lexical, 0, variable, List.of());
                return complete(index, name, null, 0, op, List.of(aggregate, emit(op.right, 0)));
            }
            return add(name, null, 0, op, name.equals("sassign")
                    ? nonNull(op.right, op.left) : nonNull(op.left, op.right));
        }

        private int emitCall(BinaryOperatorNode op) {
            if (op.left instanceof SubroutineNode evalBlock && evalBlock.useTryCatch) {
                return emit(evalBlock, 0);
            }
            int index = reserve();
            ArrayList<Integer> children = new ArrayList<>();
            children.add(add("pushmark", null, 0, op, List.of()));
            if (op.right instanceof ListNode arguments) {
                for (Node argument : arguments.elements) {
                    if (argument != null) children.add(emit(argument, 0));
                }
            } else if (op.right != null) {
                children.add(emit(op.right, 0));
            }
            if (op.left instanceof OperatorNode target && target.operator.equals("&")
                    && target.operand instanceof IdentifierNode) {
                children.add(add("gv", null, 0, target, List.of()));
            } else if (op.left != null) {
                children.add(emit(op.left, 0));
            }
            if (op.getIndex() >= 0) {
                callSites.merge(op.getIndex(), new CallSite(statementCop, index),
                        (first, duplicate) -> new CallSite(0, 0));
            }
            return complete(index, "entersub", null, 0, op, children);
        }

        private int emitIf(IfNode branch) {
            boolean unless = branch.operator.equals("unless");
            if (branch.elseBranch == null) {
                return emitBranch(branch, unless ? "or" : "and", branch.condition, branch.thenBranch);
            }
            return emitBranch(branch, "cond_expr", branch.condition,
                    unless ? branch.elseBranch : branch.thenBranch,
                    unless ? branch.thenBranch : branch.elseBranch);
        }

        private int emitBranch(Node node, String name, Node... children) {
            branching = true;
            return add(name, null, 0, node, nonNull(children));
        }

        private int emitUnsupportedFlow(Node node, String name, Node... children) {
            unsupportedFlow = true;
            return emitBranch(node, name, children);
        }

        private int link(int index, int continuation) {
            Operation op = operations.get(index - 1);
            if (op.name.equals("cond_expr") || op.name.equals("and")
                    || op.name.equals("or") || op.name.equals("dor")) {
                int condition = op.first;
                int alternative = operations.get(condition - 1).sibling;
                int fallback = alternative == 0 ? 0 : operations.get(alternative - 1).sibling;
                int other = alternative == 0 ? continuation : link(alternative, continuation);
                int next = fallback == 0 ? continuation : link(fallback, continuation);
                setLinks(index, op, next, other);
                return link(condition, index);
            }
            // A sequence is a structural wrapper. Execution continues from
            // its last statement at the enclosing operation.
            int next = continuation;
            if (!op.name.equals("lineseq")) {
                setLinks(index, op, continuation, 0);
                next = index;
            }
            if (op.first == 0) return next;
            if (operations.get(op.first - 1).sibling == 0) return link(op.first, next);
            ArrayList<Integer> children = new ArrayList<>();
            for (int child = op.first; child != 0; child = operations.get(child - 1).sibling) {
                children.add(child);
            }
            for (int i = children.size() - 1; i >= 0; i--) {
                next = link(children.get(i), next);
            }
            return next;
        }

        private void setLinks(int index, Operation op, int next, int other) {
            operations.set(index - 1, new Operation(op.name, op.lexical, op.privateFlags,
                    op.first, op.sibling, next, other, op.file, op.line));
        }

        private int add(String name, String lexical, int privateFlags, Node node, List<Node> children) {
            int index = reserve();
            ArrayList<Integer> childIndices = new ArrayList<>();
            for (Node child : children) {
                if (child != null) childIndices.add(emit(child, 0));
            }
            return complete(index, name, lexical, privateFlags, node, childIndices);
        }

        private int reserve() {
            operations.add(null);
            return operations.size();
        }

        private int complete(int index, String name, String lexical, int privateFlags, Node node,
                             List<Integer> children) {
            int token = node.getIndex();
            if (name.equals("nextstate")) {
                if (node instanceof BinaryOperatorNode assignment && "=".equals(assignment.operator)
                        && assignment.right instanceof SubroutineNode subroutine
                        && subroutine.sourceEndTokenIndex >= 0) {
                    // Compiling the nested CV consumes the lexer COP line.
                    // The surrounding assignment resumes at its terminator.
                    token = subroutine.sourceEndTokenIndex;
                } else if (node.getAnnotation("statementStartIndex") instanceof Integer startToken) {
                    token = startToken;
                }
            }
            ErrorMessageUtil.SourceLocation location = locations == null ? null
                    : locations.getSourceLocationAccurate(token);
            operations.set(index - 1, new Operation(name, lexical, privateFlags,
                    children.isEmpty() ? 0 : children.getFirst(), 0, 0, 0,
                    location == null ? "-e" : location.fileName(), location == null ? 0 : location.lineNumber()));
            for (int i = 0; i + 1 < children.size(); i++) {
                int child = children.get(i);
                Operation op = operations.get(child - 1);
                operations.set(child - 1, new Operation(op.name, op.lexical, op.privateFlags,
                        op.first, children.get(i + 1), op.next, op.other, op.file, op.line));
            }
            evaluationOrder.add(index);
            return index;
        }

        private static List<Node> nonNull(Node... nodes) {
            ArrayList<Node> present = new ArrayList<>();
            for (Node node : nodes) {
                if (node != null) present.add(node);
            }
            return present;
        }
    }
}
