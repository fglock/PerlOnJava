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
package org.joni;

import static org.joni.BitStatus.bsAll;
import static org.joni.BitStatus.bsAt;
import static org.joni.BitStatus.bsClear;
import static org.joni.BitStatus.bsOnAt;
import static org.joni.BitStatus.bsOnAtSimple;
import static org.joni.Option.isCaptureGroup;
import static org.joni.Option.isFindCondition;
import static org.joni.Option.isIgnoreCase;
import static org.joni.Option.isMultiline;
import static org.joni.ast.ListNode.newAlt;
import static org.joni.ast.ListNode.newList;
import static org.joni.ast.QuantifierNode.isRepeatInfinite;

import java.util.IllegalFormatConversionException;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.jcodings.CaseFoldCodeItem;
import org.jcodings.Encoding;
import org.jcodings.ObjPtr;
import org.jcodings.Ptr;
import org.jcodings.constants.CharacterType;
import org.joni.ast.AnchorNode;
import org.joni.ast.BackRefNode;
import org.joni.ast.CClassNode;
import org.joni.ast.CTypeNode;
import org.joni.ast.CallNode;
import org.joni.ast.CalloutNode;
import org.joni.ast.ControlVerbNode;
import org.joni.ast.EncloseNode;
import org.joni.ast.ListNode;
import org.joni.ast.Node;
import org.joni.ast.QuantifierNode;
import org.joni.ast.StringNode;
import org.joni.constants.internal.AnchorType;
import org.joni.constants.internal.EncloseType;
import org.joni.constants.internal.NodeType;
import org.joni.constants.internal.StackPopLevel;
import org.joni.constants.internal.TargetInfo;
import org.joni.exception.SyntaxException;
import org.joni.exception.ValueException;

final class Analyser extends Parser {
    private boolean perlReverseFoldClassSequenceExpanded;
    private boolean logicalOptimizationLengths;
    private Map<Node, Integer> recursiveHeadResults;
    private Map<Node, Integer> recursiveNonHeadResults;

    protected Analyser(Regex regex, Syntax syntax, byte[]bytes, int p, int end, WarnCallback warnings) {
        this(regex, syntax, bytes, p, end, warnings, true);
    }

    protected Analyser(Regex regex, Syntax syntax, byte[]bytes, int p, int end,
                       WarnCallback warnings, boolean recordParseDebug) {
        super(regex, syntax, bytes, p, end, warnings, recordParseDebug);
    }

    protected final void compile() {
        try {
        if (Config.DEBUG) Config.log.println(encStringToString(bytes, getBegin(), getEnd()));
        reset();

        regex.numMem = 0;
        regex.numRepeat = 0;
        regex.numNullCheck = 0;
        //regex.repeatRangeAlloc = 0;
        regex.repeatRangeLo = null;
        regex.repeatRangeHi = null;
        regex.numCombExpCheck = 0;

        if (Config.USE_CEC) regex.numCombExpCheck = 0;


        Node root = parseRegexp(); // onig_parse_make_tree
        parseDebugRecorder.freezeFirstPass(root);
        regex.numMem = env.numMem;
        resolveForwardNamedBackrefs(root);

        if (Config.USE_NAMED_GROUP) {
            /* mixed use named group and no-named group */
            if (env.numNamed > 0 && syntax.captureOnlyNamedGroup() && !isCaptureGroup(regex.options)) {
                if (env.numNamed != env.numMem) {
                    root = disableNoNameGroupCapture(root);
                } else {
                    numberedRefCheck(root);
                }
            }
        } // USE_NAMED_GROUP

        if (Config.USE_NAMED_GROUP) {
            if (env.numCall > 0) {
                env.unsetAddrList = new UnsetAddrList(env.numCall);
                setupSubExpCall(root);
                markSubexpressionRecursion(root);
                markSubexpressionReferences(root);
                // Dynamic pattern callouts have runtime-defined width, so a
                // static zero-width recursion proof is not sound for them.
                if (!Option.isPerlDynamicCalloutSource(env.option)
                        && !containsDynamicCallout(root) && !env.parsedProgramMetadata().has(
                        Regex.ParsedProgramFeature.DYNAMIC_CALLOUT)) {
                    subexpInfRecursiveCheckTrav(root);
                }
                // r != 0  recursion infinite ???
                regex.numCall = env.numCall;
            } else {
                regex.numCall = 0;
            }
        } // USE_NAMED_GROUP

        if (regex.hasForwardNamedBackreference) {
            parseDebugRecorder.freezeResolvedPass(root);
        }

        if (Config.DEBUG_PARSE_TREE && Config.DEBUG_PARSE_TREE_RAW) Config.log.println("<RAW TREE>\n" + root + "\n");

        Node.TopNode top = Node.newTop(root);
        setupTree(root, 0);
        root = top.getRoot();

        if (Config.DEBUG_PARSE_TREE) Config.log.println("<TREE>\n" + root + "\n");

        regex.captureHistory = env.captureHistory;
        regex.btMemStart = env.btMemStart;
        regex.hasControlVerb = env.hasControlVerb;
        if (env.hasControlVerb) {
            // ACCEPT needs stack markers to distinguish captures opened inside
            // its nearest assertion or call boundary from captures outside it.
            regex.btMemStart = bsAll();
        }

        if (isFindCondition(regex.options) || env.hasCallout) {
            regex.btMemEnd = bsAll();
        } else {
            regex.btMemEnd = env.btMemEnd;
            regex.btMemEnd |= regex.captureHistory;
        }

        if (Config.USE_CEC) {
            if (env.backrefedMem == 0 &&
                    (!Config.USE_SUBEXP_CALL || env.numCall == 0) &&
                    !env.hasOptimizationBlockingCallout) {
                setupCombExpCheck(root, 0);

                if (Config.USE_SUBEXP_CALL && env.hasRecursion) {
                    env.numCombExpCheck = 0;
                } else { // USE_SUBEXP_CALL
                    if (env.combExpMaxRegNum > 0) {
                        for (int i=1; i<env.combExpMaxRegNum; i++) {
                            if (bsAt(env.backrefedMem, i)) {
                                env.numCombExpCheck = 0;
                                break;
                            }
                        }
                    }
                }

            } // USE_SUBEXP_CALL
            regex.numCombExpCheck = env.numCombExpCheck;
        } // USE_COMBINATION_EXPLOSION_CHECK

        regex.clearOptimizeInfo();

        // A control verb can make the remainder of its current matcher program
        // unreachable. The ordinary optimizer assumes every concatenated node
        // remains mandatory, so its minimum-length and literal-search filters
        // are not sound for these programs.
        if (Config.OPTIMIZE
                && (!env.hasControlVerb || onlyAcceptCommitControlVerbs(root))
                && !env.hasOptimizationBlockingCallout
                && !regex.hasDynamicOptions) {
            setOptimizedInfoFromTree(root);
        }

        env.memNodes = null;

        new ArrayCompiler(this).compile(root);
        regex.publishParsedProgramMetadata(env.parsedProgramMetadata());

        if (regex.numRepeat != 0 || regex.btMemEnd != 0) {
            regex.stackPopLevel = StackPopLevel.ALL;
        } else {
            if (regex.btMemStart != 0) {
                regex.stackPopLevel = StackPopLevel.MEM_START;
            } else {
                regex.stackPopLevel = StackPopLevel.FREE;
            }
        }

        if (Config.DEBUG_COMPILE) {
            if (Config.USE_NAMED_GROUP) Config.log.print(regex.nameTableToString());
            Config.log.println("stack used: " + regex.requireStack);
            if (Config.USE_STRING_TEMPLATES) Config.log.print("templates: " + regex.templateNum + "\n");
            Config.log.println(new ByteCodePrinter(regex).byteCodeListToString());
        } // DEBUG_COMPILE

        regex.options &= ~syntax.options;
        } catch (SyntaxException error) {
            parseDebugRecorder.freezeFailurePrefix(getEnd() - getBegin());
            throw error.withParseDebugTrace(parseDebugTrace());
        }
    }

    Regex.ParsedProgramMetadata parsedProgramMetadata() {
        return env.parsedProgramMetadata();
    }

    ParseDebugTrace frozenParseDebugTrace() {
        return parseDebugTrace();
    }

