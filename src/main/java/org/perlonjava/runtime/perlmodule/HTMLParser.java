package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.runtimetypes.*;

import org.perlonjava.runtime.mro.InheritanceResolver;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.*;

import java.nio.charset.StandardCharsets;

/**
 * Java XS implementation of HTML::Parser and HTML::Entities.
 * <p>
 * Mirrors the original Parser.xs which contains both PACKAGE = HTML::Parser
 * and PACKAGE = HTML::Entities in a single file, loaded via
 * XSLoader::load('HTML::Parser').
 * <p>
 * Phase 1: Full HTML::Entities support (decode_entities, _decode_entities)
 * plus HTML::Parser stubs for construction and configuration.
 */
public class HTMLParser extends PerlModuleBase {

    public static final String XS_VERSION = "3.86";

    public HTMLParser() {
        super("HTML::Parser", false);
    }

    public static void initialize() {
        HTMLParser module = new HTMLParser();

        try {
            // ============================================================
            // PACKAGE = HTML::Parser
            // ============================================================
            module.registerMethod("_alloc_pstate", null);
            module.registerMethod("parse", null);
            module.registerMethod("eof", "parserEof", null);

            // 13 boolean attribute accessors (aliased in XS via strict_comment)
            module.registerMethod("strict_comment", null);
            module.registerMethod("strict_names", null);
            module.registerMethod("xml_mode", null);
            module.registerMethod("unbroken_text", null);
            module.registerMethod("marked_sections", null);
            module.registerMethod("attr_encoded", null);
            module.registerMethod("case_sensitive", null);
            module.registerMethod("strict_end", null);
            module.registerMethod("closing_plaintext", null);
            module.registerMethod("utf8_mode", null);
            module.registerMethod("empty_element_tags", null);
            module.registerMethod("xml_pic", null);
            module.registerMethod("backquote", null);

            module.registerMethod("boolean_attribute_value", null);
            module.registerMethod("handler", null);
            module.registerMethod("report_tags", "tagListAccessor", null);
            module.registerMethod("ignore_tags", "tagListAccessor", null);
            module.registerMethod("ignore_elements", "tagListAccessor", null);

        } catch (NoSuchMethodException e) {
            System.err.println("Warning: Missing HTMLParser method: " + e.getMessage());
        }

        // ============================================================
        // PACKAGE = HTML::Entities
        // Cross-package registration: these functions go into the
        // HTML::Entities:: namespace but are loaded by HTML::Parser's XS.
        // ============================================================
        try {
            java.lang.invoke.MethodHandle mh;
            RuntimeCode code;

            mh = RuntimeCode.lookup.findStatic(HTMLParser.class, "decode_entities", RuntimeCode.methodType);
            code = new RuntimeCode(mh, null, null);
            code.isStatic = true;
            GlobalVariable.getGlobalCodeRef("HTML::Entities::decode_entities").set(new RuntimeScalar(code));
            GlobalVariable.getGlobalCodeRef("HTML::Entities::decode").set(new RuntimeScalar(code));

            mh = RuntimeCode.lookup.findStatic(HTMLParser.class, "_decode_entities", RuntimeCode.methodType);
            code = new RuntimeCode(mh, null, null);
            code.isStatic = true;
            GlobalVariable.getGlobalCodeRef("HTML::Entities::_decode_entities").set(new RuntimeScalar(code));

            mh = RuntimeCode.lookup.findStatic(HTMLParser.class, "UNICODE_SUPPORT", RuntimeCode.methodType);
            code = new RuntimeCode(mh, null, null);
            code.isStatic = true;
            GlobalVariable.getGlobalCodeRef("HTML::Entities::UNICODE_SUPPORT").set(new RuntimeScalar(code));

            mh = RuntimeCode.lookup.findStatic(HTMLParser.class, "_probably_utf8_chunk", RuntimeCode.methodType);
            code = new RuntimeCode(mh, null, null);
            code.isStatic = true;
            GlobalVariable.getGlobalCodeRef("HTML::Entities::_probably_utf8_chunk").set(new RuntimeScalar(code));

        } catch (NoSuchMethodException | IllegalAccessException e) {
            System.err.println("Warning: Missing HTMLEntities method: " + e.getMessage());
        }
    }

    // ================================================================
    // HTML::Parser methods
    // ================================================================

    /**
     * _alloc_pstate($self)
     * Allocates parser state and stores it in $self->{_hparser_xs_state}.
     * We use a RuntimeHash to hold the parser configuration.
     */
    public static RuntimeList _alloc_pstate(RuntimeArray args, int ctx) {
        RuntimeScalar self = args.get(0);
        RuntimeHash selfHash = self.hashDeref();

        // Create parser state as a hash holding boolean flags, handlers, etc.
        RuntimeHash pstate = new RuntimeHash();

        // Initialize boolean flags to false
        String[] boolFlags = {
                "strict_comment", "strict_names", "xml_mode", "unbroken_text",
                "marked_sections", "attr_encoded", "case_sensitive", "strict_end",
                "closing_plaintext", "utf8_mode", "empty_element_tags", "xml_pic",
                "backquote"
        };
        for (String flag : boolFlags) {
            pstate.put(flag, scalarFalse);
        }

        // Initialize handler slots
        String[] events = {
                "declaration", "comment", "start", "end", "text",
                "process", "start_document", "end_document", "default"
        };
        RuntimeHash handlers = new RuntimeHash();
        for (String event : events) {
            handlers.put(event + "_cb", scalarUndef);
            handlers.put(event + "_argspec", scalarUndef);
        }
        pstate.put("_handlers", handlers.createAnonymousReference());

        // State tracking
        pstate.put("_parsing", scalarFalse);
        pstate.put("_eof", scalarFalse);
        pstate.put("_started", scalarFalse);
        pstate.put("_buf", new RuntimeScalar(""));
        // Tracks the representation of parser input while parseHtml() turns
        // slices into callback values.  File input is normally an octet
        // string; turning its slices into STRING corrupts later regexes that
        // correctly interpret STRING as Unicode.
        pstate.put("_input_is_byte_string", scalarFalse);
        pstate.put("_literal_mode", new RuntimeScalar(""));
        pstate.put("_ignore_current_element", scalarFalse);
        pstate.put("_ignore_elements", new RuntimeArray().createAnonymousReference());
        pstate.put("_pending_end_tag", new RuntimeScalar(""));
        pstate.put("_bool_attr_val", scalarUndef);
        pstate.put("_in_cdata", scalarFalse);
        pstate.put("_position_source", new RuntimeScalar(""));
        pstate.put("_position_cursor", new RuntimeScalar(0));
        pstate.put("_position_base_offset", new RuntimeScalar(0));
        pstate.put("_position_base_line", new RuntimeScalar(1));
        pstate.put("_position_base_column", new RuntimeScalar(0));
        pstate.put("_event_offset", new RuntimeScalar(0));
        pstate.put("_event_offset_end", new RuntimeScalar(0));
        pstate.put("_event_line", new RuntimeScalar(1));
        pstate.put("_event_column", new RuntimeScalar(1));

        // Store in self
        selfHash.put("_hparser_xs_state", pstate.createAnonymousReference());

        return new RuntimeList();
    }

    /**
     * parse($self, $chunk)
     * Feeds HTML to the parser. Phase 1: basic event-driven parsing.
     */
    public static RuntimeList parse(RuntimeArray args, int ctx) {
        RuntimeScalar self = args.get(0);
        RuntimeHash selfHash = self.hashDeref();
        RuntimeHash pstate = getPstate(selfHash);

        if (pstate.get("_parsing").getBoolean()) {
            throw new RuntimeException("Parse loop not allowed");
        }

        pstate.put("_parsing", scalarTrue);

        try {
            if (args.size() > 1) {
                RuntimeScalar chunk = args.get(1);
                if (chunk.getDefinedBoolean()) {
                    if (!pstate.get("_started").getBoolean()) {
                        pstate.put("_position_source", new RuntimeScalar(""));
                        pstate.put("_position_cursor", new RuntimeScalar(0));
                        pstate.put("_position_base_offset", new RuntimeScalar(0));
                        pstate.put("_position_base_line", new RuntimeScalar(1));
                        pstate.put("_position_base_column", new RuntimeScalar(0));
                        pstate.put("_started", scalarTrue);
                        fireEvent(self, selfHash, pstate, "start_document");
                    }
                    String chunkStr = chunk.toString();
                    RuntimeScalar buffered = pstate.get("_buf");
                    boolean utf8Mode = pstate.get("utf8_mode").getBoolean();
                    if (utf8Mode) {
                        for (int idx = 0; idx < chunkStr.length(); idx++) {
                            if (chunkStr.charAt(idx) > 255) {
                                throw new PerlCompilerException("Wide character in subroutine entry");
                            }
                        }
                    }
                    boolean inputIsByteString = utf8Mode || (!buffered.toString().isEmpty()
                            ? buffered.type == RuntimeScalarType.BYTE_STRING
                            : chunk.type == RuntimeScalarType.BYTE_STRING);

                    pstate.put("_input_is_byte_string", inputIsByteString ? scalarTrue : scalarFalse);
                    String html = buffered.toString() + chunkStr;
                    pstate.put("_position_source", new RuntimeScalar(html));
                    pstate.put("_position_cursor", new RuntimeScalar(0));
                    pstate.put("_buf", parsedScalar(pstate, ""));
                    parseHtml(self, selfHash, pstate, html);
                    int consumed = Math.max(0, html.length() - pstate.get("_buf").toString().length());
                    advancePositionBase(pstate, html, consumed, inputIsByteString);
                }
            }
        } finally {
            pstate.put("_parsing", scalarFalse);
        }

        if (pstate.get("_eof").getBoolean()) {
            pstate.put("_eof", scalarFalse);
            pstate.put("_buf", parsedScalar(pstate, ""));
            pstate.put("_literal_mode", new RuntimeScalar(""));
            pstate.put("_ignore_current_element", scalarFalse);
            return scalarUndef.getList();
        }
        return self.getList();
    }

