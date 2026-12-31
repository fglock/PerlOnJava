package org.perlonjava.runtime.runtimetypes;

/**
 * Marker class that holds control flow information for non-local control flow.
 * This is attached to RuntimeList objects to indicate they represent a control flow action.
 */
public class ControlFlowMarker {
    /**
     * The type of control flow (LAST, NEXT, REDO, GOTO, TAILCALL)
     */
    public final ControlFlowType type;

    /**
     * The label for LAST/NEXT/REDO/GOTO (null for unlabeled control flow)
     */
    public final String label;

    /**
     * The code reference for TAILCALL (goto &NAME)
     */
    public final RuntimeScalar codeRef;

    /**
     * The arguments for TAILCALL (goto &NAME)
     */
    public RuntimeArray args;
    /** Ownership-only carrier for temporary aliases transferred from {@link #args}. */
    public RuntimeArray ownedArgs;
    /** Active source {@code @_} value owners carried to the target frame. */
    RuntimeCode.TailCallArgumentOwners argumentOwners;
    /** Snapshot identity of the source call's pristine argument frame. */
    public Object argumentFrame;
    public final String namedTarget;
    public final String evalScope;
    /** Whether the tail call itself was issued by the active sort comparator. */
    public final boolean tailCallFromSortComparator;
    /** Operation token of the call which entered the frame replaced by goto &sub. */
    final int tailCallerOperationToken;
    /** Original switch-only spelling (continue/break), when normalization used NEXT/LAST. */
    public final String switchControlOperator;

    /**
     * Source file name where the control flow originated (for error messages)
     */
    public final String fileName;

    /**
     * Line number where the control flow originated (for error messages)
     */
    public final int lineNumber;

    /**
     * Constructor for control flow (last/next/redo/goto).
     *
     * @param type       The control flow type
     * @param label      The label to jump to (null for unlabeled)
     * @param fileName   Source file name (for error messages)
     * @param lineNumber Line number (for error messages)
     */
    public ControlFlowMarker(ControlFlowType type, String label, String fileName, int lineNumber) {
        this(type, label, fileName, lineNumber, null);
    }

    /**
     * Constructor for control flow that originated inside an eval scope.
     */
    public ControlFlowMarker(ControlFlowType type, String label, String fileName, int lineNumber,
                             String evalScope) {
        this(type, label, fileName, lineNumber, evalScope, null);
    }

    /** Constructor for control flow whose normalized opcode retains switch-only source spelling. */
    public ControlFlowMarker(ControlFlowType type, String label, String fileName, int lineNumber,
                             String evalScope, String switchControlOperator) {
        this.type = type;
        this.label = label;
        this.fileName = fileName;
        this.lineNumber = lineNumber;
        this.codeRef = null;
        this.args = null;
        this.ownedArgs = null;
        this.argumentOwners = null;
        this.argumentFrame = null;
        this.namedTarget = null;
        this.evalScope = evalScope;
        this.tailCallFromSortComparator = false;
        this.tailCallerOperationToken = -1;
        this.switchControlOperator = switchControlOperator;
    }

    /**
     * Constructor for tail call (goto &NAME).
     *
     * @param codeRef    The code reference to call
     * @param args       The arguments to pass
     * @param fileName   Source file name (for error messages)
     * @param lineNumber Line number (for error messages)
     */
    public ControlFlowMarker(RuntimeScalar codeRef, RuntimeArray args, String fileName, int lineNumber) {
        this(codeRef, args, fileName, lineNumber, null, null);
    }

    public ControlFlowMarker(RuntimeScalar codeRef, RuntimeArray args, String fileName, int lineNumber,
                             String namedTarget, String evalScope) {
        this.type = ControlFlowType.TAILCALL;
        this.label = null;
        this.fileName = fileName;
        this.lineNumber = lineNumber;
        this.codeRef = codeRef;
        this.args = args;
        this.ownedArgs = args != null ? args.takeTailCallOwnership() : null;
        this.argumentOwners = RuntimeCode.takeTailCallArgumentOwners(args);
        this.argumentFrame = args != null && !args.elements.isEmpty()
                ? RuntimeCode.currentArgumentAliasFrame(args.elements.get(0)) : null;
        this.namedTarget = namedTarget;
        this.evalScope = evalScope;
        this.tailCallFromSortComparator = RuntimeCode.isCurrentSortComparatorBlock();
        this.tailCallerOperationToken = RuntimeCode.callerOperationTokenForTailCall();
        this.switchControlOperator = null;
    }

    /** Drop the consumed source frame and argument graph after tail-call handoff. */
    void clearTailCallHandoff() {
        args = null;
        ownedArgs = null;
        argumentOwners = null;
        argumentFrame = null;
    }

    /**
     * Debug method to print control flow information.
     */
    public void debugPrint(String context) {
        System.err.println("[DEBUG] " + context + ": type=" + type +
                ", label=" + label +
                ", codeRef=" + (codeRef != null ? codeRef : "null") +
                ", args=" + (args != null ? args.size() : "null") +
                " @ " + fileName + ":" + lineNumber);
    }

    /**
     * Throws an appropriate PerlCompilerException for this control flow that couldn't be handled.
     * Includes source file and line number in the error message.
     *
     * @throws PerlCompilerException Always throws with contextual error message
     */
    public String buildErrorMessage() {
        String location = " at " + fileName + " line " + lineNumber;

        if (type == ControlFlowType.TAILCALL) {
            String target = namedTarget;
            if (target == null && codeRef != null && codeRef.value instanceof RuntimeCode code
                    && code.packageName != null && code.subName != null) {
                target = code.packageName + "::" + code.subName;
            }
            if (target != null) {
                return "Goto undefined subroutine &" + target + location;
            }
            // Tail call should have been handled by trampoline at returnLabel
            return "Tail call escaped to top level (internal error)" + location;
        } else if (type == ControlFlowType.RETURN) {
            return "Can't return outside a subroutine" + location;
        } else if (type == ControlFlowType.GOTO) {
            if (label != null) {
                return "Can't find label " + label + location;
            } else {
                return "goto must have a label" + location;
            }
        } else {
            // last/next/redo
            String operation = switchControlOperator != null
                    ? switchControlOperator : type.name().toLowerCase();
            if (label != null) {
                return "Label not found for \"" + operation + " " + label + "\"" + location;
            } else if ("continue".equals(switchControlOperator)) {
                return "Can't \"continue\" outside a when block" + location;
            } else if ("break-loop-topicalizer".equals(switchControlOperator)) {
                return "Can't \"break\" in a loop topicalizer" + location;
            } else if ("break".equals(switchControlOperator)) {
                return "Can't \"break\" outside a given block" + location;
            } else {
                return "Can't \"" + operation + "\" outside a loop block" + location;
            }
        }
    }

    public void throwError() {
        throw new PerlCompilerException(buildErrorMessage());
    }
}