    private void resolveForwardNamedBackrefs(Node node) {
        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode list = (ListNode)node;
            do {
                resolveForwardNamedBackrefs(list.value);
            } while ((list = list.tail) != null);
            break;
        case NodeType.QTFR:
            resolveForwardNamedBackrefs(((QuantifierNode)node).target);
            break;
        case NodeType.ENCLOSE:
            EncloseNode enclose = (EncloseNode)node;
            if (enclose.assertionCondition != null) {
                resolveForwardNamedBackrefs(enclose.assertionCondition);
            }
            if (enclose.target != null) resolveForwardNamedBackrefs(enclose.target);
            break;
        case NodeType.ANCHOR:
            AnchorNode anchor = (AnchorNode)node;
            if (anchor.target != null) resolveForwardNamedBackrefs(anchor.target);
            break;
        case NodeType.BREF:
            BackRefNode backref = (BackRefNode)node;
            if (backref.unresolvedName != null) {
                regex.hasForwardNamedBackreference = true;
                NameEntry entry = regex.nameToGroupNumbers(backref.unresolvedName,
                        backref.unresolvedNameP, backref.unresolvedNameEnd);
                if (entry == null) {
                    throw new ValueException(PERL_REFERENCE_TO_NONEXISTENT_NAMED_GROUP,
                            backref.unresolvedNameEnd - getBegin());
                }
                backref.resolve(entry.getBackRefs(), env);
            }
            break;
        default:
            break;
        }
    }

    private String encStringToString(byte[]bytes, int p, int end) {
        StringBuilder sb = new StringBuilder("\nPATTERN: /");

        if (enc.minLength() > 1) {
            int p_ = p;
            while (p_ < end) {
                int code = enc.mbcToCode(bytes, p_, end);
                if (code >= 0x80) {
                    try {
                        sb.append(String.format(" 0x%04x ", code));
                    } catch (IllegalFormatConversionException ifce) {
                        sb.append(code);
                    }
                } else {
                    sb.append((char)code);
                }
                p_ += enc.length(bytes, p_, end);
            }
        } else {
            while (p < end) {
                sb.append(new String(bytes, p, 1));
                p++;
            }
        }
        return sb.append("/").toString();
    }

    private void noNameDisableMapFor_listAlt(Node node, int[]map, Ptr counter) {
        ListNode can = (ListNode)node;
        do {
            can.setValue(noNameDisableMap(can.value, map, counter));
        } while ((can = can.tail) != null);
    }

    private void noNameDisableMapFor_quantifier(Node node, int[]map, Ptr counter) {
        QuantifierNode qn = (QuantifierNode)node;
        Node target = qn.target;
        Node old = target;
        target = noNameDisableMap(target, map, counter);

        if (target != old) {
            qn.setTarget(target);
            if (target.getType() == NodeType.QTFR) qn.reduceNestedQuantifier((QuantifierNode)target);
        }
    }

    private Node noNameDisableMapFor_enclose(Node node, int[]map, Ptr counter) {
        EncloseNode en = (EncloseNode)node;
        if (en.type == EncloseType.MEMORY) {
            if (en.isNamedGroup()) {
                counter.p++;
                map[en.regNum] = counter.p;
                en.regNum = counter.p;
                en.setTarget(noNameDisableMap(en.target, map, counter));
            } else {
                node = en.target;
                en.target = null; // remove first enclose: /(a)(?<b>c)/
                node = noNameDisableMap(node, map, counter);
            }
        } else {
            en.setTarget(noNameDisableMap(en.target, map, counter));
        }
        return node;
    }

    private void noNameDisableMapFor_anchor(Node node, int[]map, Ptr counter) {
        AnchorNode an = (AnchorNode)node;
        if (an.target != null) an.setTarget(noNameDisableMap(an.target, map, counter));
    }

    private Node noNameDisableMap(Node node, int[]map, Ptr counter) {
        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            noNameDisableMapFor_listAlt(node, map, counter);
            break;
        case NodeType.QTFR:
            noNameDisableMapFor_quantifier(node, map, counter);
            break;
        case NodeType.ENCLOSE:
            node = noNameDisableMapFor_enclose(node, map, counter);
            break;
        case NodeType.ANCHOR:
            noNameDisableMapFor_anchor(node, map, counter);
            break;
        } // switch
        return node;
    }

    private void renumberByMap(Node node, int[]map) {
        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode can = (ListNode)node;
            do {
                renumberByMap(can.value, map);
            } while ((can = can.tail) != null);
            break;

        case NodeType.QTFR:
            renumberByMap(((QuantifierNode)node).target, map);
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            if (en.type == EncloseType.CONDITION && en.calloutConditionId < 0
                    && en.assertionCondition == null && en.recursionConditionGroup < 0) {
                en.regNum = map[en.regNum];
            }
            if (en.recursionConditionGroup > 0) {
                en.recursionConditionGroup = map[en.recursionConditionGroup];
            }
            if (en.assertionCondition != null) renumberByMap(en.assertionCondition, map);
            renumberByMap(en.target, map);
            break;

        case NodeType.BREF:
            ((BackRefNode)node).renumber(map);
            break;

        case NodeType.ANCHOR:
            AnchorNode an = (AnchorNode)node;
            if (an.target != null) renumberByMap(an.target, map);
            break;
        } // switch
    }

    protected final void numberedRefCheck(Node node) {
        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode can = (ListNode)node;
            do {
                numberedRefCheck(can.value);
            } while ((can = can.tail) != null);
            break;

        case NodeType.QTFR:
            numberedRefCheck(((QuantifierNode)node).target);
            break;

        case NodeType.ENCLOSE:
            numberedRefCheck(((EncloseNode)node).target);
            break;

        case NodeType.BREF:
            BackRefNode br = (BackRefNode)node;
            if (!br.isNameRef()) newValueException(NUMBERED_BACKREF_OR_CALL_NOT_ALLOWED);
            break;

        case NodeType.ANCHOR:
            AnchorNode an = (AnchorNode)node;
            if (an.target != null) numberedRefCheck(an.target);
            break;
        } // switch
    }

    protected final Node disableNoNameGroupCapture(Node root) {
        int[]map = new int[env.numMem + 1];

        root = noNameDisableMap(root, map, new Ptr(0));
        renumberByMap(root, map);

        for (int i=1, pos=1; i<=env.numMem; i++) {
            if (map[i] > 0) {
                env.memNodes[pos] = env.memNodes[i];
                pos++;
            }
        }

        int loc = env.captureHistory;
        env.captureHistory = bsClear();

        for (int i=1; i<=Config.MAX_CAPTURE_HISTORY_GROUP; i++) {
            if (bsAt(loc, i)) {
                env.captureHistory = bsOnAtSimple(env.captureHistory, map[i]);
            }
        }

        env.numMem = env.numNamed;
        regex.numMem = env.numNamed;

        regex.renumberNameTable(map);

        return root;
    }

    // USE_INFINITE_REPEAT_MONOMANIAC_MEM_STATUS_CHECK
    private int quantifiersMemoryInfo(Node node) {
        int info = 0;

        switch(node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode can = (ListNode)node;
            do {
                int v = quantifiersMemoryInfo(can.value);
                if (v > info) info = v;
            } while ((can = can.tail) != null);
            break;

        case NodeType.CALL:
            if (Config.USE_SUBEXP_CALL) {
                CallNode cn = (CallNode)node;
                if (cn.isRecursion()) {
                    return TargetInfo.IS_EMPTY_REC; /* tiny version */
                } else {
                    info = quantifiersMemoryInfo(cn.target);
                }
            } // USE_SUBEXP_CALL
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            if (qn.upper != 0) {
                info = quantifiersMemoryInfo(qn.target);
            }
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            switch (en.type) {
            case EncloseType.MEMORY:
                return TargetInfo.IS_EMPTY_MEM;

            case EncloseType.OPTION:
            case EncloseNode.STOP_BACKTRACK:
            case EncloseNode.CONDITION:
            case EncloseNode.ABSENT:
                info = quantifiersMemoryInfo(en.target);
                break;

            case EncloseType.DEFINE:
                break;

            default:
                break;
            } // inner switch
            break;

        case NodeType.BREF:
        case NodeType.STR:
        case NodeType.CTYPE:
        case NodeType.CCLASS:
        case NodeType.CANY:
        case NodeType.ANCHOR:
        default:
            break;
        } // switch

        return info;
    }

    private int getMinMatchLength(Node node) {
        int min = 0;

        switch (node.getType()) {
        case NodeType.BREF:
            BackRefNode br = (BackRefNode)node;
            if (br.isRecursion()) break;

            if (invalidBackrefNode(br.back[0])) {
                if (!syntax.op3OptionECMAScript()) newValueException(INVALID_BACKREF);
            } else {
                min = getMinMatchLength(env.memNodes[br.back[0]]);
            }

            for (int i=1; i<br.backNum; i++) {
                if (invalidBackrefNode(br.back[i])) {
                    if (!syntax.op3OptionECMAScript()) newValueException(INVALID_BACKREF);
                } else {
                    int tmin = getMinMatchLength(env.memNodes[br.back[i]]);
                    if (min > tmin) min = tmin;
                }
            }
            break;

        case NodeType.CALL:
            if (Config.USE_SUBEXP_CALL) {
                CallNode cn = (CallNode)node;
                if (cn.isRecursion()) {
                    EncloseNode en = cn.target;
                    if (en.isMinFixed()) min = en.minLength;
                } else {
                    min = getMinMatchLength(cn.target);
                }
            } // USE_SUBEXP_CALL
            break;

        case NodeType.LIST:
            ListNode can = (ListNode)node;
            do {
                min += getMinMatchLength(can.value);
            } while ((can = can.tail) != null);
            break;

        case NodeType.ALT:
            ListNode y = (ListNode)node;
            do {
                Node x = y.value;
                int tmin = getMinMatchLength(x);
                if (y == node) {
                    min = tmin;
                } else if (min > tmin) {
                    min = tmin;
                }
            } while ((y = y.tail) != null);
            break;

        case NodeType.STR:
            min = node instanceof CalloutNode callout && callout.dynamic
                    ? 0 : ((StringNode)node).length();
            break;

        case NodeType.CTYPE:
        case NodeType.CCLASS:
        case NodeType.CANY:
            min = 1;
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            if (qn.lower > 0) {
                min = getMinMatchLength(qn.target);
                min = MinMaxLen.distanceMultiply(min, qn.lower);
            }
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            switch (en.type) {
            case EncloseType.MEMORY:
                if (Config.USE_SUBEXP_CALL) {
                    if (en.isMinFixed()) {
                        min = en.minLength;
                    } else {
                        if (en.isMark1()) {
                            min = 0; /* recursive */
                        } else {
                            en.setMark1();
                            min = getMinMatchLength(en.target);
                            en.clearMark1();
                            en.minLength = min;
                            en.setMinFixed();
                        }
                    }
                } // USE_SUBEXP_CALL
                break;

            case EncloseType.OPTION:
            case EncloseType.STOP_BACKTRACK:
            case EncloseNode.CONDITION:
                min = getMinMatchLength(en.target);
                break;

            case EncloseType.ABSENT:
            case EncloseType.DEFINE:
                break;
            } // inner switch
            break;

        case NodeType.ANCHOR:
        default:
            break;
        } // switch

        return min;
    }

    private int getMaxMatchLength(Node node) {
        int max = 0;

        switch (node.getType()) {
        case NodeType.LIST:
            ListNode ln = (ListNode)node;
            do {
                int tmax = getMaxMatchLength(ln.value);
                max = MinMaxLen.distanceAdd(max, tmax);
            } while ((ln = ln.tail) != null);
            break;

        case NodeType.ALT:
            ListNode an = (ListNode)node;
            do {
                int tmax = getMaxMatchLength(an.value);
                if (max < tmax) max = tmax;
            } while ((an = an.tail) != null);
            break;

        case NodeType.STR:
            max = node instanceof CalloutNode callout && callout.dynamic
                    ? MinMaxLen.INFINITE_DISTANCE : ((StringNode)node).length();
            break;

        case NodeType.CTYPE:
        case NodeType.CCLASS:
        case NodeType.CANY:
            max = enc.maxLength();
            break;

        case NodeType.BREF:
            BackRefNode br = (BackRefNode)node;
            if (br.isRecursion()) {
                max = MinMaxLen.INFINITE_DISTANCE;
                break;
            }

            for (int i=0; i<br.backNum; i++) {
                if (invalidBackrefNode(br.back[i])) {
                    if(!syntax.op3OptionECMAScript()) newValueException(INVALID_BACKREF);
                } else {
                    int tmax = getMaxMatchLength(env.memNodes[br.back[i]]);
                    if (max < tmax) max = tmax;
                }
            }
            break;

        case NodeType.CALL:
            if (Config.USE_SUBEXP_CALL) {
                CallNode cn = (CallNode)node;
                if (!cn.isRecursion()) {
                    max = getMaxMatchLength(cn.target);
                } else {
                    max = MinMaxLen.INFINITE_DISTANCE;
                }
            } // USE_SUBEXP_CALL
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            if (qn.upper != 0) {
                max = getMaxMatchLength(qn.target);
                if (max != 0) {
                    if (!isRepeatInfinite(qn.upper)) {
                        max = MinMaxLen.distanceMultiply(max, qn.upper);
                    } else {
                        max = MinMaxLen.INFINITE_DISTANCE;
                    }
                }
            }
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            switch (en.type) {
            case EncloseType.MEMORY:
                if (Config.USE_SUBEXP_CALL) {
                    if (en.isMaxFixed()) {
                        max = en.maxLength;
                    } else {
                        if (en.isMark1()) {
                            max = MinMaxLen.INFINITE_DISTANCE;
                        } else {
                            en.setMark1();
                            max = getMaxMatchLength(en.target);
                            en.clearMark1();
                            en.maxLength = max;
                            en.setMaxFixed();
                        }
                    }
                } // USE_SUBEXP_CALL
                break;

            case EncloseType.OPTION:
            case EncloseType.STOP_BACKTRACK:
            case EncloseNode.CONDITION:
                max = getMaxMatchLength(en.target);
                break;

            case EncloseType.ABSENT:
            case EncloseType.DEFINE:
                break;
            } // inner switch
            break;

        case NodeType.ANCHOR:
        default:
            break;
        } // switch

        return max;
    }

    private static final int GET_CHAR_LEN_VARLEN            = -1;
    private static final int GET_CHAR_LEN_TOP_ALT_VARLEN    = -2;
    protected final int getCharLengthTree(Node node) {
        return getCharLengthTree(node, 0,
                Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private int getCharLengthTree(Node node, int level, Set<Node> activeCalls) {
        level++;

        int len = 0;
        returnCode = 0;

        switch(node.getType()) {
        case NodeType.LIST:
            ListNode ln = (ListNode)node;
            do {
                int tlen = getCharLengthTree(ln.value, level, activeCalls);
                if (returnCode == 0) len = MinMaxLen.distanceAdd(len, tlen);
            } while (returnCode == 0 && (ln = ln.tail) != null);
            break;

        case NodeType.ALT:
            ListNode an = (ListNode)node;
            boolean varLen = false;

            int tlen = getCharLengthTree(an.value, level, activeCalls);
            while (returnCode == 0 && (an = an.tail) != null) {
                int tlen2 = getCharLengthTree(an.value, level, activeCalls);
                if (returnCode == 0) {
                    if (tlen != tlen2) varLen = true;
                }
            }

            if (returnCode == 0) {
                if (varLen) {
                    if (level == 1) {
                        returnCode = GET_CHAR_LEN_TOP_ALT_VARLEN;
                    } else {
                        returnCode = GET_CHAR_LEN_VARLEN;
                    }
                } else {
                    len = tlen;
                }
            }
            break;

        case NodeType.STR:
            StringNode sn = (StringNode)node;
            len = sn.length(enc);
            if (sn.isAmbig() && sn.isDontGetOptInfo() && len > 1) {
                returnCode = GET_CHAR_LEN_VARLEN;
            }
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            if (qn.lower == qn.upper) {
                tlen = getCharLengthTree(qn.target, level, activeCalls);
                if (returnCode == 0) len = MinMaxLen.distanceMultiply(tlen, qn.lower);
            } else {
                // Repeating a zero-width assertion remains zero-width even
                // when the repeat itself is optional. Such assertions can
                // still publish captures, but they do not add characters to
                // a containing look-behind's width.
                tlen = getCharLengthTree(qn.target, level, activeCalls);
                if (returnCode == 0 && tlen != 0) {
                    returnCode = GET_CHAR_LEN_VARLEN;
                }
            }
            break;

        case NodeType.CALL:
            if (Config.USE_SUBEXP_CALL) {
                CallNode cn = (CallNode)node;
                if (!activeCalls.add(cn.target)) {
                    returnCode = GET_CHAR_LEN_VARLEN;
                } else {
                    try {
                        len = getCharLengthTree(cn.target, level, activeCalls);
                    } finally {
                        activeCalls.remove(cn.target);
                    }
                }
            } // USE_SUBEXP_CALL
            break;

        case NodeType.CTYPE:
        case NodeType.CCLASS:
        case NodeType.CANY:
            len = 1;
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            switch(en.type) {
            case EncloseType.MEMORY:
                if (Config.USE_SUBEXP_CALL) {
                    if (en.isCLenFixed()) {
                        len = en.charLength;
                    } else {
                        len = getCharLengthTree(en.target, level, activeCalls);
                        if (returnCode == 0) {
                            en.charLength = len;
                            en.setCLenFixed();
                        }
                    }
                } // USE_SUBEXP_CALL
                break;

            case EncloseType.OPTION:
            case EncloseType.STOP_BACKTRACK:
            case EncloseNode.CONDITION:
                len = getCharLengthTree(en.target, level, activeCalls);
                break;

            case EncloseType.ABSENT:
            case EncloseType.DEFINE:
                break;
            } // inner switch
            break;

        case NodeType.ANCHOR:
            break;

        default:
            returnCode = GET_CHAR_LEN_VARLEN;
        } // switch
        return len;
    }

    /* x is not included y ==>  1 : 0 */
    private boolean isNotIncluded(Node x, Node y) {
        if (x.getType() == NodeType.CCLASS
                && ((CClassNode)x).hasDeferredProperties()) return false;
        if (y.getType() == NodeType.CCLASS
                && ((CClassNode)y).hasDeferredProperties()) return false;
        Node tmp;

        retry: while(true) {
        int yType = y.getType();

        switch(x.getType()) {
        case NodeType.CTYPE:
            switch(yType) {
            case NodeType.CTYPE:
            {
                CTypeNode cny = (CTypeNode)y;
                CTypeNode cnx = (CTypeNode)x;
                return cny.ctype == cnx.ctype && cny.not != cnx.not && cny.asciiRange == cnx.asciiRange;
            }
            case NodeType.CCLASS:
                // !swap:!
                tmp = x;
                x = y;
                y = tmp;
                // !goto retry;!
                continue retry;

            case NodeType.STR:
                // !goto swap;!
                tmp = x;
                x = y;
                y = tmp;
                continue retry;

            default:
                break;
            } // inner switch
            break;

        case NodeType.CCLASS:
            CClassNode xc = (CClassNode)x;

            switch(yType) {
            case NodeType.CTYPE:
            {
                CTypeNode yc = (CTypeNode)y;
                switch(yc.ctype) {
                case CharacterType.WORD:
                    if (!yc.not) {
                        if (xc.mbuf == null && !xc.isNot()) {
                            for (int i=0; i<BitSet.SINGLE_BYTE_SIZE; i++) {
                                if (xc.bs.at(i)) {
                                    if (yc.asciiRange) {
                                        if (enc.isSbWord(i)) return false;
                                    } else {
                                        if (enc.isWord(i)) return false;
                                    }
                                }
                            }
                            return true;
                        }
                        return false;
                    } else {
                        if (xc.mbuf != null) return false;
                        for (int i=0; i<BitSet.SINGLE_BYTE_SIZE; i++) {
                            boolean isWord;
                            if (yc.asciiRange) {
                                isWord = enc.isSbWord(i);
                            } else {
                                isWord = enc.isWord(i);
                            }

                            if (!isWord) {
                                if (!xc.isNot()) {
                                    if (xc.bs.at(i)) return false;
                                } else {
                                    if (!xc.bs.at(i)) return false;
                                }
                            }
                        }
                        return true;
                    }
                    // break; not reached
                default:
                    break;
                } // inner switch
                break;
            }

            case NodeType.CCLASS:
            {
                CClassNode yc = (CClassNode)y;

                for (int i=0; i<BitSet.SINGLE_BYTE_SIZE; i++) {
                    boolean v = xc.bs.at(i);
                    if ((v && !xc.isNot()) || (!v && xc.isNot())) {
                        v = yc.bs.at(i);
                        if ((v && !yc.isNot()) || (!v && yc.isNot())) return false;
                    }
                }
                if ((xc.mbuf == null && !xc.isNot()) || yc.mbuf == null && !yc.isNot()) return true;
                return false;
                // break; not reached
            }

            case NodeType.STR:
                // !goto swap;!
                tmp = x;
                x = y;
                y = tmp;
                continue retry;

            default:
                break;

            } // inner switch
            break; // case NodeType.CCLASS

        case NodeType.STR:
        {
            StringNode xs = (StringNode)x;
            if (xs.length() == 0) break;

            switch (yType) {
            case NodeType.CTYPE:
                CTypeNode cy = ((CTypeNode)y);
                switch (cy.ctype) {
                case CharacterType.WORD:
                    if (cy.asciiRange) {
                        if (Matcher.isMbcAsciiWord(enc, xs.bytes, xs.p, xs.end)) {
                            return cy.not;
                        } else {
                            return !cy.not;
                        }
                    } else {
                        if (enc.isMbcWord(xs.bytes, xs.p, xs.end)) {
                            return cy.not;
                        } else {
                            return !cy.not;
                        }
                    }

                default:
                    break;

                } // inner switch
                break;

            case NodeType.CCLASS:
                CClassNode cc = (CClassNode)y;
                int code = enc.mbcToCode(xs.bytes, xs.p, xs.p + enc.maxLength());
                return !cc.isCodeInCC(enc, code);

            case NodeType.STR:
                StringNode ys = (StringNode)y;
                int len = xs.length();
                if (len > ys.length()) len = ys.length();
                if (xs.isAmbig() || ys.isAmbig()) {
                    /* tiny version */
                    return false;
                } else {
                    for (int i=0, p=ys.p, q=xs.p; i<len; i++, p++, q++) {
                        if (ys.bytes[p] != xs.bytes[q]) return true;
                    }
                }
                break;

            default:
                break;
            } // inner switch

            break; // case NodeType.STR
        }
        } // switch

        break;
        } // retry: while
        return false;
    }

    private Node getHeadValueNode(Node node, boolean exact) {
        Node n = null;

        switch(node.getType()) {
        case NodeType.BREF:
        case NodeType.ALT:
        case NodeType.CANY:
            break;

        case NodeType.CALL:
            break; // if (Config.USE_SUBEXP_CALL)

        case NodeType.CTYPE:
        case NodeType.CCLASS:
            if (!exact) n = node;
            break;

        case NodeType.LIST:
            n = getHeadValueNode(((ListNode)node).value, exact);
            break;

        case NodeType.STR:
            StringNode sn = (StringNode)node;
            if (sn.end <= sn.p) break; // ???

            if (exact && !sn.isRaw() && isIgnoreCase(regex.options)){
                // nothing
            } else {
                n = node;
            }
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            if (qn.lower > 0) {
                if (qn.headExact != null) {
                    n = qn.headExact;
                } else {
                    n = getHeadValueNode(qn.target, exact);
                }
            }
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;

            switch (en.type) {
            case EncloseType.OPTION:
                int options = regex.options;
                regex.options = en.option;
                n = getHeadValueNode(en.target, exact);
                regex.options = options;
                break;

            case EncloseType.MEMORY:
            case EncloseType.STOP_BACKTRACK:
            case EncloseNode.CONDITION:
                n = getHeadValueNode(en.target, exact);
                break;

            case EncloseType.ABSENT:
            case EncloseType.DEFINE:
                break;
            } // inner switch
            break;

        case NodeType.ANCHOR:
            AnchorNode an = (AnchorNode)node;
            if (an.type == AnchorType.PREC_READ) n = getHeadValueNode(an.target, exact);
            break;

        default:
            break;
        } // switch

        return n;
    }

    // true: invalid
    private boolean checkTypeTree(Node node, int typeMask, int encloseMask, int anchorMask) {
        if ((node.getType2Bit() & typeMask) == 0) return true;

        boolean invalid = false;

        switch(node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode can = (ListNode)node;
            do {
                invalid = checkTypeTree(can.value, typeMask, encloseMask, anchorMask);
            } while (!invalid && (can = can.tail) != null);
            break;

        case NodeType.QTFR:
            invalid = checkTypeTree(((QuantifierNode)node).target, typeMask, encloseMask, anchorMask);
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            if ((en.type & encloseMask) == 0) return true;
            invalid = checkTypeTree(en.target, typeMask, encloseMask, anchorMask);
            break;

        case NodeType.ANCHOR:
            AnchorNode an = (AnchorNode)node;
            if ((an.type & anchorMask) == 0) return true;

            boolean perlLookAhead = syntax.op2OptionPerl()
                    && (an.type == AnchorType.PREC_READ
                            || an.type == AnchorType.PREC_READ_NOT);
            if (!perlLookAhead && an.target != null) {
                invalid = checkTypeTree(an.target, typeMask, encloseMask, anchorMask);
            }
            break;

        default:
            break;

        } // switch

        return invalid;
    }

    private static final int RECURSION_EXIST       = 1;
    private static final int RECURSION_INFINITE    = 2;
    private int subexpInfRecursiveCheck(Node node, boolean head) {
        Map<Node, Integer> results = head ? recursiveHeadResults : recursiveNonHeadResults;
        if (results != null && results.containsKey(node)) return results.get(node);
        int result = subexpInfRecursiveCheckUncached(node, head);
        // A nonzero result depends on the active recursion path.  Only a
        // proven non-recursive subtree is valid to share between paths.
        if (results != null && result == 0) results.put(node, result);
        return result;
    }

    private int subexpInfRecursiveCheckUncached(Node node, boolean head) {
        int r = 0;

        switch (node.getType()) {
        case NodeType.LIST:
            int min;
            ListNode x = (ListNode)node;
            do {
                int ret = subexpInfRecursiveCheck(x.value, head);
                if (ret == RECURSION_INFINITE) return ret;
                r |= ret;
                if (head) {
                    min = getMinMatchLength(x.value);
                    // A dynamic pattern callout has runtime-defined width.
                    // It cannot prove that a recursive path is zero-width.
                    if (min != 0 || containsDynamicCallout(x.value)) head = false;
                }
            } while ((x = x.tail) != null);
            break;

        case NodeType.ALT:
            ListNode can = (ListNode)node;
            r = RECURSION_EXIST;
            do {
                int ret = subexpInfRecursiveCheck(can.value, head);
                if (ret == RECURSION_INFINITE) return ret;
                r &= ret;
            } while ((can = can.tail) != null);
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            if (isImpossibleQuantifier(qn)) return 0;
            r = subexpInfRecursiveCheck(qn.target, head);
            if (r == RECURSION_EXIST) {
                if (qn.lower == 0) r = 0;
            }
            break;

        case NodeType.ANCHOR:
            AnchorNode an = (AnchorNode)node;
            switch (an.type) {
            case AnchorType.PREC_READ:
            case AnchorType.PREC_READ_NOT:
            case AnchorType.LOOK_BEHIND:
            case AnchorType.LOOK_BEHIND_NOT:
                r = subexpInfRecursiveCheck(an.target, head);
                break;
            } // inner switch
            break;

        case NodeType.CALL:
            r = subexpInfRecursiveCheck(((CallNode)node).target, head);
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            if (en.isMark2()) {
                return 0;
            } else if (en.isMark1()) {
                return !head ? RECURSION_EXIST : RECURSION_INFINITE;
                // throw exception here ???
            } else {
                en.setMark2();
                r = subexpInfRecursiveCheck(en.target, head);
                en.clearMark2();
            }
            break;

        default:
            break;
        } // switch
        return r;
    }

    protected final int subexpInfRecursiveCheckTrav(Node node) {
        int r = 0;

        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode can = (ListNode)node;
            do {
                r = subexpInfRecursiveCheckTrav(can.value);
            } while (r == 0 && (can = can.tail) != null);
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            if (!isImpossibleQuantifier(qn)) {
                r = subexpInfRecursiveCheckTrav(qn.target);
            }
            break;

        case NodeType.ANCHOR:
            AnchorNode an = (AnchorNode)node;
            switch (an.type) {
            case AnchorType.PREC_READ:
            case AnchorType.PREC_READ_NOT:
            case AnchorType.LOOK_BEHIND:
            case AnchorType.LOOK_BEHIND_NOT:
                r = subexpInfRecursiveCheckTrav(an.target);
                break;
            } // inner switch
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            if (en.isRecursion()) {
                en.setMark1();
                recursiveHeadResults = new IdentityHashMap<>();
                recursiveNonHeadResults = new IdentityHashMap<>();
                r = subexpInfRecursiveCheck(en.target, true);
                if (r > 0) newValueException(NEVER_ENDING_RECURSION);
                en.clearMark1();
                recursiveHeadResults = null;
                recursiveNonHeadResults = null;
            }
            r = subexpInfRecursiveCheckTrav(en.target);
            break;

        default:
            break;
        } // switch

        return r;
    }

    private int subexpRecursiveCheck(Node node) {
        int r = 0;

        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode can = (ListNode)node;
            do {
                r |= subexpRecursiveCheck(can.value);
            } while ((can = can.tail) != null);
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            if (!isImpossibleQuantifier(qn)) {
                r = subexpRecursiveCheck(qn.target);
            }
            break;

        case NodeType.ANCHOR:
            AnchorNode an = (AnchorNode)node;
            switch (an.type) {
            case AnchorType.PREC_READ:
            case AnchorType.PREC_READ_NOT:
            case AnchorType.LOOK_BEHIND:
            case AnchorType.LOOK_BEHIND_NOT:
                r = subexpRecursiveCheck(an.target);
                break;
            } // inner switch
            break;

        case NodeType.CALL:
            CallNode cn = (CallNode)node;
            r = subexpRecursiveCheck(cn.target);
            if (r != 0) cn.setRecursion();
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            if (en.isMark2()) {
                return 0;
            } else if (en.isMark1()) {
                return 1; /* recursion */
            } else {
                en.setMark2();
                r = subexpRecursiveCheck(en.target);
                en.clearMark2();
            }
            break;

        default:
            break;
        } // switch

        return r;
    }

    private static final int FOUND_CALLED_NODE  = 1;
    protected final int subexpRecursiveCheckTrav(Node node) {
        int r = 0;

        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode can = (ListNode)node;
            do {
                int ret = subexpRecursiveCheckTrav(can.value);
                if (ret == FOUND_CALLED_NODE) {
                    r = FOUND_CALLED_NODE;
                }
                // else if (ret < 0) return ret; ???
            } while ((can = can.tail) != null);
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            r = subexpRecursiveCheckTrav(qn.target);
            if (qn.upper == 0 || isImpossibleQuantifier(qn)) {
                if (r == FOUND_CALLED_NODE) qn.isRefered = true;
            }
            break;

        case NodeType.ANCHOR:
            AnchorNode an = (AnchorNode)node;
            switch (an.type) {
            case AnchorType.PREC_READ:
            case AnchorType.PREC_READ_NOT:
            case AnchorType.LOOK_BEHIND:
            case AnchorType.LOOK_BEHIND_NOT:
                r = subexpRecursiveCheckTrav(an.target);
                break;
            } // inner switch
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            r = markSubexpressionReferences(en.target);
            if (en.isCalled()) r |= FOUND_CALLED_NODE;
            break;

        default:
            break;
        } // switch

        return r;
    }

    /** Retains quantifier reference metadata without restarting call-graph searches. */
    private int markSubexpressionReferences(Node node) {
        return subexpRecursiveCheckTrav(node);
    }

    private static boolean isImpossibleQuantifier(QuantifierNode quantifier) {
        return !isRepeatInfinite(quantifier.upper)
                && quantifier.lower > quantifier.upper;
    }

    /**
     * Mark recursive subexpression calls by finding strongly connected
     * components in the call graph.  The old tree walk restarted a path search
     * from every called group.  A grammar with many shared named definitions
     * therefore revisited the same call paths exponentially often.
     */
    private void markSubexpressionRecursion(Node root) {
        Map<EncloseNode, List<CallNode>> calls = new IdentityHashMap<>();
        collectSubexpressionCalls(root, new ArrayList<>(), calls);

        Map<EncloseNode, Integer> index = new IdentityHashMap<>();
        Map<EncloseNode, Integer> lowlink = new IdentityHashMap<>();
        Map<EncloseNode, Integer> component = new IdentityHashMap<>();
        Set<EncloseNode> onStack = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<EncloseNode> stack = new ArrayDeque<>();
        int[] nextIndex = {0};
        int[] nextComponent = {0};
        Set<Integer> recursiveComponents = new HashSet<>();

        for (EncloseNode group : calls.keySet()) {
            if (!index.containsKey(group)) {
                findSubexpressionComponents(group, calls, index, lowlink, component,
                        onStack, stack, nextIndex, nextComponent, recursiveComponents);
            }
        }

        for (Map.Entry<EncloseNode, List<CallNode>> entry : calls.entrySet()) {
            Integer sourceComponent = component.get(entry.getKey());
            for (CallNode call : entry.getValue()) {
                Integer targetComponent = component.get(call.target);
                if (sourceComponent != null && sourceComponent.equals(targetComponent)
                        && recursiveComponents.contains(sourceComponent)) {
                    call.setRecursion();
                }
            }
        }
    }

    private void collectSubexpressionCalls(Node node, List<EncloseNode> enclosingGroups,
            Map<EncloseNode, List<CallNode>> calls) {
        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            for (ListNode list = (ListNode) node; list != null; list = list.tail) {
                collectSubexpressionCalls(list.value, enclosingGroups, calls);
            }
            break;
        case NodeType.QTFR:
            collectSubexpressionCalls(((QuantifierNode) node).target, enclosingGroups, calls);
            break;
        case NodeType.ANCHOR:
            AnchorNode anchor = (AnchorNode) node;
            if (anchor.target != null) collectSubexpressionCalls(anchor.target, enclosingGroups, calls);
            break;
        case NodeType.ENCLOSE:
            EncloseNode enclosure = (EncloseNode) node;
            if (enclosure.assertionCondition != null) {
                collectSubexpressionCalls(enclosure.assertionCondition, enclosingGroups, calls);
            }
            if (enclosure.isMemory()) {
                calls.computeIfAbsent(enclosure, ignored -> new ArrayList<>());
                enclosingGroups.add(enclosure);
                collectSubexpressionCalls(enclosure.target, enclosingGroups, calls);
                enclosingGroups.remove(enclosingGroups.size() - 1);
            } else {
                collectSubexpressionCalls(enclosure.target, enclosingGroups, calls);
            }
            break;
        case NodeType.CALL:
            CallNode call = (CallNode) node;
            for (EncloseNode group : enclosingGroups) {
                calls.computeIfAbsent(group, ignored -> new ArrayList<>()).add(call);
            }
            break;
        default:
            break;
        }
    }

    private void findSubexpressionComponents(EncloseNode group,
            Map<EncloseNode, List<CallNode>> calls, Map<EncloseNode, Integer> index,
            Map<EncloseNode, Integer> lowlink, Map<EncloseNode, Integer> component,
            Set<EncloseNode> onStack, Deque<EncloseNode> stack, int[] nextIndex,
            int[] nextComponent, Set<Integer> recursiveComponents) {
        int groupIndex = nextIndex[0]++;
        index.put(group, groupIndex);
        lowlink.put(group, groupIndex);
        stack.push(group);
        onStack.add(group);

        for (CallNode call : calls.getOrDefault(group, List.of())) {
            EncloseNode target = call.target;
            if (!index.containsKey(target)) {
                findSubexpressionComponents(target, calls, index, lowlink, component,
                        onStack, stack, nextIndex, nextComponent, recursiveComponents);
                lowlink.put(group, Math.min(lowlink.get(group), lowlink.get(target)));
            } else if (onStack.contains(target)) {
                lowlink.put(group, Math.min(lowlink.get(group), index.get(target)));
            }
        }

        if (!lowlink.get(group).equals(index.get(group))) return;

        int componentId = nextComponent[0]++;
        int size = 0;
        boolean selfCall = false;
        EncloseNode member;
        do {
            member = stack.pop();
            onStack.remove(member);
            component.put(member, componentId);
            size++;
        } while (member != group);
        if (size == 1) {
            for (CallNode call : calls.getOrDefault(group, List.of())) {
                if (call.target == group) {
                    selfCall = true;
                    break;
                }
            }
        }
        if (size > 1 || selfCall) {
            recursiveComponents.add(componentId);
            for (Map.Entry<EncloseNode, Integer> entry : component.entrySet()) {
                if (entry.getValue() == componentId) entry.getKey().setRecursion();
            }
        }
    }

    private void setCallAttr(CallNode cn) {
        EncloseNode en = cn.lexicalTarget != null
                ? cn.lexicalTarget
                : env.memNodes[cn.groupNum];
        if (en == null) {
            if (syntax.op2OptionPerl()) {
                newValueException(PERL_REFERENCE_TO_NONEXISTENT_NAMED_GROUP);
            }
            newValueException(UNDEFINED_NAME_REFERENCE, cn.nameP, cn.nameEnd);
        }
        // PerlOnJava subroutine calls do not replace captures already visible
        // in the caller.  Generic Joni Perl-like syntaxes retain Joni's
        // established capture-publication behavior.
        cn.preserveCallerCaptures = "PERLONJAVA".equals(syntax.name);
        if ((cn.lexicalTarget == null && env.isMultiplexMemNode(cn.groupNum))
                || (isInsideDefine(en) && !isInsideDefine(cn))) {
            cn.setRecursion();
        }
        en.setCalled();
        cn.setTarget(en);
        env.btMemStart = BitStatus.bsOnAt(env.btMemStart, cn.groupNum);
        cn.unsetAddrList = env.unsetAddrList;
    }

    private static boolean isInsideDefine(Node node) {
        for (Node current = node.parent; current != null; current = current.parent) {
            if (current instanceof EncloseNode en && en.type == EncloseType.DEFINE) {
                return true;
            }
        }
        return false;
    }

    protected final void setupSubExpCall(Node node) {

        switch(node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode can = (ListNode)node;
            do {
                setupSubExpCall(can.value);
            } while ((can = can.tail) != null);
            break;

        case NodeType.QTFR:
            setupSubExpCall(((QuantifierNode)node).target);
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            if (en.recursionConditionNameP >= 0) {
                NameEntry ne = regex.nameToGroupNumbers(bytes,
                        en.recursionConditionNameP, en.recursionConditionNameEnd);
                if (ne == null) {
                    newValueException(UNDEFINED_NAME_REFERENCE,
                            en.recursionConditionNameP, en.recursionConditionNameEnd);
                }
                int[] refs = ne.getBackRefs();
                if (refs.length != 1 && !syntax.allowMultiplexDefinitionNameCall()) {
                    newValueException(MULTIPLEX_DEFINITION_NAME_CALL,
                            en.recursionConditionNameP, en.recursionConditionNameEnd);
                }
                en.recursionConditionGroup = refs[0];
            }
            if (en.assertionCondition != null) setupSubExpCall(en.assertionCondition);
            setupSubExpCall(en.target);
            break;

        case NodeType.CALL:
            CallNode cn = (CallNode)node;
            if (cn.groupNum != 0) {
                int gNum = cn.groupNum;

                if (Config.USE_NAMED_GROUP) {
                    if (env.numNamed > 0 && syntax.captureOnlyNamedGroup() && !isCaptureGroup(env.option)) {
                        newValueException(NUMBERED_BACKREF_OR_CALL_NOT_ALLOWED);
                    }
                } // USE_NAMED_GROUP
                if (gNum > env.numMem) newValueException(UNDEFINED_GROUP_REFERENCE, cn.nameP, cn.nameEnd);
                setCallAttr(cn);
            } else {
                if (Config.USE_NAMED_GROUP) {
                    if (Config.USE_PERL_SUBEXP_CALL && cn.nameP == cn.nameEnd) {
                        setCallAttr(cn);
                    } else {
                        NameEntry ne = regex.nameToGroupNumbers(cn.name, cn.nameP, cn.nameEnd);

                        if (ne == null) {
                            if (syntax.op2OptionPerl()) {
                                newValueException(PERL_REFERENCE_TO_NONEXISTENT_NAMED_GROUP);
                            }
                            newValueException(UNDEFINED_NAME_REFERENCE, cn.nameP, cn.nameEnd);
                        } else if (ne.backNum > 1 && !syntax.allowMultiplexDefinitionNameCall()) {
                            newValueException(MULTIPLEX_DEFINITION_NAME_CALL, cn.nameP, cn.nameEnd);
                        } else {
                            cn.groupNum = ne.backRef1; // ne.backNum == 1 ? ne.backRef1 : ne.backRefs[0]; // ??? need to check ?
                            if (ne.backNum == 1) {
                                cn.lexicalTarget = env.physicalNamedMemNode(
                                        ne.getPhysicalBackRefs()[0]);
                            }
                            if (ne.backNum > 1) cn.setRecursion();
                            setCallAttr(cn);
                        }
                    }
                }
            }
            break;

        case NodeType.ANCHOR:
            AnchorNode an = (AnchorNode)node;
            switch (an.type) {
            case AnchorType.PREC_READ:
            case AnchorType.PREC_READ_NOT:
            case AnchorType.LOOK_BEHIND:
            case AnchorType.LOOK_BEHIND_NOT:
                setupSubExpCall(an.target);
                break;
            }
            break;

        } // switch
    }

    /* divide different length alternatives in look-behind.
    (?<=A|B) ==> (?<=A)|(?<=B)
    (?<!A|B) ==> (?<!A)(?<!B)
     */
    private Node divideLookBehindAlternatives(Node node) {
        AnchorNode an = (AnchorNode)node;
        int anchorType = an.type;
        Node head = an.target;
        Node np = ((ListNode)head).value;

        node.replaceWith(head);

        Node tmp = node;
        node = head;
        head = tmp;

        ((ListNode)node).setValue(head);
        ((AnchorNode)head).setTarget(np);
        np = node;

        while ((np = ((ListNode)np).tail) != null) {
            AnchorNode insert = new AnchorNode(anchorType);
            insert.setTarget(((ListNode)np).value);
            ((ListNode)np).setValue(insert);
        }

        if (anchorType == AnchorType.LOOK_BEHIND_NOT) {
            np = node;
            do {
                ((ListNode)np).toListNode(); /* alt -> list */
            } while ((np = ((ListNode)np).tail) != null);
        }

        return node;
    }

    private Node setupLookBehind(AnchorNode node) {
        AcceptLengthInfo acceptLengths = getAcceptLengthInfo(node.target);
        if (acceptLengths != null && acceptLengths.hasAccept()) {
            int min = acceptLengths.acceptMin;
            int max = acceptLengths.acceptMax;
            if (acceptLengths.hasNormal()) {
                min = Math.min(min, acceptLengths.normalMin);
                max = Math.max(max, acceptLengths.normalMax);
            }
            if (syntax.op2OptionPerl() && max > 255) {
                newSyntaxException(PERL_LOOK_BEHIND_LONGER_THAN_255);
            }
            if (max <= 255) {
                node.variableLookBehindMin = min;
                node.variableLookBehindMax = max;
                node.variableLookBehindTargetLength = -1;
                warnVariableLookBehindCapture(node, min, max);
                returnCode = 0;
                return node;
            }
        }

        int len = getCharLengthTree(node.target);
        switch(returnCode) {
        case 0:
            if (syntax.op2OptionPerl() && len > 255) {
                newSyntaxException(PERL_LOOK_BEHIND_LONGER_THAN_255);
            }
            node.charLength = len;
            break;
        case GET_CHAR_LEN_VARLEN:
            if (!setupBoundedQuantifierLookBehind(node)) {
                CharLengthRange range = syntax.op2OptionPerl()
                        ? getCharLengthRange(node.target) : null;
                if (syntax.op2OptionPerl() && (range == null || range.max > 255)) {
                    newSyntaxException(PERL_LOOK_BEHIND_LONGER_THAN_255);
                }
                newSyntaxException(INVALID_LOOK_BEHIND_PATTERN);
            }
            break;
        case GET_CHAR_LEN_TOP_ALT_VARLEN:
            if (syntax.differentLengthAltLookBehind()) {
                CharLengthRange range = getCharLengthRange(node.target);
                if (range != null) {
                    warnVariableLookBehindCapture(node, range.min, range.max);
                }
                return divideLookBehindAlternatives(node);
            } else {
                newSyntaxException(INVALID_LOOK_BEHIND_PATTERN);
            }
        }
        return node;
    }

    private boolean setupBoundedQuantifierLookBehind(AnchorNode node) {
        if (!syntax.op2OptionPerl()) {
            return false;
        }
        if (node.target instanceof QuantifierNode quantifier && !isRepeatInfinite(quantifier.upper)) {
            int targetLength = getCharLengthTree(quantifier.target);
            if (returnCode == 0 && targetLength >= 0
                    && MinMaxLen.distanceMultiply(targetLength, quantifier.upper) <= 255) {
                node.variableLookBehindMin = quantifier.lower;
                node.variableLookBehindMax = quantifier.upper;
                node.variableLookBehindTargetLength = targetLength;
                returnCode = 0;
                return true;
            }
        }

        CharLengthRange range = getCharLengthRange(node.target);
        if (range == null || range.max > 255 || range.min == range.max) {
            return false;
        }
        node.variableLookBehindMin = range.min;
        node.variableLookBehindMax = range.max;
        node.variableLookBehindTargetLength = -1;
        warnVariableLookBehindCapture(node, range.min, range.max);
        returnCode = 0;
        return true;
    }

    private void warnVariableLookBehindCapture(AnchorNode node, int min, int max) {
        if (node.variableLookBehindCaptureWarned || min == max || !containsCapture(node.target,
                Collections.newSetFromMap(new IdentityHashMap<>()))) {
            return;
        }
        node.variableLookBehindCaptureWarned = true;
        String message = node.type == AnchorType.LOOK_BEHIND_NOT
                ? PERL_NEGATIVE_VARIABLE_LOOKBEHIND_CAPTURE
                : PERL_POSITIVE_VARIABLE_LOOKBEHIND_CAPTURE;
        env.warnings.warn(message, getEnd() - getBegin());
    }

    private boolean containsCapture(Node node, Set<Node> active) {
        if (node == null || !active.add(node)) return false;
        try {
            return switch (node.getType()) {
            case NodeType.LIST, NodeType.ALT -> {
                ListNode list = (ListNode)node;
                boolean found = false;
                do {
                    found |= containsCapture(list.value, active);
                } while (!found && (list = list.tail) != null);
                yield found;
            }
            case NodeType.QTFR -> containsCapture(((QuantifierNode)node).target, active);
            case NodeType.ANCHOR -> containsCapture(((AnchorNode)node).target, active);
            case NodeType.ENCLOSE -> {
                EncloseNode enclose = (EncloseNode)node;
                yield enclose.type == EncloseType.MEMORY
                        || containsCapture(enclose.target, active);
            }
            case NodeType.CALL -> containsCapture(((CallNode)node).target, active);
            default -> false;
            };
        } finally {
            active.remove(node);
        }
    }

    private static final class CharLengthRange {
        final int min;
        final int max;

        CharLengthRange(int min, int max) {
            this.min = min;
            this.max = max;
        }
    }

    /**
     * Character widths for paths that complete normally and paths terminated
     * by ACCEPT. ACCEPT is a matcher-boundary exit, so nodes after it in a list
     * do not contribute to that path's effective lookbehind width.
     */
    private static final class AcceptLengthInfo {
        int normalMin = MinMaxLen.INFINITE_DISTANCE;
        int normalMax;
        int acceptMin = MinMaxLen.INFINITE_DISTANCE;
        int acceptMax;

        boolean hasNormal() {
            return normalMin != MinMaxLen.INFINITE_DISTANCE;
        }

        boolean hasAccept() {
            return acceptMin != MinMaxLen.INFINITE_DISTANCE;
        }

        void addNormal(int min, int max) {
            normalMin = Math.min(normalMin, min);
            normalMax = Math.max(normalMax, max);
        }

        void addAccept(int min, int max) {
            acceptMin = Math.min(acceptMin, min);
            acceptMax = Math.max(acceptMax, max);
        }
    }

    private AcceptLengthInfo getAcceptLengthInfo(Node node) {
        return getAcceptLengthInfo(node,
                Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private AcceptLengthInfo getAcceptLengthInfo(Node node, Set<Node> activeCalls) {
        if (node instanceof ControlVerbNode control) {
            AcceptLengthInfo info = new AcceptLengthInfo();
            if (control.kind == ControlVerbNode.Kind.ACCEPT) info.addAccept(0, 0);
            else info.addNormal(0, 0);
            return info;
        }
        if (node instanceof CalloutNode) return null;

        switch (node.getType()) {
        case NodeType.LIST: {
            AcceptLengthInfo result = new AcceptLengthInfo();
            result.addNormal(0, 0);
            ListNode list = (ListNode)node;
            do {
                AcceptLengthInfo item = getAcceptLengthInfo(list.value, activeCalls);
                if (item == null) return null;
                AcceptLengthInfo next = new AcceptLengthInfo();
                if (result.hasAccept()) {
                    next.addAccept(result.acceptMin, result.acceptMax);
                }
                if (result.hasNormal() && item.hasAccept()) {
                    next.addAccept(
                            MinMaxLen.distanceAdd(result.normalMin, item.acceptMin),
                            MinMaxLen.distanceAdd(result.normalMax, item.acceptMax));
                }
                if (result.hasNormal() && item.hasNormal()) {
                    next.addNormal(
                            MinMaxLen.distanceAdd(result.normalMin, item.normalMin),
                            MinMaxLen.distanceAdd(result.normalMax, item.normalMax));
                }
                result = next;
            } while ((list = list.tail) != null);
            return result;
        }
        case NodeType.ALT: {
            AcceptLengthInfo result = new AcceptLengthInfo();
            ListNode alt = (ListNode)node;
            do {
                AcceptLengthInfo branch = getAcceptLengthInfo(alt.value, activeCalls);
                if (branch == null) return null;
                if (branch.hasNormal()) result.addNormal(branch.normalMin, branch.normalMax);
                if (branch.hasAccept()) result.addAccept(branch.acceptMin, branch.acceptMax);
            } while ((alt = alt.tail) != null);
            return result;
        }
        case NodeType.STR: {
            StringNode string = (StringNode)node;
            int length = string.length(enc);
            AcceptLengthInfo info = new AcceptLengthInfo();
            info.addNormal(string.isAmbig() && string.isDontGetOptInfo() && length > 1 ? 1 : length,
                    length);
            return info;
        }
        case NodeType.CTYPE:
        case NodeType.CCLASS:
        case NodeType.CANY: {
            AcceptLengthInfo info = new AcceptLengthInfo();
            info.addNormal(1, 1);
            return info;
        }
        case NodeType.QTFR: {
            QuantifierNode quantifier = (QuantifierNode)node;
            if (isRepeatInfinite(quantifier.upper)) return null;
            AcceptLengthInfo target = getAcceptLengthInfo(quantifier.target, activeCalls);
            if (target == null) return null;
            AcceptLengthInfo info = new AcceptLengthInfo();
            if (target.hasNormal()) {
                info.addNormal(
                        MinMaxLen.distanceMultiply(target.normalMin, quantifier.lower),
                        MinMaxLen.distanceMultiply(target.normalMax, quantifier.upper));
            } else if (quantifier.lower == 0) {
                info.addNormal(0, 0);
            }
            if (target.hasAccept() && quantifier.upper > 0) {
                int repeatsBeforeAccept = target.hasNormal() ? quantifier.upper - 1 : 0;
                info.addAccept(target.acceptMin,
                        MinMaxLen.distanceAdd(
                                MinMaxLen.distanceMultiply(target.normalMax, repeatsBeforeAccept),
                                target.acceptMax));
            }
            return info;
        }
        case NodeType.ENCLOSE: {
            EncloseNode enclose = (EncloseNode)node;
            if (enclose.type == EncloseType.ABSENT) return null;
            if (enclose.type == EncloseType.DEFINE) {
                AcceptLengthInfo info = new AcceptLengthInfo();
                info.addNormal(0, 0);
                return info;
            }
            return getAcceptLengthInfo(enclose.target, activeCalls);
        }
        case NodeType.ANCHOR: {
            // Nested assertions are their own ACCEPT boundary.
            AcceptLengthInfo info = new AcceptLengthInfo();
            info.addNormal(0, 0);
            return info;
        }
        case NodeType.CALL: {
            CallNode call = (CallNode)node;
            if (!activeCalls.add(call.target)) return null;
            try {
                AcceptLengthInfo target = getAcceptLengthInfo(call.target, activeCalls);
                if (target == null) return null;

                // ACCEPT terminates the called subexpression rather than the
                // containing lookbehind, so both target exit kinds are normal
                // completions at the call site.
                AcceptLengthInfo info = new AcceptLengthInfo();
                if (target.hasNormal()) {
                    info.addNormal(target.normalMin, target.normalMax);
                }
                if (target.hasAccept()) {
                    info.addNormal(target.acceptMin, target.acceptMax);
                }
                return info;
            } finally {
                activeCalls.remove(call.target);
            }
        }
        default:
            return null;
        }
    }

    private CharLengthRange getCharLengthRange(Node node) {
        return getCharLengthRange(node,
                Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private CharLengthRange getCharLengthRange(Node node, Set<Node> activeCalls) {
        switch (node.getType()) {
        case NodeType.LIST: {
            int min = 0;
            int max = 0;
            ListNode list = (ListNode)node;
            do {
                CharLengthRange item = getCharLengthRange(list.value, activeCalls);
                if (item == null) return null;
                min = MinMaxLen.distanceAdd(min, item.min);
                max = MinMaxLen.distanceAdd(max, item.max);
            } while ((list = list.tail) != null);
            return new CharLengthRange(min, max);
        }
        case NodeType.ALT: {
            int min = MinMaxLen.INFINITE_DISTANCE;
            int max = 0;
            ListNode alt = (ListNode)node;
            do {
                CharLengthRange branch = getCharLengthRange(alt.value, activeCalls);
                if (branch == null) return null;
                min = Math.min(min, branch.min);
                max = Math.max(max, branch.max);
            } while ((alt = alt.tail) != null);
            return new CharLengthRange(min, max);
        }
        case NodeType.STR: {
            StringNode string = (StringNode)node;
            int length = string.length(enc);
            return new CharLengthRange(
                    string.isAmbig() && string.isDontGetOptInfo() && length > 1 ? 1 : length,
                    length);
        }
        case NodeType.CTYPE:
        case NodeType.CCLASS:
        case NodeType.CANY:
            return new CharLengthRange(1, 1);
        case NodeType.QTFR: {
            QuantifierNode quantifier = (QuantifierNode)node;
            if (isRepeatInfinite(quantifier.upper)) return null;
            CharLengthRange target = getCharLengthRange(quantifier.target, activeCalls);
            if (target == null) return null;
            return new CharLengthRange(
                    MinMaxLen.distanceMultiply(target.min, quantifier.lower),
                    MinMaxLen.distanceMultiply(target.max, quantifier.upper));
        }
        case NodeType.ENCLOSE: {
            EncloseNode enclose = (EncloseNode)node;
            if (enclose.type == EncloseType.ABSENT) return null;
            if (enclose.type == EncloseType.DEFINE) return new CharLengthRange(0, 0);
            return getCharLengthRange(enclose.target, activeCalls);
        }
        case NodeType.ANCHOR:
            return new CharLengthRange(0, 0);
        case NodeType.CALL: {
            CallNode call = (CallNode)node;
            if (!activeCalls.add(call.target)) return null;
            try {
                return getCharLengthRange(call.target, activeCalls);
            } finally {
                activeCalls.remove(call.target);
            }
        }
        default:
            return null;
        }
    }

    private void nextSetup(Node node, Node nextNode) {
        retry: while(true) {

        int type = node.getType();
        if (type == NodeType.QTFR) {
            QuantifierNode qn = (QuantifierNode)node;
            if (qn.greedy && isRepeatInfinite(qn.upper)) {
                if (Config.USE_QTFR_PEEK_NEXT) {
                    StringNode n = (StringNode)getHeadValueNode(nextNode, true);
                    /* '\0': for UTF-16BE etc... */
                    if (n != null && n.bytes[n.p] != 0) {
                        qn.nextHeadExact = n;
                    }
                } // USE_QTFR_PEEK_NEXT

                /* automatic possessification a*b ==> (?>a*)b */
                if (qn.lower <= 1) {
                    if (qn.target.isSimple()) {
                        Node x = getHeadValueNode(qn.target, false);
                        if (x != null) {
                            Node y = getHeadValueNode(nextNode, false);
                            if (y != null && isNotIncluded(x, y)) {
                                EncloseNode en = new EncloseNode(EncloseType.STOP_BACKTRACK);
                                en.setStopBtSimpleRepeat();
                                node.replaceWith(en);
                                en.setTarget(node);
                            }
                        }
                    }
                }
            }
        } else if (type == NodeType.ENCLOSE) {
            EncloseNode en = (EncloseNode)node;
            if (en.isMemory()) {
                node = en.target;
                continue retry;
            }
        }

        break;
        } // while
    }

    private void updateStringNodeCaseFoldSingleByte(StringNode sn, byte[]toLower) {
        int end = sn.end;
        byte[]bytes = sn.bytes;
        int sp = 0;
        int p = sn.p;

        while (p < end) {
            byte lower = toLower[bytes[p] & 0xff];
            if (lower != bytes[p]) {
                byte[]sbuf = new byte[end - sn.p];
                System.arraycopy(bytes, sn.p, sbuf, 0, sp);

                while (p < end) sbuf[sp++] = toLower[bytes[p++] & 0xff];

                sn.set(sbuf, 0, sp);
                break;
            } else {
                sp++;
                p++;
            }
        }
    }

    private void updateStringNodeCaseFoldMultiByte(StringNode sn) {
        byte[]bytes = sn.bytes;
        int end = sn.end;
        value = sn.p;
        int sp = 0;
        byte[]buf = new byte[Config.ENC_MBC_CASE_FOLD_MAXLEN];

        while (value < end) {
            int ovalue = value;
            int len = PerlCaseFold.mbcCaseFold(enc, regex.caseFoldFlagFor(regex.options), bytes, this, end, buf);

            for (int i = 0; i < len; i++) {
                if (bytes[ovalue + i] != buf[i]) {

                    byte[]sbuf = new byte[sn.length() << 1];
                    System.arraycopy(bytes, sn.p, sbuf, 0, ovalue - sn.p);
                    value = ovalue;
                    while (value < end) {
                        len = PerlCaseFold.mbcCaseFold(enc, regex.caseFoldFlagFor(regex.options), bytes, this, end, buf);
                        for (i = 0; i < len; i++) {
                            if (sp >= sbuf.length) {
                                byte[]tmp = new byte[sbuf.length << 1];
                                System.arraycopy(sbuf, 0, tmp, 0, sbuf.length);
                                sbuf = tmp;
                            }
                            sbuf[sp++] = buf[i];
                        }
                    }
                    sn.set(sbuf, 0, sp);
                    return;
                }
            }
            sp += len;
        }
    }

    private void updateStringNodeCaseFold(Node node) {
        StringNode sn = (StringNode)node;
        boolean singleSourceCharacter = sn.length(enc) == 1;
        int sourceCodePoint = singleSourceCharacter
                ? enc.mbcToCode(sn.bytes, sn.p, sn.end) : -1;
        byte[] toLower = enc.toLowerCaseTable();
        if (toLower != null) {
            updateStringNodeCaseFoldSingleByte(sn, toLower);
        } else {
            updateStringNodeCaseFoldMultiByte(sn);
        }
        if (singleSourceCharacter && PerlCaseFold.fullFoldLength(sourceCodePoint) > 1) {
            sn.setDebugSingleSourceMultiFold();
        }
    }

    private Node retainPerlLocaleFoldString(StringNode node) {
        updateStringNodeCaseFold(node);
        node.setAmbig();
        node.setDontGetOptInfo();
        return node;
    }

    private Node retainPerlLocaleRuntimeFoldString(StringNode node) {
        // The active non-UTF-8 locale is selected only when a matcher is
        // created. Preserve source characters here: matcher-local comparison
        // supplies simple locale folds and deliberately cannot consume a
        // variable-length Unicode fold such as sharp-s versus "ss".
        node.setAmbig();
        node.setDontGetOptInfo();
        return node;
    }

    private Node expandCaseFoldMakeRemString(byte[]bytes, int p, int end) {
        StringNode node = new StringNode(bytes, p, end);

        boolean singleSourceCharacter = enc.strLength(bytes, p, end) == 1;

        updateStringNodeCaseFold(node);
        if (singleSourceCharacter && node.length(enc) > 1) {
            node.setDebugSingleSourceMultiFold();
        }
        node.setAmbig();
        node.setDontGetOptInfo();
        return node;
    }

    private boolean isCaseFoldVariableLength(int itemNum, CaseFoldCodeItem[] items, int slen) {
        for(int i = 0; i < itemNum; i++) {
            if (items[i].byteLen != slen || items[i].code.length != 1) return true;
        }
        return false;
    }

    private boolean expandCaseFoldStringAlt(int itemNum, CaseFoldCodeItem[]items,
                                              byte[]bytes, int p, int slen, int end, ObjPtr<Node> node) {
        boolean varlen = false;
        for (int i=0; i<itemNum; i++) {
            if (items[i].byteLen != slen) {
                varlen = true;
                break;
            }
        }

        ListNode varANode = null, altNode, listNode;
        if (varlen) {
            node.p = varANode = newAlt(null, null);

            listNode = newList(null, null);
            varANode.setValue(listNode);

            altNode = newAlt(null, null);
            listNode.setValue(altNode);
        } else {
            node.p = altNode = newAlt(null, null);
        }

        StringNode snode = new StringNode(bytes, p, p + slen);
        altNode.setValue(snode);

        for (int i=0; i<itemNum; i++) {
            snode = new StringNode();

            for (int j = 0; j < items[i].code.length; j++) snode.catCode(items[i].code[j], enc);
            int sourceCodePoint = enc.mbcToCode(bytes, p, p + slen);
            if (enc.strLength(bytes, p, p + slen) == 1
                    && PerlCaseFold.fullFoldLength(sourceCodePoint) > 1) {
                snode.setDebugSingleSourceMultiFold();
            }

            ListNode an = newAlt(null, null);
            if (items[i].byteLen != slen) {
                int q = p + items[i].byteLen;
                if (q < end) {
                    Node rem = expandCaseFoldMakeRemString(bytes, q, end);

                    listNode = ListNode.listAdd(null, snode);
                    ListNode.listAdd(listNode, rem);
                    an.setValue(listNode);
                } else {
                    an.setValue(snode);
                }
                varANode.setTail(an);
                varANode = an;
            } else {
                an.setValue(snode);
                altNode.setTail(an);
                altNode = an;
            }
        }
        return varlen;
    }

    private static final int THRESHOLD_CASE_FOLD_ALT_FOR_EXPANSION = 8;

    private boolean perlAsciiStrictSourceCrossesIntoAscii(byte[] bytes, int p, int end,
                                                           int codePoint) {
        if (Encoding.isAscii(codePoint)) return false;

        int fullFoldLength = PerlCaseFold.fullFoldLength(codePoint);
        for (int index = 0; index < fullFoldLength; index++) {
            if (Encoding.isAscii(PerlCaseFold.fullFoldCodePoint(codePoint, index))) {
                return true;
            }
        }

        int firstEnd = p + enc.length(bytes, p, end);
        CaseFoldCodeItem[] items = PerlCaseFold.caseFoldCodes(enc,
                regex.caseFoldFlag, bytes, p, end);
        for (CaseFoldCodeItem item : items) {
            for (int foldedCodePoint : item.code) {
                if (Encoding.isAscii(foldedCodePoint)) return true;
            }
            int itemEnd = p + item.byteLen;
            if (itemEnd > firstEnd && itemEnd <= end
                    && !perlAsciiStrictAllNonAscii(bytes, p, itemEnd)) {
                return true;
            }
        }
        return false;
    }

    private Node perlAsciiStrictProtectedFoldNode(byte[] bytes, int p, int end) {
        StringNode exact = new StringNode(bytes, p, end);
        exact.setRaw();
        ListNode alternatives = newAlt(exact, null);
        ListNode tail = alternatives;

        CaseFoldCodeItem[] items = PerlCaseFold.caseFoldCodes(enc,
                regex.caseFoldFlag, bytes, p, end);
        for (CaseFoldCodeItem item : items) {
            if (item.byteLen != end - p) continue;
            boolean allNonAscii = true;
            for (int foldedCodePoint : item.code) {
                if (Encoding.isAscii(foldedCodePoint)) {
                    allNonAscii = false;
                    break;
                }
            }
            if (!allNonAscii) continue;

            StringNode folded = new StringNode();
            for (int foldedCodePoint : item.code) folded.catCode(foldedCodePoint, enc);
            folded.setRaw();
            ListNode alternative = newAlt(folded, null);
            tail.setTail(alternative);
            tail = alternative;
        }
        int sourceCodePoint = enc.mbcToCode(bytes, p, end);
        if (enc.length(bytes, p, end) == end - p) {
            int fullLength = PerlCaseFold.fullFoldLength(sourceCodePoint);
            if (fullLength > 1) {
                int[] folded = new int[fullLength];
                for (int index = 0; index < fullLength; index++) {
                    folded[index] = PerlCaseFold.fullFoldCodePoint(
                            sourceCodePoint, index);
                }
                int sourceCount = PerlCaseFold.reverseFullFoldSourceCount(
                        folded, 0, folded.length);
                for (int index = 0; index < sourceCount; index++) {
                    int siblingCodePoint = PerlCaseFold.reverseFullFoldSourceAt(
                            folded, 0, folded.length, index);
                    if (siblingCodePoint == sourceCodePoint
                            || Encoding.isAscii(siblingCodePoint)) continue;
                    StringNode sibling = new StringNode();
                    sibling.catCode(siblingCodePoint, enc);
                    sibling.setRaw();
                    ListNode alternative = newAlt(sibling, null);
                    tail.setTail(alternative);
                    tail = alternative;
                }
            }
        }
        return alternatives.tail == null ? exact : alternatives;
    }

    private boolean perlAsciiStrictAllNonAscii(byte[] bytes, int p, int end) {
        while (p < end) {
            if (Encoding.isAscii(enc.mbcToCode(bytes, p, end))) return false;
            p += enc.length(bytes, p, end);
        }
        return true;
    }

    private int perlAsciiStrictSafeMultiSourceEnd(byte[] bytes, int p, int end,
                                                   int singleEnd) {
        int safeEnd = singleEnd;
        CaseFoldCodeItem[] items = PerlCaseFold.caseFoldCodes(enc,
                regex.caseFoldFlag, bytes, p, end);
        for (CaseFoldCodeItem item : items) {
            int itemEnd = p + item.byteLen;
            if (itemEnd <= singleEnd || itemEnd > end ||
                    !perlAsciiStrictAllNonAscii(bytes, p, itemEnd)) continue;

            boolean allNonAscii = true;
            for (int foldedCodePoint : item.code) {
                if (Encoding.isAscii(foldedCodePoint)) {
                    allNonAscii = false;
                    break;
                }
            }
            if (allNonAscii && itemEnd > safeEnd) safeEnd = itemEnd;
        }
        return safeEnd;
    }

    private Node protectPerlAsciiStrictCrossings(StringNode source, int state) {
        byte[] bytes = source.bytes;
        int segmentStart = source.p;
        int p = source.p;
        ListNode root = null;
        ListNode tail = null;

        while (p < source.end) {
            int codePoint = enc.mbcToCode(bytes, p, source.end);
            int next = p + enc.length(bytes, p, source.end);
            if (perlAsciiStrictSourceCrossesIntoAscii(
                    bytes, p, source.end, codePoint)) {
                next = perlAsciiStrictSafeMultiSourceEnd(
                        bytes, p, source.end, next);
                if (segmentStart < p) {
                    ListNode segment = ListNode.newList(
                            new StringNode(bytes, segmentStart, p), null);
                    if (root == null) root = segment;
                    else tail.setTail(segment);
                    tail = segment;
                }

                ListNode segment = ListNode.newList(
                        perlAsciiStrictProtectedFoldNode(bytes, p, next), null);
                if (root == null) root = segment;
                else tail.setTail(segment);
                tail = segment;
                segmentStart = next;
            }
            p = next;
        }

        if (root == null) return source;
        if (segmentStart < source.end) {
            tail.setTail(ListNode.newList(
                    new StringNode(bytes, segmentStart, source.end), null));
        }
        source.replaceWith(root);
        setupTree(root, state);
        return root;
    }

    private Node expandCaseFoldString(Node node) {
        StringNode sn = (StringNode)node;

        if (sn.isAmbig() || sn.length() <= 0) return node;

        byte[]bytes = sn.bytes;
        int p = sn.p;
        int end = sn.end;
        int altNum = 1;

        ListNode topRoot = null, root = null;
        ObjPtr<Node> prevNode = new ObjPtr<>();
        StringNode stringNode = null;

        while (p < end) {
            CaseFoldCodeItem[]items = PerlCaseFold.caseFoldCodes(enc,
                    regex.caseFoldFlagFor(regex.options), bytes, p, end);
            int len = enc.length(bytes, p, end);

            if (items.length == 0 || !isCaseFoldVariableLength(items.length, items, len)) {
                if (stringNode == null) {
                    if (root == null && prevNode.p != null) {
                        topRoot = root = ListNode.listAdd(null, prevNode.p);
                    }

                    prevNode.p = stringNode = new StringNode(); // onig_node_new_str(NULL, NULL);

                    if (root != null) ListNode.listAdd(root, stringNode);

                }

                stringNode.catBytes(bytes, p, p + len);
            } else {
                altNum *= (items.length + 1);
                if (altNum > THRESHOLD_CASE_FOLD_ALT_FOR_EXPANSION) break;
                if (stringNode != null) {
                    updateStringNodeCaseFold(stringNode);
                    stringNode.setAmbig();
                }

                if (root == null && prevNode.p != null) {
                    topRoot = root = ListNode.listAdd(null, prevNode.p);
                }

                if (expandCaseFoldStringAlt(items.length, items, bytes, p, len, end, prevNode)) { // if (r == 1)
                    if (root == null) {
                        topRoot = (ListNode)prevNode.p;
                    } else {
                        ListNode.listAdd(root, prevNode.p);
                    }

                    root = (ListNode)((ListNode)prevNode.p).value;
                } else { /* r == 0 */
                    if (root != null) ListNode.listAdd(root, prevNode.p);
                }
                stringNode = null;
            }
            p += len;
        }

        if (stringNode != null) {
            updateStringNodeCaseFold(stringNode);
            stringNode.setAmbig();
        }

        if (p < end) {
            Node srem = expandCaseFoldMakeRemString(bytes, p, end);

            if (prevNode.p != null && root == null) {
                topRoot = root = ListNode.listAdd(null, prevNode.p);
            }

            if (root == null) {
                prevNode.p = srem;
            } else {
                ListNode.listAdd(root, srem);
            }
        }
        /* ending */
        Node xnode = topRoot != null ? topRoot : prevNode.p;
        xnode = addPerlReverseFoldPartitions(sn, xnode);
        xnode = addPerlSimpleFoldClassPartitions(sn, xnode);

        node.replaceWith(xnode);
        return xnode;
    }

    private Node addPerlSimpleFoldClassPartitions(StringNode source, Node expanded) {
        if (!syntax.op2OptionPerl() || Option.isPerlAsciiStrict(regex.options)
                || Option.isPerlBytePattern(regex.options)) {
            return expanded;
        }

        ListNode root = null;
        ListNode tail = null;
        int literalStart = source.p;
        boolean hasPerlOnlySibling = false;

        for (int p = source.p; p < source.end;) {
            int next = p + enc.length(source.bytes, p, source.end);
            int codePoint = enc.mbcToCode(source.bytes, p, source.end);
            int foldLength = PerlCaseFold.simpleFoldClassLength(codePoint);
            // JCodings already supplies ordinary two-member case pairs.  Only
            // materialize a class when Perl's pinned relation contributes an
            // extra sibling such as Kelvin or Angstrom; otherwise this would
            // needlessly discard an exact-literal optimizer candidate.
            if (foldLength <= 2 && !perlSimpleFoldNeedsPartition(codePoint)
                    && perlSimpleFoldClassIsNative(source.bytes, p, next,
                    codePoint, foldLength)) {
                p = next;
                continue;
            }

            boolean hasSibling = false;
            for (int index = 0; index < foldLength; index++) {
                int folded = PerlCaseFold.simpleFoldClassCodePoint(codePoint, index);
                if (folded != codePoint && !PerlCaseFold.isTurkicSourceExcluded(folded)) {
                    hasSibling = true;
                    break;
                }
            }
            if (!hasSibling || PerlCaseFold.isTurkicSourceExcluded(codePoint)) {
                p = next;
                continue;
            }

            if (literalStart < p) {
                ListNode literal = ListNode.newList(
                        new StringNode(source.bytes, literalStart, p), null);
                if (root == null) root = literal;
                else tail.setTail(literal);
                tail = literal;
            }

            CClassNode closure = new CClassNode();
            for (int index = 0; index < foldLength; index++) {
                int folded = PerlCaseFold.simpleFoldClassCodePoint(codePoint, index);
                if (!PerlCaseFold.isTurkicSourceExcluded(folded)) {
                    closure.addCodeRange(env, folded, folded, false);
                }
            }
            ListNode closureNode = ListNode.newList(closure, null);
            if (root == null) root = closureNode;
            else tail.setTail(closureNode);
            tail = closureNode;

            literalStart = next;
            p = next;
            hasPerlOnlySibling = true;
        }

        if (!hasPerlOnlySibling) return expanded;
        if (literalStart < source.end) {
            ListNode literal = ListNode.newList(
                    new StringNode(source.bytes, literalStart, source.end), null);
            tail.setTail(literal);
        }
        ListNode alternatives = newAlt(expanded, null);
        alternatives.setTail(newAlt(root, null));
        return alternatives;
    }

    private boolean perlSimpleFoldNeedsPartition(int codePoint) {
        // JCodings exposes the case-fold query for these pinned pairs but does
        // not make its literal matcher accept the reverse source.  Keep this
        // exceptional relation explicit rather than broadening every ordinary
        // two-member literal and losing the exact-literal optimizer.
        return codePoint == 0x023a || codePoint == 0x023e
                || codePoint == 0x2c65 || codePoint == 0x2c66;
    }

    private boolean perlSimpleFoldClassIsNative(byte[] bytes, int p, int next,
                                                int codePoint, int foldLength) {
        if (foldLength <= 1) return true;

        CaseFoldCodeItem[] items = PerlCaseFold.caseFoldCodes(enc,
                regex.caseFoldFlagFor(regex.options), bytes, p, next);
        for (int index = 0; index < foldLength; index++) {
            int sibling = PerlCaseFold.simpleFoldClassCodePoint(codePoint, index);
            if (sibling == codePoint) continue;

            boolean found = false;
            for (CaseFoldCodeItem item : items) {
                if (item.byteLen == next - p && item.code.length == 1
                        && item.code[0] == sibling) {
                    found = true;
                    break;
                }
            }
            if (!found) return false;
        }
        return true;
    }

    private Node addPerlReverseFoldPartitions(StringNode source, Node expanded) {
        if (!syntax.op2OptionPerl() || Option.isPerlAsciiStrict(regex.options)
                || Option.isPerlBytePattern(regex.options)) {
            return expanded;
        }

        int sourceLength = 0;
        int canonicalLength = 0;
        boolean hasFullFold = false;
        for (int p = source.p; p < source.end;) {
            int codePoint = enc.mbcToCode(source.bytes, p, source.end);
            int fullLength = PerlCaseFold.fullFoldLength(codePoint);
            canonicalLength += fullLength == 0 ? 1 : fullLength;
            hasFullFold |= fullLength > 1;
            sourceLength++;
            p += enc.length(source.bytes, p, source.end);
        }
        if (sourceLength < 2) {
            return expanded;
        }

        int[] canonical = new int[canonicalLength];
        boolean[] asciiProvenance = new boolean[canonicalLength];
        int offset = 0;
        for (int p = source.p; p < source.end;) {
            int codePoint = enc.mbcToCode(source.bytes, p, source.end);
            boolean sourceIsAscii = Encoding.isAscii(codePoint);
            int fullLength = PerlCaseFold.fullFoldLength(codePoint);
            if (fullLength == 0) {
                int simpleLength = PerlCaseFold.simpleFoldClassLength(codePoint);
                int simpleFold = simpleLength == 0 ? codePoint
                        : PerlCaseFold.simpleFoldClassCodePoint(codePoint, 0);
                canonical[offset++] = Character.toLowerCase(simpleFold);
                asciiProvenance[offset - 1] = sourceIsAscii;
            } else {
                for (int index = 0; index < fullLength; index++) {
                    canonical[offset++] = PerlCaseFold.fullFoldCodePoint(
                            codePoint, index);
                    asciiProvenance[offset - 1] = sourceIsAscii;
                }
            }
            p += enc.length(source.bytes, p, source.end);
        }

        if (!hasFullFold && !hasReverseFullFoldSequence(canonical)) {
            return expanded;
        }

        ArrayList<int[]> variants = new ArrayList<>();
        collectPerlReverseFoldPartitions(canonical, 0, new int[canonical.length],
                0, false, variants, asciiProvenance, false);
        if (variants.isEmpty()) return expanded;

        ListNode alternatives = newAlt(expanded, null);
        ListNode tail = alternatives;
        for (int[] variant : variants) {
            StringNode candidate = new StringNode();
            for (int codePoint : variant) candidate.catCode(codePoint, enc);
            candidate.setRaw();
            ListNode alternative = newAlt(candidate, null);
            tail.setTail(alternative);
            tail = alternative;
        }
        return alternatives;
    }

    private boolean hasReverseFullFoldSequence(int[] codePoints) {
        for (int offset = 0; offset < codePoints.length; offset++) {
            for (int length = 2; length <= 3 && offset + length <= codePoints.length;
                    length++) {
                if (PerlCaseFold.reverseFullFoldSourceCount(
                        codePoints, offset, length) > 0) return true;
            }
        }
        return false;
    }

    private void collectPerlReverseFoldPartitions(int[] canonical, int offset,
            int[] path, int pathLength, boolean usedReverse,
            ArrayList<int[]> variants, boolean[] asciiProvenance,
            boolean asciiStrict) {
        if (variants.size() >= THRESHOLD_CASE_FOLD_ALT_FOR_EXPANSION) return;
        if (offset == canonical.length) {
            if (usedReverse) {
                variants.add(java.util.Arrays.copyOf(path, pathLength));
            }
            return;
        }

        path[pathLength] = canonical[offset];
        collectPerlReverseFoldPartitions(canonical, offset + 1, path,
                pathLength + 1, usedReverse, variants,
                asciiProvenance, asciiStrict);
        for (int length = 2; length <= 3 && offset + length <= canonical.length;
                length++) {
            int count = PerlCaseFold.reverseFullFoldSourceCount(
                    canonical, offset, length);
            for (int index = 0; index < count; index++) {
                int source = PerlCaseFold.reverseFullFoldSourceAt(
                        canonical, offset, length, index);
                if (asciiStrict && !reverseFoldAsciiCompatible(
                        source, asciiProvenance, offset, length)) continue;
                path[pathLength] = source;
                collectPerlReverseFoldPartitions(canonical, offset + length,
                        path, pathLength + 1, true, variants,
                        asciiProvenance, asciiStrict);
                if (variants.size() >= THRESHOLD_CASE_FOLD_ALT_FOR_EXPANSION) {
                    return;
                }
            }
        }
    }

    private boolean reverseFoldAsciiCompatible(int source,
            boolean[] asciiProvenance, int offset, int length) {
        boolean sourceIsAscii = Encoding.isAscii(source);
        for (int index = offset; index < offset + length; index++) {
            if (asciiProvenance[index] != sourceIsAscii) return false;
        }
        return true;
    }

    private Node expandPerlByteAsciiFoldString(StringNode source, int state) {
        ListNode root = null;
        ListNode sequenceTail = null;
        boolean expanded = false;

        for (int p = source.p; p < source.end;) {
            int next = p + enc.length(source.bytes, p, source.end);
            int codePoint = enc.mbcToCode(source.bytes, p, source.end);
            StringNode exact = new StringNode(source.bytes, p, next);
            exact.setRaw();
            ListNode alternatives = newAlt(exact, null);
            ListNode tail = alternatives;

            if (Encoding.isAscii(codePoint)) {
                int foldLength = PerlCaseFold.simpleFoldClassLength(codePoint);
                for (int index = 0; index < foldLength; index++) {
                    int folded = PerlCaseFold.simpleFoldClassCodePoint(codePoint, index);
                    if (folded == codePoint || !Encoding.isAscii(folded)) continue;
                    StringNode sibling = new StringNode();
                    sibling.catCode(folded, enc);
                    sibling.setRaw();
                    ListNode alternative = newAlt(sibling, null);
                    tail.setTail(alternative);
                    tail = alternative;
                    expanded = true;
                }
            }

            Node part = alternatives.tail == null ? exact : alternatives;
            ListNode segment = ListNode.newList(part, null);
            if (root == null) root = segment;
            else sequenceTail.setTail(segment);
            sequenceTail = segment;
            p = next;
        }

        if (!expanded) {
            source.setRaw();
            return source;
        }
        source.replaceWith(root);
        setupTree(root, state);
        return root;
    }

    private boolean isUnsafePerlMultiFoldOptimizationBoundary(StringNode node) {
        if (!syntax.op2OptionPerl() || node.length() == 0) return false;

        int first = enc.mbcToCode(node.bytes, node.p, node.end);
        if (PerlCaseFold.isMultiFoldComponent(first)) return true;

        int last = node.p;
        int p = node.p;
        while (p < node.end) {
            last = p;
            p += enc.length(node.bytes, p, node.end);
        }
        return PerlCaseFold.isMultiFoldComponent(
                enc.mbcToCode(node.bytes, last, node.end));
    }

    private void disableUnsafePerlMultiFoldOptimization(Node node) {
        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode list = (ListNode)node;
            do {
                disableUnsafePerlMultiFoldOptimization(list.value);
            } while ((list = list.tail) != null);
            break;
        case NodeType.STR:
            StringNode string = (StringNode)node;
            if (isUnsafePerlMultiFoldOptimizationBoundary(string)) {
                string.setDontGetOptInfo();
            }
            break;
        default:
            break;
        }
    }

    private static final int CEC_THRES_NUM_BIG_REPEAT       = 512;
    private static final int CEC_INFINITE_NUM               = 0x7fffffff;

    private static final int CEC_IN_INFINITE_REPEAT         = (1<<0);
    private static final int CEC_IN_FINITE_REPEAT           = (1<<1);
    private static final int CEC_CONT_BIG_REPEAT            = (1<<2);

    protected final int setupCombExpCheck(Node node, int state) {
        int r = state;
        int ret;

        switch (node.getType()) {
        case NodeType.LIST:
            ListNode ln = (ListNode)node;

            do {
                r = setupCombExpCheck(ln.value, r);
                //prev = ((ConsAltNode)node).value;
            } while (r >= 0 && (ln = ln.tail) != null);
            break;

        case NodeType.ALT:
            ListNode an = (ListNode)node;
            do {
                ret = setupCombExpCheck(an.value, state);
                r |= ret;
            } while (ret >= 0 && (an = an.tail) != null);
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            int childState = state;
            int addState = 0;
            int varNum;

            if (!isRepeatInfinite(qn.upper)) {
                if (qn.upper > 1) {
                    /* {0,1}, {1,1} are allowed */
                    childState |= CEC_IN_FINITE_REPEAT;

                    /* check (a*){n,m}, (a+){n,m} => (a*){n,n}, (a+){n,n} */
                    if (env.backrefedMem == 0) {
                        if (qn.target.getType() == NodeType.ENCLOSE) {
                            EncloseNode en = (EncloseNode)qn.target;
                            if (en.type == EncloseType.MEMORY) {
                                if (en.target.getType() == NodeType.QTFR) {
                                    QuantifierNode q = (QuantifierNode)en.target;
                                    if (isRepeatInfinite(q.upper) && q.greedy == qn.greedy) {
                                        qn.upper = qn.lower == 0 ? 1 : qn.lower;
                                        if (qn.upper == 1) childState = state;
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if ((state & CEC_IN_FINITE_REPEAT) != 0) {
                qn.combExpCheckNum = -1;
            } else {
                if (isRepeatInfinite(qn.upper)) {
                    varNum = CEC_INFINITE_NUM;
                    childState |= CEC_IN_INFINITE_REPEAT;
                } else {
                    varNum = qn.upper - qn.lower;
                }

                if (varNum >= CEC_THRES_NUM_BIG_REPEAT) addState |= CEC_CONT_BIG_REPEAT;

                // A position-only CEC key is unsafe for an unbounded nullable
                // repeat nested in another unbounded repeat: the inner repeat
                // can be re-entered at the same input position after the
                // enclosing repeat has made progress. Pruning that state can
                // prevent the enclosing repeat from reaching its lower bound.
                boolean reenteredNullableRepeat = qn.lower == 0
                        && isRepeatInfinite(qn.upper);
                if (((state & CEC_IN_INFINITE_REPEAT) != 0 && varNum != 0
                        && !reenteredNullableRepeat) ||
                   ((state & CEC_CONT_BIG_REPEAT) != 0
                        && varNum >= CEC_THRES_NUM_BIG_REPEAT
                        && !reenteredNullableRepeat)) {
                    if (qn.combExpCheckNum == 0) {
                        env.numCombExpCheck++;
                        qn.combExpCheckNum = env.numCombExpCheck;
                        if (env.currMaxRegNum > env.combExpMaxRegNum) {
                            env.combExpMaxRegNum = env.currMaxRegNum;
                        }
                    }
                }
            }
            r = setupCombExpCheck(qn.target, childState);
            r |= addState;
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            switch( en.type) {
            case EncloseNode.MEMORY:
                if (env.currMaxRegNum < en.regNum) {
                    env.currMaxRegNum = en.regNum;
                }
                r = setupCombExpCheck(en.target, state);
                break;

            default:
                r = setupCombExpCheck(en.target, state);
            } // inner switch
            break;

        case NodeType.CALL:
            if (Config.USE_SUBEXP_CALL) {
                CallNode cn = (CallNode)node;
                if (cn.isRecursion()) {
                    env.hasRecursion = true;
                } else {
                    r = setupCombExpCheck(cn.target, state);
                }
            } // USE_SUBEXP_CALL
            break;

        default:
            break;

        } // switch

        return r;
    }

    private static final int IN_ALT                     = (1<<0);
    private static final int IN_NOT                     = (1<<1);
    private static final int IN_REPEAT                  = (1<<2);
    private static final int IN_VAR_REPEAT              = (1<<3);
    private static final int IN_CALL                    = (1<<4);
    private static final int IN_RECCALL                 = (1<<5);
    private static final int IN_LOOKAROUND              = (1<<6);
    private static final int EXPAND_STRING_MAX_LENGTH   = 100;

    /* setup_tree does the following work.
    1. check empty loop. (set qn->target_empty_info)
    2. expand ignore-case in char class.
    3. set memory status bit flags. (reg->mem_stats)
    4. set qn->head_exact for [push, exact] -> [push_or_jump_exact1, exact].
    5. find invalid patterns in look-behind.
    6. expand repeated string.
    */
    protected final Node setupTree(Node node, int state) {
        restart: while (true) {
        switch (node.getType()) {
        case NodeType.LIST:
            ListNode lin = (ListNode)node;
            Node prev = null;
            do {
                setupTree(lin.value, state);
                if (prev != null) {
                    nextSetup(prev, lin.value);
                }
                prev = lin.value;
            } while ((lin = lin.tail) != null);
            node = addPerlReverseFoldClassSequences((ListNode)node);
            break;

        case NodeType.ALT:
            ListNode aln = (ListNode)node;
            do {
                setupTree(aln.value, (state | IN_ALT));
            } while ((aln = aln.tail) != null);
            break;

        case NodeType.CCLASS:
            break;

        case NodeType.STR:
            if (isIgnoreCase(regex.options) && !((StringNode)node).isRaw()) {
                if (Option.isPerlBytePattern(regex.options)) {
                    node = Option.isPerlLocale(regex.options)
                            ? Option.isPerlLocaleNonUtf8(regex.options)
                                    ? retainPerlLocaleRuntimeFoldString(
                                            (StringNode)node)
                                    : retainPerlLocaleFoldString((StringNode)node)
                            : expandPerlByteAsciiFoldString(
                                    (StringNode)node, state);
                } else if (Option.isPerlLocale(regex.options)
                        && Option.isPerlLocaleNonUtf8(regex.options)) {
                    node = retainPerlLocaleRuntimeFoldString((StringNode)node);
                } else if (Option.isPerlAsciiStrict(regex.options)) {
                    Node protectedNode = protectPerlAsciiStrictCrossings(
                            (StringNode)node, state);
                    node = protectedNode == node
                            ? expandCaseFoldString(node) : protectedNode;
                } else {
                    node = expandCaseFoldString(node);
                }
                disableUnsafePerlMultiFoldOptimization(node);
            }
            break;

        case NodeType.CTYPE:
        case NodeType.CANY:
            break;

        case NodeType.CALL: // if (Config.USE_SUBEXP_CALL) ?
            break;

        case NodeType.BREF:
            BackRefNode br = (BackRefNode)node;
            for (int i=0; i<br.backNum; i++) {
                if (invalidBackrefNode(br.back[i])) {
                    if (!syntax.op3OptionECMAScript()) newValueException(INVALID_BACKREF);
                } else {
                    env.backrefedMem = bsOnAt(env.backrefedMem, br.back[i]);
                    env.btMemStart = bsOnAt(env.btMemStart, br.back[i]);
                    if (Config.USE_BACKREF_WITH_LEVEL) {
                        if (br.isNestLevel()) {
                            env.btMemEnd = bsOnAt(env.btMemEnd, br.back[i]);
                        }
                    } // USE_BACKREF_AT_LEVEL
                    env.memNodes[br.back[i]].setMemBackrefed();
                }
            }
            break;

        case NodeType.QTFR:
            QuantifierNode qn = (QuantifierNode)node;
            Node target = qn.target;

            int perlTargetMin = -1;
            if (syntax.op2OptionPerl() && qn.isByNumber()
                    && !isImpossibleQuantifier(qn)) {
                perlTargetMin = getMinMatchLength(target);
                if (perlTargetMin == 0 && !containsDynamicCallout(target)) {
                    perlSyntaxWarn(PERL_QUANTIFIER_ON_ZERO_LENGTH);
                }
            }

            if ((state & IN_REPEAT) != 0) qn.setInRepeat();

            if (isRepeatInfinite(qn.upper) || qn.lower >= 1) {
                int d = perlTargetMin >= 0
                        ? perlTargetMin : getMinMatchLength(target);
                if (d == 0) {
                    qn.targetEmptyInfo = TargetInfo.IS_EMPTY;
                    if (Config.USE_MONOMANIAC_CHECK_CAPTURES_IN_ENDLESS_REPEAT) {
                        int info = quantifiersMemoryInfo(target);
                        if (info > 0) qn.targetEmptyInfo = info;
                    } // USE_INFINITE_REPEAT_MONOMANIAC_MEM_STATUS_CHECK
                    // strange stuff here (turned off)
                }
            }

            state |= IN_REPEAT;
            if (qn.lower != qn.upper) state |= IN_VAR_REPEAT;

            target = setupTree(target, state);

            /* expand string */
            if (target.getType() == NodeType.STR
                    && !(target instanceof CalloutNode)
                    && !(target instanceof ControlVerbNode)) {
                StringNode sn = (StringNode)target;
                if (qn.lower > 1) {
                    StringNode str = new StringNode(sn.bytes, sn.p, sn.end);
                    str.flag = sn.flag;

                    int i;
                    int n = qn.lower;
                    int len = sn.length();
                    for (i = 1; i < n && (i + 1) * len <= EXPAND_STRING_MAX_LENGTH; i++) {
                        str.catBytes(sn.bytes, sn.p, sn.end);
                    }

                    if (i < qn.upper || isRepeatInfinite(qn.upper)) {
                        qn.lower -= i;
                        if (!isRepeatInfinite(qn.upper)) qn.upper -= i;
                        ListNode list = ListNode.newList(str, null);
                        qn.replaceWith(list);
                        ListNode.listAdd(list, qn);
                    } else {
                        qn.replaceWith(str);
                    }
                    break;
                }
            }

            if (Config.USE_OP_PUSH_OR_JUMP_EXACT) {
                if (qn.greedy && qn.targetEmptyInfo != 0) {
                    if (target.getType() == NodeType.QTFR) {
                        QuantifierNode tqn = (QuantifierNode)target;
                        if (tqn.headExact != null) {
                            qn.headExact = tqn.headExact;
                            tqn.headExact = null;
                        }
                    } else {
                        qn.headExact = getHeadValueNode(qn.target, true);
                    }
                }
            } // USE_OP_PUSH_OR_JUMP_EXACT
            break;

        case NodeType.ENCLOSE:
            EncloseNode en = (EncloseNode)node;
            switch (en.type) {
            case EncloseType.OPTION:
                int options = regex.options;
                regex.options = en.option;
                setupTree(en.target, state);
                regex.options = options;
                break;

            case EncloseType.MEMORY:
                if ((state & (IN_ALT | IN_NOT | IN_VAR_REPEAT | IN_CALL)) != 0) {
                    env.btMemStart = bsOnAt(env.btMemStart, en.regNum);
                    /* SET_ENCLOSE_STATUS(node, NST_MEM_IN_ALT_NOT); */
                }
                if (en.isCalled()) state |= IN_CALL;
                if (en.isRecursion()) {
                    state |= IN_RECCALL;
                } else if ((state & IN_RECCALL) != 0){
                    en.setRecursion();
                }

                setupTree(en.target, state);
                break;

            case EncloseType.STOP_BACKTRACK:
                setupTree(en.target, state);
                if (en.target.getType() == NodeType.QTFR) {
                    QuantifierNode tqn = (QuantifierNode)en.target;
                    if (isRepeatInfinite(tqn.upper) && tqn.lower <= 1 && tqn.greedy) {
                        /* (?>a*), a*+ etc... */
                        if (tqn.target.isSimple()) en.setStopBtSimpleRepeat();
                    }
                }
                break;

            case EncloseNode.CONDITION:
                if (Config.USE_NAMED_GROUP && en.assertionCondition == null
                        && en.calloutConditionId < 0 && en.recursionConditionGroup < 0) {
                    if (!en.isNameRef() && env.numNamed > 0 && syntax.captureOnlyNamedGroup() && !isCaptureGroup(env.option)) {
                        newValueException(NUMBERED_BACKREF_OR_CALL_NOT_ALLOWED);
                    }
                }
                if (en.assertionCondition == null && en.calloutConditionId < 0
                        && en.recursionConditionGroup < 0 && en.regNum > env.numMem
                        && !syntax.op2OptionPerl()) {
                    newValueException(INVALID_BACKREF);
                }
                if (en.recursionConditionGroup > env.numMem) newValueException(INVALID_BACKREF);
                if (en.assertionCondition != null) setupTree(en.assertionCondition, state);
                setupTree(en.target, state);
                break;

            case EncloseType.ABSENT:
                setupTree(en.target, state);
                break;

            case EncloseType.DEFINE:
                setupTree(en.target, state);
                break;
            } // inner switch
            break;

        case NodeType.ANCHOR:
            AnchorNode an = (AnchorNode)node;
            switch (an.type) {
            case AnchorType.PREC_READ:
                setupTree(an.target, (state | IN_LOOKAROUND));
                break;

            case AnchorType.PREC_READ_NOT:
                setupTree(an.target, (state | IN_NOT | IN_LOOKAROUND));
                break;

            case AnchorType.LOOK_BEHIND:
                int allowedInLookBehind = syntax.op2OptionPerl()
                        ? AnchorType.ALLOWED_IN_PERL_LB
                        : AnchorType.ALLOWED_IN_LB;
                if (checkTypeTree(an.target, NodeType.ALLOWED_IN_LB, EncloseType.ALLOWED_IN_LB, allowedInLookBehind)) newSyntaxException(INVALID_LOOK_BEHIND_PATTERN);
                node = setupLookBehind(an);
                if (node.getType() != NodeType.ANCHOR) continue restart;
                setupTree(((AnchorNode)node).target, (state | IN_LOOKAROUND));
                node = setupLookBehind(an);
                break;

            case AnchorType.LOOK_BEHIND_NOT:
                int allowedInNegativeLookBehind = syntax.op2OptionPerl()
                        ? AnchorType.ALLOWED_IN_PERL_LB_NOT
                        : AnchorType.ALLOWED_IN_LB_NOT;
                int allowedEnclosuresInNegativeLookBehind = syntax.op2OptionPerl()
                        ? EncloseType.ALLOWED_IN_LB
                        : EncloseType.ALLOWED_IN_LB_NOT;
                if (checkTypeTree(an.target, NodeType.ALLOWED_IN_LB, allowedEnclosuresInNegativeLookBehind, allowedInNegativeLookBehind)) newSyntaxException(INVALID_LOOK_BEHIND_PATTERN);
                node = setupLookBehind(an);
                if (node.getType() != NodeType.ANCHOR) continue restart;
                setupTree(((AnchorNode)node).target, (state | IN_NOT | IN_LOOKAROUND));
                node = setupLookBehind(an);
                break;

            case AnchorType.KEEP:
                if (syntax.op2OptionPerl() && (state & IN_LOOKAROUND) != 0) {
                    newSyntaxException(PERL_KEEP_NOT_PERMITTED_IN_LOOKAROUND);
                }
                break;

            } // inner switch
            break;
        } // switch
        return node;
        } // restart: while
    }

    private Node addPerlReverseFoldClassSequences(ListNode sequence) {
        if (!syntax.op2OptionPerl() || Option.isPerlAsciiStrict(regex.options)
                || Option.isPerlBytePattern(regex.options)) return sequence;

        ListNode previous = null;
        for (ListNode start = sequence; start != null;
                previous = start, start = start.tail) {
            if (start.value instanceof CClassNode charClass) {
                Node expandedClass = addPerlReverseFoldClassFullFolds(charClass);
                if (expandedClass != charClass) {
                    start.setValue(expandedClass);
                    perlReverseFoldClassSequenceExpanded = true;
                    disablePerlReverseFoldClassOptimization(sequence);
                    continue;
                }
            }
            if (!isReverseFoldClassSequenceRunAtom(start.value)) continue;
            // A literal with no case variants is carried as the prefix of the
            // run that follows it; treating it as a run member would end the
            // run one atom early.
            if (start.tail != null && isReverseFoldClassPrefixAtom(start.value)) continue;
            Node[] classes = new Node[3];
            ListNode cursor = start;
            int count = 0;
            while (cursor != null && count < classes.length
                    && isReverseFoldClassSequenceRunAtom(cursor.value)) {
                classes[count] = cursor.value;
                count++;
                cursor = cursor.tail;
            }
            if (count < 2) continue;
            ListNode replacementStart = start;
            int replacementCount = count;
            int prefix = -1;
            if (previous != null && previous.value instanceof StringNode prefixNode
                    && prefixNode.isAmbig() && prefixNode.length(enc) == 1) {
                prefix = enc.mbcToCode(prefixNode.bytes, prefixNode.p, prefixNode.end);
                if (PerlCaseFold.simpleFoldClassLength(prefix) == 0) {
                    replacementStart = previous;
                    replacementCount++;
                } else {
                    prefix = -1;
                }
            }
            ListNode alternatives = null;
            int candidateCount = 0;
            // A fold of `length` classes may sit at any position inside the
            // span being replaced.  Every branch must still consume the whole
            // span, so the classes before and after the folded window are
            // carried into the branch; a branch that dropped them would let one
            // character stand for the full run, as when U+00DF matched /^sss$/i.
            for (int mappingIndex = 0;
                    mappingIndex < PerlCaseFold.multiMappingCount()
                    && candidateCount < 256; mappingIndex++) {
                int source = PerlCaseFold.multiSourceAt(mappingIndex);
                int length = PerlCaseFold.multiLengthAt(mappingIndex);
                if (length < 2 || length > count || length > 3) continue;
                for (int position = 0; position + length <= count
                        && candidateCount < 256; position++) {
                    if (position > 0 && prefix >= 0) break;
                    boolean matches = true;
                    for (int index = 0; index < length; index++) {
                        int codePoint = PerlCaseFold.fullFoldCodePoint(source, index);
                        if (!reverseFoldClassAccepts(classes[position + index], codePoint)) {
                            matches = false;
                            break;
                        }
                    }
                    if (!matches) continue;
                    Node candidateBranch = perlReverseFoldClassCandidate(classes,
                            count, position, length, prefix, source,
                            PerlCaseFold.fullFoldCodePoint(source, 0));
                    if (candidateBranch == null) continue;
                    if (alternatives == null) alternatives = newAlt(candidateBranch, null);
                    else {
                        ListNode tail = alternatives;
                        while (tail.tail != null) tail = tail.tail;
                        tail.setTail(newAlt(candidateBranch, null));
                    }
                    candidateCount++;
                }
            }
            for (int sequenceIndex = 0;
                    candidateCount < 256
                    && sequenceIndex < PerlCaseFold.reverseFullFoldSequenceCount();
                    sequenceIndex++) {
                int length = PerlCaseFold.reverseFullFoldSequenceLengthAt(sequenceIndex);
                if (length < 2 || length > count || length > 3) continue;
                int[] fold = new int[length];
                for (int index = 0; index < length; index++) {
                    fold[index] = PerlCaseFold.reverseFullFoldSequenceCodePointAt(
                            sequenceIndex, index);
                }
                int sourceCount = PerlCaseFold.reverseFullFoldSourceCount(
                        fold, 0, length);
                for (int position = 0; position + length <= count
                        && candidateCount < 256; position++) {
                    if (position > 0 && prefix >= 0) break;
                    boolean matches = true;
                    for (int index = 0; index < length; index++) {
                        if (!reverseFoldClassAccepts(classes[position + index], fold[index])) {
                            matches = false;
                            break;
                        }
                    }
                    if (!matches) continue;
                    for (int sourceIndex = 0;
                            sourceIndex < sourceCount
                            && candidateCount < 256;
                            sourceIndex++) {
                        int source = PerlCaseFold.reverseFullFoldSourceAt(
                                fold, 0, length, sourceIndex);
                        Node candidateBranch = perlReverseFoldClassCandidate(classes,
                                count, position, length, prefix, source, fold[0]);
                        if (candidateBranch == null) continue;
                        if (alternatives == null) alternatives = newAlt(candidateBranch, null);
                        else {
                            ListNode tail = alternatives;
                            while (tail.tail != null) tail = tail.tail;
                            tail.setTail(newAlt(candidateBranch, null));
                        }
                        candidateCount++;
                    }
                }
            }
            if (alternatives == null) continue;

            ListNode original = null;
            ListNode originalTail = null;
            cursor = replacementStart;
            for (int index = 0; index < replacementCount; index++, cursor = cursor.tail) {
                ListNode part = newList(cursor.value, null);
                if (original == null) original = part;
                else originalTail.setTail(part);
                originalTail = part;
            }
            // Put the fixed-width reverse-fold candidates first while
            // retaining a well-formed ALT chain for the original branches.
            ListNode branch;
            if (prefix < 0) {
                branch = newAlt(original, alternatives);
            } else {
                branch = alternatives;
                while (alternatives.tail != null) alternatives = alternatives.tail;
                alternatives.setTail(newAlt(original, null));
            }
            replacementStart.setValue(branch);
            replacementStart.tail = cursor;
            if (prefix >= 0) {
                perlReverseFoldClassSequenceExpanded = true;
                disablePerlReverseFoldClassOptimization(sequence);
            }
            return sequence;
        }
        return hasPerlReverseFoldMixedAtom(sequence)
                ? addPerlReverseFoldMixedSequences(sequence) : sequence;
    }

    /**
     * Builds one branch that replaces the whole run of {@code count} class
     * atoms: copies of the atoms before the folded window, the single-character
     * source for the window, then copies of the atoms after it.  Returns null
     * when an atom cannot be copied, which drops the candidate instead of
     * producing a branch that is shorter than the pattern.
     */
    private Node perlReverseFoldClassCandidate(Node[] classes, int count,
            int position, int length, int prefix, int source, int firstFold) {
        StringNode candidate = new StringNode();
        if (prefix >= 0) candidate.catCode(prefix, enc);
        candidate.catCode(source, enc);
        candidate.setRaw();
        Node branch = appendReverseFoldClassSuffix(candidate,
                classes[position + length - 1]);
        branch = prependReverseFoldClassPrefix(branch, classes[position], firstFold);
        if (position == 0 && length == count) return branch;

        ListNode head = null;
        ListNode tail = null;
        for (int index = 0; index < position; index++) {
            Node copy = copyReverseFoldClassAtom(classes[index]);
            if (copy == null) return null;
            ListNode item = newList(copy, null);
            if (head == null) head = item; else tail.setTail(item);
            tail = item;
        }
        ListNode middle = newList(branch, null);
        if (head == null) head = middle; else tail.setTail(middle);
        tail = middle;
        for (int index = position + length; index < count; index++) {
            Node copy = copyReverseFoldClassAtom(classes[index]);
            if (copy == null) return null;
            ListNode item = newList(copy, null);
            tail.setTail(item);
            tail = item;
        }
        return head;
    }

    /** Copies the node shapes {@link #isReverseFoldClassSequenceAtom} accepts. */
    private Node copyReverseFoldClassAtom(Node node) {
        if (node instanceof CClassNode cc) return cc.copy();
        if (node instanceof StringNode string) {
            StringNode copy = new StringNode(string.bytes, string.p, string.end);
            copy.flag |= string.flag;
            return copy;
        }
        if (node instanceof QuantifierNode quantifier) {
            if (quantifier.lower != 1 || quantifier.upper != 1) return null;
            Node target = copyReverseFoldClassAtom(quantifier.target);
            if (target == null) return null;
            QuantifierNode copy = new QuantifierNode(1, 1, quantifier.isByNumber());
            copy.greedy = quantifier.greedy;
            copy.setTarget(target);
            return copy;
        }
        if (node instanceof ListNode list) {
            boolean alternation = node.getType() == NodeType.ALT;
            ListNode head = null;
            ListNode tail = null;
            for (ListNode item = list; item != null; item = item.tail) {
                Node copy = copyReverseFoldClassAtom(item.value);
                if (copy == null) return null;
                ListNode part = alternation ? newAlt(copy, null) : newList(copy, null);
                if (head == null) head = part; else tail.setTail(part);
                tail = part;
            }
            return head;
        }
        return null;
    }

    private Node addPerlReverseFoldClassFullFolds(CClassNode charClass) {
        if (charClass.isNot() || charClass.isPerlExtendedClass()
                || charClass.isPerlReverseFoldOptimizationUnsafe()
                || enc.isSingleByte()) return charClass;
        ListNode[] alternatives = new ListNode[2];
        Set<String> seenFolds = new HashSet<>();
        for (int mappingIndex = 0;
                mappingIndex < PerlCaseFold.multiMappingCount(); mappingIndex++) {
            int source = PerlCaseFold.multiSourceAt(mappingIndex);
            int length = PerlCaseFold.multiLengthAt(mappingIndex);
            if (length < 2 || !reverseFoldClassAccepts(charClass, source)) continue;

            int[] folded = new int[length];
            StringBuilder foldKey = new StringBuilder();
            for (int index = 0; index < length; index++) {
                folded[index] = PerlCaseFold.fullFoldCodePoint(source, index);
                foldKey.append(folded[index]).append(',');
            }
            if (!seenFolds.add(foldKey.toString())) continue;
            addPerlSimpleFoldVariants(folded, 0, new int[folded.length],
                    new HashSet<>(), alternatives,
                    Option.isPerlAsciiStrict(regex.options));
        }
        return alternatives[0] == null ? charClass
                : newAlt(charClass, alternatives[0]);
    }

    private void addPerlSimpleFoldVariants(int[] folded, int offset,
            int[] variant, Set<String> seen, ListNode[] alternatives,
            boolean asciiStrict) {
        if (offset == folded.length) {
            if (asciiStrict) {
                for (int codePoint : variant) {
                    if (Encoding.isAscii(codePoint)) return;
                }
            }
            StringBuilder key = new StringBuilder();
            StringNode candidate = new StringNode();
            for (int codePoint : variant) {
                key.append(codePoint).append(',');
                candidate.catCode(codePoint, enc);
            }
            if (!seen.add(key.toString())) return;
            candidate.setRaw();
            ListNode alternative = newAlt(candidate, null);
            if (alternatives[0] == null) alternatives[0] = alternative;
            else alternatives[1].setTail(alternative);
            alternatives[1] = alternative;
            return;
        }

        int classLength = PerlCaseFold.simpleFoldClassLength(folded[offset]);
        if (classLength == 0) {
            variant[offset] = folded[offset];
            addPerlSimpleFoldVariants(folded, offset + 1, variant,
                    seen, alternatives, asciiStrict);
            return;
        }
        for (int index = 0; index < classLength; index++) {
            variant[offset] = PerlCaseFold.simpleFoldClassCodePoint(
                    folded[offset], index);
            addPerlSimpleFoldVariants(folded, offset + 1, variant,
                    seen, alternatives, asciiStrict);
        }
    }

    private boolean hasPerlReverseFoldMixedAtom(ListNode sequence) {
        for (ListNode node = sequence; node != null; node = node.tail) {
            if (hasAdjacentPerlMultiFoldComponents(node.value)
                    || hasRepeatedLiteralCodePoint(node.value)
                    || hasMultiplePotentialReverseFoldComponents(node.value)) {
                return true;
            }
        }
        return false;
    }

    private boolean hasAdjacentPerlMultiFoldComponents(Node node) {
        Node core = reverseFoldClassCore(node);
        if (!(core instanceof StringNode string)) return false;
        int previous = -1;
        for (int p = string.p; p < string.end;) {
            int codePoint = enc.mbcToCode(string.bytes, p, string.end);
            if (previous >= 0 && PerlCaseFold.isMultiFoldComponent(previous)
                    && PerlCaseFold.isMultiFoldComponent(codePoint)) {
                return true;
            }
            previous = codePoint;
            p += enc.length(string.bytes, p, string.end);
        }
        return false;
    }

    private boolean hasRepeatedLiteralCodePoint(Node node) {
        Node core = reverseFoldClassCore(node);
        if (!(core instanceof StringNode string) || string.length(enc) < 2) {
            return false;
        }
        int first = enc.mbcToCode(string.bytes, string.p, string.end);
        int next = string.p + enc.length(string.bytes, string.p, string.end);
        return first == enc.mbcToCode(string.bytes, next, string.end);
    }

    private boolean hasMultiplePotentialReverseFoldComponents(Node node) {
        return reverseFoldPotentialComponentCount(node) > 1;
    }

    private int reverseFoldPotentialComponentCount(Node node) {
        if (node instanceof StringNode string) {
            return reverseFoldStringComponentCount(string);
        }
        if (node instanceof ListNode list) {
            int count = 0;
            boolean alternatives = node.getType() == NodeType.ALT;
            do {
                int branchCount = reverseFoldPotentialComponentCount(list.value);
                if (alternatives) count = Math.max(count, branchCount);
                else count += branchCount;
            } while ((list = list.tail) != null);
            return count;
        }
        if (node instanceof QuantifierNode quantifier) {
            return reverseFoldPotentialComponentCount(quantifier.target);
        }
        return 0;
    }

    /*
     * A folded singleton class may have been expanded into an alternative
     * whose literal branch contains more than one code point.  For example,
     * /:[\u03b9]\u0308[\u0301]:/i contains an alternative for the first two
     * code points of U+0390.  Treat that literal branch as consecutive
     * reverse-fold atoms while retaining the original sequence as an
     * alternative.
     */
    private ListNode addPerlReverseFoldMixedSequences(ListNode sequence) {
        for (ListNode start = sequence; start != null; start = start.tail) {
            for (int desiredLength = 3; desiredLength >= 2; desiredLength--) {
                for (int mappingIndex = 0;
                        mappingIndex < PerlCaseFold.multiMappingCount(); mappingIndex++) {
                    int source = PerlCaseFold.multiSourceAt(mappingIndex);
                    int length = PerlCaseFold.multiLengthAt(mappingIndex);
                    if (length != desiredLength) continue;

                    ListNode cursor = start;
                    ListNode last = null;
                    int offset = 0;
                    int lastConsumed = 0;
                    int startPrefixEnd = -1;
                    while (cursor != null && offset < length) {
                        int consumed = reverseFoldNodeConsumes(cursor.value, source,
                                offset, length - offset);
                        Node core = reverseFoldClassCore(cursor.value);
                        if (consumed == 0 && cursor == start
                                && core instanceof StringNode string
                                && string.length(enc) > 1) {
                            for (int suffix = string.p + enc.length(string.bytes,
                                    string.p, string.end); suffix < string.end;) {
                                int suffixConsumed = reverseFoldStringSuffixConsumes(
                                        string, suffix, source, offset, length - offset);
                                if (suffixConsumed > 0) {
                                    consumed = suffixConsumed;
                                    startPrefixEnd = suffix;
                                    break;
                                }
                                suffix += enc.length(string.bytes, suffix, string.end);
                            }
                        }
                        if (consumed == 0) break;
                        // A node that is only partly folded and is followed by
                        // more folded nodes would lose its unconsumed tail.
                        if (offset + consumed < length
                                && !reverseFoldNodeIsFullyConsumed(cursor.value,
                                        consumed, cursor == start ? startPrefixEnd : -1)) {
                            break;
                        }
                        offset += consumed;
                        last = cursor;
                        lastConsumed = consumed;
                        cursor = cursor.tail;
                    }
                    if (offset != length || last == null) continue;
                    // The candidate carries the unconsumed tail of the last
                    // node only when that node is a literal; for any other
                    // shape the tail cannot be expressed, and dropping it lets
                    // one character stand for the whole run.
                    if (!reverseFoldMixedTailRepresentable(last.value, lastConsumed)) continue;

                    int[] fold = new int[length];
                    for (int index = 0; index < length; index++) {
                        fold[index] = PerlCaseFold.fullFoldCodePoint(source, index);
                    }
                    int sourceCount = PerlCaseFold.reverseFullFoldSourceCount(
                            fold, 0, length);
                    ListNode candidates = null;
                    ListNode candidateTail = null;
                    for (int sourceIndex = 0; sourceIndex < sourceCount; sourceIndex++) {
                        StringNode candidate = new StringNode();
                        candidate.catCode(PerlCaseFold.reverseFullFoldSourceAt(
                                fold, 0, length, sourceIndex), enc);
                        candidate.setRaw();
                        Node candidateBranch = appendPerlReverseFoldMixedSuffix(candidate,
                                last.value, lastConsumed);
                        if (startPrefixEnd >= 0) {
                            candidateBranch = prependReverseFoldStringPrefix(candidateBranch,
                                    (StringNode) reverseFoldClassCore(start.value),
                                    startPrefixEnd);
                        }
                        ListNode alternative = newAlt(candidateBranch, null);
                        if (candidates == null) candidates = alternative;
                        else candidateTail.setTail(alternative);
                        candidateTail = alternative;
                    }

                    ListNode original = null;
                    ListNode originalTail = null;
                    for (ListNode part = start; part != cursor; part = part.tail) {
                        ListNode copied = newList(part.value, null);
                        if (original == null) original = copied;
                        else originalTail.setTail(copied);
                        originalTail = copied;
                    }
                    start.setValue(newAlt(original, candidates));
                    start.tail = cursor;
                    return sequence;
                }
            }
        }
        return sequence;
    }

    private int reverseFoldNodeConsumes(Node node, int source, int offset,
                                        int remaining) {
        if (node instanceof StringNode string) {
            int consumed = 0;
            for (int p = string.p; p < string.end && consumed < remaining;) {
                int codePoint = PerlCaseFold.fullFoldCodePoint(source,
                        offset + consumed);
                if (!reverseFoldStringCodePointAccepts(string, p, codePoint)) {
                    break;
                }
                p += enc.length(string.bytes, p, string.end);
                consumed++;
            }
            return consumed;
        }
        if (node instanceof CClassNode cc) {
            int codePoint = PerlCaseFold.fullFoldCodePoint(source, offset);
            return !cc.isNot() && (cc.isCodeInCC(enc, codePoint)
                    || cc.isCodeInCCLength(2, codePoint)) ? 1 : 0;
        }
        if (node instanceof ListNode alternatives
                && node.getType() == NodeType.ALT) {
            int longest = 0;
            do {
                longest = Math.max(longest, reverseFoldNodeConsumes(
                        alternatives.value, source, offset, remaining));
            } while ((alternatives = alternatives.tail) != null);
            return longest;
        }
        if (node instanceof ListNode list && node.getType() == NodeType.LIST) {
            int consumed = 0;
            do {
                int count = reverseFoldNodeConsumes(list.value, source,
                        offset + consumed, remaining - consumed);
                if (count == 0) return 0;
                consumed += count;
            } while (consumed < remaining && (list = list.tail) != null);
            return consumed;
        }
        return 0;
    }

    private int reverseFoldStringSuffixConsumes(StringNode string, int suffix,
                                                 int source, int offset,
                                                 int remaining) {
        int consumed = 0;
        for (int p = suffix; p < string.end && consumed < remaining;) {
            int codePoint = PerlCaseFold.fullFoldCodePoint(source, offset + consumed);
            if (!reverseFoldStringCodePointAccepts(string, p, codePoint)) break;
            p += enc.length(string.bytes, p, string.end);
            consumed++;
        }
        return consumed;
    }

    private Node prependReverseFoldStringPrefix(Node candidate, StringNode string,
                                                int prefixEnd) {
        if (prefixEnd <= string.p) return candidate;
        StringNode prefix = new StringNode(string.bytes, string.p, prefixEnd);
        prefix.setRaw();
        return newList(prefix, newList(candidate, null));
    }

    /** Number of code points the node always matches, or -1 when it varies. */
    private int reverseFoldFixedWidth(Node node) {
        if (node instanceof CClassNode cc) return cc.isNot() ? -1 : 1;
        if (node instanceof StringNode string) return string.length(enc);
        if (node instanceof QuantifierNode quantifier) {
            return quantifier.lower == 1 && quantifier.upper == 1
                    ? reverseFoldFixedWidth(quantifier.target) : -1;
        }
        if (node instanceof ListNode list && node.getType() == NodeType.LIST) {
            int width = 0;
            for (ListNode item = list; item != null; item = item.tail) {
                int part = reverseFoldFixedWidth(item.value);
                if (part < 0) return -1;
                width += part;
            }
            return width;
        }
        if (node instanceof ListNode list && node.getType() == NodeType.ALT) {
            int width = -2;
            for (ListNode item = list; item != null; item = item.tail) {
                int part = reverseFoldFixedWidth(item.value);
                if (part < 0 || (width != -2 && part != width)) return -1;
                width = part;
            }
            return width == -2 ? -1 : width;
        }
        return -1;
    }

    private boolean reverseFoldNodeIsFullyConsumed(Node node, int consumed,
                                                   int prefixEnd) {
        if (prefixEnd >= 0 && reverseFoldClassCore(node) instanceof StringNode string) {
            int suffixChars = 0;
            for (int p = prefixEnd; p < string.end; p += enc.length(string.bytes, p, string.end)) {
                suffixChars++;
            }
            return suffixChars == consumed;
        }
        int width = reverseFoldOriginalWidth(node);
        return width >= 0 && width == consumed;
    }

    /**
     * Width of the node as written.  An earlier reverse-fold pass wraps the
     * original sequence in an alternation whose first branch is the source
     * text, so that branch decides how many code points the node covers.
     */
    private int reverseFoldOriginalWidth(Node node) {
        if (node instanceof ListNode list && node.getType() == NodeType.ALT) {
            return reverseFoldOriginalWidth(list.value);
        }
        return reverseFoldFixedWidth(node);
    }

    private boolean reverseFoldMixedTailRepresentable(Node last, int consumed) {
        return reverseFoldLiteralTail(last, consumed) != null;
    }

    /**
     * The literal text left over once {@code consumed} code points of the node
     * as written have been folded, or null when what is left is not plain
     * literal text.  An earlier pass keeps the source text as the first branch
     * of an alternation, so that branch is the text being measured.
     */
    private java.io.ByteArrayOutputStream reverseFoldLiteralTail(Node node, int consumed) {
        java.io.ByteArrayOutputStream tail = new java.io.ByteArrayOutputStream();
        return reverseFoldCollectTail(node, consumed, tail) ? tail : null;
    }

    private boolean reverseFoldCollectTail(Node node, int consumed,
                                           java.io.ByteArrayOutputStream tail) {
        while (node instanceof QuantifierNode quantifier
                && quantifier.lower == 1 && quantifier.upper == 1) {
            node = quantifier.target;
        }
        if (node instanceof ListNode alt && node.getType() == NodeType.ALT) {
            return reverseFoldCollectTail(alt.value, consumed, tail);
        }
        if (node instanceof StringNode string) {
            int p = string.p;
            for (int index = 0; index < consumed; index++) {
                if (p >= string.end) return false;
                p += enc.length(string.bytes, p, string.end);
            }
            tail.write(string.bytes, p, string.end - p);
            return true;
        }
        if (node instanceof ListNode list && node.getType() == NodeType.LIST) {
            int remaining = consumed;
            for (ListNode item = list; item != null; item = item.tail) {
                if (remaining == 0) {
                    if (!reverseFoldCollectTail(item.value, 0, tail)
                            || !(reverseFoldOriginalNode(item.value) instanceof StringNode)) {
                        return false;
                    }
                    continue;
                }
                int width = reverseFoldOriginalWidth(item.value);
                if (width < 0) return false;
                if (width <= remaining) {
                    remaining -= width;
                } else {
                    if (!reverseFoldCollectTail(item.value, remaining, tail)) return false;
                    remaining = 0;
                }
            }
            return remaining == 0;
        }
        int width = reverseFoldOriginalWidth(node);
        return width >= 0 && width == consumed;
    }

    private Node reverseFoldOriginalNode(Node node) {
        while (true) {
            if (node instanceof QuantifierNode quantifier
                    && quantifier.lower == 1 && quantifier.upper == 1) {
                node = quantifier.target;
            } else if (node instanceof ListNode alt && node.getType() == NodeType.ALT) {
                node = alt.value;
            } else {
                return node;
            }
        }
    }

    private Node appendPerlReverseFoldMixedSuffix(StringNode candidate, Node node,
                                                   int consumed) {
        java.io.ByteArrayOutputStream tail = reverseFoldLiteralTail(node, consumed);
        if (tail == null || tail.size() == 0) {
            return tail == null ? appendReverseFoldClassSuffix(candidate, node) : candidate;
        }
        byte[] bytes = tail.toByteArray();
        candidate.catBytes(bytes, 0, bytes.length);
        return candidate;
    }

    private Node reverseFoldClassCore(Node node) {
        if (node instanceof CClassNode cc) return !cc.isNot() ? cc : null;
        if (node instanceof StringNode string) {
            return isReverseFoldStringAtom(string) ? string : null;
        }
        if (node instanceof QuantifierNode quantifier) {
            return quantifier.lower == 1 && quantifier.upper == 1
                    ? reverseFoldClassCore(quantifier.target) : null;
        }
        if (node instanceof ListNode list && node.getType() == NodeType.ALT) {
            do {
                Node core = reverseFoldClassCore(list.value);
                if (core != null) return core;
            } while ((list = list.tail) != null);
        }
        if (node instanceof ListNode list && node.getType() == NodeType.LIST) {
            return reverseFoldClassCore(list.value);
        }
        return null;
    }

    private boolean isReverseFoldClassAtom(Node node) {
        return reverseFoldClassCore(node) != null;
    }

    /*
     * The fixed-width class-sequence pass consumes one target code point per
     * list item.  A literal containing several code points must therefore be
     * handled by the mixed sequence pass below, rather than being mistaken for
     * a single class atom.  That distinction matters for /:[f]f[i]:/i and
     * similar three-code-point full folds.
     */
    private boolean isReverseFoldClassPrefixAtom(Node node) {
        if (!(node instanceof StringNode string) || !string.isAmbig()
                || string.length(enc) != 1) {
            return false;
        }
        int codePoint = enc.mbcToCode(string.bytes, string.p, string.end);
        return PerlCaseFold.simpleFoldClassLength(codePoint) == 0
                && !isPotentialReverseFoldComponent(codePoint);
    }

    /**
     * A sequence atom that can also be copied into a candidate branch.  Nodes
     * such as anchors are not part of a folded run, and must not be treated as
     * atoms the candidate has to carry.
     */
    private boolean isReverseFoldClassSequenceRunAtom(Node node) {
        return isReverseFoldClassSequenceAtom(node)
                && (node instanceof CClassNode || node instanceof StringNode
                    || node instanceof QuantifierNode || node instanceof ListNode);
    }

    private boolean isReverseFoldClassSequenceAtom(Node node) {
        if (node instanceof ListNode alternatives && node.getType() == NodeType.ALT) {
            do {
                if (!isReverseFoldClassSequenceAtom(alternatives.value)) {
                    return false;
                }
            } while ((alternatives = alternatives.tail) != null);
            return true;
        }
        if (node instanceof ListNode list && node.getType() == NodeType.LIST) {
            return reverseFoldPotentialComponentCount(list) <= 1;
        }
        if (node instanceof QuantifierNode quantifier) {
            return quantifier.lower == 1 && quantifier.upper == 1
                    && isReverseFoldClassSequenceAtom(quantifier.target);
        }
        Node core = reverseFoldClassCore(node);
        if (!(core instanceof StringNode string)) return true;
        return reverseFoldStringComponentCount(string) <= 1;
    }

    private int reverseFoldStringComponentCount(StringNode string) {
        int components = 0;
        for (int p = string.p; p < string.end;) {
            int codePoint = enc.mbcToCode(string.bytes, p, string.end);
            if (isPotentialReverseFoldComponent(codePoint)) components++;
            p += enc.length(string.bytes, p, string.end);
        }
        return components;
    }

    private boolean isPotentialReverseFoldComponent(int codePoint) {
        int type = Character.getType(codePoint);
        return Character.isLetterOrDigit(codePoint)
                || type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }

    private boolean reverseFoldClassAccepts(Node node, int codePoint) {
        Node classCore = reverseFoldClassCore(node);
        if (classCore instanceof CClassNode cc) {
            return !cc.isNot() && (cc.isCodeInCC(enc, codePoint)
                    || cc.isCodeInCCLength(2, codePoint));
        }
        if (node instanceof CClassNode cc) {
            return !cc.isNot() && (cc.isCodeInCC(enc, codePoint)
                    || cc.isCodeInCCLength(2, codePoint));
        }
        if (node instanceof StringNode string
                && isReverseFoldStringAtom(string)) {
            if (reverseFoldStringCodePointAccepts(string, string.p, codePoint)) {
                return true;
            }
            int last = enc.prevCharHead(string.bytes, string.p, string.end,
                    string.end);
            return last > string.p
                    && reverseFoldStringCodePointAccepts(string, last, codePoint);
        }
        if (node instanceof QuantifierNode quantifier) {
            return quantifier.lower == 1 && quantifier.upper == 1
                    && reverseFoldClassAccepts(quantifier.target, codePoint);
        }
        if (node instanceof ListNode list && node.getType() == NodeType.ALT) {
            do {
                if (reverseFoldClassAccepts(list.value, codePoint)) return true;
            } while ((list = list.tail) != null);
        }
        if (node instanceof ListNode list && node.getType() == NodeType.LIST) {
            return reverseFoldClassAccepts(list.value, codePoint);
        }
        return false;
    }

    private boolean isReverseFoldStringAtom(StringNode string) {
        return string.isAmbig() && string.length(enc) >= 1;
    }

    private boolean reverseFoldStringCodePointAccepts(StringNode string, int offset,
                                                       int codePoint) {
        int literal = enc.mbcToCode(string.bytes, offset, string.end);
        if (literal == codePoint) return true;
        int foldLength = PerlCaseFold.simpleFoldClassLength(literal);
        for (int index = 0; index < foldLength; index++) {
            if (PerlCaseFold.simpleFoldClassCodePoint(literal, index) == codePoint) {
                return true;
            }
        }
        return false;
    }

    private Node prependReverseFoldClassPrefix(Node candidate, Node node,
                                                int codePoint) {
        Node core = reverseFoldClassCore(node);
        if (!(core instanceof StringNode string) || string.length(enc) <= 1) {
            return candidate;
        }
        int last = enc.prevCharHead(string.bytes, string.p, string.end, string.end);
        if (reverseFoldStringCodePointAccepts(string, string.p, codePoint)
                || !reverseFoldStringCodePointAccepts(string, last, codePoint)) {
            return candidate;
        }
        StringNode prefix = new StringNode(string.bytes, string.p, last);
        prefix.setRaw();
        return newList(prefix, newList(candidate, null));
    }

    private Node appendReverseFoldClassSuffix(Node candidate, Node node) {
        if (node instanceof ListNode alternatives
                && node.getType() == NodeType.ALT) {
            Node fallback = null;
            do {
                if (alternatives.value instanceof StringNode) {
                    fallback = alternatives.value;
                    continue;
                }
                Node result = appendReverseFoldClassSuffix(
                        candidate, alternatives.value);
                if (result != candidate) return result;
            } while ((alternatives = alternatives.tail) != null);
            return fallback == null ? candidate
                    : appendReverseFoldClassSuffix(candidate, fallback);
        }
        Node core = reverseFoldClassCore(node);
        if (node instanceof StringNode string && core != null
                && string.length(enc) > 1) {
            int firstLength = enc.length(string.bytes, string.p, string.end);
            ((StringNode)candidate).catBytes(string.bytes,
                    string.p + firstLength, string.end);
            return candidate;
        }
        if (core == null || !(node instanceof ListNode list)
                || node.getType() != NodeType.LIST || list.tail == null) {
            return candidate;
        }
        if (!(list.tail.value instanceof StringNode suffix)
                || list.tail.tail != null) return candidate;
        return candidate;
    }

    private void disablePerlReverseFoldClassOptimization(Node node) {
        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode list = (ListNode)node;
            do {
                disablePerlReverseFoldClassOptimization(list.value);
            } while ((list = list.tail) != null);
            break;
        case NodeType.STR:
            ((StringNode)node).setDontGetOptInfo();
            break;
        case NodeType.CCLASS:
            CClassNode cclass = (CClassNode)node;
            cclass.markDebugOptimizationUnsafe();
            cclass.markPerlReverseFoldOptimizationUnsafe();
            break;
        case NodeType.QTFR:
            disablePerlReverseFoldClassOptimization(((QuantifierNode)node).target);
            break;
        default:
            break;
        }
    }

    /** A runtime pattern callout has unknown width, so zero is not proof of emptiness. */
    private boolean containsDynamicCallout(Node node) {
        if (node instanceof CalloutNode callout && callout.dynamic) return true;
        switch (node.getType()) {
        case NodeType.LIST:
        case NodeType.ALT:
            ListNode list = (ListNode)node;
            do {
                if (containsDynamicCallout(list.value)) return true;
            } while ((list = list.tail) != null);
            return false;
        case NodeType.QTFR:
            return containsDynamicCallout(((QuantifierNode)node).target);
        case NodeType.ENCLOSE:
            return containsDynamicCallout(((EncloseNode)node).target);
        default:
            return false;
        }
    }

    private static final int MAX_NODE_OPT_INFO_REF_COUNT   = 5;
    private void optimizeNodeLeft(Node node, NodeOptInfo opt, OptEnvironment oenv) { // oenv remove, pass mmd
        opt.clear();
        opt.setBoundNode(oenv.mmd);

        switch (node.getType()) {
        case NodeType.LIST: {
            OptEnvironment nenv = new OptEnvironment();
            NodeOptInfo nopt = new NodeOptInfo();
            nenv.copy(oenv);
            ListNode lin = (ListNode)node;
            boolean exactClosed = false;
            do {
                optimizeNodeLeft(lin.value, nopt, nenv);
                if (nopt.acceptBoundary) {
                    if (!exactClosed) opt.concatLeftNode(nopt, enc, logicalOptimizationLengths);
                    opt.acceptBoundary = true;
                    break;
                }
                if (exactClosed) {
                    opt.length.add(nopt.length);
                } else {
                    nenv.mmd.add(nopt.length);
                    opt.concatLeftNode(nopt, enc, logicalOptimizationLengths);
                }
                if (nopt.exactBoundary) {
                    exactClosed = true;
                    opt.exactBoundary = true;
                    opt.exb.reachEnd = true;
                }
            } while ((lin = lin.tail) != null);
            break;
        }

        case NodeType.ALT: {
            NodeOptInfo nopt = new NodeOptInfo();
            ListNode aln = (ListNode)node;
            do {
                optimizeNodeLeft(aln.value, nopt, oenv);
                if (aln == node) {
                    opt.copy(nopt);
                } else {
                    opt.altMerge(nopt, oenv);
                }
            } while ((aln = aln.tail) != null);
            if (logicalOptimizationLengths && opt.length.min != opt.length.max) {
                opt.hasVariableQuantifier = true;
            }
            break;
        }

        case NodeType.STR: {
            StringNode sn = (StringNode)node;

            if (sn instanceof ControlVerbNode control) {
                opt.length.set(0, 0);
                if (control.kind == ControlVerbNode.Kind.ACCEPT) {
                    opt.acceptBoundary = true;
                } else if (control.kind == ControlVerbNode.Kind.COMMIT) {
                    opt.exactBoundary = true;
                }
                break;
            }

            if (sn instanceof CalloutNode callout && callout.dynamic) {
                opt.length.set(0, MinMaxLen.INFINITE_DISTANCE);
                break;
            }
            if (sn instanceof CalloutNode callout && callout.optimistic) {
                opt.length.set(0, 0);
                opt.hasOptimisticCalloutBoundary = true;
                break;
            }

            int slen = logicalOptimizationLengths ? sn.length(enc) : sn.length();

            if (!sn.isAmbig()) {
                opt.exb.concatStr(sn.bytes, sn.p, sn.end, sn.isRaw(), enc);
                opt.exb.ignoreCase = 0;

                if (slen > 0) {
                    opt.map.addChar(sn.bytes[sn.p], enc);
                    opt.requiredTailMap.copy(opt.map);
                }

                opt.length.set(slen, slen);
            } else {
                int min = slen;
                int max;
                if (sn.isDontGetOptInfo()) {
                    int n = sn.length(enc);
                    max = enc.maxLength() * n;
                    // A multi-character canonical fold can match one encoded
                    // source character (for example U+1F80 can match U+1F88).
                    // Its canonical byte length is therefore not a sound
                    // lower bound for a following optimizer candidate.
                    min = enc.minLength();
                } else {
                    opt.exb.concatStr(sn.bytes, sn.p, sn.end, sn.isRaw(), enc);
                    opt.exb.ignoreCase = 1;

                    if (slen > 0) {
                        opt.map.addCharAmb(sn.bytes, sn.p, sn.end, enc, oenv.caseFoldFlag);
                        opt.requiredTailMap.copy(opt.map);
                    }

                    max = slen;
                }
                opt.length.set(min, max);
            }

            if (opt.exb.length == slen) {
                opt.exb.reachEnd = true;
            }
            break;
        }

        case NodeType.CCLASS: {
            CClassNode cc = (CClassNode)node;
            if (cc.isPerlReverseFoldOptimizationUnsafe()) {
                opt.length.set(enc.minLength(), enc.maxLength());
                break;
            }
            /* no need to check ignore case. (setted in setup_tree()) */
            if (cc.hasDeferredProperties()) {
                // The unresolved class still consumes exactly one character,
                // but cannot contribute a speculative class-map candidate.
                // A host wide-scalar codec may encode that one logical value
                // in more bytes than Encoding.maxLength(), so its distance to
                // a following exact literal must remain unbounded.
                opt.length.set(enc.minLength(), logicalOptimizationLengths ? 1
                        : env.syntax.wideScalarCodec == null
                                ? enc.maxLength()
                                : MinMaxLen.INFINITE_DISTANCE);
            } else if (cc.mbuf != null || cc.isNot()) {
                int min = enc.minLength();
                int max = logicalOptimizationLengths ? 1 : enc.maxLength();
                addPositiveSingletonClassMap(cc, opt.map);
                opt.requiredTailMap.copy(opt.map);
                opt.length.set(min, max);
            } else {
                for (int i=0; i<BitSet.SINGLE_BYTE_SIZE; i++) {
                    boolean z = cc.bs.at(i);
                    if ((z && !cc.isNot()) || (!z && cc.isNot())) {
                        opt.map.addChar((byte)i, enc);
                    }
                }
                opt.requiredTailMap.copy(opt.map);
                opt.length.set(1, 1);
            }
            break;
        }

        case NodeType.CTYPE: {
            int min;
            int max = logicalOptimizationLengths ? 1 : enc.maxLength();
            if (max == 1) {
                min = 1;
                CTypeNode cn = (CTypeNode)node;

                int maxCode = cn.asciiRange ? 0x80 : BitSet.SINGLE_BYTE_SIZE;
                switch (cn.ctype) {
                case CharacterType.WORD:
                    if (cn.not) {
                        for (int i=0; i<BitSet.SINGLE_BYTE_SIZE; i++) {
                            if (!enc.isWord(i) || i >= maxCode) {
                                opt.map.addChar((byte)i, enc);
                            }
                        }
                    } else {
                        for (int i=0; i<maxCode; i++) {
                            if (enc.isWord(i)) {
                                opt.map.addChar((byte)i, enc);
                            }
                        }
                    }
                    break;
                } // inner switch
                opt.requiredTailMap.copy(opt.map);
            } else {
                min = enc.minLength();
            }
            opt.length.set(min, max);
            break;
        }

        case NodeType.CANY: {
            opt.length.set(enc.minLength(), logicalOptimizationLengths ? 1 : enc.maxLength());
            break;
        }

        case NodeType.ANCHOR: {
            AnchorNode an = (AnchorNode)node;
            switch (an.type) {
            case AnchorType.BEGIN_BUF:
            case AnchorType.BEGIN_POSITION:
            case AnchorType.BEGIN_LINE:
            case AnchorType.END_BUF:
            case AnchorType.SEMI_END_BUF:
            case AnchorType.END_LINE:
            case AnchorType.LOOK_BEHIND:        /* just for (?<=x).* */
            case AnchorType.PREC_READ_NOT:      /* just for (?!x).* */
                opt.anchor.add(an.type);
                break;

            case AnchorType.PREC_READ:
                NodeOptInfo nopt = new NodeOptInfo();
                optimizeNodeLeft(an.target, nopt, oenv);
                if (nopt.exb.length > 0) {
                    opt.expr.copy(nopt.exb);
                } else if (nopt.exm.length > 0) {
                    opt.expr.copy(nopt.exm);
                }
                opt.expr.reachEnd = false;
                if (nopt.map.value > 0) opt.map.copy(nopt.map);
                if (nopt.requiredTailMap.value > 0) {
                    opt.requiredTailMap.copy(nopt.requiredTailMap);
                }
                break;

            case AnchorType.LOOK_BEHIND_NOT:
                break;

            } // inner switch
            break;
        }

        case NodeType.BREF: {
            BackRefNode br = (BackRefNode)node;

            if (br.isRecursion()) {
                opt.length.set(0, MinMaxLen.INFINITE_DISTANCE);
                break;
            }

            Node[]nodes = oenv.scanEnv.memNodes;

            int min = 0;
            int max = 0;

            if (nodes != null && nodes[br.back[0]] != null) {
                min = getMinMatchLength(nodes[br.back[0]]);
                max = getMaxMatchLength(nodes[br.back[0]]);
            }

            for (int i=1; i<br.backNum; i++) {
                if (nodes[br.back[i]] != null) {
                    int tmin = getMinMatchLength(nodes[br.back[i]]);
                    int tmax = getMaxMatchLength(nodes[br.back[i]]);
                    if (min > tmin) min = tmin;
                    if (max < tmax) max = tmax;
                }
            }
            opt.length.set(min, max);
            break;
        }

        case NodeType.CALL: {
            if (Config.USE_SUBEXP_CALL) {
                CallNode cn = (CallNode)node;
                if (cn.isRecursion()) {
                    opt.length.set(0, MinMaxLen.INFINITE_DISTANCE);
                } else {
                    int safe = oenv.options;
                    int safeCaseFoldFlag = oenv.caseFoldFlag;
                    oenv.options = cn.target.option;
                    oenv.caseFoldFlag = regex.caseFoldFlagFor(cn.target.option);
                    optimizeNodeLeft(cn.target, opt, oenv);
                    oenv.options = safe;
                    oenv.caseFoldFlag = safeCaseFoldFlag;
                }
            } // USE_SUBEXP_CALL
            break;
        }

        case NodeType.QTFR: {
            NodeOptInfo nopt = new NodeOptInfo();
            QuantifierNode qn = (QuantifierNode)node;
            if (!isRepeatInfinite(qn.upper) && qn.lower > qn.upper) {
                // Perl accepts descending intervals after warning and treats
                // them as impossible. Do not publish an optimizer distance
                // with min > max: concatenating two such atoms can otherwise
                // index MinMaxLen's distance table with a negative value.
                break;
            }
            optimizeNodeLeft(qn.target, nopt, oenv);
            if (nopt.acceptBoundary) {
                opt.copy(nopt);
                break;
            }
            if (/*qn.lower == 0 &&*/ isRepeatInfinite(qn.upper)) {
                if (oenv.mmd.max == 0 && qn.target.getType() == NodeType.CANY) {
                    if (isMultiline(oenv.options)) {
                        opt.anchor.add(AnchorType.ANYCHAR_STAR_ML);
                    } else {
                        opt.anchor.add(AnchorType.ANYCHAR_STAR);
                    }
                }
            } /*else*/ {
                if (qn.lower > 0) {
                    opt.copy(nopt);
                    if (nopt.exb.length > 0) {
                        if (nopt.exb.reachEnd) {
                            int i;
                            for (i = 2; i <= qn.lower && !opt.exb.isFull(); i++) {
                                opt.exb.concat(nopt.exb, enc);
                            }
                            if (i < qn.lower) {
                                opt.exb.reachEnd = false;
                            }
                        }
                    }
                    if (qn.lower != qn.upper) {
                        opt.exb.reachEnd = false;
                        opt.exm.reachEnd = false;
                        opt.hasVariableQuantifier = true;
                    }
                    if (qn.lower > 1) {
                        opt.exm.reachEnd = false;
                        if (logicalOptimizationLengths && nopt.hasVariableQuantifier) {
                            opt.exm.copy(opt.exb);
                            opt.exm.reachEnd = false;
                        }
                    }

                }
            }
            int min = MinMaxLen.distanceMultiply(nopt.length.min, qn.lower);
            int max;
            if (isRepeatInfinite(qn.upper)) {
                max = nopt.length.max > 0 ? MinMaxLen.INFINITE_DISTANCE : 0;
            } else {
                max = MinMaxLen.distanceMultiply(nopt.length.max, qn.upper);
            }
            opt.length.set(min, max);
            if (qn.lower == 0 && nopt.length.max > 0) {
                opt.hasZeroLowerQuantifier = true;
            }
            break;
        }

        case NodeType.ENCLOSE: {
            EncloseNode en = (EncloseNode)node;
            switch (en.type) {
            case EncloseType.OPTION:
                int save = oenv.options;
                int saveCaseFoldFlag = oenv.caseFoldFlag;
                oenv.options = en.option;
                oenv.caseFoldFlag = regex.caseFoldFlagFor(en.option);
                optimizeNodeLeft(en.target, opt, oenv);
                oenv.options = save;
                oenv.caseFoldFlag = saveCaseFoldFlag;
                break;

            case EncloseType.MEMORY:
                if (Config.USE_SUBEXP_CALL && ++en.optCount > MAX_NODE_OPT_INFO_REF_COUNT) {
                    int min = 0;
                    int max = MinMaxLen.INFINITE_DISTANCE;
                    if (en.isMinFixed()) min = en.minLength;
                    if (en.isMaxFixed()) max = en.maxLength;
                    opt.length.set(min, max);
                } else { // USE_SUBEXP_CALL
                    optimizeNodeLeft(en.target, opt, oenv);
                    if (opt.anchor.isSet(AnchorType.ANYCHAR_STAR_MASK)) {
                        if (bsAt(oenv.scanEnv.backrefedMem, en.regNum)) {
                            opt.anchor.remove(AnchorType.ANYCHAR_STAR_MASK);
                        }
                    }
                }
                break;

            case EncloseType.STOP_BACKTRACK:
                optimizeNodeLeft(en.target, opt, oenv);
                break;

            case EncloseType.CONDITION:
                optimizeNodeLeft(en.target, opt, oenv);
                if (en.optimisticCalloutCondition) {
                    opt.anchor.clear();
                    opt.exb.clear();
                    opt.exm.clear();
                    opt.expr.clear();
                    opt.map.clear();
                    opt.requiredTailMap.clear();
                    opt.hasOptimisticCalloutBoundary = true;
                }
                break;

            case EncloseType.ABSENT:
                opt.length.set(0, MinMaxLen.INFINITE_DISTANCE);
                break;

            case EncloseType.DEFINE:
                opt.length.set(0, 0);
                break;
            } // inner switch
            break;
        }

        default:
            newInternalException(PARSER_BUG);
        } // switch
    }

    /**
     * Retain a start-byte map for a positive class whose multibyte membership is
     * a bounded set of singleton code points.  Perl fold expansion produces
     * exactly this shape for the extra literal/class alternatives that JCodings
     * cannot represent as one ignore-case exact string.  Dropping the map from
     * one such alternative makes {@link OptMapInfo#altMerge} discard the safe
     * common start-class search for the whole fold.
     *
     * <p>Ranges, negation, deferred terms, and the host wide-scalar domain stay
     * deliberately unoptimized: adding only part of any of those memberships
     * would let the search skip a valid match.</p>
     */
    private void addPositiveSingletonClassMap(CClassNode cc, OptMapInfo map) {
        if (cc.isNot() || cc.hasDeferredProperties()
                || cc.hasWideScalarRanges() || cc.mbuf == null) return;

        int[] ranges = cc.mbuf.getCodeRange();
        int count = ranges[0];
        for (int index = 0; index < count; index++) {
            int from = ranges[index * 2 + 1];
            int to = ranges[index * 2 + 2];
            if (from != to || from < 0 || from > 0x10ffff
                    || enc.codeToMbcLength(from) <= 0) return;
        }

        for (int code = 0; code < BitSet.SINGLE_BYTE_SIZE; code++) {
            if (cc.bs.at(code)) map.addChar((byte)code, enc);
        }
        byte[] encoded = new byte[Config.ENC_CODE_TO_MBC_MAXLEN];
        for (int index = 0; index < count; index++) {
            int codePoint = ranges[index * 2 + 1];
            enc.codeToMbc(codePoint, encoded, 0);
            map.addChar(encoded[0], enc);
        }
    }

    protected final void setOptimizedInfoFromTree(Node node) {
        regex.leadingNonUnicodeWarningClass = leadingNonUnicodeWarningClass(node);
        NodeOptInfo opt = new NodeOptInfo();
        OptEnvironment oenv = new OptEnvironment();

        oenv.enc = regex.enc;
        oenv.options = regex.options;
        oenv.caseFoldFlag = regex.caseFoldFlagFor(regex.options);
        oenv.scanEnv = env;
        oenv.mmd.clear(); // ??

        optimizeNodeLeft(node, opt, oenv);
        regex.minimumLength = opt.length.min;
        if (regex.perlOnJavaSyntax) {
            setLogicalOptimizationInfo(node, oenv);
            CClassNode leadingClass = leadingCharacterClass(node);
            if (leadingClass != null) {
                regex.optimizationStartClass = renderAsciiStartClass(leadingClass);
            }
        }

        regex.anchor = opt.anchor.leftAnchor & (AnchorType.BEGIN_BUF |
                                                AnchorType.BEGIN_POSITION |
                                                AnchorType.ANYCHAR_STAR |
                                                AnchorType.ANYCHAR_STAR_ML |
                                                AnchorType.LOOK_BEHIND);

        if ((opt.anchor.leftAnchor & (AnchorType.LOOK_BEHIND
                | AnchorType.PREC_READ | AnchorType.PREC_READ_NOT)) != 0) {
            regex.anchor &= ~AnchorType.ANYCHAR_STAR_ML;
        }
        // A positive assertion can reject the earliest line start even when
        // a later line satisfies it. In that case the multiline anychar-star
        // shortcut cannot limit search to the initial candidate position.
        if ((regex.anchor & AnchorType.ANYCHAR_STAR_ML) != 0
                && containsPositiveLookahead(node)) {
            regex.anchor &= ~AnchorType.ANYCHAR_STAR_ML;
        }

        regex.anchor |= opt.anchor.rightAnchor & (AnchorType.END_BUF |
                                                  AnchorType.SEMI_END_BUF |
                                                  AnchorType.PREC_READ_NOT);

        if ((regex.anchor & (AnchorType.END_BUF | AnchorType.SEMI_END_BUF)) != 0) {
            regex.anchorDmin = opt.length.min;
        regex.anchorDmax = opt.length.max;
        }

        regex.optimizationBeginLine = regex.perlOnJavaSyntax
                && containsBeginLineAnchor(node);

        if (!perlReverseFoldClassSequenceExpanded
                && (opt.exb.length > 0 || opt.exm.length > 0)) {
            if (opt.hasVariableQuantifier && opt.exm.length > 0) {
                opt.exb.copy(opt.exm);
            } else {
                opt.exb.select(opt.exm, enc);
            }
            if (opt.map.value > 0 && opt.exb.compare(opt.map) > 0) {
                // !goto set_map;!
                if (isAhoCorasickExactTree(node)) {
                    regex.optimizationStartClass = "AHOCORASICK-EXACT";
                }
                regex.setOptimizeMapInfo(opt.map);
                regex.setSubAnchor(opt.map.anchor);
            } else {
                regex.syntheticStartClass = opt.map.value > 0
                        && opt.hasZeroLowerQuantifier
                        && opt.exb.mmd.max > opt.exb.mmd.min;
                regex.setOptimizeExactInfo(opt.exb);
                regex.setSubAnchor(opt.exb.anchor);
            }
        } else if (!perlReverseFoldClassSequenceExpanded && opt.map.value > 0) {
            // !set_map:!
            if (isAhoCorasickExactTree(node)) {
                regex.optimizationStartClass = "AHOCORASICK-EXACT";
            }
            regex.setOptimizeMapInfo(opt.map);
            regex.setSubAnchor(opt.map.anchor);
        } else {
            regex.subAnchor |= opt.anchor.leftAnchor & AnchorType.BEGIN_LINE;
            if (opt.length.max == 0) regex.subAnchor |= opt.anchor.rightAnchor & AnchorType.END_LINE;
        }

        regex.setRequiredTailMapInfo(opt.requiredTailMap);

        if (Config.DEBUG_COMPILE || Config.DEBUG_MATCH) {
            Config.log.println(regex.optimizeInfoToString());
        }
    }

    private CClassNode leadingCharacterClass(Node node) {
        CClassNode[] result = new CClassNode[1];
        return findLeadingCharacterClass(node, result) == 1 ? result[0] : null;
    }

    // 1 means the first consuming atom is a class, 2 means this node is
    // zero-width and traversal may continue, and 0 means it consumes or
    // branches in a way that makes the leading class ambiguous.
    private int findLeadingCharacterClass(Node node, CClassNode[] result) {
        if (node == null) return 2;
        switch (node.getType()) {
        case NodeType.LIST: {
            ListNode list = (ListNode)node;
            do {
                int status = findLeadingCharacterClass(list.value, result);
                if (status != 2) return status;
            } while ((list = list.tail) != null);
            return 2;
        }
        case NodeType.CCLASS:
            result[0] = (CClassNode)node;
            return 1;
        case NodeType.ANCHOR: {
            AnchorNode anchor = (AnchorNode)node;
            if (anchor.type == AnchorType.PREC_READ) {
                return getMinMatchLength(anchor.target) == 0
                        && !containsDynamicCallout(anchor.target) ? 2 : 0;
            }
            if (anchor.type == AnchorType.PREC_READ_NOT) return 0;
            return 2;
        }
        case NodeType.QTFR: {
            QuantifierNode quantifier = (QuantifierNode)node;
            int status = findLeadingCharacterClass(quantifier.target, result);
            return quantifier.lower == 0 && status != 2 ? 0 : status;
        }
        case NodeType.ENCLOSE:
            return findLeadingCharacterClass(((EncloseNode)node).target, result);
        case NodeType.STR: {
            StringNode string = (StringNode)node;
            return !(string instanceof ControlVerbNode)
                    && !(string instanceof CalloutNode)
                    && string.length(enc) == 0 ? 2 : 0;
        }
        default:
            return 0;
        }
    }

    private String renderAsciiStartClass(CClassNode characterClass) {
        if (characterClass.isNot() || characterClass.hasDeferredProperties()
                || characterClass.hasWideScalarRanges()) return null;
        boolean[] included = new boolean[0x80];
        for (int value = 0; value < included.length; value++) {
            included[value] = characterClass.bs.at(value);
        }
        if (characterClass.mbuf != null) {
            int[] ranges = characterClass.mbuf.getCodeRange();
            for (int index = 0; index < ranges[0]; index++) {
                int from = ranges[index * 2 + 1];
                int to = ranges[index * 2 + 2];
                if (from < 0 || to >= included.length) return null;
                for (int value = from; value <= to; value++) included[value] = true;
            }
        }
        StringBuilder rendered = new StringBuilder("ANYOF[");
        int value = 0;
        while (value < 0x80) {
            if (!included[value]) {
                value++;
                continue;
            }
            int end = value;
            while (end + 1 < 0x80 && included[end + 1]) end++;
            appendStartClassChar(rendered, value);
            if (end > value) {
                rendered.append('-');
                appendStartClassChar(rendered, end);
            }
            value = end + 1;
        }
        return rendered.append(']').toString();
    }

    private void appendStartClassChar(StringBuilder rendered, int value) {
        if (value == '\\' || value == ']' || value == '^' || value == '-') {
            rendered.append('\\');
        }
        rendered.append((char)value);
    }

    private void setLogicalOptimizationInfo(Node node, OptEnvironment oenv) {
        boolean previous = logicalOptimizationLengths;
        Map<EncloseNode, OptimizationState> saved = new IdentityHashMap<>();
        saveOptimizationState(node, saved);
        logicalOptimizationLengths = true;
        NodeOptInfo logical = new NodeOptInfo();
        try {
            optimizeNodeLeft(node, logical, oenv);
        } finally {
            logicalOptimizationLengths = previous;
            restoreOptimizationState(saved);
        }

        if (!perlReverseFoldClassSequenceExpanded
                && (logical.exb.length > 0 || logical.exm.length > 0)) {
            if (logical.hasVariableQuantifier) {
                regex.setAlternativeExactInfo(logical.exm, logical.floatingPrefixLength);
                int candidateLength = logical.exm.length - logical.floatingPrefixLength;
                regex.setAlternativeExactOffsets(
                        Math.max(0, regex.minimumLength - candidateLength),
                        logical.length.max == MinMaxLen.INFINITE_DISTANCE
                                ? MinMaxLen.INFINITE_DISTANCE
                                : Math.max(0, logical.length.max - candidateLength));
            }
            if (logical.hasVariableQuantifier && logical.exm.length > 0) {
                logical.exb.copy(logical.exm);
            } else {
                logical.exb.select(logical.exm, enc);
            }
            if (logical.map.value > 0 && logical.exb.compare(logical.map) > 0) {
                regex.logicalDMin = logical.map.mmd.min;
                regex.logicalDMax = logical.map.mmd.max;
            } else {
                regex.logicalDMin = logical.exb.mmd.min;
                regex.logicalDMax = logical.exb.mmd.max;
            }
            regex.logicalOptimizationAvailable = true;
        } else if (!perlReverseFoldClassSequenceExpanded
                && logical.map.value > 0) {
            regex.logicalDMin = logical.map.mmd.min;
            regex.logicalDMax = logical.map.mmd.max;
            regex.logicalOptimizationAvailable = true;
        }
    }

    private record OptimizationState(int optCount, int minLength, int maxLength,
                                     boolean minFixed, boolean maxFixed) {}

    private void saveOptimizationState(Node node,
                                       Map<EncloseNode, OptimizationState> saved) {
        if (node instanceof EncloseNode enclose) {
            saved.put(enclose, new OptimizationState(enclose.optCount,
                    enclose.minLength, enclose.maxLength,
                    enclose.isMinFixed(), enclose.isMaxFixed()));
            saveOptimizationState(enclose.target, saved);
            return;
        }
        switch (node.getType()) {
        case NodeType.LIST, NodeType.ALT -> {
            ListNode list = (ListNode) node;
            do {
                saveOptimizationState(list.value, saved);
            } while ((list = list.tail) != null);
        }
        case NodeType.QTFR -> saveOptimizationState(
                ((QuantifierNode) node).target, saved);
        case NodeType.ANCHOR -> {
            AnchorNode anchor = (AnchorNode) node;
            if (anchor.target != null) saveOptimizationState(anchor.target, saved);
        }
        default -> { }
        }
    }

    private void restoreOptimizationState(Map<EncloseNode, OptimizationState> saved) {
        for (Map.Entry<EncloseNode, OptimizationState> entry : saved.entrySet()) {
            EncloseNode enclose = entry.getKey();
            OptimizationState state = entry.getValue();
            enclose.optCount = state.optCount();
            enclose.minLength = state.minLength();
            enclose.maxLength = state.maxLength();
            if (state.minFixed()) enclose.setMinFixed();
            else enclose.clearMinFixed();
            if (state.maxFixed()) enclose.setMaxFixed();
            else enclose.clearMaxFixed();
        }
    }

    private boolean containsBeginLineAnchor(Node node) {
        if (node instanceof AnchorNode anchor
                && (anchor.type & AnchorType.BEGIN_LINE) != 0) {
            return true;
        }
        return switch (node.getType()) {
        case NodeType.LIST, NodeType.ALT -> {
            ListNode list = (ListNode) node;
            boolean found = false;
            do {
                found |= containsBeginLineAnchor(list.value);
            } while (!found && (list = list.tail) != null);
            yield found;
        }
        case NodeType.QTFR -> containsBeginLineAnchor(((QuantifierNode) node).target);
        case NodeType.ENCLOSE -> containsBeginLineAnchor(((EncloseNode) node).target);
        default -> false;
        };
    }

    private boolean containsPositiveLookahead(Node node) {
        if (node instanceof AnchorNode anchor
                && anchor.type == AnchorType.PREC_READ) {
            return true;
        }
        return switch (node.getType()) {
        case NodeType.LIST, NodeType.ALT -> {
            ListNode list = (ListNode) node;
            boolean found = false;
            do {
                found |= containsPositiveLookahead(list.value);
            } while (!found && (list = list.tail) != null);
            yield found;
        }
        case NodeType.QTFR -> containsPositiveLookahead(((QuantifierNode) node).target);
        case NodeType.ENCLOSE -> containsPositiveLookahead(((EncloseNode) node).target);
        default -> false;
        };
    }

    /** Recognize fixed-string alternations reported by Perl as an
     * AHOCORASICK-EXACT start class. The native map remains the matcher
     * implementation; this only preserves the public optimization label. */
    private boolean isAhoCorasickExactTree(Node node) {
        List<StringNode> strings = new ArrayList<>();
        if (!collectAhoStrings(node, strings) || strings.size() < 2) return false;
        int common = strings.get(0).length(enc);
        for (int index = 1; index < strings.size(); index++) {
            common = Math.min(common, strings.get(index).length(enc));
            while (common > 0 && !samePrefix(strings.get(0), strings.get(index), common)) {
                common--;
            }
        }
        if (common != 0) return false;
        for (StringNode string : strings) {
            if (string.isAmbig() || string.length(enc) < 3) return false;
        }
        return true;
    }

    private boolean onlyAcceptCommitControlVerbs(Node node) {
        if (node instanceof ControlVerbNode control) {
            return control.kind == ControlVerbNode.Kind.ACCEPT
                    || control.kind == ControlVerbNode.Kind.COMMIT;
        }
        return switch (node.getType()) {
        case NodeType.LIST, NodeType.ALT -> {
            ListNode list = (ListNode) node;
            boolean allowed = true;
            do {
                allowed &= onlyAcceptCommitControlVerbs(list.value);
            } while (allowed && (list = list.tail) != null);
            yield allowed;
        }
        case NodeType.QTFR -> onlyAcceptCommitControlVerbs(
                ((QuantifierNode) node).target);
        case NodeType.ENCLOSE -> onlyAcceptCommitControlVerbs(
                ((EncloseNode) node).target);
        case NodeType.ANCHOR -> {
            AnchorNode anchor = (AnchorNode) node;
            yield anchor.target == null || onlyAcceptCommitControlVerbs(anchor.target);
        }
        default -> true;
        };
    }

    private boolean collectAhoStrings(Node node, List<StringNode> strings) {
        if (node.getType() == NodeType.ALT) {
            ListNode list = (ListNode)node;
            do {
                if (!collectAhoStrings(list.value, strings)) return false;
            } while ((list = list.tail) != null);
            return true;
        }
        if (node instanceof StringNode string && !(string instanceof ControlVerbNode)) {
            strings.add(string);
            return true;
        }
        return false;
    }

    private boolean samePrefix(StringNode first, StringNode second, int length) {
        for (int index = 0; index < length; index++) {
            if (first.bytes[first.p + index] != second.bytes[second.p + index]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Retains the mandatory first consuming property class. Perl's optimizer
     * evaluates this start-class candidate before executing the real opcode,
     * and both evaluations carry the non-Unicode warning.
     */
    private CClassNode leadingNonUnicodeWarningClass(Node node) {
        while (node != null) {
            switch (node.getType()) {
            case NodeType.CCLASS:
            case NodeType.CANY:
                if (node instanceof CClassNode characterClass
                        && characterClass.warnsOnNonUnicodeProperty()
                        && characterClass.isPositiveNonUnicodeWarningProperty()) {
                    return characterClass;
                }
                return null;
            case NodeType.LIST:
                node = ((ListNode) node).value;
                continue;
            case NodeType.QTFR: {
                QuantifierNode quantifier = (QuantifierNode) node;
                if (quantifier.lower == 0) return null;
                node = quantifier.target;
                continue;
            }
            case NodeType.ENCLOSE:
                node = ((EncloseNode) node).target;
                continue;
            default:
                return null;
            }
        }
        return null;
    }

    private boolean invalidBackrefNode(int number) {
        return number <= 0 || number > env.numMem || env.memNodes == null
                || number >= env.memNodes.length || env.memNodes[number] == null;
    }
}