    /**
     * eof($self)
     * Signals end-of-document, flushes buffered text.
     */
    public static RuntimeList parserEof(RuntimeArray args, int ctx) {
        RuntimeScalar self = args.get(0);
        RuntimeHash selfHash = self.hashDeref();
        RuntimeHash pstate = getPstate(selfHash);

        if (pstate.get("_parsing").getBoolean()) {
            pstate.put("_eof", scalarTrue);
        } else {
            pstate.put("_parsing", scalarTrue);
            try {
                if (!pstate.get("_started").getBoolean()) {
                    pstate.put("_started", scalarTrue);
                    fireEvent(self, selfHash, pstate, "start_document");
                }
                String buffered = pstate.get("_buf").toString();
                pstate.put("_position_source", new RuntimeScalar(buffered));
                pstate.put("_position_cursor", new RuntimeScalar(0));
                flushBufferedAtEof(self, selfHash, pstate);
                // Fire end_document event
                fireEvent(self, selfHash, pstate, "end_document");
                pstate.put("_started", scalarFalse);
            } finally {
                pstate.put("_parsing", scalarFalse);
            }
        }
        return self.getList();
    }

    // 13 boolean attribute getter/setters - each delegates to booleanAccessorHelper
    public static RuntimeList strict_comment(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "strict_comment"); }
    public static RuntimeList strict_names(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "strict_names"); }
    public static RuntimeList xml_mode(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "xml_mode"); }
    public static RuntimeList unbroken_text(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "unbroken_text"); }
    public static RuntimeList marked_sections(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "marked_sections"); }
    public static RuntimeList attr_encoded(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "attr_encoded"); }
    public static RuntimeList case_sensitive(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "case_sensitive"); }
    public static RuntimeList strict_end(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "strict_end"); }
    public static RuntimeList closing_plaintext(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "closing_plaintext"); }
    public static RuntimeList utf8_mode(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "utf8_mode"); }
    public static RuntimeList empty_element_tags(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "empty_element_tags"); }
    public static RuntimeList xml_pic(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "xml_pic"); }
    public static RuntimeList backquote(RuntimeArray args, int ctx) { return booleanAccessorHelper(args, "backquote"); }

    private static RuntimeList booleanAccessorHelper(RuntimeArray args, String attrName) {
        RuntimeScalar self = args.get(0);
        RuntimeHash selfHash = self.hashDeref();
        RuntimeHash pstate = getPstate(selfHash);

        RuntimeScalar old = pstate.get(attrName);
        RuntimeScalar retval = (old != null && old.getBoolean()) ? scalarTrue : scalarFalse;
        if (args.size() > 1) {
            pstate.put(attrName, args.get(1).getBoolean() ? scalarTrue : scalarFalse);
        }
        return retval.getList();
    }

    /**
     * boolean_attribute_value($pstate, [$new_value])
     */
    public static RuntimeList boolean_attribute_value(RuntimeArray args, int ctx) {
        RuntimeScalar self = args.get(0);
        RuntimeHash selfHash = self.hashDeref();
        RuntimeHash pstate = getPstate(selfHash);

        RuntimeScalar old = pstate.get("_bool_attr_val");
        if (args.size() > 1) {
            pstate.put("_bool_attr_val", args.get(1));
        }
        return old.getList();
    }

    /**
     * handler($pstate, $eventname, [$callback, $argspec])
     */
    public static RuntimeList handler(RuntimeArray args, int ctx) {
        RuntimeScalar self = args.get(0);
        RuntimeHash selfHash = self.hashDeref();
        RuntimeHash pstate = getPstate(selfHash);

        if (args.size() < 2) {
            throw new RuntimeException("Usage: $p->handler(event => cb, argspec)");
        }

        String eventName = args.get(1).toString();
        RuntimeHash handlers = pstate.get("_handlers").hashDeref();

        // Return old handler
        RuntimeScalar oldCb = handlers.get(eventName + "_cb");

        // Update handler if new callback provided
        if (args.size() > 2) {
            RuntimeScalar newCb = args.get(2);
            handlers.put(eventName + "_cb", newCb);
        }
        if (args.size() > 3) {
            RuntimeScalar argspec = args.get(3);
            handlers.put(eventName + "_argspec", argspec);
        }

        return (oldCb != null) ? oldCb.getList() : scalarUndef.getList();
    }

    /**
     * Tag list accessor (report_tags, ignore_tags, ignore_elements).
     */
    public static RuntimeList tagListAccessor(RuntimeArray args, int ctx) {
        RuntimeHash selfHash = args.get(0).hashDeref();
        RuntimeHash pstate = getPstate(selfHash);
        RuntimeArray previous = pstate.get("_ignore_elements").arrayDeref();
        RuntimeArray replacement = new RuntimeArray();
        if (args.size() > 1) {
            for (int i = 1; i < args.size(); i++) {
                RuntimeScalar arg = args.get(i);
                if (arg.type == RuntimeScalarType.ARRAYREFERENCE) {
                    RuntimeArray values = arg.arrayDeref();
                    for (int j = 0; j < values.size(); j++) {
                        RuntimeArray.push(replacement, values.get(j));
                    }
                } else {
                    RuntimeArray.push(replacement, arg);
                }
            }
            pstate.put("_ignore_elements", replacement.createAnonymousReference());
        }
        RuntimeList result = new RuntimeList();
        for (int i = 0; i < previous.size(); i++) result.add(previous.get(i));
        return result;
    }

    // ================================================================
    // HTML::Entities methods (PACKAGE = HTML::Entities in Parser.xs)
    // ================================================================

    /**
     * decode_entities(...)
     * <p>
     * In void context: decodes entities in-place in the arguments.
     * In scalar context with multiple args: only processes first argument, returns copy.
     * In list context: returns decoded copies of all arguments.
     */
    public static RuntimeList decode_entities(RuntimeArray args, int ctx) {
        RuntimeHash entity2char = GlobalVariable.getGlobalHash("HTML::Entities::entity2char");

        int items = args.size();
        if (ctx == RuntimeContextType.SCALAR && items > 1) {
            items = 1;
        }

        if (ctx == RuntimeContextType.VOID) {
            // Void context: modify in-place
            for (int i = 0; i < items; i++) {
                RuntimeScalar sv = args.get(i);
                String original = sv.toString();
                String decoded = decodeEntitiesString(original, entity2char, false, sv, original);
                // A no-op entity decode must not change a byte string into a
                // Unicode string. HTML::TreeBuilder performs this operation
                // on every text node before handing it to HTML::Formatter.
                if (!decoded.equals(sv.toString())) {
                    sv.set(decoded);
                }
            }
            return new RuntimeList();
        } else {
            // Scalar/list context: return decoded copies
            RuntimeList result = new RuntimeList();
            for (int i = 0; i < items; i++) {
                RuntimeScalar source = args.get(i);
                String original = source.toString();
                String decoded = decodeEntitiesString(original, entity2char, false, source, original);
                result.add(decoded.equals(source.toString())
                        ? new RuntimeScalar(source) : new RuntimeScalar(decoded));
            }
            return result;
        }
    }

    /**
     * _decode_entities($string, \%entity2char, $expand_prefix)
     * In-place decode with explicit entity hash and optional prefix expansion.
     */
    public static RuntimeList _decode_entities(RuntimeArray args, int ctx) {
        if (args.size() < 2) {
            throw new RuntimeException("Usage: _decode_entities(string, entity2char_hash, [expand_prefix])");
        }

        RuntimeScalar stringSv = args.get(0);
        RuntimeScalar entitiesSv = args.get(1);
        boolean expandPrefix = args.size() > 2 && args.get(2).getBoolean();

        RuntimeHash entityHash = null;
        if (entitiesSv.getDefinedBoolean()) {
            if (RuntimeScalarType.isReference(entitiesSv)) {
                try {
                    entityHash = entitiesSv.hashDeref();
                } catch (Exception e) {
                    // Not a hash reference
                }
            }
            if (entityHash == null) {
                throw new RuntimeException("2nd argument must be hash reference");
            }
        }

        String original = stringSv.toString();
        String decoded = decodeEntitiesString(original, entityHash, expandPrefix, stringSv, original);
        if (!decoded.equals(stringSv.toString())) {
            stringSv.set(decoded);
        }

        return new RuntimeList();
    }

    /**
     * UNICODE_SUPPORT() - always returns 1
     */
    public static RuntimeList UNICODE_SUPPORT(RuntimeArray args, int ctx) {
        return new RuntimeScalar(1).getList();
    }

    /**
     * _probably_utf8_chunk($string) - checks if string looks like valid UTF-8
     */
    public static RuntimeList _probably_utf8_chunk(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return scalarFalse.getList();
        }
        String s = args.get(0).toString();
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) {
                return scalarTrue.getList();
            }
        }
        return scalarFalse.getList();
    }

    // ================================================================
    // Internal helpers
    // ================================================================

    /**
     * Retrieve the parser state hash from $self->{_hparser_xs_state}.
     */
    private static RuntimeHash getPstate(RuntimeHash selfHash) {
        RuntimeScalar ref = selfHash.get("_hparser_xs_state");
        if (ref == null || !ref.getDefinedBoolean()) {
            throw new RuntimeException("HTML::Parser not initialized (missing _hparser_xs_state)");
        }
        return ref.hashDeref();
    }

    /**
     * Creates a scalar for a slice of the current parser input without
     * changing its Perl byte/Unicode representation.
     */
    private static RuntimeScalar parsedScalar(RuntimeHash pstate, String value) {
        RuntimeScalar scalar = new RuntimeScalar(value);
        RuntimeScalar byteInput = pstate.get("_input_is_byte_string");
        if (byteInput != null && byteInput.getBoolean()) {
            scalar.type = RuntimeScalarType.BYTE_STRING;
        }
        return scalar;
    }

    /**
     * Fire a parser event by calling the registered handler.
     * Supports three callback types:
     * - String: method name to call on $self
     * - Code ref: subroutine reference to call directly
     * - Array ref: accumulator for PullParser/TokeParser (push event data)
     *
     * @param self the original blessed parser object (for method dispatch)
     * @param selfHash the dereferenced hash of the parser
     * @param pstate the parser state hash
     * @param eventName the event type (start, end, text, etc.)
     * @param eventArgs the event-specific arguments
     */
    private static void fireEvent(RuntimeScalar self, RuntimeHash selfHash, RuntimeHash pstate, String eventName, RuntimeScalar... eventArgs) {
        if (!"end_document".equals(eventName) && pstate.get("_eof").getBoolean()) {
            return;
        }
        updateEventPosition(pstate, eventName, eventArgs);
        RuntimeScalar pendingEndTag = pstate.get("_pending_end_tag");
        if (pendingEndTag != null && pendingEndTag.getDefinedBoolean()
                && !pendingEndTag.toString().isEmpty()
                && !eventName.equals("text") && !eventName.equals("comment")) {
            String tagName = pendingEndTag.toString();
            pstate.put("_pending_end_tag", new RuntimeScalar(""));
            fireEvent(self, selfHash, pstate, "end",
                    new RuntimeScalar(tagName), new RuntimeScalar(""));
        }

        RuntimeHash handlers = pstate.get("_handlers").hashDeref();
        RuntimeScalar cb = handlers.get(eventName + "_cb");
        String handlerName = eventName;

        if (cb == null || !cb.getDefinedBoolean()) {
            // HTML::Parser's default handler receives every event which does
            // not have its own handler.  Plugins commonly use this to process
            // a complete document with one callback (TagRescue is one such
            // consumer), so silently dropping these events loses all output.
            cb = handlers.get("default_cb");
            handlerName = "default";
            if (cb == null || !cb.getDefinedBoolean()) {
                if (eventName.equals("text")) {
                    RuntimeScalar skipped = pstate.get("_skipped_text");
                    String previous = skipped != null && skipped.getDefinedBoolean()
                            ? skipped.toString() : "";
                    pstate.put("_skipped_text",
                            parsedScalar(pstate, previous + eventArgs[0].toString()));
                }
                return;
            }
        }

        // Parse argspec to determine what arguments to pass
        RuntimeScalar argspecSv = handlers.get(handlerName + "_argspec");
        String argspec = (argspecSv != null && argspecSv.getDefinedBoolean()) ?
                argspecSv.toString() : "";

        if (cb.type == RuntimeScalarType.ARRAYREFERENCE) {
            // Array ref accumulator - used by PullParser/TokeParser
            // Build event data per argspec and push as array ref onto accumulator
            RuntimeArray accum = (RuntimeArray) cb.value;
            RuntimeArray eventData = buildEventDataFromArgspec(argspec, eventName, eventArgs, self, false, pstate);
            RuntimeArray.push(accum, eventData.createAnonymousReference());
        } else if (cb.type == RuntimeScalarType.STRING || cb.type == RuntimeScalarType.BYTE_STRING
                || cb.type == RuntimeScalarType.REFERENCE || cb.type == RuntimeScalarType.CODE) {
            boolean methodCallback = cb.type == RuntimeScalarType.STRING
                    || cb.type == RuntimeScalarType.BYTE_STRING;
            RuntimeArray callArgs = new RuntimeArray();
            RuntimeArray eventData = null;
            try {
                if (methodCallback) RuntimeArray.push(callArgs, self);
                if (!argspec.isEmpty()) {
                    // A method's invocant is already in callArgs. CODE callbacks
                    // receive self only when their argspec explicitly requests it.
                    eventData = buildEventDataFromArgspec(
                            argspec, eventName, eventArgs, self, methodCallback, pstate);
                    for (int idx = 0; idx < eventData.size(); idx++) {
                        RuntimeArray.push(callArgs, eventData.get(idx));
                    }
                } else {
                    for (RuntimeScalar arg : eventArgs) RuntimeArray.push(callArgs, arg);
                }
                if (methodCallback) {
                    int blessId = RuntimeScalarType.blessedId(self);
                    String className = blessId != 0
                            ? NameNormalizer.getBlessStr(blessId) : "HTML::Parser";
                    RuntimeScalar method = InheritanceResolver.findMethodInHierarchy(
                            cb.toString(), className, null, 0);
                    if (method != null) RuntimeCode.apply(method, callArgs, RuntimeContextType.VOID);
                } else {
                    RuntimeCode.apply(cb, callArgs, RuntimeContextType.VOID);
                }
            } finally {
                // These are owned native call buffers, including when callback
                // dispatch fails or a method is absent. Escaped @_ references
                // keep their own aggregate owner and remain usable.
                MortalList.scopeExitCleanupArray(callArgs);
                MortalList.scopeExitCleanupArray(eventData);
                MortalList.flushAboveMark();
            }
        }
    }

    private static void fireComment(
            RuntimeScalar self, RuntimeHash selfHash, RuntimeHash pstate,
            String commentBody, String originalText) {
        fireEvent(self, selfHash, pstate, "comment",
                parsedScalar(pstate, commentBody), parsedScalar(pstate, originalText));
    }

    /**
     * Build event data array from an argspec string.
     * Argspec is a comma-separated list of tokens that specify what data to include.
     *
     * Supported argspec tokens:
     * - Quoted literals: 'S', 'E', 'T', 'C', 'D', 'PI' etc.
     * - tagname: the tag name
     * - attr: hash ref of attributes (for start events)
     * - attrseq: array ref of attribute names in order (for start events)
     * - text: original HTML text
     * - dtext: decoded text (entities decoded)
     * - is_cdata: boolean - is this CDATA?
     * - self: the parser object
     * - event: the event name
     * - tag: same as tagname (alias)
     * - offset: byte offset in document
     * - length: length of original text
     * - offset_end: end offset
     * - line: line number
     * - column: column number
     * - token0: first token (for PI)
     * - skipped_text: text skipped by handler
     *
     * For start events, eventArgs = [tagname, attr_ref, attrseq_ref, origtext]
     * For end events, eventArgs = [tagname, origtext]
     * For text events, eventArgs = [text]
     * For comment events, eventArgs = [comment]
     * For declaration events, eventArgs = [decl_text]
     * For process events, eventArgs = [pi_text]
     */
    private static RuntimeArray buildEventDataFromArgspec(String argspec, String eventName, RuntimeScalar[] eventArgs, RuntimeScalar self, boolean skipSelf, RuntimeHash pstate) {
        RuntimeArray result = new RuntimeArray();
        if (argspec.isEmpty()) {
            // No argspec - pass raw event args
            for (RuntimeScalar arg : eventArgs) {
                RuntimeArray.push(result, arg);
            }
            return result;
        }

        // Parse comma-separated argspec tokens
        String[] tokens = argspec.split(",");
        for (String rawToken : tokens) {
            String token = rawToken.trim();
            if (token.isEmpty()) continue;

            // Check for quoted literal: 'X' or "X"
            if ((token.startsWith("'") && token.endsWith("'")) ||
                    (token.startsWith("\"") && token.endsWith("\""))) {
                String literal = token.substring(1, token.length() - 1);
                RuntimeArray.push(result, new RuntimeScalar(literal));
                continue;
            }

            switch (token) {
                case "tagname":
                case "tag":
                    // Only tag events have a tag name. Text and document
                    // events also carry a first internal argument, but it is
                    // not a tag. Comment events expose their body as tagname.
                    if (("start".equals(eventName) || "end".equals(eventName))
                            && eventArgs.length > 0) {
                        RuntimeArray.push(result, eventArgs[0]);
                    } else if ("comment".equals(eventName) && eventArgs.length > 0) {
                        RuntimeArray.push(result, eventArgs[0]);
                    } else {
                        RuntimeArray.push(result, scalarUndef);
                    }
                    break;

                case "attr":
                    // Second arg for start events is attr hash ref
                    if ("start".equals(eventName) && eventArgs.length > 1) {
                        RuntimeArray.push(result, eventArgs[1]);
                    } else {
                        // Return empty hash ref for non-start events
                        RuntimeArray.push(result, new RuntimeHash().createAnonymousReference());
                    }
                    break;

                case "attrseq":
                    // Third arg for start events is attrseq array ref
                    if ("start".equals(eventName) && eventArgs.length > 2) {
                        RuntimeArray.push(result, eventArgs[2]);
                    } else {
                        RuntimeArray.push(result, new RuntimeArray().createAnonymousReference());
                    }
                    break;

                case "@attr":
                    // HTML::Parser's @attr argspec expands the start-event
                    // attributes into ordered name/value pairs.  Keeping the
                    // source order matters to consumers that consume this as
                    // a flat list (for example HTML::Lint).
                    if ("start".equals(eventName) && eventArgs.length > 2) {
                        RuntimeHash attrs = eventArgs[1].hashDeref();
                        RuntimeArray attrSeq = eventArgs[2].arrayDeref();
                        for (int i = 0; i < attrSeq.size(); i++) {
                            RuntimeScalar name = attrSeq.get(i);
                            RuntimeScalar value = attrs.get(name.toString());
                            RuntimeArray.push(result, name);
                            RuntimeArray.push(result, value != null ? value : scalarUndef);
                        }
                    }
                    break;

                case "text":
                    // Original text: last arg for start/end, first arg for text
                    if ("text".equals(eventName) && eventArgs.length > 0) {
                        RuntimeArray.push(result, eventArgs[0]);
                    } else if ("start".equals(eventName) && eventArgs.length > 3) {
                        RuntimeArray.push(result, eventArgs[3]);
                    } else if ("end".equals(eventName) && eventArgs.length > 1) {
                        RuntimeArray.push(result, eventArgs[1]);
                    } else if ("comment".equals(eventName) && eventArgs.length > 0) {
                        RuntimeArray.push(result, eventArgs.length > 1
                                ? eventArgs[1]
                                : new RuntimeScalar("<!--" + eventArgs[0].toString() + "-->"));
                    } else if ("declaration".equals(eventName) && eventArgs.length > 0) {
                        RuntimeArray.push(result, eventArgs[0]);
                    } else if ("process".equals(eventName) && eventArgs.length > 0) {
                        RuntimeArray.push(result, eventArgs[0]);
                    } else if (eventArgs.length > 0) {
                        RuntimeArray.push(result, eventArgs[eventArgs.length - 1]);
                    } else {
                        RuntimeArray.push(result, new RuntimeScalar(""));
                    }
                    break;

                case "dtext":
                    // Decoded text (entity-decoded) - for text events
                    if ("text".equals(eventName) && eventArgs.length > 0) {
                        // Decode entities in the text
                        String rawText = eventArgs[0].toString();
                        RuntimeHash entity2char = GlobalVariable.getGlobalHash("HTML::Entities::entity2char");
                        boolean utf8Mode = pstate.get("utf8_mode").getBoolean();
                        String decoded = decodeEntitiesString(rawText, entity2char, false, null, rawText, utf8Mode);
                        // Retain the original scalar when no entity changed the
                        // text.  In particular, an HTML document read as UTF-8
                        // octets must not acquire Perl's UTF-8 flag merely by
                        // passing through a dtext handler.
                        if (decoded.equals(rawText)) {
                            RuntimeArray.push(result, eventArgs[0]);
                        } else {
                            RuntimeScalar dtextScalar = new RuntimeScalar(decoded);
                            if (utf8Mode) {
                                dtextScalar.type = RuntimeScalarType.BYTE_STRING;
                            }
                            RuntimeArray.push(result, dtextScalar);
                        }
                    } else if (eventArgs.length > 0) {
                        RuntimeArray.push(result, eventArgs[eventArgs.length - 1]);
                    } else {
                        RuntimeArray.push(result, new RuntimeScalar(""));
                    }
                    break;

                case "is_cdata":
                    // Boolean: is this CDATA section?
                    // Check the _in_cdata flag set by marked section parsing
                    RuntimeScalar inCdata = pstate.get("_in_cdata");
                    RuntimeArray.push(result, (inCdata != null && inCdata.getBoolean()) ? scalarTrue : scalarFalse);
                    break;

                case "self":
                    // For method callbacks, "self" is already the invocant
                    // and should not be duplicated in the args
                    if (!skipSelf) {
                        RuntimeArray.push(result, self);
                    }
                    break;

                case "event":
                    RuntimeArray.push(result, new RuntimeScalar(eventName));
                    break;

                case "offset":
                case "offset_end":
                    RuntimeArray.push(result, "offset_end".equals(token)
                            ? pstate.get("_event_offset_end") : pstate.get("_event_offset"));
                    break;

                case "length":
                    // Length of original text
                    if (eventArgs.length > 0) {
                        String lastArg;
                        if ("start".equals(eventName) && eventArgs.length > 3) {
                            lastArg = eventArgs[3].toString();
                        } else if ("end".equals(eventName) && eventArgs.length > 1) {
                            lastArg = eventArgs[1].toString();
                        } else {
                            lastArg = eventArgs[0].toString();
                        }
                        RuntimeArray.push(result, new RuntimeScalar(lastArg.length()));
                    } else {
                        RuntimeArray.push(result, new RuntimeScalar(0));
                    }
                    break;

                case "line":
                    RuntimeArray.push(result, pstate.get("_event_line"));
                    break;
                case "column":
                    RuntimeArray.push(result, pstate.get("_event_column"));
                    break;

                case "token0":
                    // First token for process instructions
                    if ("process".equals(eventName) && eventArgs.length > 0) {
                        String piText = eventArgs[0].toString();
                        // Extract first token from <?token ...?>
                        if (piText.startsWith("<?")) {
                            piText = piText.substring(2);
                            if (piText.endsWith("?>")) {
                                piText = piText.substring(0, piText.length() - 2);
                            }
                            String[] parts = piText.trim().split("\\s+", 2);
                            RuntimeArray.push(result, new RuntimeScalar(parts[0]));
                        } else {
                            RuntimeArray.push(result, new RuntimeScalar(""));
                        }
                    } else {
                        // Fall back to tokens[0] for non-PI events
                        RuntimeArray tokensArr = buildTokensArray(eventName, eventArgs);
                        if (tokensArr.size() > 0) {
                            RuntimeArray.push(result, tokensArr.get(0));
                        } else {
                            RuntimeArray.push(result, new RuntimeScalar(""));
                        }
                    }
                    break;

                case "tokens":
                    // Array reference of all tokens for this event.
                    //   start       => [tagname, attr1, val1, attr2, val2, ...]
                    //   end         => [tagname]
                    //   text/dtext  => [text]
                    //   comment     => [comment_body]
                    //   declaration => [declaration_body]
                    //   process     => [pi_body]
                    RuntimeArray.push(result,
                            buildTokensArray(eventName, eventArgs).createAnonymousReference());
                    break;

                case "tokenpos":
                    // Array reference of [start, end] byte-offset pairs
                    // matching `tokens`. We don't track byte offsets yet, so
                    // return a same-length arrayref of [0, 0] pairs. This is
                    // good enough for callers that just iterate; downstream
                    // modules treating tokenpos as authoritative will need
                    // proper offset tracking (currently a TODO at the
                    // `offset`/`offset_end` cases).
                    {
                        RuntimeArray pos = new RuntimeArray();
                        RuntimeArray tokensArr = buildTokensArray(eventName, eventArgs);
                        for (int i = 0; i < tokensArr.size(); i++) {
                            RuntimeArray pair = new RuntimeArray();
                            RuntimeArray.push(pair, new RuntimeScalar(0));
                            RuntimeArray.push(pair, new RuntimeScalar(0));
                            RuntimeArray.push(pos, pair.createAnonymousReference());
                        }
                        RuntimeArray.push(result, pos.createAnonymousReference());
                    }
                    break;

                case "skipped_text":
                    RuntimeScalar skippedText = pstate.get("_skipped_text");
                    RuntimeArray.push(result, skippedText != null ? skippedText : new RuntimeScalar(""));
                    pstate.put("_skipped_text", new RuntimeScalar(""));
                    break;

                default:
                    // tokenN where N is a non-negative integer => tokens[N]
                    if (token.length() > 5 && token.startsWith("token")
                            && token.substring(5).chars().allMatch(Character::isDigit)) {
                        int idx;
                        try {
                            idx = Integer.parseInt(token.substring(5));
                        } catch (NumberFormatException e) {
                            idx = -1;
                        }
                        RuntimeArray tokensArr = buildTokensArray(eventName, eventArgs);
                        if (idx >= 0 && idx < tokensArr.size()) {
                            RuntimeArray.push(result, tokensArr.get(idx));
                        } else {
                            RuntimeArray.push(result, new RuntimeScalar(""));
                        }
                    } else {
                        // Unknown argspec token - pass empty string
                        RuntimeArray.push(result, new RuntimeScalar(""));
                    }
                    break;
            }
        }

        return result;
    }

    /** Locate each callback's original source span for HTML::Parser positions. */
    private static void updateEventPosition(RuntimeHash pstate, String eventName, RuntimeScalar[] eventArgs) {
        String source = pstate.get("_position_source").toString();
        int cursor = (int) pstate.get("_position_cursor").getInt();
        String fragment = null;
        if ("start".equals(eventName) && eventArgs.length > 3) {
            fragment = eventArgs[3].toString();
        } else if ("end".equals(eventName) && eventArgs.length > 1) {
            fragment = eventArgs[1].toString();
        } else if (("text".equals(eventName) || "declaration".equals(eventName)
                || "process".equals(eventName)) && eventArgs.length > 0) {
            fragment = eventArgs[0].toString();
        } else if ("comment".equals(eventName) && eventArgs.length > 0) {
            fragment = eventArgs.length > 1
                    ? eventArgs[1].toString()
                    : "<!--" + eventArgs[0].toString() + "-->";
        }

        int start = cursor;
        int end = cursor;
        if (fragment != null && !fragment.isEmpty()) {
            int found = source.indexOf(fragment, Math.min(cursor, source.length()));
            if (found >= 0) {
                start = found;
                end = found + fragment.length();
                pstate.put("_position_cursor", new RuntimeScalar(end));
            }
        }

        int line = pstate.get("_position_base_line").getInt();
        int column = pstate.get("_position_base_column").getInt();
        for (int i = 0; i < start && i < source.length(); i++) {
            if (source.charAt(i) == '\n') {
                line++;
                column = 0;
            } else {
                column++;
            }
        }
        boolean byteInput = pstate.get("_input_is_byte_string").getBoolean();
        int baseOffset = pstate.get("_position_base_offset").getInt();
        int offset = baseOffset + sourceOffset(source, start, byteInput);
        int offsetEnd = baseOffset + sourceOffset(source, end, byteInput);
        pstate.put("_event_offset", new RuntimeScalar(offset));
        pstate.put("_event_offset_end", new RuntimeScalar(offsetEnd));
        pstate.put("_event_line", new RuntimeScalar(line));
        pstate.put("_event_column", new RuntimeScalar(column));
    }

    private static int sourceOffset(String source, int index, boolean byteInput) {
        String prefix = source.substring(0, Math.min(index, source.length()));
        return byteInput ? prefix.length()
                : prefix.getBytes(StandardCharsets.UTF_8).length;
    }

    /** Advance absolute document positions while retaining only unparsed input. */
    private static void advancePositionBase(RuntimeHash pstate, String source, int consumed,
            boolean byteInput) {
        String prefix = source.substring(0, Math.min(consumed, source.length()));
        int line = pstate.get("_position_base_line").getInt();
        int column = pstate.get("_position_base_column").getInt();
        for (int i = 0; i < prefix.length(); i++) {
            if (prefix.charAt(i) == '\n') {
                line++;
                column = 0;
            } else {
                column++;
            }
        }
        pstate.put("_position_base_offset", new RuntimeScalar(
                pstate.get("_position_base_offset").getInt() + sourceOffset(prefix, prefix.length(), byteInput)));
        pstate.put("_position_base_line", new RuntimeScalar(line));
        pstate.put("_position_base_column", new RuntimeScalar(column));
    }

    /**
     * Build the `tokens` array for a given event, per HTML::Parser semantics.
     * See `case "tokens":` above for the per-event shape.
     *
     * @param eventName the event name (start, end, text, comment, ...)
     * @param eventArgs the internal event-arg tuple as passed to fireEvent
     * @return a flat RuntimeArray of token scalars (NOT yet a reference)
     */
    private static RuntimeArray buildTokensArray(String eventName, RuntimeScalar[] eventArgs) {
        RuntimeArray tokens = new RuntimeArray();
        if (eventArgs == null || eventArgs.length == 0) {
            return tokens;
        }
        switch (eventName) {
            case "start":
                // eventArgs = [tagname, attr_hashref, attrseq_arrayref, original_text]
                RuntimeArray.push(tokens, eventArgs[0]);
                if (eventArgs.length > 2) {
                    RuntimeScalar attrHashRef = eventArgs[1];
                    RuntimeScalar attrSeqRef = eventArgs[2];
                    RuntimeHash attrHash = attrHashRef.hashDeref();
                    RuntimeArray attrSeq = attrSeqRef.arrayDeref();
                    int n = attrSeq.size();
                    for (int i = 0; i < n; i++) {
                        RuntimeScalar key = attrSeq.get(i);
                        String keyStr = key.toString();
                        RuntimeArray.push(tokens, key);
                        RuntimeArray.push(tokens, attrHash.get(keyStr));
                    }
                }
                break;
            case "end":
            case "text":
            case "dtext":
            case "comment":
            case "declaration":
            case "process":
            case "default":
                RuntimeArray.push(tokens, eventArgs[0]);
                break;
            default:
                // Unknown event: best-effort, push the first arg.
                RuntimeArray.push(tokens, eventArgs[0]);
                break;
        }
        return tokens;
    }


    /**
     * Basic HTML parser - fires text, start, end events.
     * This is a simplified version; Phase 2 will port the full hparser.c logic.
     */
    private static void parseHtml(RuntimeScalar self, RuntimeHash selfHash, RuntimeHash pstate, String html) {
        parseHtml(self, selfHash, pstate, html, true);
    }

    private static void parseHtml(RuntimeScalar self, RuntimeHash selfHash, RuntimeHash pstate,
            String html, boolean bufferTrailingChunkTail) {
        int len = html.length();
        int i = 0;
        int textStart = 0;

        String literalMode = pstate.get("_literal_mode").toString();
        if (!literalMode.isEmpty()) {
            boolean ignoreLiteral = pstate.get("_ignore_current_element").getBoolean();
            int endIdx = findLiteralEnd(pstate, html, literalMode, 0);
            if (endIdx < 0) {
                pstate.put("_buf", parsedScalar(pstate, html));
                return;
            }

            int endTagEnd = html.indexOf('>', endIdx);
            if (endTagEnd < 0) {
                pstate.put("_buf", parsedScalar(pstate, html));
                return;
            }

            if (endIdx > 0 && !ignoreLiteral) {
                fireEvent(self, selfHash, pstate, "text",
                        parsedScalar(pstate, html.substring(0, endIdx)));
            }
            endTagEnd++;
            if (!ignoreLiteral) {
                fireEvent(self, selfHash, pstate, "end",
                        new RuntimeScalar(literalMode),
                        new RuntimeScalar(html.substring(endIdx, endTagEnd)));
            }
            pstate.put("_literal_mode", new RuntimeScalar(""));
            pstate.put("_ignore_current_element", scalarFalse);
            i = endTagEnd;
            textStart = i;
        }

        while (i < len && !pstate.get("_eof").getBoolean()) {
            if (html.charAt(i) == '<') {
                // Flush pending text
                if (i > textStart) {
                    fireEvent(self, selfHash, pstate, "text",
                            parsedScalar(pstate, html.substring(textStart, i)));
                }

                int tagStart = i;
                i++; // skip '<'

                // If we're at end of input, buffer the '<' for next parse() call
                if (i >= len) {
                    pstate.put("_buf", parsedScalar(pstate, html.substring(tagStart)));
                    return;
                }

                if (i < len && html.charAt(i) == '/') {
                    // End tag
                    i++;
                    int nameStart = i;
                    while (i < len && html.charAt(i) != '>' && !Character.isWhitespace(html.charAt(i))) {
                        i++;
                    }
                    String tagName = html.substring(nameStart, i).toLowerCase();
                    while (i < len && html.charAt(i) != '>') i++;
                    if (i >= len) {
                        // Incomplete end tag - buffer for next parse() call
                        pstate.put("_buf", parsedScalar(pstate, html.substring(tagStart)));
                        return;
                    }
                    if (i < len) i++; // skip '>'

                    fireEvent(self, selfHash, pstate, "end",
                            new RuntimeScalar(tagName),
                            new RuntimeScalar(html.substring(tagStart, i)));
                    textStart = i;
                } else if (i < len && html.charAt(i) == '!') {
                    // Comment, marked section, or declaration
                    i++;

                    // Check for marked sections: <![KEYWORD[...]]>
                    boolean markedSections = pstate.get("marked_sections").getBoolean()
                            || pstate.get("xml_mode").getBoolean();
                    if (i < len && html.charAt(i) == '[') {
                        if (markedSections) {
                            i++; // skip '['
                            // Extract keyword (CDATA, INCLUDE, IGNORE, etc.)
                            int kwStart = i;
                            while (i < len && html.charAt(i) != '[' && html.charAt(i) != ']') i++;
                            String keyword = html.substring(kwStart, i).trim().toUpperCase();

                            if (i < len && html.charAt(i) == '[') {
                                i++; // skip second '['
                                int contentStart = i;
                                int endIdx = html.indexOf("]]>", i);

                                if (endIdx < 0) {
                                    // Unterminated marked section - buffer
                                    pstate.put("_buf", parsedScalar(pstate, html.substring(tagStart)));
                                    return;
                                }

                                String content = html.substring(contentStart, endIdx);
                                i = endIdx + 3; // skip ]]>

                                switch (keyword) {
                                    case "CDATA":
                                        // Emit as text with is_cdata=true
                                        pstate.put("_in_cdata", scalarTrue);
                                        fireEvent(self, selfHash, pstate, "text",
                                                parsedScalar(pstate, content));
                                        pstate.put("_in_cdata", scalarFalse);
                                        break;
                                    case "IGNORE":
                                        // Skip content entirely
                                        break;
                                    case "INCLUDE":
                                    default:
                                        // Recursively parse content as HTML
                                        // Save and restore textStart since we recurse
                                        RuntimeScalar savedBuf = pstate.get("_buf");
                                        pstate.put("_buf", new RuntimeScalar(""));
                                        parseHtml(self, selfHash, pstate, content, false);
                                        pstate.put("_buf", savedBuf);
                                        break;
                                }
                            } else {
                                // Malformed <![...] without second [ - treat as declaration
                                int endIdx = html.indexOf('>', i);
                                if (endIdx >= 0) {
                                    String decl = html.substring(tagStart, endIdx + 1);
                                    i = endIdx + 1;
                                    fireEvent(self, selfHash, pstate, "declaration",
                                            new RuntimeScalar(decl));
                                } else {
                                    pstate.put("_buf", parsedScalar(pstate, html.substring(tagStart)));
                                    return;
                                }
                            }
                        } else {
                            // marked_sections disabled - treat as bogus comment (text up to >)
                            int endIdx = html.indexOf('>', i);
                            if (endIdx >= 0) {
                                String comment = html.substring(i, endIdx);
                                i = endIdx + 1;
                                fireComment(self, selfHash, pstate, comment,
                                        html.substring(tagStart, i));
                            } else {
                                pstate.put("_buf", parsedScalar(pstate, html.substring(tagStart)));
                                return;
                            }
                        }
                    } else if (i + 1 < len && html.charAt(i) == '-' && html.charAt(i + 1) == '-') {
                        // Comment
                        i += 2;
                        int commentStart = i;
                        int endIdx = html.indexOf("-->", i);
                        if (endIdx >= 0) {
                            String comment = html.substring(commentStart, endIdx);
                            i = endIdx + 3;
                            fireComment(self, selfHash, pstate, comment,
                                    html.substring(tagStart, i));
                        } else {
                            // Unterminated comment - buffer it
                            pstate.put("_buf", parsedScalar(pstate, html.substring(tagStart)));
                            return;
                        }
                    } else if (i < len && Character.isWhitespace(html.charAt(i))) {
                        // HTML::Parser classifies declarations beginning with
                        // whitespace after <! as bogus comments, preserving
                        // the original token for its comment handler.
                        int endIdx = html.indexOf('>', i);
                        if (endIdx >= 0) {
                            String comment = html.substring(i, endIdx);
                            i = endIdx + 1;
                            fireComment(self, selfHash, pstate, comment,
                                    html.substring(tagStart, i));
                        } else {
                            pstate.put("_buf", parsedScalar(pstate, html.substring(tagStart)));
                            return;
                        }
                    } else {
                        // Declaration
                        int endIdx = html.indexOf('>', i);
                        if (endIdx >= 0) {
                            String decl = html.substring(tagStart, endIdx + 1);
                            i = endIdx + 1;
                            fireEvent(self, selfHash, pstate, "declaration",
                                    new RuntimeScalar(decl));
                        } else {
                            pstate.put("_buf", new RuntimeScalar(html.substring(tagStart)));
                            return;
                        }
                    }
                    textStart = i;
                } else if (i < len && html.charAt(i) == '?') {
                    // Processing instruction
                    int endIdx = html.indexOf("?>", i);
                    if (endIdx >= 0) {
                        String pi = html.substring(tagStart, endIdx + 2);
                        i = endIdx + 2;
                        fireEvent(self, selfHash, pstate, "process",
                                new RuntimeScalar(pi));
                    } else {
                        pstate.put("_buf", parsedScalar(pstate, html.substring(tagStart)));
                        return;
                    }
                    textStart = i;
                } else {
                    // Start tag
                    int nameStart = i;
                    while (i < len && html.charAt(i) != '>' && html.charAt(i) != '/'
                            && !Character.isWhitespace(html.charAt(i))) {
                        i++;
                    }
                    String rawTagName = html.substring(nameStart, i);
                    String tagName = rawTagName.toLowerCase();

                    // Parse attributes
                    RuntimeHash attrs = new RuntimeHash();
                    RuntimeArray attrSeq = new RuntimeArray();

                    while (i < len && html.charAt(i) != '>' && html.charAt(i) != '/') {
                        // Skip whitespace
                        while (i < len && Character.isWhitespace(html.charAt(i))) i++;
                        if (i >= len || html.charAt(i) == '>' || html.charAt(i) == '/') break;

                        // Attribute name
                        int attrNameStart = i;
                        while (i < len && html.charAt(i) != '=' && html.charAt(i) != '>'
                                && html.charAt(i) != '/' && !Character.isWhitespace(html.charAt(i))) {
                            i++;
                        }
                        String attrName = html.substring(attrNameStart, i).toLowerCase();
                        RuntimeArray.push(attrSeq, new RuntimeScalar(attrName));

                        // Skip whitespace
                        while (i < len && Character.isWhitespace(html.charAt(i))) i++;

                        String attrValue = attrName; // boolean attribute default
                        if (i < len && html.charAt(i) == '=') {
                            i++; // skip '='
                            while (i < len && Character.isWhitespace(html.charAt(i))) i++;

                            if (i < len) {
                                if (html.charAt(i) == '"' || html.charAt(i) == '\'') {
                                    char quote = html.charAt(i);
                                    i++;
                                    int valStart = i;
                                    while (i < len && html.charAt(i) != quote) i++;
                                    attrValue = html.substring(valStart, i);
                                    if (i < len) i++; // skip closing quote
                                } else {
                                    int valStart = i;
                                    while (i < len && html.charAt(i) != '>'
                                            && !Character.isWhitespace(html.charAt(i))) {
                                        i++;
                                    }
                                    attrValue = html.substring(valStart, i);
                                }
                            }
                        }
                        // HTML::Parser decodes character references in
                        // attribute values unless attr_encoded is enabled.
                        // Consumers such as HTML::TokeParser rely on this for
                        // URLs and other values containing numeric entities.
                        String storedAttrValue = attrValue;
                        boolean utf8Mode = pstate.get("utf8_mode").getBoolean();
                        if (!pstate.get("attr_encoded").getBoolean()) {
                            RuntimeHash entity2char = GlobalVariable.getGlobalHash("HTML::Entities::entity2char");
                            storedAttrValue = decodeEntitiesString(attrValue, entity2char, false, null, attrValue, utf8Mode);
                        }
                        RuntimeScalar attrScalar = new RuntimeScalar(storedAttrValue);
                        if (utf8Mode) {
                            attrScalar.type = RuntimeScalarType.BYTE_STRING;
                        }
                        attrs.put(attrName, attrScalar);
                    }

                    // Handle self-closing />
                    boolean selfClosing = false;
                    if (i < len && html.charAt(i) == '/') {
                        selfClosing = true;
                        // In non-XML mode, Perl HTML::Parser exposes / as a
                        // boolean attribute unless empty_element_tags is set.
                        boolean xmlMode = pstate.get("xml_mode").getBoolean();
                        boolean emptyElementTags = pstate.get("empty_element_tags").getBoolean();
                        if (!xmlMode && !emptyElementTags && !attrs.elements.isEmpty()) {
                            attrs.put("/", new RuntimeScalar("/"));
                            RuntimeArray.push(attrSeq, new RuntimeScalar("/"));
                        }
                        i++;
                    }

                    // Check if tag is complete (found closing >)
                    if (i < len && html.charAt(i) == '>') {
                        i++;
                    } else if (i >= len) {
                        // Incomplete tag - buffer for next parse() call
                        pstate.put("_buf", parsedScalar(pstate, html.substring(tagStart)));
                        return;
                    }

                    String origText = html.substring(tagStart, i);
                    String reportedTagName = pstate.get("case_sensitive").getBoolean()
                            ? rawTagName : tagName;
                    String callbackTagName = selfClosing && attrs.elements.isEmpty()
                            ? reportedTagName + "/" : reportedTagName;

                    boolean ignoreElement = !selfClosing && isIgnoredElement(pstate, tagName);
                    if (ignoreElement) {
                        pstate.put("_literal_mode", new RuntimeScalar(tagName));
                        pstate.put("_ignore_current_element", scalarTrue);
                    }

                    if (!ignoreElement) {
                        fireEvent(self, selfHash, pstate, "start",
                                new RuntimeScalar(callbackTagName),
                                attrs.createAnonymousReference(),
                                attrSeq.createAnonymousReference(),
                                new RuntimeScalar(origText));
                    }

                    // In XML mode, self-closing tags emit an end event
                    // In non-XML mode, self-closing / is just a boolean attribute
                    if (selfClosing && pstate.get("xml_mode").getBoolean()) {
                        fireEvent(self, selfHash, pstate, "end",
                                new RuntimeScalar(tagName),
                                new RuntimeScalar("</" + tagName + ">"));
                    }

                    // Raw text elements: <script>, <style>, <xmp>, <listing>, <plaintext>
                    // Content inside these elements is not parsed for tags
                    if (!selfClosing && (ignoreElement || tagName.equals("script") || tagName.equals("style")
                            || tagName.equals("xmp") || tagName.equals("listing")
                            || tagName.equals("plaintext") || tagName.equals("textarea")
                            || tagName.equals("title"))) {
                        int endIdx = findLiteralEnd(pstate, html, tagName, i);
                        if (endIdx >= 0) {
                            // Emit raw content as text
                            if (endIdx > i && !ignoreElement) {
                                fireEvent(self, selfHash, pstate, "text",
                                        new RuntimeScalar(html.substring(i, endIdx)));
                            }
                            // Parse and emit the end tag
                            int endTagEnd = html.indexOf('>', endIdx);
                            if (endTagEnd >= 0) {
                                endTagEnd++;
                                if (!ignoreElement) {
                                    fireEvent(self, selfHash, pstate, "end",
                                            new RuntimeScalar(tagName),
                                            new RuntimeScalar(html.substring(endIdx, endTagEnd)));
                                }
                                i = endTagEnd;
                                pstate.put("_literal_mode", new RuntimeScalar(""));
                                pstate.put("_ignore_current_element", scalarFalse);
                            } else {
                                // Incomplete end tag - buffer for next parse()
                                pstate.put("_buf", parsedScalar(pstate, html.substring(endIdx)));
                                return;
                            }
                        } else {
                            // The start event has already fired. Preserve literal mode and only
                            // buffer its content so a later chunk cannot emit the start twice.
                            pstate.put("_literal_mode", new RuntimeScalar(tagName));
                            pstate.put("_buf", parsedScalar(pstate, html.substring(i)));
                            return;
                        }
                    }

                    textStart = i;
                }
            } else {
                i++;
            }
        }

        // Flush remaining text
        if (textStart < len && !pstate.get("_eof").getBoolean()) {
            int tailStart = bufferTrailingChunkTail
                    ? trailingTextSuffixStart(html, textStart, len) : -1;
            if (tailStart >= 0) {
                if (tailStart > textStart) {
                    fireEvent(self, selfHash, pstate, "text",
                            parsedScalar(pstate, html.substring(textStart, tailStart)));
                }
                pstate.put("_buf", parsedScalar(pstate, html.substring(tailStart)));
                return;
            }
            fireEvent(self, selfHash, pstate, "text",
                    parsedScalar(pstate, html.substring(textStart)));
        }
    }

    private static int trailingTextSuffixStart(String input, int start, int end) {
        int entityStart = trailingEntitySuffixStart(input, start, end);
        int whitespaceStart = end;
        while (whitespaceStart > start && isHtmlSpace(input.charAt(whitespaceStart - 1))) {
            whitespaceStart--;
        }
        if (whitespaceStart < end && (entityStart < 0 || whitespaceStart < entityStart)) {
            entityStart = whitespaceStart;
        }
        return entityStart;
    }

    private static boolean isHtmlSpace(char value) {
        return value == ' ' || value == '\t' || value == '\n' || value == '\r' || value == '\f';
    }

    /**
     * Return the start of a possible entity reference at the end of this
     * input chunk.  The next parse() call may provide the remaining digits,
     * entity name, or semicolon, so decoding it now would make output depend
     * on where the caller split the document.
     */
    private static int trailingEntitySuffixStart(String input, int start, int end) {
        int ampersand = input.lastIndexOf('&', end - 1);
        if (ampersand < start) {
            return -1;
        }
        int cursor = ampersand + 1;
        if (cursor == end) {
            return ampersand;
        }
        char first = input.charAt(cursor);
        if (first == '#') {
            cursor++;
            if (cursor < end && (input.charAt(cursor) == 'x' || input.charAt(cursor) == 'X')) {
                cursor++;
                while (cursor < end && hexDigit(input.charAt(cursor)) >= 0) cursor++;
            } else {
                while (cursor < end && input.charAt(cursor) >= '0' && input.charAt(cursor) <= '9') {
                    cursor++;
                }
            }
        } else if (Character.isLetter(first)) {
            cursor++;
            while (cursor < end && isAlnum(input.charAt(cursor))) cursor++;
        } else {
            return -1;
        }
        if (cursor == end) {
            return ampersand;
        }
        return -1;
    }

    private static int findLiteralEnd(RuntimeHash pstate, String html, String tagName, int fromIndex) {
        String endTag = "</" + tagName;
        if (pstate.get("marked_sections").getBoolean()) {
            return findEndTagSkippingCdata(html, endTag, fromIndex);
        }
        return findCaseInsensitive(html, endTag, fromIndex);
    }

    private static boolean isIgnoredElement(RuntimeHash pstate, String tagName) {
        RuntimeScalar ignoredRef = pstate.get("_ignore_elements");
        if (ignoredRef == null || ignoredRef.type != RuntimeScalarType.ARRAYREFERENCE) return false;
        RuntimeArray ignored = ignoredRef.arrayDeref();
        for (int i = 0; i < ignored.size(); i++) {
            if (tagName.equalsIgnoreCase(ignored.get(i).toString())) return true;
        }
        return false;
    }

    private static void flushBufferedAtEof(RuntimeScalar self, RuntimeHash selfHash, RuntimeHash pstate) {
        while (true) {
            String remaining = pstate.get("_buf").toString();
            String literalMode = pstate.get("_literal_mode").toString();
            boolean ignoreLiteral = pstate.get("_ignore_current_element").getBoolean();
            pstate.put("_buf", parsedScalar(pstate, ""));
            pstate.put("_literal_mode", new RuntimeScalar(""));
            pstate.put("_ignore_current_element", scalarFalse);

            if (literalMode.isEmpty()) {
                if (remaining.isEmpty()) {
                    return;
                }
                parseHtml(self, selfHash, pstate, remaining);
                // Incomplete markup at EOF can be buffered unchanged by
                // parseHtml(). Perl HTML::Parser reports an unterminated
                // start tag as a comment; retrying that identical buffer
                // would otherwise make this EOF flush loop forever.
                if (pstate.get("_buf").toString().equals(remaining)
                        && pstate.get("_literal_mode").toString().isEmpty()) {
                    pstate.put("_buf", parsedScalar(pstate, ""));
                    if (!remaining.startsWith("<")) {
                        fireEvent(self, selfHash, pstate, "text", parsedScalar(pstate, remaining));
                    } else {
                        fireComment(self, selfHash, pstate, remaining, remaining);
                    }
                }
            } else if (ignoreLiteral) {
                // ignore_elements suppresses both the unclosed element and
                // its remaining content at EOF.
            } else if (literalMode.equals("script") || literalMode.equals("style")) {
                fireEvent(self, selfHash, pstate, "end",
                        new RuntimeScalar(literalMode), new RuntimeScalar(""));
                if (!remaining.isEmpty()) {
                    parseHtml(self, selfHash, pstate, remaining);
                }
            } else if (literalMode.equals("title")) {
                pstate.put("_pending_end_tag", new RuntimeScalar(literalMode));
                if (!remaining.isEmpty()) {
                    parseHtml(self, selfHash, pstate, remaining);
                }
            } else if (!remaining.isEmpty()) {
                // HTML::Parser treats unterminated textarea/xmp/iframe/plaintext
                // literal content as text at EOF. Keep the existing listing mode
                // on that same non-markup path.
                fireEvent(self, selfHash, pstate, "text", parsedScalar(pstate, remaining));
            }

            if (pstate.get("_buf").toString().isEmpty()
                    && pstate.get("_literal_mode").toString().isEmpty()) {
                return;
            }
        }
    }

    /**
     * Case-insensitive search for a substring in a string, starting at fromIndex.
     * Used to find closing tags like </script> regardless of case.
     */
    private static int findCaseInsensitive(String haystack, String needle, int fromIndex) {
        int needleLen = needle.length();
        int limit = haystack.length() - needleLen;
        for (int i = fromIndex; i <= limit; i++) {
            if (haystack.regionMatches(true, i, needle, 0, needleLen)) {
                // Make sure the next char after the tag name is > or whitespace or /
                int afterName = i + needleLen;
                if (afterName >= haystack.length() || haystack.charAt(afterName) == '>'
                        || Character.isWhitespace(haystack.charAt(afterName))
                        || haystack.charAt(afterName) == '/') {
                    return i;
                }
            }
        }
        return -1;
    }

    /**
     * Find end tag for raw text elements (like </script>) while skipping CDATA sections.
     * When marked_sections is enabled, </script> inside <![CDATA[...]]> is not a real end tag.
     */
    private static int findEndTagSkippingCdata(String haystack, String endTag, int fromIndex) {
        int pos = fromIndex;
        int len = haystack.length();
        while (pos < len) {
            // Look for <![CDATA[ marker
            int cdataStart = haystack.indexOf("<![CDATA[", pos);
            // Look for end tag
            int tagIdx = findCaseInsensitive(haystack, endTag, pos);

            if (tagIdx < 0) {
                // No end tag found at all
                return -1;
            }

            if (cdataStart >= 0 && cdataStart < tagIdx) {
                // CDATA section starts before the end tag - skip past ]]>
                int cdataEnd = haystack.indexOf("]]>", cdataStart + 9);
                if (cdataEnd >= 0) {
                    pos = cdataEnd + 3;
                    continue;
                } else {
                    // Unterminated CDATA section - no end tag found
                    return -1;
                }
            }

            // End tag is not inside a CDATA section
            return tagIdx;
        }
        return -1;
    }

    // ================================================================
    // Entity decoding core (ported from util.c decode_entities)
    // ================================================================

    /**
     * Core entity decoding algorithm, ported from util.c decode_entities().
     * Handles numeric entities (decimal/hex), named entities, surrogate pairs,
     * and prefix expansion mode.
     */
    private static String decodeEntitiesString(String input, RuntimeHash entity2char, boolean expandPrefix) {
        return decodeEntitiesString(input, entity2char, expandPrefix, null, input, false);
    }

    private static String decodeEntitiesString(String input, RuntimeHash entity2char,
            boolean expandPrefix, RuntimeScalar monitoredInput, String originalInput) {
        return decodeEntitiesString(input, entity2char, expandPrefix, monitoredInput, originalInput, false);
    }

    private static String decodeEntitiesString(String input, RuntimeHash entity2char,
            boolean expandPrefix, RuntimeScalar monitoredInput, String originalInput, boolean encodeUtf8Entities) {
        if (input == null || input.isEmpty()) {
            return input;
        }

        StringBuilder result = new StringBuilder(input.length());
        int len = input.length();
        int i = 0;
        int highSurrogate = 0;

        while (i < len) {
            char ch = input.charAt(i);
            if (ch != '&') {
                result.append(ch);
                i++;
                continue;
            }

            int entStart = i;
            i++; // skip '&'

            if (i >= len) {
                result.append('&');
                continue;
            }

            String replacement = null;

            if (input.charAt(i) == '#') {
                // Numeric entity
                i++; // skip '#'
                long num = 0;
                boolean ok = false;

                if (i < len && (input.charAt(i) == 'x' || input.charAt(i) == 'X')) {
                    // Hex: &#xHH;
                    i++;
                    while (i < len) {
                        int digit = hexDigit(input.charAt(i));
                        if (digit < 0) break;
                        num = (num << 4) | digit;
                        if (num > 0x10FFFF) { ok = false; break; }
                        i++;
                        ok = true;
                    }
                } else {
                    // Decimal: &#NNN;
                    while (i < len && input.charAt(i) >= '0' && input.charAt(i) <= '9') {
                        num = num * 10 + (input.charAt(i) - '0');
                        if (num > 0x10FFFF) { ok = false; break; }
                        i++;
                        ok = true;
                    }
                }

                if (num > 0 && ok) {
                    // Handle surrogates (matching C code logic)
                    if ((num & 0xFFFFFC00L) == 0xDC00L) {
                        // Low surrogate
                        if (highSurrogate != 0) {
                            // Combine with previous high surrogate
                            num = ((long) (highSurrogate - 0xD800) << 10) +
                                    (num - 0xDC00) + 0x10000;
                            highSurrogate = 0;
                            // Remove previously appended U+FFFD
                            if (result.length() > 0 && result.charAt(result.length() - 1) == '\uFFFD') {
                                result.setLength(result.length() - 1);
                            }
                        } else {
                            num = 0xFFFD;
                        }
                    } else if ((num & 0xFFFFFC00L) == 0xD800L) {
                        // High surrogate
                        highSurrogate = (int) num;
                        num = 0xFFFD;
                    } else {
                        highSurrogate = 0;
                        if (num == 0xFFFE || num == 0xFFFF) {
                            // Illegal
                            ok = false;
                        } else if ((num >= 0xFDD0 && num <= 0xFDEF) ||
                                ((num & 0xFFFE) == 0xFFFE) ||
                                num > 0x10FFFF) {
                            num = 0xFFFD;
                        }
                    }

                    if (ok && num > 0) {
                        replacement = new String(Character.toChars((int) num));
                    }
                }

                if (replacement == null) {
                    highSurrogate = 0;
                }
            } else {
                // Named entity
                int nameStart = i;
                while (i < len && isAlnum(input.charAt(i))) {
                    i++;
                }

                if (i > nameStart && entity2char != null) {
                    String entityName = input.substring(nameStart, i);

                    // Try exact match without semicolon
                    RuntimeScalar val = entity2char.get(entityName);
                    ensureEntityLookupDidNotModifyInput(monitoredInput, originalInput);
                    if (val != null && val.getDefinedBoolean()) {
                        replacement = val.toString();
                        ensureEntityLookupDidNotModifyInput(monitoredInput, originalInput);
                    }

                    // Try with semicolon appended (for entities keyed with trailing ";")
                    if (replacement == null && i < len && input.charAt(i) == ';') {
                        val = entity2char.get(entityName + ";");
                        ensureEntityLookupDidNotModifyInput(monitoredInput, originalInput);
                        if (val != null && val.getDefinedBoolean()) {
                            replacement = val.toString();
                            ensureEntityLookupDidNotModifyInput(monitoredInput, originalInput);
                        }
                    }

                    // Prefix expansion mode
                    if (replacement == null && expandPrefix) {
                        for (int end = i - 1; end > nameStart; end--) {
                            String prefix = input.substring(nameStart, end);
                            val = entity2char.get(prefix);
                            ensureEntityLookupDidNotModifyInput(monitoredInput, originalInput);
                            if (val != null && val.getDefinedBoolean()) {
                                replacement = val.toString();
                                ensureEntityLookupDidNotModifyInput(monitoredInput, originalInput);
                                i = end;
                                break;
                            }
                        }
                    }
                }
                highSurrogate = 0;
            }

            if (replacement != null) {
                // Consume trailing semicolon if present
                if (i < len && input.charAt(i) == ';') {
                    i++;
                }
                if (encodeUtf8Entities) {
                    byte[] utf8Bytes = replacement.getBytes(StandardCharsets.UTF_8);
                    for (byte b : utf8Bytes) {
                        result.append((char) (b & 0xFF));
                    }
                } else {
                    result.append(replacement);
                }

                if (i >= len || input.charAt(i) != '&') {
                    highSurrogate = 0;
                }
            } else {
                // No match - output original text
                result.append(input, entStart, i);
            }
        }

        return result.toString();
    }

    private static void ensureEntityLookupDidNotModifyInput(RuntimeScalar input, String original) {
        if (input != null && !input.toString().equals(original)) {
            throw new RuntimeException("string modified while fetching an entity value");
        }
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static boolean isAlnum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                (c >= '0' && c <= '9') || c == '_';
    }
}
