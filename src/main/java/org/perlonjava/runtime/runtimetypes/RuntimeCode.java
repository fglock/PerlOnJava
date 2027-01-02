package org.perlonjava.runtime.runtimetypes;

import org.perlonjava.app.cli.CompilerOptions;
import org.perlonjava.app.scriptengine.PerlLanguageProvider;
import org.perlonjava.backend.bytecode.BytecodeCompiler;
import org.perlonjava.backend.bytecode.Disassemble;
import org.perlonjava.backend.bytecode.InterpretedCode;
import org.perlonjava.backend.bytecode.InterpreterState;
import org.perlonjava.backend.jvm.ByteCodeSourceMapper;
import org.perlonjava.backend.jvm.EmitterContext;
import org.perlonjava.backend.jvm.EmitterMethodCreator;
import org.perlonjava.backend.jvm.InterpreterFallbackException;
import org.perlonjava.backend.jvm.JavaClassInfo;
import org.perlonjava.frontend.analysis.ConstantFoldingVisitor;
import org.perlonjava.frontend.analysis.CvOptree;
import org.perlonjava.frontend.astnode.AbstractNode;
import org.perlonjava.frontend.astnode.Node;
import org.perlonjava.frontend.astnode.OperatorNode;
import org.perlonjava.frontend.lexer.Lexer;
import org.perlonjava.frontend.lexer.LexerToken;
import org.perlonjava.frontend.parser.Parser;
import org.perlonjava.frontend.parser.SpecialBlockParser;
import org.perlonjava.frontend.semantic.ScopedSymbolTable;
import org.perlonjava.frontend.semantic.SymbolTable;
import org.perlonjava.runtime.ForkOpenCompleteException;
import org.perlonjava.runtime.HintHashRegistry;
import org.perlonjava.runtime.WarningBitsRegistry;
import org.perlonjava.runtime.regex.RegexQuoteMeta;
import org.perlonjava.runtime.mro.InheritanceResolver;
import org.perlonjava.runtime.debugger.DebugHooks;
import org.perlonjava.runtime.debugger.DebugState;
import org.perlonjava.runtime.operators.ModuleOperators;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.perlmodule.BHooksEndOfScope;
import org.perlonjava.runtime.perlmodule.Strict;
import org.perlonjava.runtime.perlmodule.Warnings;
import org.perlonjava.runtime.CoreSubroutineGenerator;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.perlonjava.runtime.perlmodule.Universal;
import java.util.function.Supplier;

import static org.perlonjava.frontend.parser.ParserTables.CORE_PROTOTYPES;
import static org.perlonjava.frontend.parser.SpecialBlockParser.getCurrentScope;
import static org.perlonjava.frontend.parser.SpecialBlockParser.setCurrentScope;
import static org.perlonjava.runtime.runtimetypes.GlobalVariable.getGlobalVariable;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarType.*;
import static org.perlonjava.runtime.runtimetypes.SpecialBlock.runUnitcheckBlocks;

/**
 * The RuntimeCode class represents a compiled code object in the runtime environment.
 * It provides functionality to compile, store, and execute Perl subroutines and eval strings.
 */
public class RuntimeCode extends RuntimeBase implements RuntimeScalarReference {
    /** Empty native argument array shared by generated zero-argument calls. */
    public static final RuntimeBase[] EMPTY_CALL_ARGUMENTS = new RuntimeBase[0];
    private static final CallerStack.CallerInfo NO_ACTIVE_CALL_SITE =
            new CallerStack.CallerInfo(null, null, 0);
    private static final java.util.concurrent.atomic.AtomicLong CORE_EVALBYTES_TAGS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final ThreadLocal<ArrayDeque<EvalRuntimeContext>> EVAL_RUNTIME_CONTEXTS =
            ThreadLocal.withInitial(ArrayDeque::new);
    private static final ThreadLocal<Map<EvalBeginLexicalKey, Integer>> EVAL_BEGIN_LEXICAL_IDS =
            ThreadLocal.withInitial(HashMap::new);

    private static final class StableHashMethodFieldCellCache {
        private final WeakReference<RuntimeHash> hash;
        private final WeakReference<java.util.Map<String, RuntimeScalar>> elements;
        private final WeakReference<RuntimeScalar> firstCell;
        private final WeakReference<RuntimeScalar> secondCell;
        private final long revision;

        private StableHashMethodFieldCellCache(RuntimeHash hash,
                java.util.Map<String, RuntimeScalar> elements, RuntimeScalar firstCell,
                RuntimeScalar secondCell, long revision) {
            this.hash = new WeakReference<>(hash);
            this.elements = new WeakReference<>(elements);
            this.firstCell = new WeakReference<>(firstCell);
            this.secondCell = new WeakReference<>(secondCell);
            this.revision = revision;
        }

        private boolean matches(RuntimeHash candidateHash,
                java.util.Map<String, RuntimeScalar> candidateElements,
                long candidateRevision) {
            return revision == candidateRevision && hash.get() == candidateHash
                    && elements.get() == candidateElements;
        }
    }

    /** Active eval STRING BEGIN bodies follow the Java thread across runtime bindings. */
    private static final ThreadLocal<Integer> evalBeginExecutionDepth =
            ThreadLocal.withInitial(() -> 0);

    /** Nesting of comparator invocations currently owned by sort(). */
    private static final ThreadLocal<Integer> sortComparatorDepth = ThreadLocal.withInitial(() -> 0);
    private record SortComparatorFrame(RuntimeScalar comparator, int entryDepth) {
        RuntimeCode currentComparatorCode() {
            if (comparator == null || !(comparator.value instanceof RuntimeCode code)) {
                return null;
            }
            // A lazily compiled named comparator keeps its original RuntimeCode
            // placeholder and installs the active InterpretedCode as its
            // subroutine. Match the executing frame after that installation.
            return code.subroutine instanceof RuntimeCode interpretedCode
                    ? interpretedCode : code;
        }
    }
    private static final ThreadLocal<ArrayDeque<SortComparatorFrame>> sortComparatorFrames =
            ThreadLocal.withInitial(ArrayDeque::new);

    /** Values staged while a JVM call site's argument expressions are evaluated. */
    public static final class CallArguments extends RuntimeScalar {
        /**
         * A non-persistent scalar argument is itself temporary call storage.
         * Perl allows the callee to assign through @_, so remember its initial
         * contents and retire a replacement value when that temporary leaves
         * the call. The separate staged-value owner only protects the value
         * that was present before the call.
         */
        private static final class TemporaryArgumentCell {
            private final RuntimeScalar scalar;
            private final int initialType;
            private final Object initialValue;
            private final PerlOwnerSlot initialOwner;
            private final boolean initialOwnerActive;
            private final RuntimeBase initialOwnerReferent;

            private TemporaryArgumentCell(RuntimeScalar scalar) {
                this.scalar = scalar;
                initialType = scalar.type;
                initialValue = scalar.value;
                initialOwner = scalar.countedOwnerSlot();
                initialOwnerActive = initialOwner != null && initialOwner.isActive();
                initialOwnerReferent = initialOwner == null ? null : initialOwner.referent();
            }

            private boolean wasChanged() {
                PerlOwnerSlot owner = scalar.countedOwnerSlot();
                boolean ownerActive = owner != null && owner.isActive();
                RuntimeBase ownerReferent = owner == null ? null : owner.referent();
                return scalar.type != initialType
                        || scalar.value != initialValue
                        || owner != initialOwner
                        || ownerActive != initialOwnerActive
                        || ownerReferent != initialOwnerReferent;
            }
        }

        private final RuntimeBase[] values;
        private final java.util.ArrayList<RuntimeScalar> listResultOwners = new java.util.ArrayList<>();
        /** Created on first temporary argument; most calls pass only persistent cells. */
        private IdentityHashMap<RuntimeScalar, TemporaryArgumentCell> temporaryArgumentCells;
        private final java.util.ArrayList<PerlOwnerSlot> temporaryCodeArgumentOwners =
                new java.util.ArrayList<>();
        private final java.util.ArrayList<RuntimeScalar.ArgumentAliasOwner> argumentAliasOwners =
                new java.util.ArrayList<>();
        private final java.util.ArrayList<ArgumentContainerOwner> argumentContainerOwners =
                new java.util.ArrayList<>();
        private int size;
        /**
         * Bit i is set when add() proved that values[i] (for i below 32) has a
         * persistent argument cell, so entering the call need not ask again.
         */
        private int persistentCellMask;
        private final ExecutionRuntimeState ownerState;
        private int argumentDepth;
        private RuntimeArray materializedArguments;
        private boolean escapedArguments;
        /**
         * Set once a reference to the staged {@code @_} exists. A callee can
         * then take and release a reference to a temporary argument cell while
         * the escaped array still aliases it, so the final reference release
         * must not destroy the cell; this frame owns its retirement.
         */
        private boolean temporaryCellsProtected;
        /** Number of argument-stack entries that currently refer to this frame. */
        private int argumentStackEntries;
        /** Whether this frame is listed in its runtime's active staging frames. */
        private boolean registered;
        private RuntimeCode deferredTarget;

        private CallArguments(int capacity, ExecutionRuntimeState executionState) {
            values = capacity <= 0 ? EMPTY_CALL_ARGUMENTS : new RuntimeBase[capacity];
            ownerState = executionState;
            register();
        }

        private void restartEmpty() {
            escapedArguments = false;
            register();
        }

        /**
         * Clear a completed frame for reuse by a later call of the same
         * capacity. Returns false while anything may still observe it: a
         * registration, an argument-stack entry, a materialized or escaped
         * {@code @_}, or an owner that finish() did not retire.
         */
        private boolean clearForReuse() {
            if (registered || escapedArguments || materializedArguments != null
                    || argumentStackEntries != 0 || temporaryCellsProtected
                    || (temporaryArgumentCells != null && !temporaryArgumentCells.isEmpty())
                    || !listResultOwners.isEmpty() || !temporaryCodeArgumentOwners.isEmpty()
                    || !argumentAliasOwners.isEmpty() || !argumentContainerOwners.isEmpty()) {
                return false;
            }
            Arrays.fill(values, 0, size, null);
            size = 0;
            persistentCellMask = 0;
            deferredTarget = null;
            return true;
        }

        private void register() {
            argumentDepth = ownerState.argsStack.size();
            ArrayList<CallArguments> frames = ownerState.callArgumentFrames;
            if (!frames.isEmpty()
                    && frames.get(frames.size() - 1).argumentDepth > argumentDepth) {
                ownerState.callArgumentFramesDepthOrdered = false;
            }
            frames.add(this);
            registered = true;
        }

        /** Remove this frame; it is normally the most recently registered one. */
        private void unregister() {
            registered = false;
            if (temporaryCellsProtected) {
                temporaryCellsProtected = false;
                ownerState.protectedTemporaryCellFrames--;
            }
            ArrayList<CallArguments> frames = ownerState.callArgumentFrames;
            for (int i = frames.size() - 1; i >= 0; i--) {
                if (frames.get(i) == this) {
                    frames.remove(i);
                    break;
                }
            }
            if (frames.isEmpty()) ownerState.callArgumentFramesDepthOrdered = true;
        }

        /** Record one more argument-stack entry that refers to this frame. */
        void enteredArgumentStack() {
            argumentStackEntries++;
            if (materializedArguments != null && materializedArguments.argumentFramesTracked) {
                materializedArguments.activeArgumentFrames++;
            }
        }

        /** Record that one argument-stack entry for this frame was removed. */
        void leftArgumentStack() {
            argumentStackEntries--;
            if (materializedArguments != null && materializedArguments.argumentFramesTracked) {
                materializedArguments.activeArgumentFrames--;
            }
        }

        public void add(RuntimeBase value) {
            add(value, false);
        }

        /**
         * @param knownPersistentCell the caller already proved that a scalar
         *        value has a persistent storage cell, so the lookup is skipped
         */
        private void add(RuntimeBase value, boolean knownPersistentCell) {
            if (size == values.length) {
                throw new IllegalStateException("too many call arguments");
            }
            int index = size;
            values[size++] = value;
            retainArgumentContainerOwners(value, argumentContainerOwners);
            // The staging frame retains this scalar cell through argument
            // evaluation and the call. Record that cell alias even when it has
            // no lexical or container marker yet; the alias does not add a
            // referent count. A mortal return keeps its exact RETURN_VALUE
            // release queued until this alias frame leaves.
            if (value instanceof RuntimeScalar scalar) {
                boolean persistentCell = knownPersistentCell || hasPersistentArgumentCell(scalar);
                if (persistentCell && index < Integer.SIZE) persistentCellMask |= 1 << index;
                if (!persistentCell) {
                    if (temporaryArgumentCells == null) {
                        temporaryArgumentCells = new IdentityHashMap<>(4);
                    }
                    temporaryArgumentCells.computeIfAbsent(
                            scalar, TemporaryArgumentCell::new);
                }
                // A temporary CODE value can own compiled pad constants or
                // closure captures without belonging to a lexical or aggregate.
                // A captured CV needs an independent call-frame owner because
                // weakening a local copy can retire the scalar cell's own edge.
                // Empty capture arrays continue to use the ordinary @_ owner.
                if (scalar.type == RuntimeScalarType.CODE
                        && scalar.value instanceof RuntimeCode code
                        && !WeakRefRegistry.isweak(scalar)
                        && argumentAliasContainer(scalar) == null
                        && (hasNoCaptureMetadata(code) || hasCapturedPadValues(code))
                        && !code.hasIndependentPerlOwnerSlotForArgument()) {
                    PerlOwnerSlot owner = new PerlOwnerSlot(PerlOwnerSlot.Kind.ARGUMENT_VALUE);
                    owner.acquireCountedIdentity(code);
                    temporaryCodeArgumentOwners.add(owner);
                }
                boolean pendingStrongRelease = ((scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0
                            || scalar.type == RuntimeScalarType.GLOB
                            || scalar.type == RuntimeScalarType.CODE)
                        && scalar.value instanceof RuntimeBase referent
                        && !WeakRefRegistry.isweak(scalar)
                        && MortalList.hasPendingStrongReleaseFor(referent);
                if (persistentCell
                        || hasCurrentCountedCellOwner(scalar)
                        || pendingStrongRelease) {
                    argumentAliasOwners.add(scalar.retainArgumentAliasOwner());
                }
                if (needsStagedArgumentValueOwner(scalar, persistentCell)) {
                    listResultOwners.add(RuntimeScalar.retainStagedArgumentValue(scalar));
                }
            } else if (value instanceof RuntimeList) {
                retainListResultOwners(value);
            }
        }

        private static boolean hasNoCaptureMetadata(RuntimeCode code) {
            return code.capturedScalars == null && code.capturedAggregates == null;
        }

        private static boolean hasCapturedPadValues(RuntimeCode code) {
            return (code.capturedScalars != null && code.capturedScalars.length > 0)
                    || (code.capturedAggregates != null && code.capturedAggregates.length > 0);
        }

        private boolean needsStagedArgumentValueOwner(RuntimeScalar scalar) {
            return needsStagedArgumentValueOwner(scalar, false);
        }

        private boolean needsStagedArgumentValueOwner(
                RuntimeScalar scalar, boolean knownPersistentCell) {
            if (scalar == null || (scalar.type & RuntimeScalarType.REFERENCE_BIT) == 0
                    || WeakRefRegistry.isweak(scalar)
                    || !(scalar.value instanceof RuntimeBase referent)) {
                return false;
            }
            if (scalar.isMortalReturnSnapshot()) {
                // A return snapshot backed by a durable storage edge only
                // aliases its source cell. If it is the sole counted edge,
                // the call frame must acquire its own value owner before
                // later argument cleanup can consume the pending return
                // release.
                return !referent.hasIndependentPerlOwnerSlotForArgument();
            }
            // Anonymous aggregate literals passed directly to a call have no
            // source cell whose lifetime covers @_. The argument alias is a
            // borrow, so retain an otherwise ownerless literal for the
            // argument frame. Stored references and other temporary values
            // retain their own rules.
            if (knownPersistentCell || hasPersistentArgumentCell(scalar)
                    || hasCurrentCountedCellOwner(scalar)) return false;
            if (scalar.type == RuntimeScalarType.HASHREFERENCE
                    && referent instanceof RuntimeHash hash) {
                return hash.refCount == 0 && !hash.hasCurrentPerlStorageOwner();
            }
            if (scalar.type == RuntimeScalarType.ARRAYREFERENCE
                    && referent instanceof RuntimeArray array) {
                return array.refCount == 0 && !array.hasCurrentPerlStorageOwner();
            }
            return false;
        }

        private void retainListResultOwners(RuntimeBase value) {
            if (value instanceof RuntimeList list) {
                for (RuntimeBase element : list.elements) {
                    retainListResultOwners(element);
                }
            } else if (value instanceof RuntimeArray array) {
                for (RuntimeScalar element : array.elements) {
                    retainListResultOwners(element);
                }
            } else if (value instanceof RuntimeHash hash) {
                for (RuntimeScalar element : hash.elements.values()) {
                    retainListResultOwners(element);
                }
            } else if (value instanceof RuntimeScalar scalar
                    && scalar.value instanceof RuntimeBase
                    && (scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0
                    && !WeakRefRegistry.isweak(scalar)) {
                if (scalar.isMortalReturnSnapshot()) {
                    if (needsStagedArgumentValueOwner(scalar)) {
                        listResultOwners.add(
                                RuntimeScalar.retainStagedArgumentValue(scalar));
                    } else {
                        // A separate durable counted owner already protects
                        // this referent, so retain only the aliased scalar cell.
                        argumentAliasOwners.add(scalar.retainArgumentAliasOwner());
                    }
                } else {
                    RuntimeScalar owner = RuntimeScalar.retainStagedArgumentValue(scalar);
                    listResultOwners.add(owner);
                }
            }
        }

        private RuntimeBase[] argumentValues() {
            return Arrays.copyOf(values, size);
        }

        public RuntimeArray toRuntimeArray() {
            if (materializedArguments != null) return materializedArguments;
            RuntimeArray args = new RuntimeArray(size);
            materializedArguments = args;
            args.stagingCallFrame = this;
            for (RuntimeBase value : argumentValues()) {
                value.setArrayOfAlias(args);
            }
            return args;
        }

        RuntimeArray materializedArgumentsIfPresent() {
            return materializedArguments;
        }

        @Override
        public RuntimeArray getArrayOfAlias() {
            return toRuntimeArray();
        }

        void protectTemporaryCells() {
            if (temporaryCellsProtected || !registered) return;
            temporaryCellsProtected = true;
            ownerState.protectedTemporaryCellFrames++;
        }

        private boolean holdsProtectedTemporaryCell(RuntimeScalar scalar) {
            return temporaryCellsProtected
                    && temporaryArgumentCells != null
                    && temporaryArgumentCells.containsKey(scalar);
        }

        private void retainEscapedArguments(RuntimeArray arguments) {
            escapedArguments = true;
            for (RuntimeScalar scalar : new ArrayList<>(arguments.elements)) {
                if (scalar == null || !arguments.containsElementCell(scalar)) continue;
                // Keep the exact cell and take ownership only where the
                // argument array, rather than a caller variable, owns it.
                boolean immutableConstant = scalar instanceof RuntimeScalarReadOnly
                        && !(scalar instanceof ReadOnlyAlias);
                boolean borrowed = !immutableConstant && (argumentAliasMagicProxy(scalar) != null
                        || !arguments.ownsElement(scalar)
                            && (temporaryArgumentCells == null || !temporaryArgumentCells.containsKey(scalar))
                            && (hasPersistentArgumentCell(scalar) || scalar.hasCurrentAggregateStorageSlot()));
                if (borrowed) {
                    arguments.retainArrayAliasCell(scalar);
                    // The escaped array can observe this exact cell after
                    // the caller's original storage slot goes away.
                    scalar.referencedByScalarReference = true;
                } else {
                    arguments.retainEscapedArgumentCell(scalar);
                    if (temporaryArgumentCells != null) {
                        temporaryArgumentCells.remove(scalar);
                    }
                }
            }
        }

        public void finish() {
            unregister();
            Throwable failure = null;
            // Allocated only when an owned alias element is actually cleaned.
            Set<RuntimeScalar> cleanedArgumentCells = null;
            RuntimeArray finishedArguments = materializedArguments;
            if (materializedArguments != null) {
                RuntimeArray arguments = materializedArguments;
                materializedArguments = null;
                arguments.stagingCallFrame = null;
                if (arguments.argumentFramesTracked) {
                    arguments.activeArgumentFrames -= argumentStackEntries;
                }
                if (!escapedArguments && arguments.ownedAliasElements != null) {
                    for (RuntimeScalar scalar : arguments.ownedAliasElements
                            .toArray(new RuntimeScalar[0])) {
                        PerlOwnerSlot owner = scalar.countedOwnerSlot();
                        if (owner != null && owner.isActive()
                                && owner.kind() == PerlOwnerSlot.Kind.ARGUMENT_VALUE) {
                            failure = attemptCleanup(
                                    failure, () -> RuntimeScalar.scopeExitCleanup(scalar));
                            if (cleanedArgumentCells == null) {
                                cleanedArgumentCells =
                                        Collections.newSetFromMap(new IdentityHashMap<>());
                            }
                            cleanedArgumentCells.add(scalar);
                        }
                        failure = attemptCleanup(
                                failure, () -> arguments.forgetOwnedAliasElement(scalar));
                    }
                }
            }
            if (temporaryArgumentCells != null && !temporaryArgumentCells.isEmpty()) {
                TemporaryArgumentCell[] temporaryCells =
                        temporaryArgumentCells.values().toArray(new TemporaryArgumentCell[0]);
                temporaryArgumentCells.clear();
                for (TemporaryArgumentCell temporaryCell : temporaryCells) {
                    RuntimeScalar scalar = temporaryCell.scalar;
                    if ((cleanedArgumentCells == null || !cleanedArgumentCells.contains(scalar))
                            && temporaryCell.wasChanged()) {
                        failure = attemptCleanup(
                                failure, () -> RuntimeScalar.scopeExitCleanup(scalar));
                    }
                }
            }
            failure = releaseStagedArgumentOwners(listResultOwners, failure);
            failure = releaseArgumentAliasOwners(argumentAliasOwners, failure);
            failure = releaseArgumentContainerOwners(argumentContainerOwners, failure);
            failure = releaseOwnerSlots(temporaryCodeArgumentOwners, failure);
            failure = attemptCleanup(failure, MortalList::drainDeferredArgumentOwnerReleases);
            // The staged argument array is dead after the call unless something
            // kept it; retire its container edge from every aliased cell so
            // long-lived argument cells do not accumulate one owner per call.
            if (finishedArguments != null && !finishedArguments.hasCurrentPerlStorageOwner()
                    && !finishedArguments.hasTemporaryRootOwnerSlotIdentity()) {
                RuntimeArray dead = finishedArguments;
                failure = attemptCleanup(failure, dead::dropElementOwnerEdges);
            }
            rethrowCleanupFailure(failure);
        }

        private List<ArgumentContainerOwner> transferArgumentContainerOwners(
                RuntimeArray arguments) {
            if (materializedArguments != arguments) return null;
            ArrayList<ArgumentContainerOwner> transferred = new ArrayList<>(argumentContainerOwners);
            argumentContainerOwners.clear();
            return transferred;
        }

        private List<ArgumentContainerOwner> transferStagedContainerOwners() {
            // The argument stack only pops and releases this list.
            if (argumentContainerOwners.isEmpty()) return List.of();
            ArrayList<ArgumentContainerOwner> transferred = new ArrayList<>(argumentContainerOwners);
            argumentContainerOwners.clear();
            return transferred;
        }

        private boolean hasPlainScalarArguments() {
            for (int i = 0; i < size; i++) {
                if (values[i] == null || values[i].getClass() != RuntimeScalar.class
                        || ((RuntimeScalar) values[i]).type == RuntimeScalarType.CODE) return false;
            }
            return true;
        }

        /**
         * Whether this staging frame already holds the alias identity for a
         * cell whose current value is a strong reference. The staging frame
         * outlives the argument-stack frame entered for the same call, and
         * alias owners are only tested for presence, so a second alias for
         * that frame adds no protection. A strong reference value also gets a
         * fresh alias when {@code goto &sub} hands the cell to a tail call.
         */
        boolean holdsStrongArgumentAlias(RuntimeScalar scalar) {
            if (argumentAliasOwners.isEmpty() || !holdsStrongArgumentValue(scalar)) return false;
            for (int i = 0, n = argumentAliasOwners.size(); i < n; i++) {
                if (argumentAliasOwners.get(i).matches(scalar)) return true;
            }
            return false;
        }

        private void prependMethodInvocant(RuntimeScalar invocant, boolean knownPersistentCell) {
            int previousSize = size;
            add(invocant, knownPersistentCell);
            System.arraycopy(values, 0, values, 1, previousSize);
            values[0] = invocant;
            if (previousSize < Integer.SIZE - 1) {
                int invocantBit = (persistentCellMask >>> previousSize) & 1;
                persistentCellMask = ((persistentCellMask & ~(1 << previousSize)) << 1) | invocantBit;
            } else {
                persistentCellMask = 0;
            }
        }

        /** Release a partially evaluated call that will never enter its callee. */
        public Throwable abandon(Throwable failure) {
            Throwable pendingFailure = attemptCleanup(failure, this::finish);
            // A non-local return carries a result whose mortal owner must
            // survive until the receiving call boundary consumes it.
            if (!(failure instanceof PerlNonLocalReturnException)) {
                pendingFailure = attemptCleanup(pendingFailure, MortalList::flushAboveMark);
            }
            return pendingFailure;
        }
    }

    /** One counted edge from an active argument alias to its containing aggregate. */
    static final class ArgumentContainerOwner {
        private final RuntimeBase container;
        private final RuntimeScalar ownerValue;
        // A proxy may carry tie magic independently of the aggregate itself.
        // Keep the proxy view and its handler owner until this argument frame
        // exits, even if untie replaces the aggregate's current storage.
        private final RuntimeBaseProxy magicProxy;
        private final RuntimeScalar handlerOwner;
        private boolean active = true;

        private ArgumentContainerOwner(RuntimeBase container, RuntimeScalar ownerValue,
                                       RuntimeBaseProxy magicProxy,
                                       RuntimeScalar handlerOwner) {
            this.container = container;
            this.ownerValue = ownerValue;
            this.magicProxy = magicProxy;
            this.handlerOwner = handlerOwner;
        }

        void release() {
            if (!active) return;
            if (ownerValue.value != container) {
                throw new IllegalStateException(
                        "argument-container owner changed its referent before release");
            }
            active = false;
            Throwable failure = attemptCleanup(null,
                    () -> RuntimeScalar.releaseTiedHandlerValue(handlerOwner));
            failure = attemptCleanup(failure,
                    () -> RuntimeScalar.releaseArgumentContainerValue(ownerValue));
            failure = attemptCleanup(failure,
                    () -> refreshUntrackedCellsAfterContainerTransfer(container));
            rethrowCleanupFailure(failure);
        }
    }

    /**
     * Retire stale scalar-to-value edges after this transfer was the final
     * Perl owner of an aggregate. The container's direct cells are the exact
     * affected edges; no transitive runtime-root traversal is needed.
     */
    static void refreshUntrackedCellsAfterContainerTransfer(RuntimeBase container) {
        if (container == null || container.hasCurrentPerlStorageOwner()
                || container.hasTemporaryRootOwnerSlotIdentity()) return;
        if (container instanceof RuntimeArray array) {
            array.refreshUntrackedElementOwnersAfterTransfer();
        } else if (container instanceof RuntimeHash hash) {
            hash.refreshUntrackedElementOwnersAfterTransfer();
        }
    }

    /** Active {@code @_} value owners held while a {@code goto &sub} changes frames. */
    static final class TailCallArgumentOwners {
        private RuntimeArray sourceArguments;
        private final java.util.ArrayList<RuntimeScalar.ArgumentAliasOwner> owners;
        private RuntimeArray ownedArgs;

        private TailCallArgumentOwners(RuntimeArray sourceArguments,
                java.util.List<RuntimeScalar.ArgumentAliasOwner> owners) {
            this.sourceArguments = sourceArguments;
            this.owners = new java.util.ArrayList<>(owners);
        }

        private boolean matches(RuntimeArray args) {
            if (sourceArguments == args) return true;
            for (RuntimeScalar scalar : args.elements) {
                if (scalar != null && owners.stream().anyMatch(owner -> owner.matches(scalar))) {
                    return true;
                }
            }
            return owners.isEmpty();
        }

        private List<RuntimeScalar.ArgumentAliasOwner> takeMatching(RuntimeArray args) {
            java.util.ArrayList<RuntimeScalar.ArgumentAliasOwner> adopted = new java.util.ArrayList<>();
            for (java.util.Iterator<RuntimeScalar.ArgumentAliasOwner> it = owners.iterator();
                    it.hasNext();) {
                RuntimeScalar.ArgumentAliasOwner owner = it.next();
                if (args.elements.stream().anyMatch(owner::matches)) {
                    adopted.add(owner);
                    it.remove();
                }
            }
            // The handoff has been matched against the replacement frame. Do
            // not keep the abandoned source @_ array alive through the owner
            // token after its scalar-cell aliases have moved.
            sourceArguments = null;
            return adopted;
        }

        void releaseRemaining() {
            Throwable failure = releaseArgumentAliasOwners(owners, null);
            sourceArguments = null;
            RuntimeArray pendingOwnedArgs = ownedArgs;
            if (pendingOwnedArgs != null) {
                try {
                    cleanupTailCallArgs(pendingOwnedArgs);
                    ownedArgs = null;
                } catch (Throwable cleanupFailure) {
                    if (failure == null) failure = cleanupFailure;
                    else if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
                }
            }
            rethrowCleanupFailure(failure);
        }

        private void attachOwnedArgs(RuntimeArray ownedArgs) {
            if (ownedArgs == null) return;
            if (this.ownedArgs != null) {
                throw new IllegalStateException("tail-call argument owners already have owned args");
            }
            this.ownedArgs = ownedArgs;
        }
    }

    /** Run every cleanup action while preserving the first failure as primary. */
    static Throwable attemptCleanup(Throwable pendingFailure, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (Throwable cleanupFailure) {
            if (pendingFailure == null) return cleanupFailure;
            if (pendingFailure != cleanupFailure) pendingFailure.addSuppressed(cleanupFailure);
        }
        return pendingFailure;
    }

    static void rethrowCleanupFailure(Throwable failure) {
        if (failure == null) return;
        if (failure instanceof RuntimeException runtimeException) throw runtimeException;
        if (failure instanceof Error error) throw error;
        throw new IllegalStateException("argument-owner cleanup failed", failure);
    }

    private static Throwable releaseStagedArgumentOwners(
            List<RuntimeScalar> owners, Throwable failure) {
        if (owners.isEmpty()) return failure;
        RuntimeScalar[] pendingOwners = owners.toArray(new RuntimeScalar[0]);
        owners.clear();
        for (RuntimeScalar owner : pendingOwners) {
            failure = attemptCleanup(
                    failure, () -> RuntimeScalar.releaseStagedArgumentValue(owner));
        }
        return failure;
    }

    private static Throwable releaseArgumentAliasOwners(
            List<RuntimeScalar.ArgumentAliasOwner> owners, Throwable failure) {
        if (owners.isEmpty()) return failure;
        if (owners.size() == 1) {
            // Common single-alias frame: detach it like the general path
            // does, without a snapshot array or cleanup closure.
            RuntimeScalar.ArgumentAliasOwner owner = owners.get(0);
            owners.clear();
            return releaseArgumentAliasOwner(owner, failure);
        }
        RuntimeScalar.ArgumentAliasOwner[] pendingOwners =
                owners.toArray(new RuntimeScalar.ArgumentAliasOwner[0]);
        owners.clear();
        for (RuntimeScalar.ArgumentAliasOwner owner : pendingOwners) {
            failure = releaseArgumentAliasOwner(owner, failure);
        }
        return failure;
    }

    /** {@link #attemptCleanup} for one alias owner, without allocating a closure. */
    private static Throwable releaseArgumentAliasOwner(
            RuntimeScalar.ArgumentAliasOwner owner, Throwable pendingFailure) {
        try {
            owner.release();
        } catch (Throwable cleanupFailure) {
            if (pendingFailure == null) return cleanupFailure;
            if (pendingFailure != cleanupFailure) pendingFailure.addSuppressed(cleanupFailure);
        }
        return pendingFailure;
    }

    private static Throwable releaseArgumentContainerOwners(
            List<ArgumentContainerOwner> owners, Throwable failure) {
        if (owners.isEmpty()) return failure;
        ArgumentContainerOwner[] pendingOwners =
                owners.toArray(new ArgumentContainerOwner[0]);
        owners.clear();
        for (ArgumentContainerOwner owner : pendingOwners) {
            failure = attemptCleanup(failure, owner::release);
        }
        return failure;
    }

    private static Throwable releaseOwnerSlots(List<PerlOwnerSlot> owners, Throwable failure) {
        if (owners.isEmpty()) return failure;
        PerlOwnerSlot[] pendingOwners = owners.toArray(new PerlOwnerSlot[0]);
        owners.clear();
        for (PerlOwnerSlot owner : pendingOwners) {
            failure = attemptCleanup(failure, owner::release);
        }
        return failure;
    }

    private static RuntimeBase argumentAliasContainer(RuntimeBase value) {
        RuntimeBaseProxy proxy = argumentAliasMagicProxy(value);
        if (proxy != null) {
            RuntimeBase container = proxy.argumentAliasContainer();
            return container instanceof RuntimeArray || container instanceof RuntimeHash
                    ? container : null;
        }
        if (value instanceof RuntimeScalar scalar) {
            RuntimeBase container = scalar.getContainerOwner();
            return container instanceof RuntimeArray || container instanceof RuntimeHash
                    ? container : null;
        }
        return null;
    }

    private static ArgumentContainerOwner retainArgumentContainerOwner(RuntimeBase value) {
        RuntimeBase container = argumentAliasContainer(value);
        if (container == null) return null;
        RuntimeScalar ownerValue = RuntimeScalar.retainArgumentContainerValue(container);
        if (ownerValue == null) return null;
        RuntimeBaseProxy magicProxy = argumentAliasMagicProxy(value);
        RuntimeScalar handlerOwner = null;
        try {
            handlerOwner = magicProxy == null ? null
                    : magicProxy.retainArgumentAliasHandlerOwner();
            return new ArgumentContainerOwner(container, ownerValue, magicProxy, handlerOwner);
        } catch (Throwable acquisitionFailure) {
            RuntimeScalar handlerOwnerToRelease = handlerOwner;
            Throwable failure = attemptCleanup(acquisitionFailure,
                    () -> RuntimeScalar.releaseTiedHandlerValue(handlerOwnerToRelease));
            failure = attemptCleanup(failure,
                    () -> RuntimeScalar.releaseArgumentContainerValue(ownerValue));
            rethrowCleanupFailure(failure);
            return null;
        }
    }

    private static RuntimeBaseProxy argumentAliasMagicProxy(RuntimeBase value) {
        if (value instanceof RuntimeBaseProxy proxy) return proxy;
        if (value instanceof RuntimeScalar scalar
                && scalar.type == RuntimeScalarType.TIED_SCALAR
                && scalar.value instanceof RuntimeBaseProxy proxy) {
            return proxy;
        }
        return null;
    }

    /**
     * Whether the most recently retained owner already holds {@code container}.
     * Owners of one argument frame are only released together, so one owner per
     * container is enough; checking the last entry keeps {@code f(@list)} from
     * retaining the same array once per element.
     */
    private static boolean lastOwnerHolds(List<ArgumentContainerOwner> owners, RuntimeBase container) {
        if (container == null || owners.isEmpty()) return false;
        ArgumentContainerOwner last = owners.get(owners.size() - 1);
        return last.container == container && last.magicProxy == null;
    }

    private static void retainArgumentContainerOwners(
            RuntimeBase value, List<ArgumentContainerOwner> owners) {
        if (value instanceof RuntimeScalar) {
            if (argumentAliasMagicProxy(value) == null
                    && lastOwnerHolds(owners, argumentAliasContainer(value))) {
                return;
            }
            ArgumentContainerOwner owner = retainArgumentContainerOwner(value);
            if (owner != null) owners.add(owner);
        } else if (value instanceof RuntimeList list) {
            for (RuntimeBase element : list.elements) {
                if (element != null) retainArgumentContainerOwners(element, owners);
            }
        } else if (value instanceof RuntimeArray array) {
            for (RuntimeScalar element : array.elements) {
                if (element != null) {
                    retainArgumentContainerOwners(element, owners);
                } else if (!lastOwnerHolds(owners, array)) {
                    RuntimeScalar ownerValue = RuntimeScalar.retainArgumentContainerValue(array);
                    if (ownerValue != null) {
                        owners.add(new ArgumentContainerOwner(array, ownerValue, null, null));
                    }
                }
            }
        }
    }

    /**
     * Whether {@code scalar} is a temporary argument cell of an active call
     * frame whose {@code @_} has been referenced. Such a cell stays alive
     * until its frame retires it or the escaped array takes ownership.
     */
    static boolean isProtectedTemporaryArgumentCell(RuntimeScalar scalar) {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        if (runtime == null) return false;
        ExecutionRuntimeState state = runtime.executionState();
        if (state.protectedTemporaryCellFrames == 0) return false;
        ArrayList<CallArguments> frames = state.callArgumentFrames;
        for (int i = frames.size() - 1; i >= 0; i--) {
            if (frames.get(i).holdsProtectedTemporaryCell(scalar)) return true;
        }
        return false;
    }

    static boolean hasPersistentArgumentCell(RuntimeScalar scalar) {
        return scalar.hasPersistentArgumentStorageCell() || isCurrentArgumentAlias(scalar);
    }

    /** A staging frame may borrow a counted cell before its storage is registered. */
    private static boolean hasCurrentCountedCellOwner(RuntimeScalar scalar) {
        if (scalar == null || !scalar.refCountOwned || WeakRefRegistry.isweak(scalar)
                || !(scalar.value instanceof RuntimeBase referent)) {
            return false;
        }
        PerlOwnerSlot owner = scalar.countedOwnerSlot();
        return owner != null && PerlOwnerSlot.isCountedKind(owner.kind())
                && owner.isActive() && owner.referent() == referent;
    }

    /** Largest staging-frame capacity kept for reuse after a completed method call. */
    static final int RECYCLED_CALL_ARGUMENT_CAPACITY = 4;

    public static CallArguments newCallArguments(int capacity) {
        ExecutionRuntimeState executionState = PerlRuntime.current().executionState();
        if (capacity > 0 && capacity <= RECYCLED_CALL_ARGUMENT_CAPACITY) {
            CallArguments recycled = executionState.recycledCallArguments[capacity];
            if (recycled != null) {
                executionState.recycledCallArguments[capacity] = null;
                recycled.restartEmpty();
                return recycled;
            }
        }
        return newCallArguments(capacity, executionState);
    }

    /** Keep a completed method-call staging frame for the next call of its capacity. */
    private static void recycleCallArguments(CallArguments args) {
        int capacity = args.values.length;
        if (capacity <= 0 || capacity > RECYCLED_CALL_ARGUMENT_CAPACITY) return;
        CallArguments[] cache = args.ownerState.recycledCallArguments;
        if (cache[capacity] == null && args.clearForReuse()) {
            cache[capacity] = args;
        }
    }

    public static CallArguments newCallArguments(int capacity, ExecutionRuntimeState executionState) {
        return new CallArguments(capacity, executionState);
    }

    /**
     * Seed an eval parser snapshot with the lexical package aliases captured at
     * the eval site. A package statement in the eval source must not rebind an
     * outer `our` declaration to the eval's current package.
     */
    private static void seedEvalOurAliases(
            ScopedSymbolTable target, ScopedSymbolTable capturedSymbolTable) {
        Map<String, String> aliases = new LinkedHashMap<>(
                capturedSymbolTable.getVisibleOurRegistry());
        RuntimeCode evalCaller = getActiveCodeAtCallerFrame(0);
        if (evalCaller != null && evalCaller.ourVariableRegistry != null) {
            aliases.putAll(evalCaller.ourVariableRegistry);
        }
        for (Map.Entry<String, String> alias : aliases.entrySet()) {
            if (alias.getKey() == null || alias.getValue() == null) continue;
            SymbolTable.SymbolEntry existing = target.getSymbolEntry(alias.getKey());
            if (existing == null
                    || ("our".equals(existing.decl())
                    && !alias.getValue().equals(existing.perlPackage()))) {
                target.addVariable(alias.getKey(), "our", alias.getValue(), null);
            }
        }
    }

    /**
     * Guard for the generated read-only parameter-unpack fast path. The
     * runtime validates the argument/hash shape and overload state; stable
     * field-cell candidates validate each field before enabling cached reads.
     */
    public static boolean canBorrowReadOnlyArguments(
            RuntimeArray args, int hashArgumentIndex, int integerArgumentIndex,
            String firstHashKey, String secondHashKey, boolean cacheHashFieldCells) {
        if (args != null && args.getClass() == RuntimeArray.class
                && hashArgumentIndex >= 0 && hashArgumentIndex < args.size()
                && args.hasVerifiedMethodHashFields(hashArgumentIndex,
                        integerArgumentIndex, firstHashKey, secondHashKey,
                        args.get(hashArgumentIndex))) {
            return true;
        }
        if (args == null || args.getClass() != RuntimeArray.class
                || args.type != RuntimeArray.PLAIN_ARRAY
                || hashArgumentIndex < 0 || hashArgumentIndex >= args.size()
                || integerArgumentIndex < 0 || integerArgumentIndex >= args.size()
                || firstHashKey == null) {
            return false;
        }
        RuntimeScalar self = args.get(hashArgumentIndex);
        if (self == null || self.type != HASHREFERENCE
                || !(self.value instanceof RuntimeHash hash)
                || hash.getClass() != RuntimeHash.class
                || hash.type != RuntimeHash.PLAIN_HASH) {
            return false;
        }
        // Ordinary classes have a positive effective blessing ID. Only
        // overloaded classes need the direct `%{}` lookup; avoiding the
        // overload-context query here keeps the common blessed-hash path
        // from repeating class resolution on every call.
        if (!PerlRuntime.current().runtimeCodeState()
                .stableHashMethodHashDereferenceAllowed(self)) {
            return false;
        }
        if (cacheHashFieldCells) {
            if (hash.threadShared || hash.isEnvironmentHash) return false;
        } else {
            RuntimeScalar firstValue = hash.elements.get(firstHashKey);
            if (firstValue == null || firstValue.type != INTEGER) return false;
            if (secondHashKey != null) {
                RuntimeScalar secondValue = hash.elements.get(secondHashKey);
                if (secondValue == null || secondValue.type != INTEGER) return false;
            }
        }
        RuntimeScalar integerArgument = args.get(integerArgumentIndex);
        return integerArgument != null && integerArgument.type == INTEGER;
    }

    /** True when the caller already validated this exact stable-hash argument frame. */
    public static boolean hasActiveVerifiedMethodHashFields(RuntimeArray args,
            int hashArgumentIndex, int integerArgumentIndex,
            String firstHashKey, String secondHashKey) {
        return args != null && args.getClass() == RuntimeArray.class
                && args.hasActiveVerifiedMethodHashFields(hashArgumentIndex,
                        integerArgumentIndex, firstHashKey, secondHashKey);
    }

    /** Read a cached field cell on the generated method's prevalidated entry path. */
    public static RuntimeScalar getActiveVerifiedReadOnlyPlainHashMethodField(
            RuntimeArray args, RuntimeScalar hashArgument, String key) {
        return args == null ? null : args.activeVerifiedMethodHashField(hashArgument, key);
    }

    /** Prepare the call-local cell cache and validate the guarded fast path. */
    private static boolean prepareStableHashMutationMethodArguments(
            RuntimeCode code, RuntimeArray args, String firstHashKey,
            String secondHashKey, PerlRuntime runtime) {
        if (args != null) args.clearVerifiedMethodHashFields();
        if (args == null || args.getClass() != RuntimeArray.class
                || args.type != RuntimeArray.PLAIN_ARRAY || args.size() < 2
                || firstHashKey == null) {
            return false;
        }
        RuntimeScalar hashArgument = args.get(0);
        RuntimeScalar integerArgument = args.get(1);
        if (hashArgument == null || hashArgument.type != HASHREFERENCE
                || !(hashArgument.value instanceof RuntimeHash hash)
                || hash.getClass() != RuntimeHash.class
                || hash.type != RuntimeHash.PLAIN_HASH
                || hash.threadShared || hash.isEnvironmentHash
                || integerArgument == null || integerArgument.type != INTEGER
                || runtime == null || !runtime.runtimeCodeState()
                        .stableHashMethodHashDereferenceAllowed(hashArgument)) {
            return false;
        }
        long revision = hash.stableMethodFieldCacheRevision();
        StableHashMethodFieldCellCache cache = code.stableHashMethodFieldCellCache;
        RuntimeScalar firstCell = null;
        RuntimeScalar secondCell = null;
        boolean cacheHit = revision >= 0 && cache != null
                && cache.matches(hash, hash.elements, revision);
        if (cacheHit) {
            firstCell = cache.firstCell.get();
            secondCell = cache.secondCell.get();
            cacheHit = firstCell != null && (secondHashKey == null || secondCell != null);
        }
        if (!cacheHit) {
            return prepareStableHashMutationMethodArgumentsFromHash(
                    code, args, firstHashKey, secondHashKey, hash, hashArgument,
                    integerArgument, revision);
        }
        if (!RuntimeScalar.isCacheableReadOnlyPlainHashMethodField(firstCell)
                || (secondHashKey != null
                    && !RuntimeScalar.isCacheableReadOnlyPlainHashMethodField(secondCell))) {
            return false;
        }
        args.cacheVerifiedMethodHashFields(0, 1, firstHashKey, secondHashKey,
                hashArgument, integerArgument, firstCell, secondCell);
        return true;
    }

    private static boolean prepareStableHashMutationMethodArgumentsFromHash(
            RuntimeCode code, RuntimeArray args, String firstHashKey, String secondHashKey,
            RuntimeHash hash, RuntimeScalar hashArgument, RuntimeScalar integerArgument,
            long revision) {
        RuntimeScalar firstCell = hash.elements.get(firstHashKey);
        RuntimeScalar secondCell = secondHashKey == null
                ? null : hash.elements.get(secondHashKey);
        if (!RuntimeScalar.isCacheableReadOnlyPlainHashMethodField(firstCell)
                || (secondHashKey != null
                    && !RuntimeScalar.isCacheableReadOnlyPlainHashMethodField(secondCell))) {
            return false;
        }
        long currentRevision = hash.stableMethodFieldCacheRevision();
        if (revision >= 0 && currentRevision == revision) {
            code.stableHashMethodFieldCellCache = new StableHashMethodFieldCellCache(
                    hash, hash.elements, firstCell, secondCell, revision);
        }
        args.cacheVerifiedMethodHashFields(0, 1, firstHashKey, secondHashKey,
                hashArgument, integerArgument, firstCell, secondCell);
        return true;
    }

    /** Return a field cell already validated for this call, or use the normal fast lookup. */
    public static RuntimeScalar getVerifiedReadOnlyPlainHashMethodField(
            RuntimeArray args, RuntimeScalar target, String key) {
        if (args != null && target != null) {
            RuntimeScalar activeCell = args.activeVerifiedMethodHashField(target, key);
            if (activeCell != null) return activeCell;
        }
        if (args != null && target != null
                && args.hasVerifiedMethodHashFields(0, 1,
                        args.verifiedMethodFirstHashKey(),
                        args.verifiedMethodSecondHashKey(), target)) {
            RuntimeScalar cell = args.verifiedMethodHashField(key);
            if (cell != null) return cell;
        }
        return RuntimeScalar.getReadOnlyPlainHashMethodField(target, key);
    }

    /** Runtime guard for the generated read-only array-backed method fast path. */
    public static boolean canBorrowReadOnlyArrayArguments(
            RuntimeArray args, int arrayArgumentIndex, int integerArgumentIndex,
            int firstArrayIndex, int secondArrayIndex, boolean cacheArrayFieldCells) {
        if (args == null || args.getClass() != RuntimeArray.class
                || args.type != RuntimeArray.PLAIN_ARRAY
                || arrayArgumentIndex < 0 || arrayArgumentIndex >= args.size()
                || integerArgumentIndex < 0 || integerArgumentIndex >= args.size()
                || firstArrayIndex < 0) {
            return false;
        }
        RuntimeScalar self = args.get(arrayArgumentIndex);
        if (self == null || self.type != ARRAYREFERENCE
                || !(self.value instanceof RuntimeArray array)
                || array.getClass() != RuntimeArray.class
                || array.type != RuntimeArray.PLAIN_ARRAY) {
            return false;
        }
        int blessId = RuntimeScalarType.blessedId(self);
        if (blessId < 0 && OverloadContext.hasDirectOverload(self, "(@{}")) {
            return false;
        }
        if (cacheArrayFieldCells && array.threadShared) return false;
        RuntimeScalar firstValue = array.elements.size() > firstArrayIndex
                ? array.elements.get(firstArrayIndex) : null;
        if (firstValue == null || firstValue.type != INTEGER) return false;
        if (secondArrayIndex >= 0) {
            RuntimeScalar secondValue = array.elements.size() > secondArrayIndex
                    ? array.elements.get(secondArrayIndex) : null;
            if (secondValue == null || secondValue.type != INTEGER) return false;
        }
        RuntimeScalar integerArgument = args.get(integerArgumentIndex);
        return integerArgument != null && integerArgument.type == INTEGER;
    }

    public static void enterSortComparator(RuntimeScalar comparator) {
        sortComparatorDepth.set(sortComparatorDepth.get() + 1);
        sortComparatorFrames.get().push(new SortComparatorFrame(comparator, activeCodeStack().size()));
    }

    public static void leaveSortComparator() {
        int depth = sortComparatorDepth.get() - 1;
        if (depth <= 0) sortComparatorDepth.remove();
        else sortComparatorDepth.set(depth);
        ArrayDeque<SortComparatorFrame> frames = sortComparatorFrames.get();
        if (!frames.isEmpty()) frames.pop();
        if (frames.isEmpty()) sortComparatorFrames.remove();
    }

    public static boolean isInSortComparator() {
        return sortComparatorDepth.get() > 0;
    }

    public static boolean isCurrentSortComparatorBlock() {
        RuntimeCode active = getActiveCodeAt(0);
        if (active != null && active.isSortComparator) return true;
        ArrayDeque<SortComparatorFrame> frames = sortComparatorFrames.get();
        if (!frames.isEmpty()) {
            SortComparatorFrame frame = frames.peek();
            // A nested named subroutine (including AUTOLOAD) may tail-call
            // while the comparator is on the stack. Reject only a tail call
            // made by the comparator frame itself, not one from that helper.
            return active == frame.currentComparatorCode()
                    || activeCodeStack().size() <= frame.entryDepth + 1;
        }
        return Boolean.TRUE.equals(
                PerlRuntime.current().executionState().activeJvmSortComparators.peek());
    }
    private static final String INDIRECT_BLOCK_METHOD_PREFIX = "\uFDD0indirect-block:";
    private static final String FIRST_ARGUMENT_METHOD_PREFIX = "\uFDD1first-argument:";

    /** Marks the parser's {@code method { BLOCK }} indirect-object form. */
    public static String indirectBlockMethodName(String methodName) {
        return INDIRECT_BLOCK_METHOD_PREFIX + methodName;
    }

    /** Marks a parser form whose first evaluated argument is the method receiver. */
    public static String firstArgumentMethodName(String methodName) {
        return FIRST_ARGUMENT_METHOD_PREFIX + methodName;
    }
    private static final ThreadLocal<Integer> SIGNATURE_CALL_DEPTH =
            ThreadLocal.withInitial(() -> 0);

    public static boolean isInsideSignaturedSubroutine() {
        return SIGNATURE_CALL_DEPTH.get() > 0;
    }

    protected boolean enterSignatureCall() {
        boolean entered = signatureSubName != null || signaturePositionalCount > 0
                || !signatureNamedParams.isEmpty() || signatureSlurpySigil != null;
        if (entered) SIGNATURE_CALL_DEPTH.set(SIGNATURE_CALL_DEPTH.get() + 1);
        return entered;
    }

    protected static void exitSignatureCall(boolean entered) {
        if (entered) SIGNATURE_CALL_DEPTH.set(Math.max(0, SIGNATURE_CALL_DEPTH.get() - 1));
    }
    static final class JvmClosureFrame {
        java.util.ArrayList<RuntimeCode> created;
        java.util.IdentityHashMap<RuntimeCode, Boolean> returned;
    }
    private static final ThreadLocal<JvmClosureFrame> REUSABLE_JVM_CLOSURE_FRAME =
            new ThreadLocal<>();

    private static JvmClosureFrame pushJvmClosureFrame() {
        JvmClosureFrame frame = REUSABLE_JVM_CLOSURE_FRAME.get();
        if (frame == null) {
            frame = new JvmClosureFrame();
        } else {
            REUSABLE_JVM_CLOSURE_FRAME.remove();
        }
        PerlRuntime.current().executionState().jvmClosureFrames.push(frame);
        return frame;
    }

    private static void registerJvmClosure(RuntimeCode closure) {
        Deque<JvmClosureFrame> frames = PerlRuntime.current().executionState().jvmClosureFrames;
        if (!frames.isEmpty()) {
            JvmClosureFrame frame = frames.peek();
            if (frame.created == null) {
                frame.created = new java.util.ArrayList<>();
            }
            frame.created.add(closure);
        }
    }

    private static void protectReturnedJvmClosures(JvmClosureFrame frame, RuntimeBase value) {
        if (value == null) return;
        if (value instanceof RuntimeScalar scalar) {
            if (scalar.type == RuntimeScalarType.CODE && scalar.value instanceof RuntimeCode code) {
                if (frame.returned == null) {
                    frame.returned = new java.util.IdentityHashMap<>();
                }
                frame.returned.put(code, Boolean.TRUE);
            }
            return;
        }
        if (value instanceof RuntimeControlFlowList flow && flow.returnValue != null) {
            protectReturnedJvmClosures(frame, flow.returnValue);
            return;
        }
        if (value instanceof RuntimeList list) {
            for (RuntimeBase element : list.elements) {
                protectReturnedJvmClosures(frame, element);
            }
        }
    }

    private static void popJvmClosureFrame(JvmClosureFrame frame) {
        Deque<JvmClosureFrame> frames = PerlRuntime.current().executionState().jvmClosureFrames;
        boolean removed;
        if (!frames.isEmpty() && frames.peek() == frame) {
            frames.pop();
            removed = true;
        } else {
            removed = frames.removeFirstOccurrence(frame);
        }

        if (frame.created != null) {
            for (RuntimeCode closure : frame.created) {
                if ((closure.capturedScalars != null || closure.capturedAggregates != null)
                        && (frame.returned == null || !frame.returned.containsKey(closure))) {
                    closure.requestCaptureReleaseWhenUnowned();
                }
            }
        }

        // The frame may be reused by another call on this Java thread, possibly
        // under a different PerlRuntime binding. Drop every closure reference
        // before caching it, and retain only one idle frame per thread.
        frame.created = null;
        frame.returned = null;
        if (removed && REUSABLE_JVM_CLOSURE_FRAME.get() == null) {
            REUSABLE_JVM_CLOSURE_FRAME.set(frame);
        }
    }

    private PerlRuntime boundRuntime;

    // Generated JVM methods whose compiler metadata proves they cannot create
    // a CODE object may skip the invocation closure-cleanup frame entirely.
    // Keep the conservative default for RuntimeCode objects created outside
    // that compiler path.
    private boolean jvmClosureFrameRequired = true;
    // Java-backed methods with no Perl lexical pad can omit the active lexical
    // frame while remaining on the active-code stack for caller semantics.
    private boolean activeLexicalFrameRequired = true;
    // Leaf Java-backed methods cannot recurse through Perl, so they do not
    // need per-invocation deep-recursion bookkeeping.
    private boolean callDepthTrackingRequired = true;

    /** Attach the compile-time closure-frame requirement to a generated CV. */
    public static RuntimeScalar setJvmClosureFrameRequired(
            RuntimeScalar codeRef, boolean required) {
        if (codeRef != null
                && codeRef.type == RuntimeScalarType.CODE
                && codeRef.value instanceof RuntimeCode code) {
            code.jvmClosureFrameRequired = required;
        }
        return codeRef;
    }

    /** Attach the source span's final location to an anonymous CV. */
    public static RuntimeScalar setCvEndLocation(
            RuntimeScalar codeRef, String filename, int line) {
        if (codeRef != null
                && codeRef.type == RuntimeScalarType.CODE
                && codeRef.value instanceof RuntimeCode code) {
            code.cvEndFile = filename;
            code.cvEndLine = line;
        }
        return codeRef;
    }

    public boolean requiresJvmClosureFrame() {
        return jvmClosureFrameRequired;
    }

    public void setJvmClosureFrameRequired(boolean required) {
        jvmClosureFrameRequired = required;
    }

    public boolean requiresActiveLexicalFrame() {
        return activeLexicalFrameRequired;
    }

    public void setActiveLexicalFrameRequired(boolean required) {
        activeLexicalFrameRequired = required;
    }

    public boolean requiresCallDepthTracking() {
        return callDepthTrackingRequired;
    }

    public void setCallDepthTrackingRequired(boolean required) {
        callDepthTrackingRequired = required;
    }

    // Signature metadata shared by the JVM and interpreter backends. The
    // parser still emits the ordinary lexical binding code, but validation of
    // named arguments must happen at the call boundary before that code can
    // accidentally turn an odd list into a hash.
    public List<String> signatureNamedParams = List.of();
    public List<String> signatureRequiredNamedParams = List.of();
    public List<String> signatureInvocants = List.of();
    public List<String> signaturePositionalRequired = List.of();
    public List<String> signaturePositionalOptional = List.of();
    public List<String> signatureNamedRequired = List.of();
    public List<String> signatureNamedOptional = List.of();
    public Map<String, String> signatureParameterTypes = Map.of();
    public Map<String, RuntimeScalar> signatureParameterTypeObjects = Map.of();
    public Map<String, String> signatureParameterTypeObjectVariables = Map.of();
    public String signatureTypeReifier;
    public int signaturePositionalCount = 0;
    public String signatureSlurpySigil;
    public String signatureSlurpyName;
    public String signatureSubName;
    public String signatureKeyword;

    public void applySignatureMetadata(Node ast) {
        Object names = ast.getAnnotation("signatureNamedParams");
        Object required = ast.getAnnotation("signatureRequiredNamedParams");
        if (names instanceof List<?> list) {
            signatureNamedParams = list.stream().map(String::valueOf).toList();
        }
        if (required instanceof List<?> list) {
            signatureRequiredNamedParams = list.stream().map(String::valueOf).toList();
        }
        Object invocants = ast.getAnnotation("signatureInvocants");
        if (invocants instanceof List<?> list) {
            signatureInvocants = list.stream().map(String::valueOf).toList();
        }
        Object keyword = ast.getAnnotation("signatureKeyword");
        if (keyword instanceof String name) signatureKeyword = name;
        Object positionalRequired = ast.getAnnotation("signaturePositionalRequired");
        if (positionalRequired instanceof List<?> list) {
            signaturePositionalRequired = list.stream().map(String::valueOf).toList();
        }
        Object positionalOptional = ast.getAnnotation("signaturePositionalOptional");
        if (positionalOptional instanceof List<?> list) {
            signaturePositionalOptional = list.stream().map(String::valueOf).toList();
        }
        Object namedRequired = ast.getAnnotation("signatureNamedRequired");
        if (namedRequired instanceof List<?> list) {
            signatureNamedRequired = list.stream().map(String::valueOf).toList();
        }
        Object namedOptional = ast.getAnnotation("signatureNamedOptional");
        if (namedOptional instanceof List<?> list) {
            signatureNamedOptional = list.stream().map(String::valueOf).toList();
        }
        Object parameterTypes = ast.getAnnotation("signatureParameterTypes");
        if (parameterTypes instanceof Map<?, ?> types) {
            Map<String, String> parsed = new LinkedHashMap<>();
            for (var entry : types.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    parsed.put(String.valueOf(entry.getKey()), String.valueOf(entry.getValue()));
                }
            }
            signatureParameterTypes = Map.copyOf(parsed);
        }
        Object typeObjects = ast.getAnnotation("signatureParameterTypeObjects");
        if (typeObjects instanceof Map<?, ?> objectMap) {
            Map<String, RuntimeScalar> parsed = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : objectMap.entrySet()) {
                if (entry.getKey() instanceof String name && entry.getValue() instanceof RuntimeScalar type) {
                    parsed.put(name, type);
                }
            }
            signatureParameterTypeObjects = Map.copyOf(parsed);
        }
        Object typeObjectVariables = ast.getAnnotation("signatureParameterTypeObjectVariables");
        if (typeObjectVariables instanceof Map<?, ?> variableMap) {
            Map<String, String> parsed = new LinkedHashMap<>();
            Map<String, RuntimeScalar> resolvedObjects = new LinkedHashMap<>(signatureParameterTypeObjects);
            for (Map.Entry<?, ?> entry : variableMap.entrySet()) {
                if (entry.getKey() instanceof String name && entry.getValue() instanceof String variableName) {
                    parsed.put(name, variableName);
                    RuntimeScalar typeObject = GlobalVariable.globalVariables.get(variableName);
                    if (typeObject != null) resolvedObjects.putIfAbsent(name, typeObject);
                }
            }
            signatureParameterTypeObjectVariables = Map.copyOf(parsed);
            signatureParameterTypeObjects = Map.copyOf(resolvedObjects);
        }
        Object typeReifier = ast.getAnnotation("signatureTypeReifier");
        signatureTypeReifier = typeReifier instanceof String value ? value : null;
        Object positional = ast.getAnnotation("signaturePositionalCount");
        if (positional instanceof Integer count) signaturePositionalCount = count;
        Object slurpy = ast.getAnnotation("signatureSlurpySigil");
        signatureSlurpySigil = slurpy instanceof String value ? value : null;
        Object slurpyName = ast.getAnnotation("signatureSlurpyName");
        signatureSlurpyName = slurpyName instanceof String value ? value : null;
        Object subName = ast.getAnnotation("signatureSubName");
        if (subName instanceof String value) signatureSubName = value;
    }

    /** Attach parser metadata to an anonymous Function::Parameters code object. */
    public static RuntimeScalar attachFunctionParametersMetadata(
            RuntimeScalar codeRef, String keyword, String subName,
            String[] invocants, String[] positionalRequired, String[] positionalOptional,
            String[] namedRequired, String[] namedOptional, String[] namedParams,
            String[] requiredNamedParams, int positionalCount,
            String slurpySigil, String slurpyName, String[] parameterTypes,
            String[] typeObjectVariables) {
        if (codeRef != null && codeRef.value instanceof RuntimeCode code) {
            code.signatureKeyword = keyword;
            code.signatureSubName = subName;
            code.signatureInvocants = signatureNames(invocants);
            code.signaturePositionalRequired = signatureNames(positionalRequired);
            code.signaturePositionalOptional = signatureNames(positionalOptional);
            code.signatureNamedRequired = signatureNames(namedRequired);
            code.signatureNamedOptional = signatureNames(namedOptional);
            code.signatureNamedParams = signatureNames(namedParams);
            code.signatureRequiredNamedParams = signatureNames(requiredNamedParams);
            code.signaturePositionalCount = positionalCount;
            code.signatureSlurpySigil = slurpySigil;
            code.signatureSlurpyName = slurpyName;
            if (parameterTypes != null) {
                Map<String, String> types = new LinkedHashMap<>();
                for (int i = 0; i + 1 < parameterTypes.length; i += 2) {
                    types.put(parameterTypes[i], parameterTypes[i + 1]);
                }
                code.signatureParameterTypes = Map.copyOf(types);
            }
            if (typeObjectVariables != null) {
                Map<String, String> variables = new LinkedHashMap<>();
                Map<String, RuntimeScalar> objects = new LinkedHashMap<>(code.signatureParameterTypeObjects);
                for (int i = 0; i + 1 < typeObjectVariables.length; i += 2) {
                    String parameterName = typeObjectVariables[i];
                    String variableName = typeObjectVariables[i + 1];
                    variables.put(parameterName, variableName);
                    RuntimeScalar typeObject = GlobalVariable.globalVariables.get(variableName);
                    if (typeObject != null) objects.putIfAbsent(parameterName, typeObject);
                }
                code.signatureParameterTypeObjectVariables = Map.copyOf(variables);
                code.signatureParameterTypeObjects = Map.copyOf(objects);
            }
        }
        return codeRef;
    }

    /** Name a runtime-installed Function::Parameters CV. */
    public static RuntimeScalar configureFunctionParametersRuntime(
            RuntimeScalar codeRef, String fullName) {
        if (codeRef == null || !(codeRef.value instanceof RuntimeCode code)) return codeRef;
        int separator = fullName.lastIndexOf("::");
        code.packageName = separator < 0 ? "main" : fullName.substring(0, separator);
        code.subName = separator < 0 ? fullName : fullName.substring(separator + 2);
        code.isDeclared = true;
        code.hasBodyDefinition = true;
        return codeRef;
    }

    private static List<String> signatureNames(String[] names) {
        return names == null ? List.of() : List.of(names.clone());
    }

    protected void validateNamedSignatureArguments(RuntimeArray args) {
        if (signatureNamedParams.isEmpty() && !"%".equals(signatureSlurpySigil)) return;
        int start = Math.min(signaturePositionalCount, args.size());
        int namedCount = args.size() - start;
        if ("%".equals(signatureSlurpySigil) && (namedCount & 1) != 0) {
            if (hasTooFewFunctionParametersNamedArguments(namedCount)) {
                dieFunctionParametersValidation("Too few arguments for " + signatureKeyword
                        + " " + signatureDiagnosticName());
                return;
            }
            String message = signatureKeyword != null
                    ? "Odd number of paired arguments for " + signatureKeyword + " "
                            + signatureDiagnosticName()
                    : "Odd name/value argument for subroutine '"
                            + (signatureSubName == null ? "" : signatureSubName) + "'";
            if (signatureKeyword != null) {
                dieFunctionParametersValidation(message);
                return;
            }
            WarnDie.die(new RuntimeScalar(message), new RuntimeScalar(""));
        }
        if (signatureNamedParams.isEmpty()) return;
        // A native signature with a trailing @ slurpy accepts an odd final
        // argument as positional slurpy data. It is not a malformed named
        // pair, and must not make an otherwise absent named parameter fatal.
        if (signatureKeyword == null && "@".equals(signatureSlurpySigil)
                && (namedCount & 1) != 0) {
            return;
        }
        if ((signatureKeyword != null || !"@".equals(signatureSlurpySigil))
                && (namedCount & 1) != 0) {
            if (hasTooFewFunctionParametersNamedArguments(namedCount)) {
                dieFunctionParametersValidation("Too few arguments for " + signatureKeyword
                        + " " + signatureDiagnosticName());
                return;
            }
            String message = signatureKeyword != null
                    ? "Odd number of paired arguments for " + signatureKeyword + " "
                            + signatureDiagnosticName()
                    : "Odd name/value argument for subroutine '"
                            + (signatureSubName == null ? "" : signatureSubName) + "'";
            if (signatureKeyword != null) {
                dieFunctionParametersValidation(message);
                return;
            }
            WarnDie.die(new RuntimeScalar(message), new RuntimeScalar(""));
        }

        Map<String, RuntimeScalar> values = new LinkedHashMap<>();
        for (int i = start; i + 1 < args.size(); i += 2) {
            values.put(args.elements.get(i).toString(), args.elements.get(i + 1));
        }
        List<String> missing = new ArrayList<>();
        for (String required : signatureRequiredNamedParams) {
            if (!values.containsKey(required)) missing.add(required);
        }
        if (signatureKeyword != null && !missing.isEmpty()) {
            String functionName = signatureDiagnosticName();
            if (hasTooFewFunctionParametersNamedArguments(namedCount)) {
                dieFunctionParametersValidation("Too few arguments for " + signatureKeyword
                        + " " + functionName);
                return;
            }
            String label = missing.size() == 1 ? "parameter" : "parameters";
            dieFunctionParametersValidation("In " + signatureKeyword + " " + functionName
                    + ": missing named " + label + ": " + String.join(", ", missing));
            return;
        }
        if (signatureSlurpySigil == null) {
            List<String> unrecognized = new ArrayList<>();
            for (String name : values.keySet()) {
                if (!signatureNamedParams.contains(name)) {
                    unrecognized.add(name);
                }
            }
            if (!unrecognized.isEmpty()) {
                if (signatureKeyword != null) {
                    String label = unrecognized.size() == 1 ? "parameter" : "parameters";
                    dieFunctionParametersValidation("In " + signatureKeyword + " "
                            + signatureDiagnosticName() + ": no such named " + label + ": "
                            + String.join(", ", unrecognized));
                    return;
                }
                boolean truncated = unrecognized.size() > 5;
                String listed = truncated
                        ? String.join("', '", unrecognized.subList(0, 5)) + "', ..."
                        : String.join("', '", unrecognized);
                String label = unrecognized.size() == 1 ? "parameter" : "parameters";
                String message = "Unrecognized named " + label + " '" + listed
                        + (truncated ? " to subroutine '" : "' to subroutine '")
                        + signatureSubName + "'";
                WarnDie.die(new RuntimeScalar(message), new RuntimeScalar(""));
            }
        }
        if (!missing.isEmpty()) {
            int minimumNamedArgumentCount = signatureRequiredNamedParams.size() * 2;
            if (signatureKeyword != null && namedCount < minimumNamedArgumentCount) {
                WarnDie.die(new RuntimeScalar("Too few arguments for " + signatureKeyword
                        + " " + signatureSubName), new RuntimeScalar(""));
            }
            if (signatureKeyword != null) {
                String label = missing.size() == 1 ? "named parameter" : "named parameters";
                WarnDie.die(new RuntimeScalar("missing " + label + " '"
                        + String.join("', '", missing) + "' to " + signatureKeyword
                        + " " + signatureSubName), new RuntimeScalar(""));
            }
            String label = missing.size() == 1 ? "parameter" : "parameters";
            WarnDie.die(new RuntimeScalar("Missing required named " + label + " '"
                    + String.join("', '", missing) + "' to subroutine '" + signatureSubName + "'"),
                    new RuntimeScalar(""));
        }
    }

    private String signatureDiagnosticName() {
        if (signatureSubName == null) return "(anon)";
        int namespaceSeparator = signatureSubName.lastIndexOf("::");
        return namespaceSeparator < 0
                ? signatureSubName
                : signatureSubName.substring(namespaceSeparator + 2);
    }

    private boolean hasTooFewFunctionParametersNamedArguments(int namedCount) {
        return signatureKeyword != null
                && !signatureRequiredNamedParams.isEmpty()
                && namedCount < signatureRequiredNamedParams.size() * 2;
    }

    private void dieFunctionParametersValidation(String message) {
        CallerStack.CallerInfo callSite = activeCallerSiteAt(0);
        if (callSite != null && callSite.filename() != null && callSite.line() > 0) {
            WarnDie.dieAtCallSite(new RuntimeScalar(message), callSite.filename(), callSite.line());
            return;
        }
        WarnDie.die(new RuntimeScalar(message), new RuntimeScalar(""));
    }

    /** Bind Java callbacks that may be invoked by an arbitrary worker thread. */
    public RuntimeCode bindCallbackTo(PerlRuntime runtime) {
        this.boundRuntime = runtime;
        return this;
    }

    // Lookup object for performing method handle operations
    public static final MethodHandles.Lookup lookup = MethodHandles.lookup();

    public static IdentityHashMap<OperatorNode, Integer> evalBeginIds() {
        return PerlRuntime.current().runtimeCodeState().evalBeginIds;
    }

    /** Resolve the stable BEGIN package for a captured lexical, including AST-less pads. */
    public static int evalBeginId(SymbolTable.SymbolEntry entry) {
        OperatorNode ast = entry.ast();
        if (ast != null) {
            return evalBeginIds().computeIfAbsent(
                    ast, ignored -> EmitterMethodCreator.classCounter.getAndIncrement());
        }
        EvalRuntimeContext context = getEvalRuntimeContext();
        if (context == null) {
            return EmitterMethodCreator.classCounter.getAndIncrement();
        }
        EvalBeginLexicalKey key = new EvalBeginLexicalKey(
                context.evalTag(), entry.index(), entry.name());
        return EVAL_BEGIN_LEXICAL_IDS.get().computeIfAbsent(
                key, ignored -> EmitterMethodCreator.classCounter.getAndIncrement());
    }

    /**
     * Flag to control whether eval STRING should use the interpreter backend.
     * Enabled by default. eval STRING compiles to InterpretedCode instead of generating JVM bytecode.
     * This provides 46x faster compilation for workloads with many unique eval strings.
     * <p>
     * Set environment variable JPERL_EVAL_NO_INTERPRETER=1 to disable.
     */
    public static final boolean EVAL_USE_INTERPRETER =
            System.getenv("JPERL_EVAL_NO_INTERPRETER") == null;

    /**
     * Flag to control whether eval compilation errors should be printed to stderr.
     * By default, eval failures are silent (errors only stored in $@).
     * <p>
     * Set environment variable JPERL_EVAL_VERBOSE=1 to enable verbose error reporting.
     * This is useful for debugging eval compilation issues, especially when testing
     * the interpreter path.
     */
    public static final boolean EVAL_VERBOSE =
            System.getenv("JPERL_EVAL_VERBOSE") != null;

    public static final boolean EVAL_TRACE =
            System.getenv("JPERL_EVAL_TRACE") != null;
    /**
     * ThreadLocal stack for runtime values of captured variables during eval STRING compilation.
     * <p>
     * PROBLEM: In perl5, BEGIN blocks inside eval STRING can access outer lexical variables' runtime values:
     * my @imports = qw(a b);
     * eval q{ BEGIN { say @imports } };  # perl5 prints: a b
     * <p>
     * In PerlOnJava, BEGIN blocks execute during parsing (before the eval class is instantiated),
     * so they couldn't access runtime values - they would see empty variables.
     * <p>
     * SOLUTION: When evalStringHelper() is called, the runtime values are pushed onto this ThreadLocal stack.
     * During parsing, when SpecialBlockParser sets up BEGIN blocks, it can access these runtime values
     * and use them to initialize the special globals that lexical variables become in BEGIN blocks.
     * <p>
     * This ThreadLocal stores:
     * - Key: The evalTag identifying this eval compilation
     * - Value: EvalRuntimeContext containing:
     * - runtimeValues: Object[] of captured variable values
     * - capturedEnv: String[] of captured variable names (matching array indices)
     * <p>
     * Thread-safety: Each thread's eval compilation uses its own ThreadLocal stack, so parallel
     * eval compilations don't interfere with each other. A stack is required because eval STRING
     * compilation can re-enter eval STRING compilation via BEGIN/use/require.
     */
    private static ArrayDeque<EvalRuntimeContext> evalRuntimeContextStack() {
        return EVAL_RUNTIME_CONTEXTS.get();
    }
    private static ArrayDeque<ArrayList<String>> syntheticCallerFrames() {
        return PerlRuntime.current().executionState().syntheticCallerFrames;
    }
    private static Deque<EvalSourceFrame> activeEvalSources() {
        return PerlRuntime.current().executionState().activeEvalSources;
    }

    /** Source identity retained for caller(EXPR)'s eval-text element. */
    public record EvalSourceFrame(String filename, String text) {}

    public static void pushActiveEvalSource(String filename, String text) {
        activeEvalSources().push(new EvalSourceFrame(filename, text));
    }

    public static void popActiveEvalSource() {
        Deque<EvalSourceFrame> sources = activeEvalSources();
        if (!sources.isEmpty()) sources.pop();
    }

    /** Filename of the currently executing eval STRING, when present. */
    public static String getActiveEvalFilename() {
        EvalSourceFrame source = activeEvalSources().peek();
        return source == null ? null : source.filename();
    }

    /** Retain the current file while its top-level code compiles and executes. */
    public static ActiveSourceFileScope pushActiveSourceFile(String filename) {
        if (filename != null && !filename.isEmpty()) {
            PerlRuntime.current().executionState().activeSourceFiles.push(filename);
            return new ActiveSourceFileScope(true);
        }
        return new ActiveSourceFileScope(false);
    }

    /** Current source file for file-scope operations without an active Perl CV. */
    public static String getActiveSourceFile() {
        return PerlRuntime.current().executionState().activeSourceFiles.peek();
    }

    public static final class ActiveSourceFileScope implements AutoCloseable {
        private final boolean pushed;

        private ActiveSourceFileScope(boolean pushed) {
            this.pushed = pushed;
        }

        @Override
        public void close() {
            if (pushed) {
                PerlRuntime.current().executionState().activeSourceFiles.pop();
            }
        }
    }

    private static String activeEvalText(String filename) {
        if (filename == null) return null;
        for (EvalSourceFrame source : activeEvalSources()) {
            if (filename.equals(source.filename())) return source.text();
        }
        return null;
    }

    private static String currentActiveEvalText() {
        EvalSourceFrame source = activeEvalSources().peek();
        return source == null ? null : source.text();
    }

    public static void enableStringEvalOptrees() {
        PerlRuntime.current().runtimeCodeState().inspectStringEvalOptrees = true;
    }

    public static boolean inspectsStringEvalOptrees() {
        return PerlRuntime.current().runtimeCodeState().inspectStringEvalOptrees;
    }

    private static Map<String, Class<?>> evalCache() {
        return PerlRuntime.current().runtimeCodeState().evalCache;
    }


    /**
     * Flag to enable disassembly of eval STRING bytecode.
     * When set, prints the interpreter bytecode for each eval STRING compilation.
     * <p>
     * Set environment variable JPERL_DISASSEMBLE=1 to enable, or use --disassemble CLI flag.
     * The --disassemble flag sets this via setDisassemble().
     */
    public static final boolean FORCE_INTERPRETER =
            System.getenv("JPERL_INTERPRETER") != null;
    public static final MethodType methodType =
            MethodType.methodType(RuntimeList.class, RuntimeArray.class, int.class);

    /**
     * Tracks the current eval nesting depth for $^S support.
     * 0 = not inside any eval, >0 = inside eval (eval STRING or eval BLOCK).
     * Incremented on eval entry, decremented on eval exit (success or failure).
     */
    public static int getEvalDepth() {
        return PerlRuntime.current().executionState().evalDepth;
    }

    public static void incrementEvalDepth() {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        state.evalDepth++;
        state.evalPseudoConstantScopes.add(null);  // lazy: allocate only when a sub is promoted
    }

    /** Start observing backends used by subsequent string eval executions. */
    public static void startEvalBackendObservation() {
        PerlRuntime.current().executionState().observedEvalBackends = 0;
    }

    /** Stop observation and report all backends seen since it was started. */
    public static String stopEvalBackendObservation() {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        int observed = state.observedEvalBackends;
        state.observedEvalBackends = -1;
        return switch (observed) {
            case 1 -> "jvm";
            case 2 -> "interpreter";
            case 3 -> "mixed";
            default -> "unknown";
        };
    }

    /** Enter an actual string-eval body, recording its backend when requested. */
    public static void incrementEvalDepthForCode(RuntimeCode code) {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        if (state.observedEvalBackends >= 0) {
            if (code == null || code.isBuiltin || code.compilerSupplier != null
                    || (code.subroutine == null && code.methodHandle == null
                        && !(code instanceof InterpretedCode))) {
                state.observedEvalBackends |= 4;
            } else if (code instanceof InterpretedCode || code.codeObject instanceof InterpretedCode
                    || code.subroutine instanceof InterpretedCode) {
                state.observedEvalBackends |= 2;
            } else {
                state.observedEvalBackends |= 1;
            }
        }
        state.evalDepth++;
        state.evalPseudoConstantScopes.add(null);
    }

    public static void decrementEvalDepth() {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        java.util.LinkedHashMap<String, RuntimeScalar> promotions =
                state.evalPseudoConstantScopes.isEmpty() ? null
                        : state.evalPseudoConstantScopes.remove(state.evalPseudoConstantScopes.size() - 1);
        if (promotions != null) {
            for (var entry : promotions.entrySet()) {
                GlobalVariable.clearGlobalPseudoConstant(entry.getKey());
                RuntimeScalar saved = entry.getValue();
                if (saved.type == RuntimeScalarType.ARRAYREFERENCE
                        || saved.type == RuntimeScalarType.GLOBREFERENCE
                        || saved.type == RuntimeScalarType.GLOB) {
                    GlobalVariable.setGlobalCompactStashValue(entry.getKey(), saved);
                } else {
                    GlobalVariable.setGlobalPseudoConstant(entry.getKey(), saved);
                }
            }
        }
        state.evalDepth--;
    }

    public static void adjustEvalDepth(int delta) {
        PerlRuntime.current().executionState().evalDepth += delta;
    }

    /** Mark execution of a BEGIN block found in an eval STRING. */
    public static void enterEvalBeginExecution() {
        int depth = evalBeginExecutionDepth.get() + 1;
        evalBeginExecutionDepth.set(depth);
    }

    /** Leave a BEGIN block found in an eval STRING. */
    public static void exitEvalBeginExecution() {
        int depth = evalBeginExecutionDepth.get() - 1;
        if (depth <= 0) evalBeginExecutionDepth.remove();
        else evalBeginExecutionDepth.set(depth);
    }

    /** Enforce Perl's dynamically scoped ${^MAX_NESTED_EVAL_BEGIN_BLOCKS}. */
    public static void checkNestedEvalBeginLimit(boolean parsingEvalString) {
        if (!parsingEvalString) return;
        int depth = evalBeginExecutionDepth.get() + 1;
        int maximum = GlobalVariable.getGlobalVariable(
                GlobalContext.encodeSpecialVar("MAX_NESTED_EVAL_BEGIN_BLOCKS")).getInt();
        if (depth > maximum) {
            throw new PerlCompilerException("Too many nested BEGIN blocks, maximum of "
                    + maximum + " allowed");
        }
    }

    /**
     * Thread-local stack of @_ arrays for each active subroutine call.
     * This allows nested code blocks (like those passed to List::Util::any/all/grep/map)
     * to access the outer subroutine's @_ via $_[0], $_[1], etc.
     * 
     * Push/pop is handled by RuntimeCode.apply() methods.
     * Access via getCurrentArgs() for Java-implemented functions that need caller's @_.
     */
    private static ArgumentFrameStack argsStack() {
        return PerlRuntime.current().executionState().argsStack;
    }

    /**
     * Thread-local stack of RuntimeCode objects currently executing on this
     * Java thread. Weak CODE backrefs, especially Sub::Defer's self slot, must
     * not be cleared while the referent CODE is still running.
     */
    /** An executing frame retains each of its explicit scalar capture slots. */
    static boolean activeCodeOwnsCapture(RuntimeScalar scalar) {
        for (RuntimeCode code : activeCodeStack()) {
            if (code.capturedScalarOwnerSlots == null) continue;
            for (PerlOwnerSlot slot : code.capturedScalarOwnerSlots) {
                if (slot != null && slot.isActive() && slot.referent() == scalar) return true;
            }
        }
        return false;
    }

    private static Deque<RuntimeCode> activeCodeStack() {
        return PerlRuntime.current().executionState().activeCodeStack;
    }

    private static Deque<RuntimeCode> activeCodeStack(ExecutionRuntimeState executionState) {
        return executionState.activeCodeStack;
    }

    private static final class ActiveLexicalFrame {
        private final PerlOwnerSlot codeOwner = new PerlOwnerSlot(PerlOwnerSlot.Kind.ACTIVE_CODE);
        private RuntimeCode code;
        private Map<String, RuntimeBase> cells;
        private Map<String, PerlOwnerSlot> lexicalOwnerSlots;
        private Map<Integer, AggregateDeclaration> freshAggregateDeclarations;
        private String previousCallerPackage;
        private String callSitePackage;

        private ActiveLexicalFrame(RuntimeCode code, String previousCallerPackage,
                String callSitePackage) {
            rebind(code, previousCallerPackage, callSitePackage);
        }

        private RuntimeCode code() {
            return code;
        }

        private void rebind(RuntimeCode code, String previousCallerPackage,
                String callSitePackage) {
            this.code = code;
            this.previousCallerPackage = previousCallerPackage;
            this.callSitePackage = callSitePackage;
            codeOwner.acquireActiveCodeIdentity(code);
        }

        private String previousCallerPackage() {
            return previousCallerPackage;
        }

        private String callSitePackage() {
            return callSitePackage;
        }

        private void clearForReuse() {
            codeOwner.release();
            if (lexicalOwnerSlots != null) {
                for (PerlOwnerSlot ownerSlot : lexicalOwnerSlots.values()) {
                    if (ownerSlot != null) ownerSlot.release();
                }
                lexicalOwnerSlots.clear();
                lexicalOwnerSlots = null;
            }
            code = null;
            cells = null;
            freshAggregateDeclarations = null;
            previousCallerPackage = null;
            callSitePackage = null;
        }

        private Map<String, RuntimeBase> cells() {
            return cells == null ? Collections.emptyMap() : cells;
        }

        private void put(String name, RuntimeBase cell) {
            if (cells == null) cells = new HashMap<>();
            RuntimeBase previous = cells.put(name, cell);
            if (previous == cell) {
                retainLexicalOwner(name, cell);
                return;
            }
            // Keep the slot identity stable across replacement. The slot
            // acquires the new pad cell before its previous referent is
            // released, so scope cleanup cannot observe an ownership gap.
            retainLexicalOwner(name, cell);
        }

        private void retainLexicalOwner(String name, RuntimeBase cell) {
            boolean lexicalOwner = isActiveLexicalOwnerCell(cell)
                    && MyVarCleanupStack.isRegistered(cell);
            PerlOwnerSlot existing = lexicalOwnerSlots == null
                    ? null : lexicalOwnerSlots.get(name);
            if (!lexicalOwner) {
                releaseLexicalOwner(name);
                return;
            }
            if (existing != null) {
                existing.acquireActiveLexicalIdentity(cell);
                return;
            }
            if (lexicalOwnerSlots == null) lexicalOwnerSlots = new HashMap<>();
            PerlOwnerSlot ownerSlot = new PerlOwnerSlot(PerlOwnerSlot.Kind.ACTIVE_LEXICAL);
            ownerSlot.acquireActiveLexicalIdentity(cell);
            lexicalOwnerSlots.put(name, ownerSlot);
        }

        private void remove(String name) {
            if (cells != null) cells.remove(name);
            releaseLexicalOwner(name);
        }

        private void releaseLexicalOwner(String name) {
            if (lexicalOwnerSlots == null) return;
            PerlOwnerSlot ownerSlot = lexicalOwnerSlots.remove(name);
            if (ownerSlot != null) ownerSlot.release();
            if (lexicalOwnerSlots.isEmpty()) lexicalOwnerSlots = null;
        }

        private int removeLexicalCell(RuntimeBase cell) {
            if (cells == null || lexicalOwnerSlots == null) return 0;
            // Find the name first: removal mutates the map, and a scope exit
            // must not copy the whole pad to release one cell.
            String name = null;
            for (Map.Entry<String, RuntimeBase> entry : cells.entrySet()) {
                if (entry.getValue() == cell
                        && lexicalOwnerSlots.containsKey(entry.getKey())) {
                    name = entry.getKey();
                    break;
                }
            }
            if (name == null) return 0;
            remove(name);
            return 1;
        }

        private int removeAllLexicalCells(RuntimeBase cell) {
            if (cells == null) return 0;
            // Collect matches first: removal mutates the map, but most frames
            // hold no matching name and must not pay for a copy.
            List<String> names = null;
            for (Map.Entry<String, RuntimeBase> entry : cells.entrySet()) {
                if (entry.getValue() == cell) {
                    if (names == null) names = new ArrayList<>(2);
                    names.add(entry.getKey());
                }
            }
            if (names == null) return 0;
            for (String name : names) remove(name);
            return names.size();
        }

    }
    @SuppressWarnings("unchecked")
    private static Deque<ActiveLexicalFrame> activeLexicalFrames(
            ExecutionRuntimeState executionState) {
        return (Deque<ActiveLexicalFrame>) (Deque<?>) executionState.activeLexicalFrames;
    }

    /**
     * Thread-local stack of pristine (unshifted) @_ snapshots taken at sub-entry
     * time. Used to populate {@code @DB::args} for {@code caller(N)} from package DB.
     * <p>
     * In Perl, {@code @DB::args} reflects the args the sub was called with,
     * regardless of whether the sub later shifted or otherwise mutated @_.
     * Without this snapshot, patterns like DBIC's TxnScopeGuard double-DESTROY
     * detection — which relies on {@code @DB::args} to hold a strong reference
     * to the object being destroyed — would break once the callee does
     * {@code shift(@_)}.
     * <p>
     * The snapshot is a cheap new ArrayList of the same RuntimeScalar element
     * references; subsequent shifts/modifications of the live @_ don't affect it.
     */
    private static Deque<java.util.List<RuntimeScalar>> pristineArgsStack() {
        return PerlRuntime.current().executionState().pristineArgsStack;
    }

    private static final List<RuntimeScalar> EMPTY_ARGUMENT_SNAPSHOT = List.of();

    // Unknown and externally-created code must preserve the caller's original
    // argument slots. Generated CVs may clear this only after static analysis.
    private boolean pristineArgsSnapshotRequired = true;

    public static RuntimeScalar setPristineArgsSnapshotRequired(
            RuntimeScalar codeRef, boolean required) {
        if (codeRef != null
                && codeRef.type == RuntimeScalarType.CODE
                && codeRef.value instanceof RuntimeCode code) {
            code.pristineArgsSnapshotRequired = required;
        }
        return codeRef;
    }

    public boolean requiresPristineArgsSnapshot() {
        return pristineArgsSnapshotRequired;
    }

    public void setPristineArgsSnapshotRequired(boolean required) {
        pristineArgsSnapshotRequired = required;
    }

    public void enableStableHashMutationMethod(List<String> keys) {
        if (keys == null || keys.isEmpty() || keys.size() > 2) return;
        stableHashMutationMethodKeys = keys.toArray(String[]::new);
    }

    /**
     * Thread-local stack tracking whether each call frame created a fresh @_ (hasargs).
     * In Perl 5, caller()[4] (hasargs) is 1 when the subroutine was called with explicit
     * arguments (func() or &func()), and false/empty when called via &func (no parens)
     * which inherits the caller's @_.
     *
     * Push/pop is handled alongside argsStack in the apply() methods.
     */
    private static Deque<Boolean> hasArgsStack() {
        return PerlRuntime.current().executionState().hasArgsStack;
    }

    /** Push caller()[4] hasargs for a Perl subroutine call frame. */
    public static void pushHasArgs(boolean hasArgs) {
        hasArgsStack().push(hasArgs);
    }

    /** Push caller()[4] hasargs for a 2-arg apply(), honoring method dispatch overrides. */
    public static void pushInheritedOrMethodHasArgs() {
        ExecutionRuntimeState executionState = PerlRuntime.current().executionState();
        boolean methodHasArgs = !executionState.methodCallHasArgsOverrides.isEmpty()
                && executionState.methodCallHasArgsOverrides.pop();
        executionState.hasArgsStack.push(methodHasArgs);
    }

    /**
     * Thread-local stack tracking the context each active subroutine was called in.
     * Perl exposes this as caller(EXPR)[5]: undef for void, false for scalar, true
     * for list context.
     */
    private static Deque<Integer> callContextStack() {
        return PerlRuntime.current().executionState().callContextStack;
    }

    /**
     * Get the current subroutine's @_ array.
     * Used by Java-implemented functions (like List::Util::any) that need to pass
     * the caller's @_ to code blocks.
     *
     * @return The current @_ array, or null if not in a subroutine
     */
    public static RuntimeArray getCurrentArgs() {
        ArgumentFrameStack stack = argsStack();
        return stack.isEmpty() ? null : stack.peek();
    }

    /** Resolve a deferred generated-method parameter on its first use. */
    public static RuntimeArray materializeJvmArguments(RuntimeArray arguments) {
        if (arguments != null) return arguments;
        RuntimeArray active = getCurrentArgs();
        if (active == null) throw new IllegalStateException("missing active argument frame");
        return active;
    }

    /** Capture the current argument frame before evaluating a subscript. */
    public static Object captureArgumentFrame(RuntimeArray arguments) {
        if (arguments != null) return arguments;
        Object frame = PerlRuntime.current().executionState().argsStack.peekFrame();
        if (frame == null) throw new IllegalStateException("missing active argument frame");
        return frame;
    }

    /** Read an existing scalar alias without constructing an unobserved array. */
    public static RuntimeScalar getArgumentElement(Object frame, int index) {
        if (frame instanceof CallArguments staged) {
            RuntimeArray array = staged.materializedArgumentsIfPresent();
            if (array == null && staged.hasPlainScalarArguments()) {
                int normalized = index < 0 ? staged.size + index : index;
                if (normalized >= 0 && normalized < staged.size) {
                    return (RuntimeScalar) staged.values[normalized];
                }
            }
            return staged.toRuntimeArray().get(index);
        }
        return ((RuntimeArray) frame).get(index);
    }

    public static RuntimeScalar getArgumentElement(Object frame, RuntimeScalar index) {
        if (frame instanceof CallArguments staged && staged.materializedArgumentsIfPresent() == null
                && staged.hasPlainScalarArguments() && index != null
                && index.getClass() == RuntimeScalar.class && index.type == INTEGER) {
            int value = index.getInt();
            int normalized = value < 0 ? staged.size + value : value;
            if (normalized >= 0 && normalized < staged.size) {
                return (RuntimeScalar) staged.values[normalized];
            }
        }
        RuntimeArray array = frame instanceof CallArguments staged
                ? staged.toRuntimeArray() : (RuntimeArray) frame;
        return array.get(index);
    }

    /**
     * Return the current call frame's argument array for {@code goto &sub}.
     *
     * <p>A {@code local *_} performed by this call frame replaces its argument
     * array for a tail call. An underscore glob localized by an outer frame
     * (as File::Find does) must not replace a nested call's arguments.</p>
     */
    public static RuntimeArray getGotoArgs(RuntimeArray lexicalArgs, String packageName) {
        RuntimeArray localized = RuntimeGlob.localizedUnderscoreArrayForCurrentCall();
        if (localized != null) return localized;
        return lexicalArgs;
    }

    public static java.util.List<RuntimeArray> snapshotArgsStack() {
        return new java.util.ArrayList<>(argsStack());
    }

    /**
     * Whether a hash-slot reference is also held by an active user call frame
     * outside the B::SV::REFCNT probe that is asking about it.
     */
    public static boolean hasUncountedActiveHashArgumentOwner(RuntimeBase referent) {
        if (referent == null || PerlRuntime.currentOrNull() == null) return false;
        int depth = 0;
        for (RuntimeArray activeArgs : argsStack()) {
            RuntimeCode activeCode = getActiveCodeAt(depth++);
            if (activeCode == null || activeCode.packageName == null
                    || "B".equals(activeCode.packageName)
                    || activeCode.packageName.startsWith("B::")
                    || "Internals".equals(activeCode.packageName)) {
                continue;
            }
            RuntimeCode innerCode = getActiveCodeAt(depth - 2);
            if (innerCode != null && "B::SV".equals(innerCode.packageName)
                    && "REFCNT".equals(innerCode.subName)) {
                // The helper's own @_ is the value being queried. It is not a
                // second Perl owner; only an outer user frame can add one.
                continue;
            }
            for (int index = 0; index < activeArgs.elements.size(); index++) {
                RuntimeScalar argument = activeArgs.elements.get(index);
                if (argument == null || argument.value != referent
                        || (argument.type & RuntimeScalarType.REFERENCE_BIT) == 0
                        || WeakRefRegistry.isweak(argument)
                        || !(argument.getContainerOwner() instanceof RuntimeHash)) {
                    continue;
                }
                if (index == 0 && "DESTROY".equals(activeCode.subName)) continue;
                return true;
            }
        }
        return false;
    }

    /** Return the active call's live @_ array at the given stack depth. */
    public static RuntimeArray getActiveArgsAt(int depth) {
        return argsStack().getAt(depth);
    }

    /** Resolve {@code __CLASS__} from the active method or constructor invocant. */
    public static RuntimeScalar currentClassName() {
        java.util.List<java.util.List<RuntimeScalar>> pristineArgs = snapshotPristineArgsStack();
        if (!pristineArgs.isEmpty() && !pristineArgs.getFirst().isEmpty()) {
            RuntimeScalar invocant = pristineArgs.getFirst().getFirst();
            while (invocant.type == RuntimeScalarType.READONLY_SCALAR) {
                invocant = (RuntimeScalar) invocant.value;
            }
            if (RuntimeScalarType.isReference(invocant)
                    && invocant.value instanceof RuntimeBase referent
                    && referent.blessId != 0) {
                String className = NameNormalizer.getBlessStr(referent.blessId);
                if (className != null) return new RuntimeScalar(className);
            }
            if (invocant.isString() && invocant.getDefinedBoolean()) {
                return new RuntimeScalar(invocant.toString());
            }
        }
        RuntimeCode activeCode = getActiveCodeAt(0);
        return new RuntimeScalar(activeCode != null && activeCode.declaringClass != null
                ? activeCode.declaringClass : "");
    }

    /**
     * Snapshot the original arguments of active calls before @_ mutations.
     * A method commonly shifts its invocant into a lexical; retaining these
     * frame arguments keeps the owner ledger aligned while the method is
     * still executing.
     */
    public static java.util.List<java.util.List<RuntimeScalar>> snapshotPristineArgsStack() {
        java.util.List<java.util.List<RuntimeScalar>> snapshot = new java.util.ArrayList<>();
        for (java.util.List<RuntimeScalar> args : pristineArgsStack()) {
            snapshot.add(new java.util.ArrayList<>(args));
        }
        return snapshot;
    }

    public static int argsStackDepth() {
        return argsStack().size();
    }

    public static void pushActiveCode(RuntimeCode code) {
        PerlRuntime runtime = PerlRuntime.current();
        pushActiveCode(code, runtime.executionState());
    }

    private static void pushActiveCode(
            RuntimeCode code, ExecutionRuntimeState executionState) {
        RuntimeScalar callerPackage = executionState.currentCallerPackage;
        String previousPackage = callerPackage.toString();
        String callSitePackage = executionState.pendingCallerPackages.peek();
        if (callSitePackage == null) callSitePackage = previousPackage;
        CallerStack.CallerInfo directCallSite = executionState.pendingDirectCallSites.poll();
        executionState.activeCodeCallSites.push(directCallSite != null
                ? directCallSite
                : NO_ACTIVE_CALL_SITE);
        activeCodeStack(executionState).push(code);
        // Keep the live pad for every active CV. Besides Devel::LexAlias and
        // runtime regex sources, eval STRING in package DB must resolve the
        // debugged caller's lexicals rather than DB's own closure.
        ActiveLexicalFrame frame = (ActiveLexicalFrame) executionState.reusableActiveLexicalFrame;
        executionState.reusableActiveLexicalFrame = null;
        if (frame == null) {
            frame = new ActiveLexicalFrame(code, previousPackage, callSitePackage);
        } else {
            frame.rebind(code, previousPackage, callSitePackage);
        }
        activeLexicalFrames(executionState).push(frame);
        // Package statements inside a subroutine update this runtime tracker
        // for the active lexical scope. Seed it with the subroutine's own
        // package so calls made by that subroutine capture the right package,
        // even when the sub itself was invoked from another package.
        if (code.packageName != null && !code.packageName.isEmpty()) {
            callerPackage.setInternalPackageName(code.packageName);
        }
    }

    /** Current compiled subroutine package for builtins that need call-site scope. */
    public static String getActivePackageName() {
        RuntimeCode active = activeCodeStack().peek();
        return active == null ? null : active.packageName;
    }

    /** Return the package of the nearest active named Perl subroutine. */
    public static String getActiveNamedSubroutinePackage() {
        RuntimeCode previous = null;
        for (RuntimeCode active : activeCodeStack()) {
            if (isCompilerWrapperPair(active, previous)) {
                continue;
            }
            previous = active;
            if (active.isRegexCallbackPseudoBlock || active.isTryExpressionWrapper
                    || active.isBuiltin || active.subName == null || active.subName.isBlank()) {
                continue;
            }
            if (active.packageName != null && !active.packageName.isBlank()) {
                return active.packageName;
            }
        }
        return null;
    }

    public static String getActiveSymbolicCallPackage() {
        String packageName = getActiveNamedSubroutinePackage();
        if (packageName == null || packageName.isBlank()) {
            packageName = InterpreterState.currentPackage.get().toString();
        }
        return packageName == null || packageName.isBlank() ? "main" : packageName;
    }

    public static void popActiveCode(RuntimeCode code) {
        PerlRuntime runtime = PerlRuntime.current();
        popActiveCode(code, runtime.executionState(), runtime.lifecycleState);
    }

    private static void popActiveCode(
            RuntimeCode code, ExecutionRuntimeState executionState,
            LifecycleRuntimeState lifecycleState) {
        Deque<RuntimeCode> stack = activeCodeStack(executionState);
        Deque<ActiveLexicalFrame> frames = activeLexicalFrames(executionState);
        ActiveLexicalFrame retiredFrame = null;
        if (!frames.isEmpty() && frames.peek().code() == code) {
            retiredFrame = frames.pop();
            executionState.currentCallerPackage.setInternalPackageName(
                    retiredFrame.previousCallerPackage());
        } else {
            var iterator = frames.iterator();
            while (iterator.hasNext()) {
                ActiveLexicalFrame frame = iterator.next();
                if (frame.code() == code) {
                    iterator.remove();
                    retiredFrame = frame;
                    break;
                }
            }
        }
        boolean removedStackEntry = false;
        if (!stack.isEmpty() && stack.peek() == code) {
            RuntimeCode callerCode = null;
            if (stack.size() > 1) {
                Iterator<RuntimeCode> callerIterator = stack.iterator();
                callerIterator.next();
                callerCode = callerIterator.next();
            }
            MortalList.handoffTransientListAssignmentRhs(
                    lifecycleState, code, stack.size(), callerCode, stack.size() - 1);
            stack.pop();
            if (!executionState.activeCodeCallSites.isEmpty()) {
                executionState.activeCodeCallSites.pop();
            }
            removedStackEntry = true;
        } else {
            int index = 0;
            java.util.List<RuntimeCode> stackSnapshot = new java.util.ArrayList<>(stack);
            for (Iterator<RuntimeCode> iterator = stack.iterator(); iterator.hasNext();) {
                if (iterator.next() == code) {
                    int executionDepth = stack.size() - index;
                    RuntimeCode callerCode = index + 1 < stackSnapshot.size()
                            ? stackSnapshot.get(index + 1) : null;
                    MortalList.handoffTransientListAssignmentRhs(
                            lifecycleState, code, executionDepth, callerCode,
                            executionDepth - 1);
                    iterator.remove();
                    removeActiveCodeCallSiteAt(executionState, index);
                    removedStackEntry = true;
                    break;
                }
                index++;
            }
        }
        if (removedStackEntry) MortalList.frameExited(lifecycleState, stack.size());
        // Remove the stack entry while its ACTIVE_CODE slot still owns the CV.
        // Releasing the slot then becomes the final, authoritative lifecycle
        // boundary instead of relying on a second stack-membership check.
        if (removedStackEntry) code.finishActiveCodeOwnerRelease();
        if (retiredFrame != null) recycleActiveLexicalFrame(retiredFrame, executionState);
    }

    private static void removeActiveCodeCallSiteAt(
            ExecutionRuntimeState executionState, int frameIndex) {
        int index = 0;
        for (Iterator<CallerStack.CallerInfo> iterator =
                executionState.activeCodeCallSites.iterator(); iterator.hasNext();) {
            iterator.next();
            if (index++ == frameIndex) {
                iterator.remove();
                return;
            }
        }
    }

    private static void recycleActiveLexicalFrame(
            ActiveLexicalFrame frame, ExecutionRuntimeState executionState) {
        frame.clearForReuse();
        if (executionState.reusableActiveLexicalFrame == null) {
            executionState.reusableActiveLexicalFrame = frame;
        }
    }

    public static boolean isActiveCode(RuntimeCode code) {
        if (code == null) return false;
        for (RuntimeCode active : activeCodeStack()) {
            if (active == code) return true;
        }
        return false;
    }

    private boolean finalReleaseDeferredToActiveCode;
    /** A temporary closure cleanup requested capture retirement at its last owner boundary. */
    private boolean captureReleaseRequested;

    boolean hasActiveCodeOwner() {
        return ownerSlotCount(PerlOwnerSlot.Kind.ACTIVE_CODE) != 0;
    }

    /** Whether a current named package CODE slot still installs this CV. */
    public boolean hasStashCodeSlotOwner() {
        if (ownerSlotCount(PerlOwnerSlot.Kind.CODE_SLOT) == 0) return false;
        for (PerlOwnerSlot slot : codeSlotOwnerSlotsView()) {
            LifecycleHotPathDiagnostics.ownerSlotsVisited(1);
            if (!slot.isActive() || slot.kind() != PerlOwnerSlot.Kind.CODE_SLOT
                    || slot.referent() != this) continue;
            RuntimeScalar scalar = slot.countedScalarOwner();
            if (scalar != null && scalar.value == this && scalar.hasStashCodeSlotBinding()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether this CODE object still has a Perl owner that can use its pad.
     * Closure-capture cleanup uses this ledger instead of proving liveness by
     * walking the Java object graph.
     */
    boolean hasPerlOwnerForCapture() {
        return hasBasePerlOwnerForCapture()
                || (definitionAlias != null
                    ? definitionAlias.hasBasePerlOwnerForCaptureOtherThan(null)
                    : hasDefinitionAliasOwner());
    }

    private boolean hasBasePerlOwnerForCapture() {
        return refCount > 0
                || hasActiveCodeOwner()
                || hasCallTransferOwner()
                || hasOwnerSlots()
                || isConstantCv
                || constantValue != null;
    }

    /** Release an untracked CV's compiled ownership edges when its last Perl owner leaves. */
    void releasePadConstantsForUntrackedOwnerSlot() {
        // The compatibility count can outlive the scalar slot that contributed
        // it. Once a slot release reaches this point, capture liveness comes
        // from the remaining owner identities and non-scalar CODE roots.
        if (PerlRuntime.currentOrNull() == null
                || (padConstantOwnerSlots.isEmpty()
                    && codeTemplateOwnerSlots.isEmpty()
                    && compiledDirectCallSiteOwners.isEmpty())
                || hasPerlOwnerForCaptureOtherThan(null)) {
            return;
        }
        clearPadConstantWeakRefs();
    }

    /** Whether a Perl owner other than one scalar slot still needs this CV's captures. */
    public boolean hasPerlOwnerForCaptureOtherThan(PerlOwnerSlot excludedOwner) {
        // Do not use refCount here: this release path handles CODE objects
        // whose compatibility count can remain positive after their last
        // real scalar owner has gone away.
        return hasBasePerlOwnerForCaptureOtherThan(excludedOwner)
                || (definitionAlias != null
                    ? definitionAlias.hasBasePerlOwnerForCaptureOtherThan(excludedOwner)
                    : hasDefinitionAliasOwner());
    }

    private boolean hasBasePerlOwnerForCaptureOtherThan(PerlOwnerSlot excludedOwner) {
        return hasStashCodeSlotOwner()
                || hasActiveCodeOwner()
                || hasCallTransferOwner()
                || hasCurrentPerlOwnerSlotsOtherThan(excludedOwner)
                || (PerlRuntime.currentOrNull() != null && SpecialBlock.hasPendingEndBlock(this))
                || isConstantCv
                || constantValue != null;
    }

    private boolean hasDefinitionAliasOwner() {
        synchronized (definitionAliases) {
            definitionAliases.removeIf(reference -> reference.get() == null);
            for (WeakReference<RuntimeCode> reference : definitionAliases) {
                RuntimeCode alias = reference.get();
                if (alias != null && alias.hasBasePerlOwnerForCaptureOtherThan(null)) return true;
            }
        }
        return false;
    }

    private boolean hasCurrentPerlOwnerSlotsOtherThan(PerlOwnerSlot excludedOwner) {
        for (PerlOwnerSlot slot : ownerSlotArraySnapshot()) {
            if (slot == excludedOwner || !slot.isActive()) continue;
            if (slot.kind() == PerlOwnerSlot.Kind.UNTRACKED_REFERENCE) {
                RuntimeScalar owner = slot.untrackedScalarOwner();
                // A live argument or return transfer is still a Perl owner
                // of this CV. Its exact owner slot is released at the transfer
                // boundary, so it can safely keep the pad and direct-call
                // targets alive until then.
                if (owner != null && owner.hasLiveCurrentStrongValueSlot()
                        && !WeakRefRegistry.isweak(owner)
                        && (owner.type & RuntimeScalarType.REFERENCE_BIT) != 0
                        && owner.value == this) return true;
            } else if (slot.kind() == PerlOwnerSlot.Kind.SCALAR_CELL) {
                RuntimeScalar owner = slot.countedScalarOwner();
                if (owner != null
                        && (owner.isCurrentCountedScalarOwner(this, slot)
                            || owner.isUnregisteredCountedScalarCellOwner(this, slot))) {
                    return true;
                }
            } else if (DestroyDispatch.isCurrentPerlOwnerSlot(this, slot)) {
                return true;
            }
        }
        return false;
    }

    /** A removed stash slot requests final state cleanup at the last owner boundary. */
    void noteStashOwnerReleased() {
        if (perlLifecycleState() == RuntimeBase.PerlLifecycleState.DESTROYED
                || ownerSlotCount(PerlOwnerSlot.Kind.CODE_SLOT) != 0) return;
        deferFinalReleaseToActiveCode();
        finishActiveCodeOwnerRelease();
    }

    /**
     * Retire frame-temporary scalar cells that are the only direct holders of
     * this generated CV. The owner-slot back-reference is weak so ownership
     * metadata does not extend the scalar's lifetime.
     */
    public boolean releaseTemporaryCodeScalarOwners() {
        if (hasActiveCodeOwner()) return false;
        boolean released = false;
        for (PerlOwnerSlot ownerSlot : ownerSlotSnapshot()) {
            if (!ownerSlot.isActive()
                    || ownerSlot.kind() != PerlOwnerSlot.Kind.SCALAR_CELL
                    || ownerSlot.referent() != this) continue;
            RuntimeScalar owner = ownerSlot.countedScalarOwner();
            RuntimeArray ownedArgumentArray = owner != null
                    && owner.containerOwner instanceof RuntimeArray array
                    && array.elementsAliased && array.ownsElement(owner)
                    ? array : null;
            RuntimeArray borrowedArgumentArray = owner != null
                    && owner.containerOwner instanceof RuntimeArray array
                    && array.elementsAliased && !array.ownsElement(owner)
                    && array.containsElementCell(owner)
                    ? array : null;
            if (owner == null || owner.countedOwnerSlot() != ownerSlot
                    || owner.type != RuntimeScalarType.CODE || owner.value != this
                    || !owner.refCountOwned || owner.scopeExited
                    || owner.hasCodeSlotBinding()
                    || (owner.containerOwner != null && ownedArgumentArray == null
                        && borrowedArgumentArray == null)
                    || owner.localBindingExists || owner.isPackageGlobalRoot
                    || MyVarCleanupStack.isRegistered(owner)) continue;
            RuntimeScalar.scopeExitCleanup(owner);
            if (ownedArgumentArray != null) ownedArgumentArray.forgetOwnedAliasElement(owner);
            released = true;
        }
        return released;
    }

    /** Rebind shared capture identities when this wrapper becomes the Perl CV. */
    void rebindCaptureOwnerSlots() {
        if (capturedScalarOwnerSlots != null) {
            for (PerlOwnerSlot ownerSlot : capturedScalarOwnerSlots) {
                if (ownerSlot != null) ownerSlot.rebindCaptureOwner(this);
            }
        }
        if (capturedAggregateOwnerSlots != null) {
            for (PerlOwnerSlot ownerSlot : capturedAggregateOwnerSlots) {
                if (ownerSlot != null) ownerSlot.rebindCaptureOwner(this);
            }
        }
        rebindStateOwnerSlots(stateScalarOwnerSlots);
        rebindStateOwnerSlots(stateArrayOwnerSlots);
        rebindStateOwnerSlots(stateHashOwnerSlots);
        rebindStateOwnerSlots(stateAggregateAliasOwnerSlots);
    }

    private void rebindStateOwnerSlots(Map<String, PerlOwnerSlot> ownerSlots) {
        for (PerlOwnerSlot ownerSlot : ownerSlots.values()) {
            if (ownerSlot != null) ownerSlot.rebindCaptureOwner(this);
        }
    }

    void deferFinalReleaseToActiveCode() {
        finalReleaseDeferredToActiveCode = true;
    }

    void finishActiveCodeOwnerRelease() {
        if (hasActiveCodeOwner()) return;
        releasePendingCaptureEdges();
        finishRequestedCaptureRelease();
        if (!finalReleaseDeferredToActiveCode) return;
        // CODE can reach refCount zero while a current Perl owner still
        // protects it. Recheck at each exact owner-release boundary; otherwise
        // closure captures could outlive their final owner.
        if (hasPerlOwnerForCaptureOtherThan(null) || SpecialBlock.hasPendingEndBlock(this)) return;
        finalReleaseDeferredToActiveCode = false;
        DestroyDispatch.callDestroyFromCountedOwner(this);
    }

    /** Request capture retirement for a temporary closure without consulting its count. */
    public void requestCaptureReleaseWhenUnowned() {
        if (capturedScalars == null && capturedAggregates == null) return;
        captureReleaseRequested = true;
        finishRequestedCaptureRelease();
    }

    private void finishRequestedCaptureRelease() {
        if (!captureReleaseRequested) return;
        if (!captureReleaseRequested
                || hasPerlOwnerForCaptureOtherThan(null)
                || SpecialBlock.hasPendingEndBlock(this)
                || hasPendingOwnerRelease()) {
            return;
        }
        captureReleaseRequested = false;
        releaseCaptures();
    }

    public static RuntimeCode getActiveCodeAt(int depth) {
        if (depth < 0) return null;
        int i = 0;
        for (RuntimeCode active : activeCodeStack()) {
            if (i++ == depth) {
                return active;
            }
        }
        return null;
    }

    /** Package at the active Perl call site, when a call frame has recorded it. */
    public static String getPendingCallerPackage() {
        return PerlRuntime.current().executionState().pendingCallerPackages.peek();
    }

    /** Number of Perl code frames currently executing on this thread. */
    static int currentExecutionDepth() {
        return activeCodeStack().size();
    }

    /** Whether the active Perl frame is the file-level main block. */
    static boolean isCurrentExecutionTopLevel() {
        RuntimeCode active = getActiveCodeAt(0);
        return active == null || (activeCodeStack().size() <= 1
                && "main".equals(active.packageName)
                && (active.subName == null || active.subName.isBlank()
                    || "<anonymous>".equals(active.subName)));
    }

    /** Whether the current Perl call originates in a file-scope code block. */
    public static boolean isCurrentFileScope() {
        RuntimeCode active = getActiveCodeAt(0);
        boolean anonymousActiveCode = active != null
                && (active.subName == null || active.subName.isBlank()
                    || "<anonymous>".equals(active.subName)
                    || "__ANON__".equals(active.subName));
        boolean activeFileCode = active == null || (activeCodeStack().size() <= 1
                && anonymousActiveCode);
        boolean beginFileCode = anonymousActiveCode
                && SpecialBlockParser.isExecutingBeginBlock();
        boolean beginCallSite = isExecutingBeginCallSite(0);
        return activeFileCode || beginFileCode || beginCallSite;
    }

    /** True when the current Perl call chain is executing a sort BLOCK comparator. */
    public static boolean hasActiveSortComparator() {
        for (RuntimeCode active : activeCodeStack()) {
            if (active.isSortComparator) return true;
        }
        for (boolean active : PerlRuntime.current().executionState().activeJvmSortComparators) {
            if (active) return true;
        }
        return PerlRuntime.current().executionState().activeSortComparatorInvocations > 0;
    }

    /**
     * Perl distinguishes a tail call written directly in a sort BLOCK from a
     * tail call made by a named subroutine invoked by that comparator.
     */
    public static PerlCompilerException sortTailCallError() {
        RuntimeCode source = getActiveCodeAt(0);
        boolean sourceIsSortComparator = source != null
                ? source.isSortComparator
                : Boolean.TRUE.equals(
                        PerlRuntime.current().executionState().activeJvmSortComparators.peek());
        String message = sourceIsSortComparator
                ? "Can't goto subroutine outside a subroutine"
                : "Can't goto subroutine from a sort sub";
        return new PerlCompilerException(message);
    }

    /** Diagnostic for a tail call written directly in a sort BLOCK. */
    public static PerlCompilerException sortTailCallOutsideError() {
        return new PerlCompilerException("Can't goto subroutine outside a subroutine");
    }

    /** Reject a tail call written directly in an active sort pseudo-block. */
    public static void checkSortTailCall() {
        if (isCurrentSortComparatorBlock()) {
            throw sortTailCallError();
        }
    }

    /** Enter/leave the dynamic extent in which sort invokes its comparator. */
    public static void enterSortComparatorInvocation() {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        state.activeSortComparatorInvocations++;
        state.sortComparatorFrameDepths.push(
                state.activeCodeStack.size() + state.activeJvmSortComparators.size());
    }

    public static void exitSortComparatorInvocation() {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        if (state.activeSortComparatorInvocations > 0) state.activeSortComparatorInvocations--;
        if (!state.sortComparatorFrameDepths.isEmpty()) state.sortComparatorFrameDepths.pop();
    }

    /**
     * Track a JVM-generated method's Perl-visible self reference. Generated
     * methods call each other directly and therefore do not enter the
     * interpreter's {@link #activeCodeStack()}.
     */
    public static void pushJvmSelfReference(RuntimeScalar selfReference) {
        if (selfReference != null) {
            PerlRuntime.current().executionState().activeJvmSelfReferences.push(selfReference);
        }
    }

    /** Push both pieces of generated-frame metadata with one runtime lookup. */
    public static void pushJvmFrame(RuntimeScalar selfReference, boolean comparator) {
        pushJvmFrame(PerlRuntime.current().executionState(), selfReference, comparator);
    }

    /** Ints recorded per generated frame in {@code activeJvmFrameSnapshots}. */
    static final int JVM_FRAME_SNAPSHOT_WIDTH = 3;

    /** Push generated-frame metadata through the state captured by its caller. */
    public static void pushJvmFrame(
            ExecutionRuntimeState state, RuntimeScalar selfReference, boolean comparator) {
        int[] snapshots = state.activeJvmFrameSnapshots;
        int offset = state.activeJvmFrameDepth * JVM_FRAME_SNAPSHOT_WIDTH;
        if (offset + JVM_FRAME_SNAPSHOT_WIDTH > snapshots.length) {
            snapshots = Arrays.copyOf(snapshots, snapshots.length * 2);
            state.activeJvmFrameSnapshots = snapshots;
        }
        snapshots[offset] = state.activeJvmSelfReferences.size();
        snapshots[offset + 1] = state.activeJvmSortComparators.size();
        snapshots[offset + 2] = MortalList.flushSuppressionMarkDepth();
        state.activeJvmFrameDepth++;
        if (selfReference != null) {
            state.activeJvmSelfReferences.push(selfReference);
        }
        state.activeJvmSortComparators.push(comparator);
    }

    /** Remove the matching JVM-generated method self reference on return. */
    public static void popJvmSelfReference(RuntimeScalar selfReference) {
        if (selfReference == null) return;
        Deque<RuntimeScalar> stack = PerlRuntime.current().executionState().activeJvmSelfReferences;
        if (!stack.isEmpty() && stack.peek() == selfReference) {
            stack.pop();
        } else {
            stack.removeFirstOccurrence(selfReference);
        }
    }

    /** Pop both pieces of generated-frame metadata with one runtime lookup. */
    public static void popJvmFrame(RuntimeScalar selfReference) {
        popJvmFrame(PerlRuntime.current().executionState(), selfReference);
    }

    /** Pop generated-frame metadata through the state captured by its caller. */
    public static void popJvmFrame(
            ExecutionRuntimeState state, RuntimeScalar selfReference) {
        if (state.activeJvmFrameDepth > 0) {
            int offset = --state.activeJvmFrameDepth * JVM_FRAME_SNAPSHOT_WIDTH;
            int[] snapshots = state.activeJvmFrameSnapshots;
            int flushSuppressionMarkDepth = snapshots[offset + 2];
            restoreJvmFrameMetadata(state, snapshots[offset], snapshots[offset + 1],
                    flushSuppressionMarkDepth, false);
            // A return can bypass a Java finally block that entered a local
            // suppression scope. Clear that leaked scope back to the caller's
            // suppression depth; never reassert a shallower or stale snapshot,
            // since a finally block may already have restored it.
            if (MortalList.flushSuppressionMarkDepth() > flushSuppressionMarkDepth) {
                MortalList.restoreFlushSuppression(flushSuppressionMarkDepth);
            }
            return;
        }
        if (selfReference != null) {
            Deque<RuntimeScalar> stack = state.activeJvmSelfReferences;
            if (!stack.isEmpty() && stack.peek() == selfReference) {
                stack.pop();
            } else {
                stack.removeFirstOccurrence(selfReference);
            }
        }
        Deque<Boolean> comparatorStack = state.activeJvmSortComparators;
        if (!comparatorStack.isEmpty()) comparatorStack.pop();
    }

    /** Number of live generated frames at a Perl exception boundary. */
    public static int jvmFrameDepth(ExecutionRuntimeState state) {
        return state.activeJvmFrameDepth;
    }

    /** Remove generated frames that escaped through a Perl eval/try catch. */
    public static void unwindJvmFramesToDepth(ExecutionRuntimeState state, int depth) {
        while (state.activeJvmFrameDepth > depth) {
            int offset = --state.activeJvmFrameDepth * JVM_FRAME_SNAPSHOT_WIDTH;
            int[] snapshots = state.activeJvmFrameSnapshots;
            restoreJvmFrameMetadata(state, snapshots[offset], snapshots[offset + 1],
                    snapshots[offset + 2], true);
        }
    }

    private static void restoreJvmFrameMetadata(
            ExecutionRuntimeState state, int selfDepth, int sortComparatorDepth,
            int flushSuppressionMarkDepth, boolean restoreFlushSuppression) {
        while (state.activeJvmSelfReferences.size() > selfDepth) {
            state.activeJvmSelfReferences.pop();
        }
        while (state.activeJvmSortComparators.size() > sortComparatorDepth) {
            state.activeJvmSortComparators.pop();
        }
        if (restoreFlushSuppression) {
            MortalList.restoreFlushSuppression(flushSuppressionMarkDepth);
        }
    }

    /** Track whether a JVM-generated frame is a sort BLOCK pseudo-block. */
    public static void pushJvmSortComparator(boolean comparator) {
        PerlRuntime.current().executionState().activeJvmSortComparators.push(comparator);
    }

    /** Pop the JVM sort pseudo-block state paired with method entry. */
    public static void popJvmSortComparator() {
        Deque<Boolean> stack = PerlRuntime.current().executionState().activeJvmSortComparators;
        if (!stack.isEmpty()) stack.pop();
    }

    /** The innermost JVM-generated Perl subroutine, if any. */
    public static RuntimeScalar getJvmSelfReference() {
        return PerlRuntime.current().executionState().activeJvmSelfReferences.peek();
    }

    /** True when an interpreter-owned Future::AsyncAwait frame is active. */
    public static boolean hasActiveFutureAsyncAwaitSub() {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        if (runtime == null) return false;
        for (RuntimeCode active : runtime.executionState().activeCodeStack) {
            if (active instanceof InterpretedCode interpreted
                    && interpreted.futureAsyncAwaitSub) {
                return true;
            }
        }
        return false;
    }

    public static boolean hasActiveCode() {
        return !activeCodeStack().isEmpty();
    }

    public static void enableLexicalAliasSupport() {
        PerlRuntime.current().runtimeCodeState().lexicalAliasSupportEnabled = true;
    }

    private static boolean sameLogicalCode(RuntimeCode left, RuntimeCode right) {
        if (left == right) return true;
        return left != null && left.__SUB__ != null && left.__SUB__.value == right
                || right != null && right.__SUB__ != null && right.__SUB__.value == left;
    }

    private static void registerActiveLexical(
            RuntimeCode code, String variableName, RuntimeBase cell) {
        PerlRuntime runtime = PerlRuntime.current();
        Deque<ActiveLexicalFrame> frames = activeLexicalFrames(runtime.executionState());
        ActiveLexicalFrame top = frames.peek();
        if (top != null && sameLogicalCode(top.code(), code)) {
            top.put(variableName, cell);
            return;
        }
        for (ActiveLexicalFrame frame : frames) {
            if (sameLogicalCode(frame.code(), code)) {
                frame.put(variableName, cell);
                return;
            }
        }
        // Lazy named-CV materialization and ithread adoption can execute a
        // runtime-owned CODE object while generated lexical initialization
        // still carries the logically equivalent template CODE reference.
        // The top frame is nevertheless the authoritative invocation whose
        // cell is being initialized. Without this fallback the child frame is
        // left empty and runtime regex source captures undef for outer cells.
        if (!frames.isEmpty()) {
            frames.peek().put(variableName, cell);
        }
    }

    public static RuntimeBase findActiveLexical(RuntimeCode code, String variableName) {
        PerlRuntime runtime = PerlRuntime.current();
        if (!runtime.runtimeCodeState().lexicalAliasSupportEnabled) return null;
        for (ActiveLexicalFrame frame : activeLexicalFrames(runtime.executionState())) {
            if (sameLogicalCode(frame.code(), code)) {
                RuntimeBase cell = frame.cells().get(variableName);
                if (cell != null) return cell;
            }
        }
        return null;
    }

    /** Find the Perl lexical name for a live cell, for value-specific diagnostics. */
    public static String findActiveLexicalName(RuntimeBase cell) {
        if (cell == null) return null;
        PerlRuntime runtime = PerlRuntime.current();
        for (ActiveLexicalFrame frame : activeLexicalFrames(runtime.executionState())) {
            for (Map.Entry<String, RuntimeBase> entry : frame.cells().entrySet()) {
                if (entry.getValue() == cell) return entry.getKey();
            }
        }
        return null;
    }

    /** Keep active eval pads aligned when the interpreter replaces a scalar cell. */
    public static void replaceActiveLexicalCell(RuntimeBase previous, RuntimeBase replacement) {
        if (previous == null || replacement == null || previous == replacement
                || PerlRuntime.currentOrNull() == null) return;
        PerlRuntime runtime = PerlRuntime.current();
        for (ActiveLexicalFrame frame : activeLexicalFrames(runtime.executionState())) {
            for (Map.Entry<String, RuntimeBase> entry
                    : new ArrayList<>(frame.cells().entrySet())) {
                if (entry.getValue() == previous) frame.put(entry.getKey(), replacement);
            }
        }
    }

    /** Return a stable snapshot of the live lexical cells for an active CV. */
    public static Map<String, RuntimeBase> snapshotActiveLexicals(RuntimeCode code) {
        if (code == null) return Collections.emptyMap();
        PerlRuntime runtime = PerlRuntime.current();
        for (ActiveLexicalFrame frame : activeLexicalFrames(runtime.executionState())) {
            if (sameLogicalCode(frame.code(), code)) {
                Map<String, RuntimeBase> snapshot = new LinkedHashMap<>(frame.cells());
                // Lexicals captured from an enclosing pad belong to this CV's
                // live Perl pad too, even when the generated JVM frame does
                // not materialize them as local register cells.
                if (code.closedOverVariables != null) {
                    code.closedOverVariables.forEach(snapshot::putIfAbsent);
                }
                return snapshot;
            }
        }
        return Collections.emptyMap();
    }

    /**
     * Return the lexical cells visible to the currently executing eval site.
     * Dynamic caller frames can reuse a lexical name without belonging to the
     * subroutine that compiled the eval, so they must not seed its lexical pad.
     */
    private static Map<String, RuntimeBase> snapshotEvalActiveLexicals() {
        RuntimeCode currentCode = getActiveCodeAt(0);
        return currentCode == null
                ? Collections.emptyMap()
                : snapshotActiveLexicals(currentCode);
    }

    /** Return the nearest active cell for each lexical name across call frames. */
    public static Map<String, RuntimeBase> snapshotAllActiveLexicals() {
        PerlRuntime runtime = PerlRuntime.current();
        Map<String, RuntimeBase> result = new LinkedHashMap<>();
        for (ActiveLexicalFrame frame : activeLexicalFrames(runtime.executionState())) {
            for (Map.Entry<String, RuntimeBase> entry : frame.cells().entrySet()) {
                result.putIfAbsent(entry.getKey(), entry.getValue());
            }
        }
        for (Map.Entry<String, RuntimeBase> entry
                : runtime.executionState().topLevelLexicals.entrySet()) {
            result.putIfAbsent(entry.getKey(), entry.getValue());
        }
        return result;
    }

    private static final class AggregateDeclaration extends WeakReference<RuntimeBase> {
        final String name;

        AggregateDeclaration(String name, RuntimeBase cell) {
            super(cell);
            this.name = name;
        }
    }

    /** Label the fresh default pad only when this declaration actually uses it. */
    public static RuntimeBase resolveFreshAggregateLexicalAlias(RuntimeBase fresh,
            RuntimeScalar codeRef, String name, int register) {
        RuntimeBase selected = resolveLexicalAlias(fresh, codeRef, name);
        recordFreshAggregateLexicalAlias(fresh, selected, name, register);
        return selected;
    }

    /**
     * Record the aggregate allocated for this name and register in the active frame.
     * An overridden pad belongs to the alias source and cannot provide this proof.
     */
    public static void recordFreshAggregateLexicalAlias(RuntimeBase fresh,
            RuntimeBase selected, String name, int register) {
        ActiveLexicalFrame frame = activeLexicalFrames(PerlRuntime.current().executionState()).peek();
        if (frame == null) return;
        if (fresh == selected && frame.cells().get(name) == selected) {
            if (frame.freshAggregateDeclarations == null) {
                frame.freshAggregateDeclarations = new HashMap<>();
            }
            // Exceptional exits can leave the declaration metadata until
            // this invocation ends. Keep no extra strong root for the cell.
            frame.freshAggregateDeclarations.put(register, new AggregateDeclaration(name, selected));
        } else if (frame.freshAggregateDeclarations != null) {
            frame.freshAggregateDeclarations.remove(register);
        }
    }

    /**
     * Consume proof for a generated scope exit. A reused register, displaced
     * lexical, or another lexical owner needs the ordinary cleanup guard.
     */
    static String takeOwnedAggregateDeclaration(RuntimeBase cell, int register) {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        if (runtime == null || register < 0) return null;
        ExecutionRuntimeState state = runtime.executionState();
        ActiveLexicalFrame frame = activeLexicalFrames(state).peek();
        if (frame == null || frame.freshAggregateDeclarations == null) return null;
        AggregateDeclaration declaration = frame.freshAggregateDeclarations.remove(register);
        if (declaration == null || !declaration.refersTo(cell)
                || frame.cells().get(declaration.name) != cell
                || state.registeredMyVarCounts.getOrDefault(cell, 0) != 1
                || cell.ownerSlotCount(PerlOwnerSlot.Kind.ACTIVE_LEXICAL) != 1) {
            return null;
        }
        return declaration.name;
    }

    static void releaseOwnedAggregateDeclaration(RuntimeBase cell, String name) {
        ActiveLexicalFrame frame = activeLexicalFrames(PerlRuntime.current().executionState()).peek();
        if (frame != null && frame.cells().get(name) == cell) frame.remove(name);
    }

    /** Return live top-level lexical cells without consulting subroutine pads. */
    public static Map<String, RuntimeBase> snapshotTopLevelLexicals() {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        Map<String, RuntimeBase> result = new LinkedHashMap<>();
        for (ActiveLexicalFrame frame : activeLexicalFrames(state)) {
            if (frame.code() == null || frame.code().subName == null
                    || frame.code().subName.isBlank()) {
                result.putAll(frame.cells());
            }
        }
        result.putAll(state.topLevelLexicals);
        return result;
    }

    /** Whether this exact lexical cell belongs to any currently active CV. */
    public static boolean isActiveLexicalCell(RuntimeBase cell) {
        if (cell == null) return false;
        PerlRuntime runtime = PerlRuntime.current();
        if (runtime.executionState().topLevelLexicals.containsValue(cell)) return true;
        for (ActiveLexicalFrame frame : activeLexicalFrames(runtime.executionState())) {
            for (RuntimeBase activeCell : frame.cells().values()) {
                if (activeCell == cell) return true;
            }
        }
        return false;
    }

    /** Whether an active lexical cell belongs to a caller of {@code currentCode}. */
    public static boolean isActiveLexicalCellInCallerFrame(
            RuntimeBase cell, RuntimeCode currentCode) {
        if (cell == null) return false;
        PerlRuntime runtime = PerlRuntime.current();
        ExecutionRuntimeState executionState = runtime.executionState();
        boolean skippedCurrentFrame = false;
        for (ActiveLexicalFrame frame : activeLexicalFrames(executionState)) {
            if (!skippedCurrentFrame && sameLogicalCode(frame.code(), currentCode)) {
                skippedCurrentFrame = true;
                continue;
            }
            boolean containsCell = false;
            for (RuntimeBase activeCell : frame.cells().values()) {
                if (executionState.countCallerLexicalVisits) executionState.callerLexicalVisits++;
                if (activeCell == cell) {
                    containsCell = true;
                    break;
                }
            }
            if (containsCell) return true;
        }
        boolean topLevelContainsCell;
        if (executionState.countCallerLexicalVisits) {
            topLevelContainsCell = false;
            for (RuntimeBase topLevelCell : executionState.topLevelLexicals.values()) {
                executionState.callerLexicalVisits++;
                if (java.util.Objects.equals(cell, topLevelCell)) {
                    topLevelContainsCell = true;
                    break;
                }
            }
        } else {
            topLevelContainsCell = executionState.topLevelLexicals.containsValue(cell);
        }
        if (topLevelContainsCell) {
            boolean currentIsTopLevel = currentCode != null
                    && "main".equals(currentCode.packageName)
                    && (currentCode.subName == null || currentCode.subName.isBlank()
                        || "<anonymous>".equals(currentCode.subName));
            return !currentIsTopLevel;
        }
        return false;
    }

    /** Bind a format's captured lexical to the currently executing pad frame. */
    public static void registerCurrentActiveLexical(String variableName, RuntimeBase cell) {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        Deque<ActiveLexicalFrame> frames = activeLexicalFrames(state);
        if (!frames.isEmpty() && variableName != null && cell != null) {
            frames.peek().put(variableName, cell);
        } else if (variableName != null && cell != null) {
            putTopLevelLexical(state, variableName, cell);
        }
    }

    /** Complete the common initialization path for a plain scalar {@code my}. */
    public static RuntimeScalar finishMyScalarInitialization(
            RuntimeBase currentSub, RuntimeScalar scalar, String variableName) {
        RuntimeScalar resolved = (RuntimeScalar) resolveLexicalAlias(
                currentSub, scalar, variableName);
        resolved.setLexicalDisplayName(variableName);
        registerCurrentActiveLexical(variableName, resolved);
        return resolved;
    }

    /** Backfill lexical owner identities when registration follows the first pad bind. */
    static void noteMyVarRegistered(RuntimeBase cell) {
        if (!(cell instanceof RuntimeArray || cell instanceof RuntimeHash
                || cell instanceof RuntimeScalar scalar && scalar.referencedByScalarReference)
                || PerlRuntime.currentOrNull() == null) return;
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        for (ActiveLexicalFrame frame : activeLexicalFrames(state)) {
            for (Map.Entry<String, RuntimeBase> entry : frame.cells().entrySet()) {
                if (entry.getValue() == cell) {
                    frame.retainLexicalOwner(entry.getKey(), cell);
                }
            }
        }
        for (Map.Entry<String, RuntimeBase> entry : state.topLevelLexicals.entrySet()) {
            if (entry.getValue() == cell) {
                retainTopLevelLexicalOwner(state, entry.getKey(), cell);
            }
        }
    }

    private static void putTopLevelLexical(
            ExecutionRuntimeState state, String variableName, RuntimeBase cell) {
        RuntimeBase previous = state.topLevelLexicals.put(variableName, cell);
        if (previous == cell) {
            retainTopLevelLexicalOwner(state, variableName, cell);
            return;
        }
        retainTopLevelLexicalOwner(state, variableName, cell);
    }

    private static void retainTopLevelLexicalOwner(
            ExecutionRuntimeState state, String variableName, RuntimeBase cell) {
        boolean lexicalOwner = isActiveLexicalOwnerCell(cell)
                && MyVarCleanupStack.isRegistered(cell);
        PerlOwnerSlot ownerSlot = state.topLevelLexicalOwnerSlots.get(variableName);
        if (!lexicalOwner) {
            if (ownerSlot != null) {
                state.topLevelLexicalOwnerSlots.remove(variableName, ownerSlot);
                ownerSlot.release();
            }
            return;
        }
        if (ownerSlot != null) {
            ownerSlot.acquireActiveLexicalIdentity(cell);
            return;
        }
        ownerSlot = new PerlOwnerSlot(PerlOwnerSlot.Kind.ACTIVE_LEXICAL);
        ownerSlot.acquireActiveLexicalIdentity(cell);
        state.topLevelLexicalOwnerSlots.put(variableName, ownerSlot);
    }

    private static boolean isActiveLexicalOwnerCell(RuntimeBase cell) {
        return cell instanceof RuntimeArray || cell instanceof RuntimeHash
                || cell instanceof RuntimeScalar scalar && scalar.referencedByScalarReference;
    }

    /** Release pad-map owner identities when a lexical cell leaves scope. */
    static boolean releaseActiveLexicalOwner(RuntimeBase cell) {
        if (!(cell instanceof RuntimeArray || cell instanceof RuntimeHash
                || cell instanceof RuntimeScalar scalar && scalar.referencedByScalarReference)
                || PerlRuntime.currentOrNull() == null) return false;
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        Deque<ActiveLexicalFrame> frames = activeLexicalFrames(state);
        ActiveLexicalFrame currentFrame = frames.peek();
        if (currentFrame != null && currentFrame.removeLexicalCell(cell) != 0) {
            return true;
        }
        String topLevelName = null;
        for (Map.Entry<String, RuntimeBase> entry : state.topLevelLexicals.entrySet()) {
            if (entry.getValue() == cell) {
                topLevelName = entry.getKey();
                break;
            }
        }
        if (topLevelName == null) return false;
        state.topLevelLexicals.remove(topLevelName);
        PerlOwnerSlot ownerSlot = state.topLevelLexicalOwnerSlots.remove(topLevelName);
        if (ownerSlot != null) {
            ownerSlot.release();
            return true;
        }
        return false;
    }

    /** Release every pad name for a cell after its final lexical registration leaves. */
    static int releaseAllActiveLexicalOwners(RuntimeBase cell) {
        if (!(cell instanceof RuntimeArray || cell instanceof RuntimeHash
                || cell instanceof RuntimeScalar scalar && scalar.referencedByScalarReference)
                || PerlRuntime.currentOrNull() == null) return 0;
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        int removed = 0;
        for (ActiveLexicalFrame frame : activeLexicalFrames(state)) {
            removed += frame.removeAllLexicalCells(cell);
        }
        List<String> topLevelNames = null;
        for (Map.Entry<String, RuntimeBase> entry : state.topLevelLexicals.entrySet()) {
            if (entry.getValue() != cell) continue;
            if (topLevelNames == null) topLevelNames = new ArrayList<>(2);
            topLevelNames.add(entry.getKey());
        }
        if (topLevelNames != null) {
            for (String name : topLevelNames) {
                state.topLevelLexicals.remove(name);
                PerlOwnerSlot ownerSlot = state.topLevelLexicalOwnerSlots.remove(name);
                if (ownerSlot != null) ownerSlot.release();
                removed++;
            }
        }
        return removed;
    }


    /**
     * Select eval STRING captures for Perl's package-DB rule. An eval run by
     * a DB subroutine is evaluated in the lexical pad of the code being
     * debugged (its active caller), not in DB's definition-time closure.
     */
    public static Object[] selectDbEvalRuntimeValues(Object[] runtimeValues,
                                                     String[] capturedEnv,
                                                     String evalPackage) {
        if (!"DB".equals(evalPackage) || capturedEnv == null || runtimeValues == null) {
            return runtimeValues;
        }
        RuntimeCode caller = getActiveCodeAtCallerFrame(1);
        Map<String, RuntimeBase> callerLexicals = snapshotActiveLexicals(caller);
        if (callerLexicals.isEmpty()) return runtimeValues;

        Object[] selected = runtimeValues.clone();
        for (int i = 3; i < capturedEnv.length; i++) {
            RuntimeBase callerCell = callerLexicals.get(capturedEnv[i]);
            int valueIndex = i - 3;
            if (callerCell != null && valueIndex < selected.length) {
                selected[valueIndex] = callerCell;
            }
        }
        return selected;
    }

    /** Fill eval captures that are materialized only in the active lexical pad. */
    private static Object[] mergeActiveLexicalsIntoEvalValues(
            Object[] runtimeValues, String[] capturedEnv,
            Map<String, RuntimeBase> activeLexicals) {
        if (runtimeValues == null || capturedEnv == null || activeLexicals == null
                || activeLexicals.isEmpty()) return runtimeValues;
        Object[] merged = runtimeValues.clone();
        for (int envIndex = 3; envIndex < capturedEnv.length; envIndex++) {
            int runtimeIndex = envIndex - 3;
            String name = capturedEnv[envIndex];
            RuntimeBase activeCell = name == null ? null : activeLexicals.get(name);
            if (activeCell != null && runtimeIndex < merged.length) {
                merged[runtimeIndex] = activeCell;
            }
        }
        return merged;
    }

    /** Return the active caller pad for an eval lexically compiled in package DB. */
    public static Map<String, RuntimeBase> getDbEvalCallerLexicals(String evalPackage) {
        if (!"DB".equals(evalPackage)) return Collections.emptyMap();
        return snapshotActiveLexicals(getActiveCodeAtCallerFrame(1));
    }

    /**
     * Get the caller's @_ array (one level up from current).
     * Used by Java-implemented functions (like List::Util::any) that need to pass
     * the outer Perl subroutine's @_ to code blocks.
     * 
     * When a Java method is called via RuntimeCode.apply(), its @_ is pushed onto the stack.
     * To get the @_ from the Perl subroutine that called this Java method, we need to look
     * one level deeper in the stack.
     *
     * @return The caller's @_ array, or null if not available
     */
    public static RuntimeArray getCallerArgs() {
        return argsStack().getAt(1);
    }

    /**
     * Push @_ onto the args stack when entering a subroutine.
     * Public so BytecodeInterpreter can use it when calling InterpretedCode directly.
     */
    public static void pushArgs(RuntimeArray args) {
        pushArgs(args, true, false);
    }

    /** Push the current caller's argument frame for a map/grep block invocation. */
    public static void pushMapGrepBlockArgs(RuntimeArray args) {
        pushArgs(args, true, true);
    }

    private static void pushArgs(RuntimeArray args, boolean snapshotRequired,
            boolean shareCurrentArgumentFrame) {
        pushArgs(args, snapshotRequired, shareCurrentArgumentFrame,
                PerlRuntime.current().executionState());
    }

    private static void pushArgs(
            RuntimeArray args, boolean snapshotRequired, boolean shareCurrentArgumentFrame,
            ExecutionRuntimeState executionState) {
        Objects.requireNonNull(args, "args");
        TailCallArgumentOwners tailCallOwners = null;
        List<RuntimeScalar.ArgumentAliasOwner> argumentOwners = new ArrayList<>();
        List<ArgumentContainerOwner> containerOwners = new ArrayList<>();
        boolean argsPushed = false;
        boolean aliasOwnersPushed = false;
        boolean containerOwnersPushed = false;
        boolean pristineArgsPushed = false;
        if (!executionState.pendingTailCallArgumentOwners.isEmpty()) {
            TailCallArgumentOwners pending =
                    executionState.pendingTailCallArgumentOwners.peek();
            if (pending.matches(args)) {
                tailCallOwners = executionState.pendingTailCallArgumentOwners.pop();
            }
        }
        try {
            // Some runtime operators invoke a block repeatedly with the
            // caller's exact @_ array. Its active frame already retains every
            // cell and referent for this synchronous invocation, so adding a
            // second owner frame would repeat an O(n) scan on each iteration.
            boolean borrowedCurrentArguments = tailCallOwners == null
                    && shareCurrentArgumentFrame
                    && !executionState.argsStack.isEmpty()
                    && executionState.argsStack.peek() == args
                    && !executionState.pristineArgsStack.isEmpty();
            if (borrowedCurrentArguments) {
                // A map/grep block shares its containing sub's @_ in Perl. The
                // active frame already owns those cells, so keep that frame
                // visible instead of pushing a duplicate argument/owner frame.
                executionState.inheritedArgumentFrames.push(true);
                return;
            }
            if (tailCallOwners == null) {
                retainArgumentAliasOwners(args, argumentOwners);
            } else {
                argumentOwners.addAll(tailCallOwners.takeMatching(args));
                retainMissingArgumentAliasOwners(args, argumentOwners);
            }
            List<ArgumentContainerOwner> stagedContainerOwners =
                    takeStagedArgumentContainerOwners(args, executionState);
            if (stagedContainerOwners != null) {
                containerOwners = stagedContainerOwners;
            } else {
                retainArgumentContainerOwners(args, containerOwners);
            }
            // Snapshot the args list so @DB::args stays pristine even if the
            // sub later shifts/pops from @_.
            List<RuntimeScalar> pristineArguments = args.elements.isEmpty()
                            ? EMPTY_ARGUMENT_SNAPSHOT
                            : snapshotRequired
                                    ? ArgumentSnapshot.copyOf(args.elements)
                                    : args.elements;
            if (tailCallOwners != null) tailCallOwners.releaseRemaining();

            executionState.argsStack.push(args);
            argsPushed = true;
            executionState.argumentAliasOwnerFrames.push(argumentOwners);
            aliasOwnersPushed = true;
            executionState.argumentContainerOwnerFrames.push(containerOwners);
            containerOwnersPushed = true;
            executionState.pristineArgsStack.push(pristineArguments);
            pristineArgsPushed = true;
            executionState.inheritedArgumentFrames.push(false);
        } catch (Throwable setupFailure) {
            Throwable failure = setupFailure;
            if (pristineArgsPushed) popPristineArgs(executionState);
            if (containerOwnersPushed) executionState.argumentContainerOwnerFrames.pop();
            if (aliasOwnersPushed) executionState.argumentAliasOwnerFrames.pop();
            if (argsPushed) executionState.argsStack.pop();
            failure = releaseArgumentAliasOwners(argumentOwners, failure);
            failure = releaseArgumentContainerOwners(containerOwners, failure);
            if (tailCallOwners != null) {
                failure = attemptCleanup(failure, tailCallOwners::releaseRemaining);
            }
            rethrowCleanupFailure(failure);
        }
    }

    private static void pushStagedArgs(CallArguments staged, ExecutionRuntimeState state) {
        ArgumentSnapshot original = new ArgumentSnapshot(staged.size);
        // Frames on the alias stack are only searched, trimmed and released,
        // so a call that retains no alias of its own can share an empty list.
        List<RuntimeScalar.ArgumentAliasOwner> aliases = List.of();
        List<ArgumentContainerOwner> containers = null;
        boolean argsPushed = false, aliasesPushed = false, containersPushed = false;
        boolean pristinePushed = false;
        try {
            for (int i = 0; i < staged.size; i++) {
                RuntimeScalar scalar = (RuntimeScalar) staged.values[i];
                original.addOriginal(scalar);
                boolean knownPersistent = i < Integer.SIZE
                        && (staged.persistentCellMask & (1 << i)) != 0;
                if (!staged.holdsStrongArgumentAlias(scalar)
                        && (knownPersistent || hasPersistentArgumentCell(scalar))) {
                    if (aliases.isEmpty()) aliases = new ArrayList<>(staged.size);
                    aliases.add(scalar.retainArgumentAliasOwner());
                }
            }
            containers = staged.transferStagedContainerOwners();
            state.argsStack.pushStaged(staged);
            argsPushed = true;
            state.argumentAliasOwnerFrames.push(aliases);
            aliasesPushed = true;
            state.argumentContainerOwnerFrames.push(containers);
            containersPushed = true;
            state.pristineArgsStack.push(original.isEmpty() ? EMPTY_ARGUMENT_SNAPSHOT : original);
            pristinePushed = true;
            state.inheritedArgumentFrames.push(false);
        } catch (Throwable failure) {
            if (pristinePushed) popPristineArgs(state);
            if (containersPushed) state.argumentContainerOwnerFrames.pop();
            if (aliasesPushed) state.argumentAliasOwnerFrames.pop();
            if (argsPushed) state.argsStack.popIfMaterialized();
            Throwable pending = releaseArgumentAliasOwners(aliases, failure);
            if (containers != null) pending = releaseArgumentContainerOwners(containers, pending);
            rethrowCleanupFailure(pending);
        }
    }

    private static void retainArgumentAliasOwners(
            RuntimeArray args, List<RuntimeScalar.ArgumentAliasOwner> owners) {
        for (RuntimeScalar scalar : args.elements) {
            if (scalar == null || !hasPersistentArgumentCell(scalar)) continue;
            owners.add(scalar.retainArgumentAliasOwner());
        }
    }

    /** A copy of one frame's arguments; each instance is pushed for a single frame. */
    private static final class ArgumentSnapshot extends ArrayList<RuntimeScalar>
            implements IdentityTokenMap.TokenKey {
        private final boolean wide;
        private boolean originalMembership = true;
        private RuntimeScalar firstMortalArgument;
        private Set<RuntimeScalar> otherMortalArguments;
        private int identityToken;

        @Override
        public int identityToken() {
            int token = identityToken;
            if (token == 0) identityToken = token = IdentityTokenMap.newKeyToken();
            return token;
        }

        ArgumentSnapshot(int capacity) {
            super(capacity);
            wide = capacity > SMALL_ARGUMENT_FRAME;
        }

        private ArgumentSnapshot(List<RuntimeScalar> shortArguments) {
            super(shortArguments);
            wide = false;
            originalMembership = size() <= SMALL_ARGUMENT_FRAME;
        }

        static ArgumentSnapshot copyOf(List<RuntimeScalar> arguments) {
            if (arguments.size() <= SMALL_ARGUMENT_FRAME) return new ArgumentSnapshot(arguments);
            ArgumentSnapshot snapshot = new ArgumentSnapshot(arguments.size());
            for (RuntimeScalar argument : arguments) snapshot.addOriginal(argument);
            return snapshot;
        }

        void addOriginal(RuntimeScalar argument) {
            super.add(argument);
            // Becoming a mortal return snapshot requires creating a fresh scalar.
            // Ordinary cells published in this frame can never acquire that flag.
            if (!wide || argument == null || !argument.hasMortalReturnSnapshot()) return;
            if (firstMortalArgument == null) {
                firstMortalArgument = argument;
            } else if (firstMortalArgument != argument) {
                if (otherMortalArguments == null) {
                    otherMortalArguments = Collections.newSetFromMap(new IdentityHashMap<>());
                }
                otherMortalArguments.add(argument);
            }
        }

        boolean containsOriginalMortal(RuntimeScalar scalar) {
            if (wide) {
                return firstMortalArgument == scalar || (otherMortalArguments != null
                        && otherMortalArguments.contains(scalar));
            }
            // Avoid allocating an index for an originally short argument list.
            for (int i = 0, count = size(); i < count; i++) {
                if (get(i) == scalar) return true;
            }
            return false;
        }

        private void invalidateOriginalMembership() {
            originalMembership = false;
            firstMortalArgument = null;
            otherMortalArguments = null;
        }

        @Override
        public RuntimeScalar set(int index, RuntimeScalar value) {
            invalidateOriginalMembership();
            return super.set(index, value);
        }

        @Override
        public boolean add(RuntimeScalar value) {
            invalidateOriginalMembership();
            return super.add(value);
        }

        @Override
        public void add(int index, RuntimeScalar value) {
            invalidateOriginalMembership();
            super.add(index, value);
        }

        @Override
        public boolean addAll(Collection<? extends RuntimeScalar> values) {
            invalidateOriginalMembership();
            return super.addAll(values);
        }

        @Override
        public boolean addAll(int index, Collection<? extends RuntimeScalar> values) {
            invalidateOriginalMembership();
            return super.addAll(index, values);
        }

        @Override
        public RuntimeScalar remove(int index) {
            invalidateOriginalMembership();
            return super.remove(index);
        }

        @Override
        public boolean remove(Object value) {
            invalidateOriginalMembership();
            return super.remove(value);
        }

        @Override
        public RuntimeScalar removeFirst() {
            invalidateOriginalMembership();
            return super.removeFirst();
        }

        @Override
        public RuntimeScalar removeLast() {
            invalidateOriginalMembership();
            return super.removeLast();
        }

        @Override
        public void clear() {
            invalidateOriginalMembership();
            super.clear();
        }

        @Override
        public boolean removeAll(Collection<?> values) {
            invalidateOriginalMembership();
            return super.removeAll(values);
        }

        @Override
        public boolean retainAll(Collection<?> values) {
            invalidateOriginalMembership();
            return super.retainAll(values);
        }

        @Override
        public boolean removeIf(java.util.function.Predicate<? super RuntimeScalar> filter) {
            invalidateOriginalMembership();
            return super.removeIf(filter);
        }

        @Override
        public void replaceAll(java.util.function.UnaryOperator<RuntimeScalar> transform) {
            invalidateOriginalMembership();
            super.replaceAll(transform);
        }

        @Override
        public void sort(Comparator<? super RuntimeScalar> comparator) {
            invalidateOriginalMembership();
            super.sort(comparator);
        }

        @Override
        public List<RuntimeScalar> subList(int fromIndex, int toIndex) {
            // ArrayList's view can change a cell without calling the root setter.
            invalidateOriginalMembership();
            return super.subList(fromIndex, toIndex);
        }
    }

    private static void popPristineArgs(ExecutionRuntimeState executionState) {
        popPristineArgs(executionState, null);
    }

    /**
     * @param exitedArgs the argument array popped with this frame, when known
     */
    private static void popPristineArgs(
            ExecutionRuntimeState executionState, RuntimeArray exitedArgs) {
        Deque<List<RuntimeScalar>> stack = executionState.pristineArgsStack;
        if (stack.isEmpty()) return;
        List<RuntimeScalar> frame = stack.pop();
        // An index is built only when argument identity is queried. Without
        // one there is nothing to retire, even if the same frame is active
        // elsewhere on the stack (as with the shared empty snapshot).
        if (executionState.pristineArgsIdentityIndex.isEmpty()
                || !executionState.pristineArgsIdentityIndex.containsKey(frame)) return;
        // A snapshot is created for exactly one frame, and a live element
        // list is pushed only together with its array, so the list can be
        // active further down only while that array is on another frame.
        boolean stillActive = false;
        boolean exitedArrayInactive = exitedArgs != null && exitedArgs.elements == frame
                && !exitedArgs.threadShared
                && !isArgumentArrayActive(exitedArgs, executionState);
        if (!(frame instanceof ArgumentSnapshot) && !exitedArrayInactive) {
            for (List<RuntimeScalar> activeFrame : stack) {
                if (activeFrame == frame) {
                    stillActive = true;
                    break;
                }
            }
        }
        if (!stillActive) executionState.pristineArgsIdentityIndex.remove(frame);
    }

    private static boolean holdsStrongArgumentValue(RuntimeScalar scalar) {
        return scalar != null
                && (((scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0)
                    || scalar.type == RuntimeScalarType.GLOB
                    || scalar.type == RuntimeScalarType.CODE)
                && scalar.value instanceof RuntimeBase
                && !WeakRefRegistry.isweak(scalar);
    }

    private static void retainMissingArgumentAliasOwners(
            RuntimeArray args, List<RuntimeScalar.ArgumentAliasOwner> adopted) {
        java.util.IdentityHashMap<RuntimeScalar, Integer> adoptedCounts =
                new java.util.IdentityHashMap<>();
        for (RuntimeScalar.ArgumentAliasOwner owner : adopted) {
            adoptedCounts.merge(owner.scalar(), 1, Integer::sum);
        }
        for (RuntimeScalar scalar : args.elements) {
            if (scalar == null || (!hasPersistentArgumentCell(scalar)
                    && !holdsStrongArgumentValue(scalar))) continue;
            int count = adoptedCounts.getOrDefault(scalar, 0);
            if (count > 0) {
                adoptedCounts.put(scalar, count - 1);
            } else {
                adopted.add(scalar.retainArgumentAliasOwner());
            }
        }
    }

    /** Detach current {@code @_} value owners before source-frame cleanup. */
    static TailCallArgumentOwners takeTailCallArgumentOwners(RuntimeArray args) {
        if (args == null || PerlRuntime.currentOrNull() == null) {
            return new TailCallArgumentOwners(args, List.of());
        }
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        if (state.argsStack.isEmpty() || state.argumentAliasOwnerFrames.isEmpty()) {
            return new TailCallArgumentOwners(args, List.of());
        }
        ArrayList<RuntimeScalar.ArgumentAliasOwner> transferred = new ArrayList<>();
        List<RuntimeScalar.ArgumentAliasOwner> frame = state.argumentAliasOwnerFrames.peek();
        for (java.util.Iterator<RuntimeScalar.ArgumentAliasOwner> it = frame.iterator();
                it.hasNext();) {
            RuntimeScalar.ArgumentAliasOwner owner = it.next();
            if (args.elements.stream().anyMatch(owner::matches)) {
                transferred.add(owner);
                it.remove();
            }
        }
        for (RuntimeScalar scalar : args.elements) {
            if (scalar == null || !holdsStrongArgumentValue(scalar)
                    || transferred.stream().anyMatch(owner -> owner.matches(scalar))) continue;
            // A transient reference argument may not have received an alias
            // identity at ordinary call entry. Establish the handoff owner
            // while the source @_ cell is still active so its mortal release
            // cannot run before the replacement frame adopts the cell.
            transferred.add(scalar.retainArgumentAliasOwner());
        }
        return new TailCallArgumentOwners(args, transferred);
    }

    private static void releaseExitedArgumentArrayContainerOwners(
            RuntimeArray args, ExecutionRuntimeState executionState) {
        if (args == null || args.threadShared
                || isArgumentArrayActive(args, executionState)
                || args.hasPerlStrongOwner()) {
            return;
        }
        Throwable failure = attemptCleanup(null,
                () -> refreshUntrackedCellsAfterContainerTransfer(args));
        for (RuntimeScalar scalar : new ArrayList<>(args.elements)) {
            if (scalar != null) {
                failure = attemptCleanup(failure, () -> scalar.releaseContainerOwner(args));
            }
        }
        rethrowCleanupFailure(failure);
    }

    /** Check membership without walking the active stack for staged arrays. */
    private static boolean isArgumentArrayActive(
            RuntimeArray args, ExecutionRuntimeState executionState) {
        if (args.argumentFramesTracked) return args.activeArgumentFrames > 0;
        CallArguments stagingFrame = args.stagingCallFrame;
        if (stagingFrame != null && stagingFrame.ownerState == executionState
                && stagingFrame.materializedArguments == args) {
            return stagingFrame.argumentStackEntries > 0;
        }
        return executionState.argsStack.contains(args);
    }

    private static List<ArgumentContainerOwner> takeStagedArgumentContainerOwners(
            RuntimeArray args, ExecutionRuntimeState executionState) {
        // Only the staging frame that materialized this array can hold its
        // container owners, so no search through the active frames is needed.
        CallArguments frame = args.stagingCallFrame;
        if (frame == null || !frame.registered || frame.ownerState != executionState) return null;
        return frame.transferArgumentContainerOwners(args);
    }

    private static void retainArgumentContainerOwners(
            RuntimeArray args, List<ArgumentContainerOwner> owners) {
        for (RuntimeScalar scalar : args.elements) {
            if (scalar == null) continue;
            if (argumentAliasMagicProxy(scalar) == null) {
                RuntimeBase container = argumentAliasContainer(scalar);
                // The frame being entered keeps its own argument array on
                // the argument stack until it exits, so a cell whose container
                // is that array needs no second owner for the same lifetime.
                if (container == args || lastOwnerHolds(owners, container)) continue;
            }
            ArgumentContainerOwner owner = retainArgumentContainerOwner(scalar);
            if (owner != null) owners.add(owner);
        }
    }

    /** Retire the active {@code @_} alias identity for one removed argument slot. */
    static void argumentArraySlotRemoved(RuntimeArray args, RuntimeScalar scalar) {
        if (args == null || scalar == null) return;
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        if (runtime == null) return;
        ExecutionRuntimeState state = runtime.executionState();
        Iterator<Object> argumentFrames = state.argsStack.rawFrames();
        Iterator<List<RuntimeScalar.ArgumentAliasOwner>> ownerFrames =
                state.argumentAliasOwnerFrames.iterator();
        while (argumentFrames.hasNext() && ownerFrames.hasNext()) {
            Object activeArgs = argumentFrames.next();
            List<RuntimeScalar.ArgumentAliasOwner> owners = ownerFrames.next();
            if (!ArgumentFrameStack.ownsMaterializedArray(activeArgs, args)) continue;
            RuntimeScalar.ArgumentAliasOwner aliasOwnerToRelease = null;
            for (Iterator<RuntimeScalar.ArgumentAliasOwner> iterator = owners.iterator();
                    iterator.hasNext();) {
                RuntimeScalar.ArgumentAliasOwner owner = iterator.next();
                if (owner.matches(scalar)) {
                    iterator.remove();
                    aliasOwnerToRelease = owner;
                    break;
                }
            }
            if (aliasOwnerToRelease != null) aliasOwnerToRelease.release();
            // Perl keeps the containing aggregate through the entire active
            // argument frame, even after the alias is shifted out of @_ .
            return;
        }
    }

    public static void pushCallContext(int callContext) {
        pushCallContext(callContext, PerlRuntime.current().executionState());
    }

    public static void pushAssignmentRhs(RuntimeBase rhs) {
        if (rhs == null) throw new IllegalArgumentException("Assignment RHS must be materialized");
        PerlRuntime.current().executionState().assignmentRhsStack.push(rhs);
    }

    public static void popAssignmentRhs() {
        Deque<RuntimeBase> values = PerlRuntime.current().executionState().assignmentRhsStack;
        if (!values.isEmpty()) values.pop();
    }

    public static RuntimeBase currentAssignmentRhs() {
        return PerlRuntime.current().executionState().assignmentRhsStack.peek();
    }

    public static void pushMapGrepBlockWantArrayContext(int callContext) {
        PerlRuntime.current().executionState().mapGrepBlockWantArrayContexts.push(callContext);
    }

    public static void popMapGrepBlockWantArrayContext() {
        Deque<Integer> contexts = PerlRuntime.current().executionState().mapGrepBlockWantArrayContexts;
        if (!contexts.isEmpty()) contexts.pop();
    }

    /** Return the enclosing map/grep context when wantarray() is called from its block. */
    public static Integer getMapGrepBlockWantArrayContext() {
        RuntimeCode caller = getActiveCodeAtCallerFrame(0);
        if (caller == null || !caller.isMapGrepBlock) {
            caller = getActiveCodeAtCallerFrame(1);
        }
        if (caller == null || !caller.isMapGrepBlock) return null;
        Deque<Integer> contexts = PerlRuntime.current().executionState().mapGrepBlockWantArrayContexts;
        return contexts.peek();
    }

    /** Whether execution is dynamically inside a map block, including nested subs. */
    public static boolean isMapBlockContextActive() {
        return !PerlRuntime.current().executionState().mapGrepBlockWantArrayContexts.isEmpty();
    }

    /** Apply the enclosing map/grep context to wantarray() inside its block. */
    public static int resolveWantArrayContext(int context) {
        Deque<Integer> contexts = PerlRuntime.current().executionState().mapGrepBlockWantArrayContexts;
        if (contexts.isEmpty()) return context;
        RuntimeCode current = getActiveCodeAtCallerFrame(0);
        if (current != null && current.isMapGrepBlock) {
            return contexts.peek();
        }
        RuntimeCode caller = getActiveCodeAtCallerFrame(1);
        if (caller != null && caller.isMapGrepBlock) {
            // Map evaluates its block in list context, but an expression inside
            // that block can still call a sub in scalar or void context. Keep
            // the direct call's context when available; only use list context
            // when the generated call frame reports void for the block result.
            Integer directCallContext = getCallContextAtCallerFrame(0);
            if (directCallContext == null || directCallContext == RuntimeContextType.VOID) {
                return RuntimeContextType.LIST;
            }
            return directCallContext;
        }
        return context;
    }

    private static void pushCallContext(
            int callContext, ExecutionRuntimeState executionState) {
        executionState.callContextStack.push(callContext);
        executionState.pendingCallerPackages.push(
                executionState.currentCallerPackage.toString());
    }

    public static int currentRawCallContext() {
        Integer context = getCallContextAtCallerFrame(0);
        return context != null ? context : RuntimeContextType.SCALAR;
    }

    /**
     * Pop @_ and hasargs flag from their respective stacks when exiting a subroutine.
     * Both stacks are pushed in the instance apply() methods and must be popped together.
     * Public so BytecodeInterpreter can use it when calling InterpretedCode directly.
     */
    public static void popArgs() {
        popArgs(PerlRuntime.current().executionState());
    }

    private static void popArgs(ExecutionRuntimeState executionState) {
        ArgumentFrameStack stack = executionState.argsStack;
        boolean inheritedArgumentFrame = !executionState.inheritedArgumentFrames.isEmpty()
                && executionState.inheritedArgumentFrames.pop();
        RuntimeArray exitedArgs = null;
        Throwable failure = null;
        if (!inheritedArgumentFrame && !stack.isEmpty()) {
            exitedArgs = stack.popIfMaterialized();
            if (!executionState.argumentAliasOwnerFrames.isEmpty()) {
                failure = releaseArgumentAliasOwners(
                        executionState.argumentAliasOwnerFrames.pop(), failure);
            }
            if (!executionState.argumentContainerOwnerFrames.isEmpty()) {
                failure = releaseArgumentContainerOwners(
                        executionState.argumentContainerOwnerFrames.pop(), failure);
            }
        }
        // A return inside an argument expression can bypass the invocation
        // wrapper without throwing. Retire staging frames belonging to this
        // callee, preserving frames created in its still-active callers.
        ArrayList<CallArguments> stagedFrames = executionState.callArgumentFrames;
        if (!stagedFrames.isEmpty()) {
            int depth = stack.size();
            // In depth order the callee's frames form the tail of the list, so
            // the scan stops at the first frame owned by a still-active caller.
            int first = 0;
            if (executionState.callArgumentFramesDepthOrdered) {
                first = stagedFrames.size();
                while (first > 0 && stagedFrames.get(first - 1).argumentDepth > depth) first--;
            }
            if (first < stagedFrames.size()) {
                CallArguments[] candidates = stagedFrames.subList(first, stagedFrames.size())
                        .toArray(new CallArguments[0]);
                for (CallArguments frame : candidates) {
                    if (frame.argumentDepth > depth) {
                        failure = attemptCleanup(failure, frame::finish);
                    }
                }
            }
        }
        RuntimeArray argumentsToRelease = exitedArgs;
        if (!inheritedArgumentFrame && !executionState.pristineArgsStack.isEmpty()) {
            failure = attemptCleanup(
                    failure, () -> popPristineArgs(executionState, argumentsToRelease));
        }
        failure = attemptCleanup(failure, MortalList::drainDeferredArgumentOwnerReleases);
        failure = attemptCleanup(
                failure, () -> cleanupOwnedArgumentAliases(argumentsToRelease, executionState));
        failure = attemptCleanup(failure,
                () -> releaseExitedArgumentArrayContainerOwners(argumentsToRelease, executionState));
        failure = attemptCleanup(failure,
                () -> drainDeferredArgumentAggregateCleanup(executionState));
        Deque<Boolean> haStack = executionState.hasArgsStack;
        if (!haStack.isEmpty()) {
            failure = attemptCleanup(failure, haStack::pop);
        }
        Deque<Integer> ctxStack = executionState.callContextStack;
        if (!ctxStack.isEmpty()) {
            failure = attemptCleanup(failure, ctxStack::pop);
        }
        Deque<String> pendingPackages = executionState.pendingCallerPackages;
        if (!pendingPackages.isEmpty()) {
            failure = attemptCleanup(failure, pendingPackages::pop);
        }
        rethrowCleanupFailure(failure);
    }

    /**
     * Release temporary scalar wrappers created when a RuntimeCode is passed
     * through an aliased argument array. Ordinary scalar arguments alias their
     * caller's slot and must remain untouched when the callee returns.
     */
    private static void cleanupOwnedArgumentAliases(
            RuntimeArray args, ExecutionRuntimeState executionState) {
        if (args == null) return;
        if (args.argumentFrameReferenceTaken && args.stagingCallFrame != null) {
            if (executionState.argsStack.contains(args)) return;
            args.argumentFrameReferenceTaken = false;
            // Taking a reference to @_ starts tracking the array. Its
            // implicit binding ends with the owning argument frame.
            args.localBindingExists = false;
            if (args.hasCurrentPerlStorageOwner()) {
                args.stagingCallFrame.retainEscapedArguments(args);
                return;
            }
        }
        if (args.ownedAliasElements == null || args.ownedAliasElements.isEmpty()) return;
        RuntimeScalar[] owned = args.ownedAliasElements.toArray(new RuntimeScalar[0]);
        Throwable failure = null;
        for (RuntimeScalar scalar : owned) {
            failure = attemptCleanup(failure, () -> RuntimeScalar.scopeExitCleanup(scalar));
            failure = attemptCleanup(failure, () -> args.forgetOwnedAliasElement(scalar));
        }
        rethrowCleanupFailure(failure);
    }

    /**
     * Return the frame-N snapshot of original invocation args, used by
     * caller()'s {@code @DB::args} support. Frame 0 is the innermost call.
     *
     * @param frame zero-based frame index (0 = current sub)
     * @return a RuntimeArray wrapping the snapshot, or null if frame is out of range
     */
    public static RuntimeArray getOriginalArgsAt(int frame) {
        Deque<java.util.List<RuntimeScalar>> stack = pristineArgsStack();
        if (frame < 0 || frame >= stack.size()) return null;
        int i = 0;
        for (java.util.List<RuntimeScalar> list : stack) {
            if (i++ == frame) {
                RuntimeArray ra = new RuntimeArray();
                ra.elements = new java.util.ArrayList<>(list);
                return ra;
            }
        }
        return null;
    }

    /** True when this scalar is one of the current call's original @_ aliases. */
    public static boolean isCurrentArgumentAlias(RuntimeScalar scalar) {
        if (scalar == null) return false;
        if (PerlRuntime.currentOrNull() == null) return false;
        ExecutionRuntimeState executionState = PerlRuntime.current().executionState();
        Deque<List<RuntimeScalar>> stack = executionState.pristineArgsStack;
        if (stack.isEmpty()) return false;
        List<RuntimeScalar> frame = stack.peek();
        return currentArgumentAliases(executionState, frame).contains(scalar);
    }

    /** Check whether an already marked mortal scalar is an original argument cell. */
    static boolean isCurrentMortalArgumentAlias(RuntimeScalar scalar) {
        if (PerlRuntime.currentOrNull() == null) return false;
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        List<RuntimeScalar> frame = state.pristineArgsStack.peek();
        if (frame == null || frame.isEmpty()) return false;
        if (frame instanceof ArgumentSnapshot snapshot && snapshot.originalMembership) {
            if (snapshot.wide) return snapshot.containsOriginalMortal(scalar);
            Set<RuntimeScalar> aliases = state.pristineArgsIdentityIndex.get(frame);
            return aliases != null ? aliases.contains(scalar) : snapshot.containsOriginalMortal(scalar);
        }
        return currentArgumentAliases(state, frame).contains(scalar);
    }

    /** Identity token for the active argument frame containing {@code scalar}. */
    static Object currentArgumentAliasFrame(RuntimeScalar scalar) {
        if (scalar == null || PerlRuntime.currentOrNull() == null) return null;
        ExecutionRuntimeState executionState = PerlRuntime.current().executionState();
        Deque<List<RuntimeScalar>> stack = executionState.pristineArgsStack;
        if (stack.isEmpty()) return null;
        java.util.List<RuntimeScalar> frame = stack.peek();
        return currentArgumentAliases(executionState, frame).contains(scalar) ? frame : null;
    }

    /** Build the identity index only when a caller actually asks about aliases. */
    private static Set<RuntimeScalar> currentArgumentAliases(
            ExecutionRuntimeState executionState, List<RuntimeScalar> frame) {
        Set<RuntimeScalar> aliases = executionState.pristineArgsIdentityIndex.get(frame);
        if (aliases != null) return aliases;
        if (frame.isEmpty()) return Set.of();
        if (frame.size() <= SMALL_ARGUMENT_FRAME) {
            aliases = new SmallIdentitySet(frame);
        } else {
            aliases = Collections.newSetFromMap(new IdentityHashMap<>());
            for (RuntimeScalar argument : frame) {
                if (argument != null) aliases.add(argument);
            }
        }
        executionState.pristineArgsIdentityIndex.put(frame, aliases);
        return aliases;
    }

    private static final int SMALL_ARGUMENT_FRAME = 8;

    /** Immutable identity set over a short argument frame; cheaper than a hash map per call. */
    private static final class SmallIdentitySet extends java.util.AbstractSet<RuntimeScalar> {
        private final RuntimeScalar[] members;

        SmallIdentitySet(List<RuntimeScalar> frame) {
            RuntimeScalar[] collected = new RuntimeScalar[frame.size()];
            int count = 0;
            for (int i = 0, n = collected.length; i < n; i++) {
                RuntimeScalar member = frame.get(i);
                if (member != null) collected[count++] = member;
            }
            members = count == collected.length
                    ? collected : java.util.Arrays.copyOf(collected, count);
        }

        @Override
        public boolean contains(Object candidate) {
            for (RuntimeScalar member : members) {
                if (member == candidate) return true;
            }
            return false;
        }

        @Override
        public Iterator<RuntimeScalar> iterator() {
            return java.util.Arrays.asList(members).iterator();
        }

        @Override
        public int size() {
            return members.length;
        }
    }

    /** Resolve the explicit source frame associated with a queued scalar owner. */
    static Object argumentAliasFrameForOwner(RuntimeScalar scalar) {
        if (scalar == null || PerlRuntime.currentOrNull() == null) return null;
        Object activeFrame = currentArgumentAliasFrame(scalar);
        return activeFrame != null ? activeFrame : scalar.copiedFromArgumentFrameToken();
    }

    /** True only while the argument frame represented by {@code token} is active. */
    static boolean isArgumentFrameActive(Object token) {
        if (token == null || PerlRuntime.currentOrNull() == null) return false;
        for (java.util.List<RuntimeScalar> frame : pristineArgsStack()) {
            if (frame == token) return true;
        }
        return false;
    }

    /** Defer aggregate destruction while an active @_ frame still aliases it. */
    static boolean deferCleanupForActiveArgumentAggregate(RuntimeBase aggregate) {
        if (aggregate == null || PerlRuntime.currentOrNull() == null
                || !isActiveArgumentReferent(aggregate)) {
            return false;
        }
        // This is a borrowed caller aggregate, not a lexical owned by the
        // frame currently unwinding.  Calling its scope-exit cleanup after
        // the argument frame pops would incorrectly clear the caller's
        // localBindingExists marker.  The caller will perform its own cleanup
        // when its lexical scope actually exits.
        return true;
    }

    private static boolean isActiveArgumentReferent(RuntimeBase aggregate) {
        for (java.util.List<RuntimeScalar> frame : pristineArgsStack()) {
            for (RuntimeScalar argument : frame) {
                if (argument != null
                        && (argument.type & RuntimeScalarType.REFERENCE_BIT) != 0
                        && argument.value == aggregate) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void drainDeferredArgumentAggregateCleanup(ExecutionRuntimeState state) {
        if (state.deferredArgumentAggregateCleanup.isEmpty()) return;
        for (RuntimeBase aggregate : new java.util.ArrayList<>(
                state.deferredArgumentAggregateCleanup.keySet())) {
            if (isActiveArgumentReferent(aggregate)) continue;
            state.deferredArgumentAggregateCleanup.remove(aggregate);
            if (aggregate instanceof RuntimeArray array) {
                MortalList.scopeExitCleanupArray(array);
            } else if (aggregate instanceof RuntimeHash hash) {
                MortalList.scopeExitCleanupHash(hash);
            }
        }
    }

    /**
     * Return the pristine arguments belonging to a specific active code object.
     * The formatted caller stack collapses compiler/interpreter wrapper pairs,
     * while the argument stack retains both entries, so a logical caller frame
     * cannot always be used as a raw argument-stack index.
     */
    private static RuntimeArray getOriginalArgsForCode(RuntimeCode target) {
        if (target == null) return null;
        Iterator<RuntimeCode> codeIt = activeCodeStack().iterator();
        Iterator<java.util.List<RuntimeScalar>> argsIt = pristineArgsStack().iterator();
        while (codeIt.hasNext() && argsIt.hasNext()) {
            if (codeIt.next() == target) {
                java.util.List<RuntimeScalar> list = argsIt.next();
                RuntimeArray result = new RuntimeArray();
                result.elements = new java.util.ArrayList<>(list);
                return result;
            }
            argsIt.next();
        }
        return null;
    }

    private static RuntimeArray getOriginalArgsForCallerName(String callerName, int preferredFrame) {
        if (callerName == null || callerName.isEmpty()) return null;
        Iterator<RuntimeCode> codeIt = activeCodeStack().iterator();
        Iterator<java.util.List<RuntimeScalar>> argsIt = pristineArgsStack().iterator();
        RuntimeCode previous = null;
        RuntimeArray bestArgs = null;
        int bestDistance = Integer.MAX_VALUE;
        int logicalFrame = 0;
        while (codeIt.hasNext() && argsIt.hasNext()) {
            RuntimeCode active = codeIt.next();
            java.util.List<RuntimeScalar> arguments = argsIt.next();
            if (isCompilerWrapperPair(active, previous)) continue;
            String activeName = callerSubNameForCode(active);
            if (callerName.equals(activeName)) {
                int distance = Math.abs(logicalFrame - preferredFrame);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    bestArgs = new RuntimeArray();
                    bestArgs.elements = new java.util.ArrayList<>(arguments);
                }
            }
            previous = active;
            logicalFrame++;
        }
        return bestArgs;
    }

    /**
     * Get the hasargs flag for a given call depth.
     * depth=0 is the current (innermost) frame, depth=1 is its caller, etc.
     *
     * This depth maps directly to the user-supplied argument of caller(N):
     * caller(0) queries depth 0, caller(1) queries depth 1, etc.
     * The mapping works because hasArgsStack has one entry per Perl subroutine
     * call (pushed in the instance apply() methods), and the Deque iteration
     * order is LIFO (most recent first), matching the call stack order.
     *
     * @return true if the frame at that depth created fresh @_, false if it
     *         inherited @_ (via &amp;func with no parens), null if depth is out of range
     */
    public static Boolean getHasArgsAt(int depth) {
        if (depth < 0) return null;
        if (depth == 0) {
            Iterator<RuntimeCode> codeIterator = activeCodeStack().iterator();
            Iterator<Boolean> hasArgsIterator = hasArgsStack().iterator();
            if (!codeIterator.hasNext() || !hasArgsIterator.hasNext()) return null;
            RuntimeCode innermost = codeIterator.next();
            Boolean outermostHasArgs = hasArgsIterator.next();
            while (codeIterator.hasNext() && hasArgsIterator.hasNext()) {
                RuntimeCode next = codeIterator.next();
                Boolean nextHasArgs = hasArgsIterator.next();
                if (!isCompilerWrapperPair(next, innermost)) break;
                outermostHasArgs = nextHasArgs;
            }
            return outermostHasArgs;
        }
        java.util.List<RuntimeCode> codes = new java.util.ArrayList<>(activeCodeStack());
        java.util.List<Boolean> hasArgsList = new java.util.ArrayList<>(hasArgsStack());
        int size = Math.min(codes.size(), hasArgsList.size());
        int logicalIndex = 0;
        for (int i = 0; i < size; ) {
            RuntimeCode innermost = codes.get(i);
            Boolean outermostHasArgs = hasArgsList.get(i);
            int j = i + 1;
            while (j < size) {
                RuntimeCode next = codes.get(j);
                if (!isCompilerWrapperPair(next, innermost)) break;
                outermostHasArgs = hasArgsList.get(j);
                j++;
            }
            if (logicalIndex++ == depth) return outermostHasArgs;
            i = j;
        }
        return null;
    }

    public static Integer getCallContextAt(int depth) {
        Integer context = getRawCallContextAt(depth);
        if (context != null && context == RuntimeContextType.BOOLEAN) {
            return RuntimeContextType.SCALAR;
        }
        return context;
    }

    /** Return the unnormalized call context for runtime features that inspect parent ops. */
    public static Integer getRawCallContextAt(int depth) {
        Deque<Integer> stack = callContextStack();
        int i = 0;
        for (Integer callContext : stack) {
            if (i == depth) return callContext;
            i++;
        }
        return null;
    }

    /**
     * Return the outermost raw context for one logical Perl call frame.
     * Interpreter execution can add an adjacent compiler-wrapper frame with
     * effective scalar context; parent-op consumers need the outer raw frame.
     */
    public static Integer getCallContextAtCallerFrame(int logicalFrame) {
        Integer context = getRawCallContextAtCallerFrame(logicalFrame);
        if (context != null && context == RuntimeContextType.BOOLEAN) {
            return RuntimeContextType.SCALAR;
        }
        return context;
    }

    /** Return the unnormalized context for a logical call frame. */
    public static Integer getRawCallContextAtCallerFrame(int logicalFrame) {
        if (logicalFrame < 0) return null;
        if (logicalFrame == 0) {
            Iterator<RuntimeCode> codeIterator = activeCodeStack().iterator();
            Iterator<Integer> contextIterator = callContextStack().iterator();
            if (!codeIterator.hasNext() || !contextIterator.hasNext()) return null;
            // A logical frame is its innermost entry plus the wrappers paired
            // with that entry. Pairing each wrapper with the entry before it
            // instead would chain through every level of a recursive call.
            RuntimeCode innermost = codeIterator.next();
            Integer outermostContext = contextIterator.next();
            while (codeIterator.hasNext() && contextIterator.hasNext()) {
                RuntimeCode next = codeIterator.next();
                Integer nextContext = contextIterator.next();
                if (!isCompilerWrapperPair(next, innermost)) break;
                outermostContext = nextContext;
            }
            return outermostContext;
        }
        java.util.List<RuntimeCode> codes = new java.util.ArrayList<>(activeCodeStack());
        java.util.List<Integer> contexts = new java.util.ArrayList<>(callContextStack());
        int size = Math.min(codes.size(), contexts.size());
        int logicalIndex = 0;
        for (int i = 0; i < size; ) {
            RuntimeCode innermost = codes.get(i);
            Integer outermostContext = contexts.get(i);
            int j = i + 1;
            while (j < size) {
                RuntimeCode next = codes.get(j);
                if (!isCompilerWrapperPair(next, innermost)) break;
                outermostContext = contexts.get(j);
                j++;
            }
            if (logicalIndex++ == logicalFrame) return outermostContext;
            i = j;
        }
        return null;
    }

    /**
     * Return the package active where a logical Perl frame was called.
     *
     * Source-mapped JVM frames normally provide the package from the compiled
     * subroutine. For generated methods that report their own source location
     * as the outer call site, caller() needs the package captured when the
     * method was entered instead.
     */
    public static String getCallerPackageAtCallerFrame(int logicalFrame) {
        if (logicalFrame < 0) return null;
        java.util.List<RuntimeCode> codes = new java.util.ArrayList<>(activeCodeStack());
        java.util.List<ActiveLexicalFrame> frames = new java.util.ArrayList<>(
                activeLexicalFrames(PerlRuntime.current().executionState()));
        int size = Math.min(codes.size(), frames.size());
        int logicalIndex = 0;
        for (int i = 0; i < size; ) {
            RuntimeCode previous = codes.get(i);
            String callSitePackage = frames.get(i).callSitePackage();
            int j = i + 1;
            while (j < size) {
                RuntimeCode next = codes.get(j);
                if (!isCompilerWrapperPair(next, previous)) break;
                callSitePackage = frames.get(j).callSitePackage();
                previous = next;
                j++;
            }
            if (logicalIndex++ == logicalFrame) return callSitePackage;
            i = j;
        }
        return null;
    }

    /** Propagate a runtime pragma mutation through compiler wrappers for its caller. */
    public static void setImportingCallerHints(int hints) {
        int physicalFrames = importingCallerPhysicalFrameCount();
        WarningBitsRegistry.setImportingCallerHints(hints, physicalFrames);
    }

    public static void setImportingCallerWarningBits(String bits) {
        int physicalFrames = importingCallerPhysicalFrameCount();
        WarningBitsRegistry.setImportingCallerBits(bits, physicalFrames);
    }

    private static int importingCallerPhysicalFrameCount() {
        java.util.List<RuntimeCode> codes = new java.util.ArrayList<>(activeCodeStack());
        int physicalFrames = 1;
        for (int i = 0; i + 1 < codes.size()
                && isCompilerWrapperPair(codes.get(i), codes.get(i + 1)); i++) {
            physicalFrames++;
        }
        return physicalFrames;
    }

    private static RuntimeScalar callerWantarrayScalar(Integer callContext) {
        if (callContext == null) {
            return RuntimeScalarCache.scalarUndef;
        }
        if (RuntimeContextType.isListLike(callContext)) {
            return RuntimeScalarCache.scalarTrue;
        }
        if (callContext == RuntimeContextType.SCALAR || callContext == RuntimeContextType.LVALUE
                || callContext == RuntimeContextType.OBJECT) {
            return RuntimeScalarCache.scalarFalse;
        }
        return RuntimeScalarCache.scalarUndef;
    }

    /**
     * Inline method cache for fast method dispatch at monomorphic call sites.
     * 
     * In OO code, most call sites (e.g., `$obj->method()`) repeatedly call the same
     * method on objects of the same class. This is called a "monomorphic" call site.
     * Without caching, each call requires a full method lookup traversing the @ISA
     * hierarchy, which is expensive.
     * 
     * How it works:
     * 1. Each method call site in compiled code gets a unique callsiteId (allocated
     *    at compile time via allocateMethodCallsiteId()).
     * 2. The callsiteId maps to a cache slot via: cacheIndex = callsiteId & (SIZE - 1)
     * 3. Each cache slot stores: (blessId, methodHash, RuntimeCode)
     *    - blessId: identifies the class of the object (from $obj's bless)
     *    - methodHash: identifies which method is being called
     *    - RuntimeCode: the resolved method to invoke
     * 4. On cache hit (same blessId + methodHash), we skip method resolution and
     *    directly invoke the cached MethodHandle.
     * 5. On cache miss, we do full method resolution and update the cache.
     * 
     * Cache invalidation:
     * When @ISA changes or methods are redefined, InheritanceResolver.invalidateCache()
     * calls clearInlineMethodCache() to clear all cached entries.
     * 
     * This optimization provides ~50% speedup for method-heavy code like:
     *   while ($i < 10000) { $obj->method($arg); $i++ }
     */
    public static int allocateMethodCallsiteId() {
        return PerlRuntime.current().runtimeCodeState().allocateMethodCallsiteId();
    }
    
    /**
     * Clear the inline method cache. Should be called when method definitions change.
     */
    public static void clearInlineMethodCache() {
        PerlRuntime.current().runtimeCodeState().clearInlineMethodCache();
    }

    public static int effectiveCallContext(int callContext) {
        return callContext == RuntimeContextType.LVALUE
                || callContext == RuntimeContextType.OBJECT
                || callContext == RuntimeContextType.BOOLEAN
                ? RuntimeContextType.SCALAR
                : callContext;
    }

    public static int effectiveCallContext(RuntimeCode code, int callContext) {
        if ((callContext == RuntimeContextType.LVALUE
                || callContext == RuntimeContextType.LVALUE_LIST)
                && isLvalueCode(code)) {
            return callContext;
        }
        return effectiveCallContext(callContext);
    }

    public static RuntimeList returnList(RuntimeBase retVal, int callContext) {
        return returnList(retVal, callContext, true);
    }

    /** Materialize context-sensitive aggregate values before their declaring scope ends. */
    public static RuntimeBase prepareScopeResult(RuntimeBase result, int context) {
        if (context == RuntimeContextType.LVALUE || context == RuntimeContextType.LVALUE_LIST
                || context == RuntimeContextType.OBJECT) {
            retainTiedScopeResultOwners(result);
        } else if (context != RuntimeContextType.VOID && result instanceof RuntimeScalar scalar
                && scalar.type == RuntimeScalarType.TIED_SCALAR) {
            // FETCH belongs to this rvalue evaluation, before its lexical magic
            // can retire. A returned lvalue instead retains the magic's storage.
            result = scalar.tiedFetch();
        }
        if (result instanceof RuntimeArray || result instanceof RuntimeHash) {
            if (context == RuntimeContextType.LIST) {
                result = result.getList();
            } else if (context == RuntimeContextType.SCALAR || context == RuntimeContextType.OBJECT) {
                result = result.scalar();
            }
        }
        return prepareScopeReturn(result, context, true);
    }

    private static void retainTiedScopeResultOwners(RuntimeBase result) {
        if (result instanceof RuntimeList list) {
            for (RuntimeBase value : list.elements) retainTiedScopeResultOwners(value);
            return;
        }
        TiedVariableBase magic = result instanceof TiedVariableBase tied ? tied
                : result instanceof RuntimeScalar scalar
                    && scalar.type == RuntimeScalarType.TIED_SCALAR
                    && scalar.value instanceof TiedVariableBase tied ? tied : null;
        if (magic != null) {
            RuntimeScalar storage = magic.storageOwnerReference();
            if (storage != null) RuntimeScalar.copyToMortalReturnSlot(storage);
        }
    }

    /** Acquire rvalue reference owners before lexical cleanup can retire their referents. */
    public static RuntimeBase prepareScopeReturn(
            RuntimeBase returned, int callContext, boolean copyScalars) {
        if (callContext == RuntimeContextType.LVALUE
                || callContext == RuntimeContextType.LVALUE_LIST) {
            retainTiedScopeResultOwners(returned);
            return returned;
        }
        if (returned instanceof RuntimeArraySizeLvalue sizeLvalue
                && callContext != RuntimeContextType.VOID) {
            // $#array is an lvalue proxy, but returning it as an rvalue must
            // capture its current index before the array's lexical scope exits.
            returned = new RuntimeScalar(sizeLvalue);
        }
        if (!copyScalars || callContext == RuntimeContextType.VOID) return returned;
        // A CODE object can reach this path directly from a `do` block or
        // conditional expression without first passing through a RuntimeScalar.
        // Acquire the return owner before the expression's lexical scope exits.
        if (returned instanceof RuntimeCode code) {
            return RuntimeScalar.copyToMortalReturnSlot(new RuntimeScalar(code));
        }
        if (returned instanceof RuntimeScalar scalar
                && (scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0
                && !scalar.isMortalReturnSnapshot()) {
            return RuntimeScalar.copyToMortalReturnSlot(scalar);
        }
        if (returned instanceof RuntimeList list && !(returned instanceof RuntimeControlFlowList)) {
            for (RuntimeBase value : list.elements) {
                if (value instanceof RuntimeScalar scalar
                        && (scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0
                        && !scalar.isMortalReturnSnapshot()) {
                    return list.copyToMortalReturnSlots();
                }
            }
        }
        return returned;
    }

    /** Materialize a local array's rvalue return before its element slots end. */
    public static RuntimeBase prepareLocalArrayReturn(
            RuntimeBase returned, RuntimeArray localArray, int callContext, boolean copyScalars) {
        if (localArray == null || returned != localArray || !copyScalars
                || callContext == RuntimeContextType.LVALUE
                || callContext == RuntimeContextType.LVALUE_LIST) return returned;
        if (callContext == RuntimeContextType.VOID) return new RuntimeList();
        if (callContext == RuntimeContextType.SCALAR || callContext == RuntimeContextType.OBJECT) {
            return localArray.scalar();
        }
        RuntimeList result = new RuntimeList();
        for (int i = 0, size = localArray.size(); i < size; i++) {
            RuntimeScalar value = localArray.get(i);
            result.elements.add(value == null ? new RuntimeScalar()
                    : RuntimeScalar.copyToMortalReturnSlot(value));
        }
        return result;
    }

    /** Return the scalar lvalue represented by {@code keys %hash}. */
    public static RuntimeScalar keysLvalue(RuntimeBase container) {
        RuntimeScalar result = new RuntimeScalar(container.keys(RuntimeContextType.SCALAR));
        result.setKeysLvalueContainer(container);
        return result;
    }

    public static RuntimeList returnList(RuntimeBase retVal, int callContext, boolean copyReferenceScalars) {
        // A control-flow marker has not produced a Perl return value yet. In
        // particular, goto &sub must reach its replacement subroutine before
        // lvalue-return validation; the marker itself is intentionally empty.
        if (retVal instanceof RuntimeControlFlowList) {
            return (RuntimeList) retVal;
        }
        requireWritableLvalueReturn(callContext, retVal);
        if (retVal == null) {
            requireNonemptyLvalueReturn(callContext, null);
            return new RuntimeList();
        }
        if (callContext == RuntimeContextType.LVALUE_LIST
                && !(retVal instanceof RuntimeControlFlowList)) {
            RuntimeList result = new RuntimeList();
            if (retVal instanceof RuntimeList list && list.keyValueHashSlice) {
                // A key/value slice used as a foreach source aliases values,
                // never its read-only key literals.
                for (int i = 1; i < list.elements.size(); i += 2) {
                    result.elements.add(list.elements.get(i));
                }
                return result;
            }
            if (retVal instanceof RuntimeArray array && array.lvalueSliceContainer) {
                result.elements.addAll(array.elements);
                return result;
            }
            result.add(retVal);
            return result;
        }
        RuntimeList result;
        if (!copyReferenceScalars && retVal instanceof RuntimeArray array) {
            // An :lvalue sub returning an array must expose its element cells;
            // RuntimeArray.getList() intentionally copies them for ordinary
            // rvalue returns.
            result = new RuntimeList();
            result.elements.addAll(array.elements);
        } else if (!copyReferenceScalars && retVal instanceof RuntimeList list) {
            result = new RuntimeList();
            for (RuntimeBase value : list.elements) {
                if (value instanceof RuntimeArray array) {
                    result.elements.addAll(array.elements);
                } else {
                    result.elements.add(value);
                }
            }
        } else if (callContext == RuntimeContextType.SCALAR
                && retVal instanceof RuntimeArray array && array.lvalueSliceContainer) {
            // A hash/array slice is represented as an array container, but
            // unlike an ordinary array it remains a list of selected scalar
            // values. In scalar context Perl returns the final selected value.
            result = array.size() == 0 ? new RuntimeList() : array.get(-1).getList();
        } else if (callContext == RuntimeContextType.SCALAR
                && (retVal instanceof RuntimeArray || retVal instanceof RuntimeHash)) {
            // An array/hash dereference is itself context-sensitive: in scalar
            // context Perl returns the aggregate's scalar value, not its final
            // flattened element.  Preserve that distinction before getList()
            // turns the aggregate into its list-context elements.
            result = retVal.scalar().getList();
        } else {
            result = retVal.getList();
        }
        requireNonemptyLvalueReturn(callContext, result);
        if (copyReferenceScalars && callContext == RuntimeContextType.LIST) {
            RuntimeList copied = copyReturnedReferenceScalars(result, callContext, true, false);
            if (copied != result) {
                MortalList.pushTemporaryRoot(copied);
            }
            result = copied;
        }
        transferReturnedIoOwners(retVal, result);
        return result;
    }

    /**
     * A scalar lvalue call needs a returned slot. Perl permits an empty
     * lvalue-sub return only when the caller requested a list lvalue.
     */
    private static void requireNonemptyLvalueReturn(int callContext, RuntimeList result) {
        if (callContext == RuntimeContextType.LVALUE
                && (result == null || result.elements.isEmpty())) {
            throw new PerlCompilerException("Can't return undef from lvalue subroutine");
        }
    }

    /**
     * Literal and constant scalars cannot be the target returned by an lvalue
     * subroutine. Unlike undef, they are invalid in both scalar and list
     * lvalue contexts.
     */
    public static void requireWritableLvalueReturn(int callContext, RuntimeBase value) {
        if (callContext != RuntimeContextType.LVALUE
                && callContext != RuntimeContextType.LVALUE_LIST) {
            return;
        }
        if (value instanceof RuntimeScalar scalar
                && scalar.type == RuntimeScalarType.READONLY_SCALAR
                && (!(scalar instanceof RuntimeBaseProxy)
                    || scalar instanceof RuntimeScalarReadOnly)) {
            throw new PerlCompilerException("Can't return a readonly value from lvalue subroutine");
        }
        if (value instanceof RuntimeControlFlowList flow
                && flow.getControlFlowType() == ControlFlowType.RETURN) {
            requireWritableLvalueReturn(callContext, flow.getReturnValue());
            return;
        }
        if (value instanceof RuntimeList list) {
            // A list lvalue may be a key/value hash slice returned to foreach.
            // foreach aliases its writable value cells and never assigns to the
            // alternating key literals; direct assignment is rejected at the
            // call site by the compiler.
            if (callContext == RuntimeContextType.LVALUE_LIST && list.keyValueHashSlice) {
                return;
            }
            for (RuntimeBase element : list.elements) {
                requireWritableLvalueReturn(callContext, element);
            }
            return;
        }
        if (value instanceof RuntimeScalar scalar
                && scalar.type == RuntimeScalarType.UNDEF) {
            // A missing aggregate element is represented by a proxy until a
            // write vivifies its backing slot. It is still a valid lvalue.
            if (scalar instanceof RuntimeScalarReadOnly) {
                if (callContext == RuntimeContextType.LVALUE_LIST) return;
                throw new PerlCompilerException("Can't return undef from lvalue subroutine");
            }
            if (scalar instanceof RuntimeBaseProxy) return;
            if (callContext == RuntimeContextType.LVALUE
                    && (scalar instanceof RuntimeScalarReadOnly
                            || !scalar.hasDurableLvalueStorage())) {
                throw new PerlCompilerException("Can't return undef from lvalue subroutine");
            }
            return;
        }
        if (value instanceof RuntimeScalar scalar) {
            if (scalar instanceof RuntimeScalarTemporary) {
                WarnDie.warnWithCategory(
                        new RuntimeScalar("Useless assignment to a temporary"),
                        new RuntimeScalar(""), "void");
                throw new PerlCompilerException("Can't return a temporary from lvalue subroutine");
            }
            if (scalar instanceof RuntimeScalarReadOnly) {
                throw new PerlCompilerException("Can't return a readonly value from lvalue subroutine");
            }
            if ((scalar.type == RuntimeScalarType.STRING
                    || scalar.type == RuntimeScalarType.BYTE_STRING
                    || scalar.type == RuntimeScalarType.VSTRING)
                    && !scalar.hasDurableLvalueStorage()) {
                throw new PerlCompilerException("Can't return a readonly value from lvalue subroutine");
            }
        }
    }

    protected RuntimeList lvalueConstantValue() {
        RuntimeList result = new RuntimeList();
        for (RuntimeBase value : constantValue.elements) {
            if (value instanceof RuntimeScalar scalar) {
                result.elements.add(scalar.type == RuntimeScalarType.UNDEF
                        ? new RuntimeScalarReadOnly()
                        : new RuntimeScalarReadOnly(scalar.toString()));
            } else {
                result.elements.add(value);
            }
        }
        return result;
    }

    /** Validate the interpreter's mutable undef sentinel for an lvalue CV. */
    public static void requireInterpreterLvalueReturn(RuntimeCode code, RuntimeBase value, int callContext) {
        if (!isLvalueCode(code)) {
            return;
        }
        if (value instanceof RuntimeScalar scalar && scalar.isKeysLvalue()) {
            // The keys-specific list-assignment diagnostic belongs to the
            // assignment operation after the lvalue call returns.
            return;
        }
        requireWritableLvalueReturn(callContext, value);
        if (value instanceof RuntimeControlFlowList flow
                && flow.getControlFlowType() == ControlFlowType.RETURN) {
            requireInterpreterLvalueReturn(code, flow.getReturnValue(), callContext);
            return;
        }
        if (value instanceof RuntimeList list) {
            if (callContext == RuntimeContextType.LVALUE_LIST && list.keyValueHashSlice) {
                // Key expressions are read-only metadata; only the alternating
                // value cells are returned as foreach lvalues.
                for (int index = 1; index < list.elements.size(); index += 2) {
                    requireInterpreterLvalueReturn(code, list.elements.get(index), callContext);
                }
                return;
            }
            for (RuntimeBase element : list.elements) {
                requireInterpreterLvalueReturn(code, element, callContext);
            }
            return;
        }
        if (callContext == RuntimeContextType.LVALUE
                && value instanceof RuntimeScalar scalar
                && !scalar.isKeysLvalue()
                && !(scalar instanceof RuntimeBaseProxy)
                && !(scalar.type == RuntimeScalarType.TIED_SCALAR
                    && scalar.value instanceof TiedVariableBase)
                && !scalar.hasDurableLvalueStorage()) {
            throw new PerlCompilerException("Can't return a readonly value from lvalue subroutine");
        }
        if (callContext != RuntimeContextType.LVALUE
                || !(value instanceof RuntimeScalar scalar)
                || scalar.type != RuntimeScalarType.UNDEF
                || scalar instanceof RuntimeBaseProxy
                || scalar instanceof RuntimeScalarReadOnly
                || scalar.hasDurableLvalueStorage()) {
            return;
        }
        throw new PerlCompilerException("Can't return undef from lvalue subroutine");
    }

    /**
     * Materialize only anonymous-IO scalars before JVM lexical cleanup. Other
     * return values retain their existing identity and DESTROY/refcount timing.
     */
    public static RuntimeBase materializeReturnedIoAliases(RuntimeBase value) {
        if (value instanceof RuntimeScalar scalar) {
            int context = currentRawCallContext();
            if (context == RuntimeContextType.LVALUE || context == RuntimeContextType.LVALUE_LIST) {
                return value;
            }
            RuntimeScalar ioCopy = RuntimeScalar.copyReturnedIoAlias(scalar);
            return ioCopy == null ? value : ioCopy;
        }

        java.util.List<? extends RuntimeBase> source;
        if (value instanceof RuntimeArray array) source = array.elements;
        else if (value instanceof RuntimeList list) source = list.elements;
        else return value;

        RuntimeList materialized = null;
        for (int i = 0; i < source.size(); i++) {
            RuntimeBase element = source.get(i);
            RuntimeScalar ioCopy = element instanceof RuntimeScalar scalar
                    ? RuntimeScalar.copyReturnedIoAlias(scalar) : null;
            if (ioCopy != null && materialized == null) {
                materialized = new RuntimeList();
                materialized.elements.addAll(source.subList(0, i));
            }
            if (materialized != null) {
                materialized.elements.add(ioCopy != null ? ioCopy : element);
            }
        }
        return materialized == null ? value : materialized;
    }

    private static void transferReturnedIoOwners(
            RuntimeBase sourceValue, RuntimeList returned) {
        java.util.List<? extends RuntimeBase> source;
        if (sourceValue instanceof RuntimeArray array) source = array.elements;
        else if (sourceValue instanceof RuntimeList list) source = list.elements;
        else return;
        int count = Math.min(source.size(), returned.elements.size());
        for (int i = 0; i < count; i++) {
            RuntimeBase value = returned.elements.get(i);
            RuntimeBase sourceElement = source.get(i);
            if (sourceElement instanceof RuntimeScalar sourceScalar
                    && value instanceof RuntimeScalar returnedScalar) {
                RuntimeScalar.transferIoOwnerToReturnedCopy(
                        sourceScalar, returnedScalar);
            }
        }
    }

    /**
     * Perl collapses a multi-value list returned from a subroutine when the callee runs in
     * scalar context: only the last element survives as the actual return SV. PerlOnJava
     * historically returned the raw {@link RuntimeList} and relied on the caller (e.g.
     * chained {@code ->}) to call {@link RuntimeList#scalar()}, which ran too late — mortal
     * temporaries from intermediate values (DBI execute results, etc.) could be flushed and
     * tear down shared JDBC state before the outer method ran.
     */
    public static RuntimeList coerceScalarCallResult(RuntimeList result, int effectiveContext) {
        return coerceScalarCallResult(result, effectiveContext, effectiveContext, true);
    }

    public static RuntimeList coerceScalarCallResult(RuntimeList result, int effectiveContext, int originalContext) {
        return coerceScalarCallResult(result, effectiveContext, originalContext, true);
    }

    public static RuntimeList coerceScalarCallResult(RuntimeList result, int effectiveContext,
                                                     int originalContext, boolean copyCapturedScalars) {
        try {
            if (result == null) {
                return null;
            }
            if (result.freshScalarResult) {
                copyCapturedScalars = false;
            }
            if (effectiveContext == RuntimeContextType.VOID) {
                return result;
            }
            if (result instanceof RuntimeControlFlowList) {
                return result;
            }
            if (effectiveContext == RuntimeContextType.SCALAR && result.elements.size() > 1) {
                return copyReturnedReferenceScalars(new RuntimeList(result.scalar()), originalContext,
                        copyCapturedScalars, true);
            }
            if (effectiveContext == RuntimeContextType.SCALAR && result.elements.size() == 1) {
                RuntimeBase value = result.elements.getFirst();
                if (originalContext != RuntimeContextType.LVALUE
                        && originalContext != RuntimeContextType.LVALUE_LIST
                        && originalContext != RuntimeContextType.OBJECT
                        && copyCapturedScalars
                        && value instanceof RuntimeScalar scalar
                        && scalar.type == RuntimeScalarType.TIED_SCALAR) {
                    return copyReturnedReferenceScalars(new RuntimeList(scalar.tiedFetch()), originalContext,
                            copyCapturedScalars, true);
                }
            }
            return copyReturnedReferenceScalars(copyReadonlyListReturns(result, effectiveContext),
                    originalContext, copyCapturedScalars,
                    effectiveContext == RuntimeContextType.SCALAR);
        } finally {
            MortalList.popTemporaryRoot(result);
        }
    }

    /** Consume a map/grep return at an eval boundary after releasing its lexical owners. */
    public static RuntimeList finishEvalCallbackReturn(
            PerlNonLocalReturnException transfer, Object[] locals, int context) {
        return finishEvalCallbackReturn(transfer, locals, context, () -> {});
    }

    /** Keep the return owners through backend-specific argument and local restoration. */
    public static RuntimeList finishEvalCallbackReturn(
            PerlNonLocalReturnException transfer, Object[] locals, int context, Runnable unwind) {
        java.util.ArrayList<RuntimeScalar> owners = new java.util.ArrayList<>();
        RuntimeBase value = retainEvalReturnReferences(transfer.returnValue, owners);
        try {
            // The return slots above remain counted during nested DESTROY and
            // flushes. Only expression values are traversed, never referent graphs.
            for (int i = locals.length - 1; i >= 0; i--) {
                MortalList.evalExceptionScopeCleanup(locals[i]);
                MyVarCleanupStack.unregister(locals[i]);
            }
            unwind.run();
            MortalList.flush();
            GlobalVariable.setGlobalVariable("main::@", "");
            return coerceScalarCallResult(value == null ? new RuntimeList() : value.getList(),
                    context, context, true);
        } finally {
            for (RuntimeScalar owner : owners) {
                RuntimeScalar.releaseStagedArgumentValue(owner);
            }
        }
    }

    private static RuntimeBase retainEvalReturnReferences(
            RuntimeBase value, java.util.List<RuntimeScalar> owners) {
        if (value instanceof RuntimeList list) {
            RuntimeList copy = new RuntimeList();
            for (RuntimeBase element : list.elements) {
                copy.elements.add(retainEvalReturnReferences(element, owners));
            }
            return copy;
        }
        if (value instanceof RuntimeScalar scalar
                && (scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0) {
            RuntimeScalar owner = RuntimeScalar.retainEvalReturnValue(scalar);
            owners.add(owner);
            return owner;
        }
        return value;
    }

    /** Keep an eval result alive while the eval body's temporaries are released. */
    public static void flushEvalResult(RuntimeBase value) {
        java.util.ArrayList<RuntimeScalar> owners = new java.util.ArrayList<>();
        retainEvalFlushReferences(value, owners);
        try {
            MortalList.flushAboveMark();
        } finally {
            for (RuntimeScalar owner : owners) {
                RuntimeScalar.releaseStagedArgumentValue(owner);
            }
        }
    }

    private static void retainEvalFlushReferences(RuntimeBase value, java.util.List<RuntimeScalar> owners) {
        if (value instanceof RuntimeArray array) {
            for (RuntimeScalar element : array.elements) retainEvalFlushReferences(element, owners);
        } else if (value instanceof RuntimeList list) {
            for (RuntimeBase element : list.elements) retainEvalFlushReferences(element, owners);
        } else if (value instanceof RuntimeScalar scalar
                && (scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0) {
            owners.add(RuntimeScalar.retainEvalReturnValue(scalar));
        }
    }

    /** True when draining a callee's scope exits cannot invalidate its result. */
    private static boolean containsNoReference(RuntimeList result) {
        if (result instanceof RuntimeControlFlowList flow
                && flow.getControlFlowType() == ControlFlowType.RETURN) {
            RuntimeBase value = flow.getReturnValue();
            return value == null || containsNoReference(value.getList());
        }
        if (result == null) return false;
        // Runs after every cached method call; avoid stream allocation.
        for (RuntimeBase element : result.elements) {
            if (element instanceof RuntimeScalar scalar
                    && ((scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0
                        || scalar.type == RuntimeScalarType.TIED_SCALAR
                        || scalar instanceof TiedVariableBase)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Eval-block locals are released by deferred cleanup after the generated
     * body returns. Flush that cleanup before its successful $@ reset when the
     * materialized result contains no references that the flush could release.
     */
    public static void flushEvalBlockCleanupForScalarResult(RuntimeBase result) {
        boolean resultHasNoReferences;
        if (result instanceof RuntimeList list) {
            resultHasNoReferences = containsNoReference(list);
        } else if (result instanceof RuntimeScalar scalar) {
            resultHasNoReferences = (scalar.type & RuntimeScalarType.REFERENCE_BIT) == 0
                    && scalar.type != RuntimeScalarType.TIED_SCALAR
                    && !(scalar instanceof TiedVariableBase);
        } else {
            resultHasNoReferences = true;
        }
        if (resultHasNoReferences) {
            MortalList.flushAboveMark();
        }
    }

    private static RuntimeList copyReturnedReferenceScalars(RuntimeList result, int originalContext,
                                                        boolean copyCapturedScalars,
                                                        boolean recyclableScalarResult) {
        if (result == null
                || result instanceof RuntimeControlFlowList
                || !copyCapturedScalars
                || originalContext == RuntimeContextType.LVALUE
                || originalContext == RuntimeContextType.LVALUE_LIST) {
            return result;
        }
        for (RuntimeBase value : result.elements) {
            if (value instanceof RuntimeScalar scalar
                    && !scalar.isMortalReturnSnapshot()) {
                if (recyclableScalarResult && result.elements.size() == 1) {
                    // Scalar-context callers discard the list wrapper after extracting this
                    // copied rvalue. Reuse a private one-scalar input wrapper when possible;
                    // otherwise acquire a runtime-local wrapper for the copied value.
                    RuntimeScalar copied = RuntimeScalar.copyToMortalReturnSlot(scalar);
                    if (result.replaceRecyclableScalarResult(copied)) return result;
                    return RuntimeList.acquireScalarResult(copied);
                }
                return result.copyToMortalReturnSlots();
            }
        }
        return result;
    }

    private static RuntimeList copyReadonlyListReturns(RuntimeList result, int effectiveContext) {
        if (effectiveContext != RuntimeContextType.LIST) {
            return result;
        }

        RuntimeList copy = null;
        for (int i = 0; i < result.elements.size(); i++) {
            RuntimeBase value = result.elements.get(i);
            RuntimeBase replacement = value;

            if (value instanceof RuntimeScalarReadOnly ro && !(value instanceof ReadOnlyAlias)) {
                RuntimeScalar scalar = new RuntimeScalar();
                scalar.type = ro.type;
                scalar.value = ro.value;
                scalar.blessId = ro.blessId;
                replacement = scalar;
            }

            if (replacement != value && copy == null) {
                copy = new RuntimeList();
                copy.elements.addAll(result.elements.subList(0, i));
            }
            if (copy != null) {
                copy.elements.add(replacement);
            }
        }

        return copy != null ? copy : result;
    }

    /**
     * Keep the blessed invocant's referent alive for the duration of a method dispatch.
     * Nested {@code MortalList.flushAboveMark()} (e.g. from {@link RuntimeScalar#set})
     * can otherwise dequeue deferred decrements and run DESTROY on chain temporaries such as
     * {@code $db->query(...)->arrays} mid-callee — JDBC cursors appear truncated vs a lexical
     * holding the intermediate result (DBIx::Simple).
     */
    public static RuntimeBase acquireMethodInvocantHold(RuntimeScalar runtimeScalar) {
        RuntimeBase referent = methodInvocantHoldReferent(runtimeScalar);
        return referent == null ? null
                : new MethodInvocantHold(referent, PerlRuntime.current().executionState());
    }

    private static RuntimeBase methodInvocantHoldReferent(RuntimeScalar runtimeScalar) {
        RuntimeScalar v = runtimeScalar;
        while (v != null && v.type == RuntimeScalarType.READONLY_SCALAR) {
            v = (RuntimeScalar) v.value;
        }
        if (v == null || !RuntimeScalarType.isReference(v)) {
            return null;
        }
        if (!(v.value instanceof RuntimeBase base)) {
            return null;
        }
        if (base.blessId == 0) {
            return null;
        }
        if (base.isPerlDestroyed() || base.currentlyDestroying) {
            return null;
        }
        if (!base.isRefCountTracked()) {
            return null;
        }
        return base;
    }

    interface MethodInvocantLease {
        void release(boolean abandoned);
    }

    private static void acquireMethodInvocantLease(
            MethodInvocantLease lease, RuntimeBase referent,
            ExecutionRuntimeState ownerState, PerlOwnerSlot owner) {
        owner.acquireCountedMethodInvocantOwner(
                referent, "RuntimeCode.method invocant hold (+1)");
        referent.acquireTransientTraceOwner("method invocant hold", "RuntimeCode.acquireMethodInvocantHold");
        ownerState.methodInvocantHolds.add(lease);
    }

    private static void releaseMethodInvocantLease(
            MethodInvocantLease lease, RuntimeBase referent,
            ExecutionRuntimeState ownerState, PerlOwnerSlot owner, boolean abandoned) {
        if (!owner.isActive()) return;
        ownerState.methodInvocantHolds.remove(lease);
        referent.releaseTransientTraceOwner("method invocant hold", "RuntimeCode.MethodInvocantHold.release");
        MortalList.releaseCountedMethodInvocantOwner(referent, owner,
                "RuntimeCode.method invocant hold release (-1)", abandoned);
    }

    /** One call's invocant edge, kept separate from every other hold of the same value. */
    private static final class MethodInvocantHold extends RuntimeScalar implements MethodInvocantLease {
        private final RuntimeBase referent;
        private final ExecutionRuntimeState ownerState;
        private final PerlOwnerSlot owner = new PerlOwnerSlot(PerlOwnerSlot.Kind.ARGUMENT_VALUE);

        MethodInvocantHold(RuntimeBase referent, ExecutionRuntimeState ownerState) {
            this.referent = referent;
            this.ownerState = ownerState;
            acquireMethodInvocantLease(this, referent, ownerState, owner);
        }

        public void release(boolean abandoned) {
            releaseMethodInvocantLease(this, referent, ownerState, owner, abandoned);
        }
    }

    /** Internal dispatch does not expose its hold as a Perl runtime value. */
    private static final class CompactMethodInvocantHold implements MethodInvocantLease {
        private final RuntimeBase referent;
        private final ExecutionRuntimeState ownerState;
        private final PerlOwnerSlot owner = new PerlOwnerSlot(PerlOwnerSlot.Kind.ARGUMENT_VALUE);

        CompactMethodInvocantHold(RuntimeBase referent, ExecutionRuntimeState ownerState) {
            this.referent = referent;
            this.ownerState = ownerState;
            acquireMethodInvocantLease(this, referent, ownerState, owner);
        }

        public void release(boolean abandoned) {
            releaseMethodInvocantLease(this, referent, ownerState, owner, abandoned);
        }
    }

    static MethodInvocantLease acquireInternalMethodInvocantHold(RuntimeScalar invocant) {
        RuntimeBase referent = methodInvocantHoldReferent(invocant);
        return referent == null ? null
                : new CompactMethodInvocantHold(referent, PerlRuntime.current().executionState());
    }

    /** Release a hold returned by {@link #acquireMethodInvocantHold(RuntimeScalar)}. */
    public static void releaseMethodInvocantHold(RuntimeBase hold) {
        if (hold != null) ((MethodInvocantHold) hold).release(false);
    }

    private static RuntimeScalar.ArgumentAliasOwner acquireUntrackedMethodInvocantAlias(
            RuntimeScalar runtimeScalar, RuntimeBase countedInvocantHold) {
        if (countedInvocantHold != null) return null;
        RuntimeScalar invocant = runtimeScalar;
        while (invocant != null && invocant.type == RuntimeScalarType.READONLY_SCALAR) {
            invocant = (RuntimeScalar) invocant.value;
        }
        return invocant != null && RuntimeScalarType.isReference(invocant)
                ? invocant.retainArgumentAliasOwner() : null;
    }

    private static void releaseMethodInvocantAlias(
            RuntimeScalar.ArgumentAliasOwner argumentAliasHold) {
        if (argumentAliasHold != null) argumentAliasHold.release();
    }

    /** Retire an abandoned call's invocant edge without waiting for a result receiver. */
    public static void releaseAbandonedMethodInvocantHold(RuntimeBase hold) {
        if (hold != null) ((MethodInvocantHold) hold).release(true);
    }

    /** Current method-invocant owner depth, used to scope eval unwinding. */
    public static int methodInvocantHoldDepth(ExecutionRuntimeState executionState) {
        return executionState.methodInvocantHolds.size();
    }

    /** Current argument-staging depth, used to scope eval unwinding. */
    public static int callArgumentFrameDepth(ExecutionRuntimeState executionState) {
        return executionState.callArgumentFrames.size();
    }

    static boolean hasActiveCallArgumentFrame() {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        return runtime != null && !runtime.executionState().callArgumentFrames.isEmpty();
    }

    /**
     * Finish only argument frames and method-invocant owners created inside an
     * eval boundary. Argument aliases retire before the enclosing receiver hold,
     * matching the interpreter's eval-unwind order.
     */
    public static void unwindEvalMethodInvocantHolds(
            ExecutionRuntimeState executionState, int argumentDepth, int holdDepth) {
        int pendingBefore = MortalList.pendingSize();
        boolean releasedArguments = false;
        while (executionState.callArgumentFrames.size() > argumentDepth) {
            int last = executionState.callArgumentFrames.size() - 1;
            executionState.callArgumentFrames.get(last).finish();
            releasedArguments = true;
        }
        while (executionState.methodInvocantHolds.size() > holdDepth) {
            MethodInvocantLease hold = executionState.methodInvocantHolds
                    .get(executionState.methodInvocantHolds.size() - 1);
            hold.release(true);
        }
        if (releasedArguments) {
            // Argument-frame cleanup may queue releases above an outer mark.
            // Drain only those new entries: flushAboveMark also consumes older
            // caller-owned RETURN_VALUE entries that must survive this unwind
            // until the receiving scalar acquires them.
            MortalList.drainPendingSince(pendingBefore);
        }
    }

    private static boolean isReferenceToGlobInvocant(RuntimeScalar invocant) {
        if (invocant.type != REFERENCE || !(invocant.value instanceof RuntimeScalar inner)) {
            return false;
        }
        while (inner.type == READONLY_SCALAR) {
            inner = (RuntimeScalar) inner.value;
        }
        return inner.type == GLOB || inner.type == GLOBREFERENCE;
    }

    private static RuntimeGlob globInvocant(RuntimeScalar invocant) {
        if ((invocant.type == GLOB || invocant.type == GLOBREFERENCE)
                && invocant.value instanceof RuntimeGlob glob) {
            return glob;
        }
        if (invocant.type == REFERENCE && invocant.value instanceof RuntimeScalar inner) {
            while (inner.type == READONLY_SCALAR) {
                inner = (RuntimeScalar) inner.value;
            }
            if ((inner.type == GLOB || inner.type == GLOBREFERENCE)
                    && inner.value instanceof RuntimeGlob glob) {
                return glob;
            }
        }
        return null;
    }

    private static boolean isOpenGlobInvocant(RuntimeScalar invocant) {
        // Handles both stash-backed RuntimeGlob values and direct RuntimeIO
        // glob references (used by pipes, sockets, and selected handles).
        return RuntimeIO.getRuntimeIO(invocant) != null;
    }

    public static boolean isLvalueCode(RuntimeCode code) {
        if (code == null) return false;
        if (code.attributes != null) {
            java.util.List<String> attributes = code.attributes;
            int attributeCount = attributes.size();
            if (attributeCount == 1) {
                if ("lvalue".equals(attributes.get(0))) return true;
            } else if (attributeCount > 1 && attributes.contains("lvalue")) {
                return true;
            }
        }
        if ("CORE".equals(code.packageName) && "undef".equals(code.subName)) return true;
        return "CORE::undef".equals(code.referenceOriginFqn);
    }

    private static void restoreLazyAttributes(RuntimeCode code, java.util.List<String> savedAttributes) {
        if (savedAttributes == null || savedAttributes.isEmpty()) {
            return;
        }
        if (code.attributes == null) {
            code.attributes = new java.util.ArrayList<>(savedAttributes);
            return;
        }
        for (String attribute : savedAttributes) {
            if (!code.attributes.contains(attribute)) {
                code.attributes.add(attribute);
            }
        }
    }

    public static void requireLvalueCallable(RuntimeCode code, int callContext, String subroutineName) {
        if ((callContext != RuntimeContextType.LVALUE && callContext != RuntimeContextType.LVALUE_LIST)
                || isLvalueCode(code)
                || (code != null && (code.isConstantCv || code.constantValue != null))
                || (code != null && code.isTryExpressionWrapper)) {
            return;
        }

        String displayName = subroutineName;
        if ((displayName == null || displayName.isEmpty()) && code != null
                && code.packageName != null && code.subName != null) {
            displayName = code.packageName + "::" + code.subName;
        }
        if (displayName == null || displayName.isEmpty()) {
            displayName = "__ANON__";
        }

        throw new PerlCompilerException(
                "Can't modify non-lvalue subroutine call of &" + displayName);
    }

    private RuntimeList detachTryExpressionLvalueResult(RuntimeList result, int callContext) {
        if (!isTryExpressionWrapper
                || (callContext != RuntimeContextType.LVALUE
                && callContext != RuntimeContextType.LVALUE_LIST)
                || result == null
                || result instanceof RuntimeControlFlowList) {
            return result;
        }
        if (callContext == RuntimeContextType.LVALUE_LIST) {
            RuntimeList detached = new RuntimeList();
            for (RuntimeBase elem : result.elements) {
                RuntimeList values = elem.getList();
                for (RuntimeBase value : values.elements) {
                    detached.elements.add(value instanceof RuntimeScalar scalar ? scalar.clone() : value);
                }
            }
            return detached;
        }
        return result.cloneScalars();
    }
    
    public static void registerAnonymousSub(String className, Class<?> generatedClass) {
        PerlRuntime.current().runtimeCodeState().anonymousSubs.put(className, generatedClass);
    }

    public static void setMainCode(RuntimeCode code, Node body, ErrorMessageUtil locations) {
        code.cvOptree = CvOptree.fromMainBody(body, locations);
        code.hasBodyDefinition = true;
        PerlRuntime.current().runtimeCodeState().mainCode = code;
    }

    public static RuntimeCode getMainCode() {
        return PerlRuntime.current().runtimeCodeState().mainCode;
    }

    public static void registerDeparseSourceText(String className, String sourceText) {
        PerlRuntime.current().runtimeCodeState().deparseSourceTextsByClassName.put(className, sourceText);
    }

    public static String getDeparseSourceText(String className) {
        return PerlRuntime.current().runtimeCodeState().deparseSourceTextsByClassName.get(className);
    }

    public static void putInterpretedSub(String key, Object code) {
        PerlRuntime.current().runtimeCodeState().interpretedSubs.put(key, code);
    }

    public static Object getInterpretedSub(String key) {
        return PerlRuntime.current().runtimeCodeState().interpretedSubs.get(key);
    }

    public static void putEvalContext(String evalTag, EmitterContext context) {
        PerlRuntime.current().runtimeCodeState().evalContexts.put(evalTag, context);
    }

    public static void removeEvalContext(String evalTag) {
        PerlRuntime.current().runtimeCodeState().evalContexts.remove(evalTag);
    }

    private static EmitterContext getEvalContext(String evalTag) {
        return PerlRuntime.current().runtimeCodeState().evalContexts.get(evalTag);
    }

    public static void registerPadConstants(String className, RuntimeBase[] constants) {
        registerPadConstants(className, constants, Map.of(), Map.of());
    }

    public static void registerPadConstants(
            String className,
            RuntimeBase[] constants,
            Map<String, RuntimeBase[]> embeddedConstants,
            Map<String, Set<String>> embeddedDescendants) {
        RuntimeCodeRuntimeState state = PerlRuntime.current().runtimeCodeState();
        state.padConstantsByClassName.put(className,
                constants == null ? new RuntimeBase[0] : constants.clone());
        state.embeddedPadConstantsByClassName.put(className, copyPadConstantArrays(embeddedConstants));
        state.embeddedPadConstantDescendantsByClassName.put(
                className, copyPadConstantDescendants(embeddedDescendants));
    }

    /** Read a stable optree constant by generated code class and pad index. */
    public static RuntimeScalar getPadConstant(String className, int index) {
        RuntimeCode activeCode = getActiveCodeAt(0);
        RuntimeBase[] constants = activeCode == null
                ? null : activeCode.padConstantsForClass(className);
        if (constants == null || index < 0 || index >= constants.length
                || !(constants[index] instanceof RuntimeScalar)) {
            RuntimeCodeRuntimeState state = PerlRuntime.current().runtimeCodeState();
            constants = state.padConstantsByClassName.get(className);
        }
        if (constants == null || index < 0 || index >= constants.length
                || !(constants[index] instanceof RuntimeScalar scalar)) {
            throw new IllegalStateException(
                    "missing pad constant " + index + " for " + className);
        }
        return scalar;
    }

    private static Map<String, RuntimeBase[]> copyPadConstantArrays(
            Map<String, RuntimeBase[]> source) {
        if (source == null || source.isEmpty()) return Collections.emptyMap();
        Map<String, RuntimeBase[]> copy = new LinkedHashMap<>();
        source.forEach((name, values) -> copy.put(name,
                values == null ? new RuntimeBase[0] : values.clone()));
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, Set<String>> copyPadConstantDescendants(
            Map<String, Set<String>> source) {
        if (source == null || source.isEmpty()) return Collections.emptyMap();
        Map<String, Set<String>> copy = new LinkedHashMap<>();
        source.forEach((name, descendants) -> copy.put(name,
                descendants == null ? Collections.emptySet()
                        : Collections.unmodifiableSet(new LinkedHashSet<>(descendants))));
        return Collections.unmodifiableMap(copy);
    }

    public static void registerStableHashMutationMethod(
            String className, String[] keys) {
        if (className != null && keys != null && keys.length > 0 && keys.length <= 2) {
            RuntimeCodeRuntimeState state = PerlRuntime.current().runtimeCodeState();
            state.stableHashMutationMethodKeysByClassName.put(className, keys.clone());
        }
    }

    public static void attachStableHashMutationMethod(String className, RuntimeCode code) {
        if (className == null || code == null) return;
        String[] keys = PerlRuntime.current().runtimeCodeState()
                .stableHashMutationMethodKeysByClassName.remove(className);
        if (keys != null) code.stableHashMutationMethodKeys = keys;
        code.stableHashMutationShapeEligible = hasStableHashMutationMethodShape(code);
        code.stableHashMutationShapeFinalized = true;
    }

    private static boolean hasStableHashMutationMethodShape(RuntimeCode code) {
        String[] keys = code.stableHashMutationMethodKeys;
        return keys != null && keys.length > 0 && keys.length <= 2
                && !code.isMapGrepBlock && !code.isTryExpressionWrapper
                && !code.requiresJvmClosureFrame()
                && code.signatureSubName == null && code.signaturePositionalCount == 0
                && code.signatureNamedParams.isEmpty() && code.signatureSlurpySigil == null
                && (code.subroutine != null || code.methodHandle != null);
    }

    public static void registerDisabledWarnings(String className, Set<String> categories) {
        PerlRuntime.current().runtimeCodeState().disabledWarningsByClassName.put(
                className,
                categories == null || categories.isEmpty()
                        ? Collections.emptySet()
                        : Collections.unmodifiableSet(new LinkedHashSet<>(categories)));
    }
    // Method object representing the compiled subroutine (legacy - used by PerlModuleBase)
    public MethodHandle methodHandle;
    private record WarningBitsCache(Class<?> codeClass, String bits,
            org.perlonjava.runtime.CompilationRuntimeState state, int version) {}
    private volatile WarningBitsCache warningBitsCache;
    // Functional interface for direct subroutine invocation (preferred for generated classes)
    public PerlSubroutine subroutine;
    /** Compile-time CODE reference placeholder for this materialized CV. */
    private RuntimeCode definitionAlias;
    /** Weak placeholders whose compile-time CODE references alias this CV. */
    private final List<WeakReference<RuntimeCode>> definitionAliases = new ArrayList<>();
    /** Literal keys for the compiler-proven simple hash mutation method path. */
    public String[] stableHashMutationMethodKeys;
    private volatile StableHashMethodFieldCellCache stableHashMethodFieldCellCache;
    /** Immutable method-shape guard finalized once after compiled metadata is attached. */
    private boolean stableHashMutationShapeFinalized;
    private boolean stableHashMutationShapeEligible;
    public boolean isStatic;
    /** True for a `method` declared inside a Perl class. */
    public boolean isClassMethod;
    /** Synthetic constructor emitted for a Perl class declaration. */
    public boolean generatedClassConstructor;
    /** Anonymous CV implementing a Perl class ADJUST block. */
    public boolean classAdjustBlock;
    /** Declaring class for {@link #isClassMethod}. */
    public String declaringClass;
    public String autoloadVariableName = null;
    // Code object instance used during execution (legacy - used with methodHandle)
    public Object codeObject;
    // Prototype of the subroutine
    public String prototype;
    // Attributes associated with the subroutine
    public List<String> attributes = new ArrayList<>();
    public boolean isTryExpressionWrapper = false;
    /** A :lvalue CV whose direct result is a %hash{...} key/value slice. */
    public boolean returnsKeyValueHashSlice = false;
    /** A :lvalue CV whose direct result is a %array[...] index/value slice. */
    public boolean returnsIndexValueArraySlice = false;
    // Method context information for next::method support
    public String packageName;
    public String subName;
    // Source package for imported forward declarations (used for AUTOLOAD resolution)
    public String sourcePackage = null;
    /** Package at which an undefined named coderef was created, for B::CV provenance. */
    public String forwardReferencePackageName;
    // Historical marker for symbolic references created by \&{string}. A CODE
    // scalar is defined as a scalar value even when its underlying subroutine is
    // only declared; RuntimeCode.defined() still reports whether the subroutine
    // itself has an implementation.
    public boolean isSymbolicReference = false;
    // Stash slot from which an explicit CODE reference such as `\&Pkg::name`
    // was taken. Stored on the CV so detached scalar snapshots retain it.
    public String referenceOriginFqn = null;
    /** Last symbol-table name found for anonymous-name recovery. */
    private volatile String registeredCodeNameCache = null;
    /** CODE-table version for the cached name, including a cached miss. */
    private volatile long registeredCodeNameCacheVersion = Long.MIN_VALUE;
    // An undefined named CV assigned into a different typeglob must remain a
    // live alias when the source CV is defined later. Module::Install uses
    // `*authors = \&author` before dynamically installing `author`.
    public boolean hasForwardGlobAlias = false;
    // Undefined CV placeholders can already be cached independently by call
    // sites for both glob names. Keep those placeholders in one alias group so
    // a later definition can populate every cached CV in place.
    public List<RuntimeCode> forwardGlobAliases = new ArrayList<>();
    // Set only when interpreter bytecode lowers `*target = \&source` to a live
    // source-slot load. JVM compilation resolves later named subs at compile
    // time and must retain its existing replacement behavior.
    public boolean requiresForwardGlobAliasGroup = false;
    // A bodyless lexical sub becomes a real undefined CV only when code is
    // explicitly requested from it (for example, `*target = \&lexical`).
    // It must not resolve through an independently-defined package sub; its
    // definition arrives through the typeglob alias group that requested it.
    public boolean lexicalForwardGlobPlaceholder = false;
    /** True after the private lexical-forward CV has been installed in a glob. */
    public boolean lexicalForwardGlobAliasInstalled = false;
    // Flag to indicate this is a built-in operator
    public boolean isBuiltin = false;
    /** True when invoking this provider registers dynamic state in its caller's scope. */
    public boolean registersCallerScopeState = false;
    // Flag to indicate this was explicitly declared (sub foo; or sub foo { ... })
    // as opposed to auto-created by getGlobalCodeRef() for lookups.
    // In Perl 5, declared subs (even forward declarations) are visible via *{glob}{CODE}.
    public boolean isDeclared = false;
    /** True when undef cleared this CV's body without replacing its identity. */
    public boolean codeReferenceUndefined = false;
    /** True once this named CV has received an actual body, not just a declaration. */
    public boolean hasBodyDefinition = false;
    // Flag to indicate this is a closure prototype (the template CV before cloning).
    // In Perl 5, MODIFY_CODE_ATTRIBUTES receives the closure prototype for closures.
    // Calling a closure prototype should die with "Closure prototype called".
    public boolean isClosurePrototype = false;
    /** This anonymous CV is a noncapturing code template owned by its optree. */
    public boolean isOptreeCodeTemplate;
    /** Whether repeated evaluation may reuse this template's CV identity. */
    public boolean canReuseAnonymousCodeRefIdentity = true;
    // Anonymous CODE attributes are dispatched before backend compilation.
    // These flags carry built-in effects until the executable definition and
    // (for closures) captured environment are available.
    public boolean definitionPending = false;
    public boolean attributesDispatchedAtCompileTime = false;
    public boolean deferredConstAttribute = false;
    // Flag to indicate this code is a map/grep block - non-local return should propagate through it
    public boolean isMapGrepBlock = false;
    /** True for the synthetic CV backing a sort BLOCK pseudo-block. */
    public boolean isSortComparator = false;
    // Executable regex callbacks are Perl pseudo-blocks. They execute through
    // an implementation CV but must not add a caller() frame.
    public boolean isRegexCallbackPseudoBlock = false;
    // A callback compiled as part of qr// contributes Perl's anonymous-regex
    // frame to caller(), unlike an inline m// callback pseudo-block.
    public boolean isQuotedRegexCallback = false;
    // Executable regex interpolation may stringify an overloaded value into
    // source that references any lexical in the containing CV. Track live pad
    // cells for these rare CVs without enabling global Devel::LexAlias support.
    public boolean tracksRuntimeRegexLexicals = false;
    // Implementation callbacks such as map/grep do not introduce a Perl
    // subroutine scope, so their __SUB__ comes from the enclosing RuntimeCode.
    public boolean inheritsSelfReference = false;
    // Flag to indicate this code is an eval BLOCK - non-local return should propagate through it
    public boolean isEvalBlock = false;
    // Flag to indicate this CV has been explicitly renamed via Sub::Name::subname
    // (or Sub::Util::set_subname). When set, B::svref_2object($cv)->GV->NAME should
    // return the assigned name even if the resulting fully-qualified name does not
    // correspond to an installed stash entry — matching real-Perl XS Sub::Name
    // behaviour, where the CV's CvGV points to a free-floating GV with the name.
    public boolean explicitlyRenamed = false;
    public boolean lexicalSubDisplayName = false;
    /** A parser-validated closure warning emitted when this CV is created. */
    public String deferredClosureWarning;
    public String deferredClosureWarningLocation;
    public String deferredConstantCvError;

    /**
     * Source location of the start of this CV's body (Perl {@code B::CV->START->line} /
     * COP). Used by the stub {@code B} module; {@code 0} means unknown.
     */
    public String cvStartFile;
    public int cvStartLine;
    /** Source location immediately after the closing brace of an anonymous CV. */
    public String cvEndFile;
    public int cvEndLine;
    public CvOptree cvOptree;
    public String deparseSourceText;
    public int deparseFlags;
    public int deparseSourceOffset = -1;
    /** Exclusive source offset for the compiler-recorded subroutine span. */
    public int deparseSourceEnd = -1;
    public static final int DEPARSE_FLAG_STRICT = 1;
    public static final int DEPARSE_FLAG_WARNINGS = 2;
    /**
     * True when the parser recognized this CV as a compile-time constant sub
     * (for example {@code sub foo () { 1 }}). {@link #constantValue} covers
     * constants installed through {@code use constant} and stash assignment.
     */
    public boolean isConstantCv;

    /** True for a parser-recognized `sub () { $lexical }` constant CV. */
    public boolean isLexicalConstantCv;

    /**
     * When a coderef is installed with {@code *Package::name = $cr}, records the
     * stash slot FQN for method dispatch helpers without mutating
     * {@link #packageName}/{@link #subName}, which must stay anonymous for
     * {@code caller()} and {@code Sub::Util::subname()} unless the CV was renamed
     * via {@code Sub::Name}/{@code Sub::Util::set_subname}.
     */
    public String stashInstallPackage;
    public String stashInstallSub;
    /**
     * True once this CODE object has been installed in a package stash. After
     * the visible stash slot is deleted, weak refs to the CODE should not be
     * kept alive by stale internal owner records.
     */
    public boolean hadStashRef = false;
    /** True when Perl code explicitly materialized the CV's named typeglob. */
    public boolean explicitlyMaterializedGlob;
    /**
     * True when this CV was last installed with {@code *Pkg::name = $anonymous_cr}
     * (stash slot recorded, but not {@code Sub::Name}/{@code set_subname}).
     * Such subs must not use the fast {@code next::method} path.
     */
    public boolean installedViaAnonGlobAssign;

    // Depth of active recursive calls to this subroutine, used by the
    // "Deep recursion on subroutine" warning. Incremented on entry and
    // decremented in a finally-block on exit.
    // Active-call depth at which Perl emits the "Deep recursion on
    // subroutine" warning.  Perl's default PERL_SUB_DEPTH_WARN is 100.
    public static final int DEEP_RECURSION_WARN_DEPTH = 100;
    private static final int REGEX_CALLBACK_RECURSION_LIMIT = 64;

    // When the tail-call trampoline in the static apply() re-enters a sub,
    // we want to skip the "Deep recursion" tracking for that entry.
    // The goto &sub caller's `no warnings 'recursion'` scope has already
    // unwound by the time the trampoline runs, so we can't honor it; and
    // tail calls don't consume real Java stack, so a depth warning for
    // them is misleading anyway. Nested tail-call trampolines use an int
    // counter so re-entries only skip tracking for the outermost trampoline.
    /**
     * Increment the recursion depth counter and, if we've just crossed the
     * "Deep recursion on subroutine" threshold for the first time in this
     * recursion chain, emit a warning under the "recursion" warnings category.
     * Must be matched with a call to exitCall() in a finally-block.
     *
     * Map/grep/eval blocks are exempt so that map { ... } and eval { ... }
     * don't report their dispatch wrapper. Tail-call trampoline re-entries
     * are also exempt — see inTailCallTrampoline.
     */
    protected void enterCall() {
        enterCall(PerlRuntime.current().executionState());
    }

    private void enterCall(ExecutionRuntimeState executionState) {
        if (!callDepthTrackingRequired || isMapGrepBlock || isEvalBlock || isBuiltin) {
            return;
        }
        if (executionState.tailCallTrampolineDepth > 0) {
            return;
        }
        ExecutionRuntimeState.CallDepthState callState =
                executionState.callDepth(this);
        int depth = ++callState.depth;
        if (isRegexCallbackPseudoBlock && depth > REGEX_CALLBACK_RECURSION_LIMIT) {
            // Joni callback recursion consumes Java stack outside the matcher's
            // own backtracking stack. Bound it independently of -Xss so a
            // recursive callback cannot monopolize the process until the JVM
            // eventually exhausts a large configured stack.
            callState.depth--;
            throw new StackOverflowError("Infinite recursion via empty pattern");
        }
        if (depth >= DEEP_RECURSION_WARN_DEPTH && !callState.warned) {
            callState.warned = true;
            String name = (lexicalSubDisplayName && subName != null)
                    ? subName
                    : (packageName != null && subName != null)
                    ? packageName + "::" + subName
                    : (subName != null ? subName : "__ANON__");
            String warning = name.equals("__ANON__") || name.endsWith("::__ANON__")
                    ? "Deep recursion on anonymous subroutine"
                    : "Deep recursion on subroutine \"" + name + "\"";
            WarnDie.warnWithCategoryFromCode(
                    new RuntimeScalar(warning),
                    RuntimeScalarCache.scalarEmptyString,
                    "recursion",
                    WarningBitsRegistry.getCallSiteBits());
        }
    }

    /** Paired with enterCall() — decrements the recursion counter. */
    protected void exitCall() {
        exitCall(PerlRuntime.current().executionState());
    }

    private void exitCall(ExecutionRuntimeState executionState) {
        if (!callDepthTrackingRequired || isMapGrepBlock || isEvalBlock || isBuiltin) {
            return;
        }
        if (executionState.tailCallTrampolineDepth > 0) {
            return;
        }
        ExecutionRuntimeState.CallDepthState callState =
                executionState.callDepth(this);
        if (--callState.depth <= 0) {
            callState.depth = 0;
            callState.warned = false;
            executionState.releaseCallDepth(this);
        }
    }
    // State variables
    public Map<String, Boolean> stateVariableInitialized = new HashMap<>();
    public Map<String, RuntimeScalar> stateVariable = new HashMap<>();
    public Map<String, RuntimeArray> stateArray = new HashMap<>();
    public Map<String, RuntimeHash> stateHash = new HashMap<>();
    Map<String, RuntimeScalar> stateAggregateAliasOwners = new HashMap<>();
    Map<String, PerlOwnerSlot> stateScalarOwnerSlots = new HashMap<>();
    Map<String, PerlOwnerSlot> stateArrayOwnerSlots = new HashMap<>();
    Map<String, PerlOwnerSlot> stateHashOwnerSlots = new HashMap<>();
    Map<String, PerlOwnerSlot> stateAggregateAliasOwnerSlots = new HashMap<>();

    void bindStateScalar(String name, RuntimeScalar scalar) {
        PerlOwnerSlot replacementSlot = scalar.retainCodeStateOwner(this);
        RuntimeScalar previous = stateVariable.put(name, scalar);
        PerlOwnerSlot previousSlot = stateScalarOwnerSlots.put(name, replacementSlot);
        if (previous != null && (previous != scalar || previousSlot != replacementSlot)) {
            releaseStateScalarBinding(previous, previousSlot);
        }
    }

    private void bindStateAggregate(String name, RuntimeBase aggregate) {
        boolean array = aggregate instanceof RuntimeArray;
        String aliasKey = (array ? "@" : "%") + name;
        PerlOwnerSlot replacementSlot = aggregate.retainCodeStateOwner(this);
        RuntimeBase previous = array
                ? stateArray.put(name, (RuntimeArray) aggregate)
                : stateHash.put(name, (RuntimeHash) aggregate);
        PerlOwnerSlot previousSlot = array
                ? stateArrayOwnerSlots.put(name, replacementSlot)
                : stateHashOwnerSlots.put(name, replacementSlot);
        RuntimeScalar previousAlias = stateAggregateAliasOwners.remove(aliasKey);
        PerlOwnerSlot previousAliasSlot = stateAggregateAliasOwnerSlots.remove(aliasKey);
        if (previousAlias != null) releaseStateScalarBinding(previousAlias, previousAliasSlot);
        if (previous != null && previous != aggregate) {
            if (previousSlot != null) releaseStateAggregateBinding(previous, previousSlot);
            else if (previousAlias == null) {
                releaseStateAggregateBinding(previous, (PerlOwnerSlot) null);
            }
        } else if (previousSlot != null && previousSlot != replacementSlot) {
            releaseStateAggregateBinding(previous, previousSlot);
        }
    }

    void bindStateArray(String name, RuntimeArray array) {
        bindStateAggregate(name, array);
    }

    void bindStateHash(String name, RuntimeHash hash) {
        bindStateAggregate(name, hash);
    }

    void bindStateAggregateAlias(String name, RuntimeBase aggregate) {
        boolean array = aggregate instanceof RuntimeArray;
        String ownerKey = (array ? "@" : "%") + name;
        RuntimeScalar owner = new RuntimeScalar();
        owner.set(array ? ((RuntimeArray) aggregate).createAnonymousReference()
                : ((RuntimeHash) aggregate).createAnonymousReference());
        PerlOwnerSlot ownerSlot = owner.retainCodeStateOwner(this);
        RuntimeBase previous = array ? stateArray.put(name, (RuntimeArray) aggregate)
                : stateHash.put(name, (RuntimeHash) aggregate);
        RuntimeScalar previousOwner = stateAggregateAliasOwners.put(ownerKey, owner);
        PerlOwnerSlot previousOwnerSlot = stateAggregateAliasOwnerSlots.put(ownerKey, ownerSlot);
        PerlOwnerSlot previousAggregateSlot = array
                ? stateArrayOwnerSlots.remove(name) : stateHashOwnerSlots.remove(name);
        if (previousOwner != null) releaseStateScalarBinding(previousOwner, previousOwnerSlot);
        if (previous != null) releaseStateAggregateBinding(previous, previousAggregateSlot);
    }

    /** Retire this CV's persistent pad bindings at final CV destruction. */
    void releaseStateStorage() {
        clearPadConstantWeakRefs();
        if (stateVariable.isEmpty() && stateArray.isEmpty() && stateHash.isEmpty()
                && stateAggregateAliasOwners.isEmpty()
                && stateScalarOwnerSlots.isEmpty() && stateArrayOwnerSlots.isEmpty()
                && stateHashOwnerSlots.isEmpty() && stateAggregateAliasOwnerSlots.isEmpty()) {
            stateVariableInitialized.clear();
            return;
        }
        // Detach all bindings before cleanup: destructors may re-enter Perl.
        // State aliases can address the same cell under more than one name.
        Map<RuntimeScalar, List<PerlOwnerSlot>> scalarBindings = new IdentityHashMap<>();
        for (Map.Entry<String, RuntimeScalar> entry : stateVariable.entrySet()) {
            addStateScalarBinding(
                    scalarBindings, entry.getValue(), stateScalarOwnerSlots.get(entry.getKey()));
        }
        for (Map.Entry<String, RuntimeScalar> entry : stateAggregateAliasOwners.entrySet()) {
            addStateScalarBinding(scalarBindings, entry.getValue(),
                    stateAggregateAliasOwnerSlots.get(entry.getKey()));
        }
        Map<RuntimeBase, List<PerlOwnerSlot>> aggregateBindings = new IdentityHashMap<>();
        for (var entry : stateArray.entrySet()) {
            if (!stateAggregateAliasOwners.containsKey("@" + entry.getKey())) {
                addStateAggregateBinding(aggregateBindings, entry.getValue(),
                        stateArrayOwnerSlots.get(entry.getKey()));
            }
        }
        for (var entry : stateHash.entrySet()) {
            if (!stateAggregateAliasOwners.containsKey("%" + entry.getKey())) {
                addStateAggregateBinding(aggregateBindings, entry.getValue(),
                        stateHashOwnerSlots.get(entry.getKey()));
            }
        }
        stateVariable.clear();
        stateArray.clear();
        stateHash.clear();
        stateAggregateAliasOwners.clear();
        stateScalarOwnerSlots.clear();
        stateArrayOwnerSlots.clear();
        stateHashOwnerSlots.clear();
        stateAggregateAliasOwnerSlots.clear();
        stateVariableInitialized.clear();
        for (Map.Entry<RuntimeScalar, List<PerlOwnerSlot>> entry : scalarBindings.entrySet()) {
            releaseStateScalarBinding(entry.getKey(), entry.getValue());
        }
        for (Map.Entry<RuntimeBase, List<PerlOwnerSlot>> entry : aggregateBindings.entrySet()) {
            releaseStateAggregateBinding(entry.getKey(), entry.getValue());
        }
    }

    private static void addStateScalarBinding(
            Map<RuntimeScalar, List<PerlOwnerSlot>> bindings,
            RuntimeScalar scalar, PerlOwnerSlot ownerSlot) {
        if (scalar == null) return;
        bindings.computeIfAbsent(scalar, ignored -> new ArrayList<>());
        if (ownerSlot != null) bindings.get(scalar).add(ownerSlot);
    }

    private static void addStateAggregateBinding(
            Map<RuntimeBase, List<PerlOwnerSlot>> bindings,
            RuntimeBase aggregate, PerlOwnerSlot ownerSlot) {
        if (aggregate == null) return;
        bindings.computeIfAbsent(aggregate, ignored -> new ArrayList<>());
        if (ownerSlot != null) bindings.get(aggregate).add(ownerSlot);
    }

    private static void releaseStateScalarBinding(RuntimeScalar scalar, PerlOwnerSlot ownerSlot) {
        releaseStateScalarBinding(scalar,
                ownerSlot == null ? Collections.emptyList() : List.of(ownerSlot));
    }

    private static void releaseStateScalarBinding(
            RuntimeScalar scalar, List<PerlOwnerSlot> ownerSlots) {
        if (scalar == null) return;
        scalar.localBindingExists = false;
        RuntimeScalar.scopeExitCleanup(scalar);
        for (PerlOwnerSlot ownerSlot : ownerSlots) {
            scalar.releaseCodeStateOwner(ownerSlot);
        }
    }

    private static void releaseStateAggregateBinding(RuntimeBase aggregate,
                                                     PerlOwnerSlot ownerSlot) {
        releaseStateAggregateBinding(aggregate,
                ownerSlot == null ? Collections.emptyList() : List.of(ownerSlot));
    }

    private static void releaseStateAggregateBinding(
            RuntimeBase aggregate, List<PerlOwnerSlot> ownerSlots) {
        if (aggregate == null) return;
        if (aggregate instanceof RuntimeArray array) MortalList.scopeExitCleanupArray(array);
        else if (aggregate instanceof RuntimeHash hash) MortalList.scopeExitCleanupHash(hash);
        for (PerlOwnerSlot ownerSlot : ownerSlots) {
            aggregate.releaseCodeStateOwner(ownerSlot);
        }
        if (aggregate instanceof RuntimeArray array) MortalList.scopeExitCleanupArray(array);
        else if (aggregate instanceof RuntimeHash hash) MortalList.scopeExitCleanupHash(hash);
    }

    /** Reconstruct direct owner slots for independently cloned CODE state storage. */
    void retainClonedStateOwnerSlots() {
        for (Map.Entry<String, RuntimeScalar> entry : stateVariable.entrySet()) {
            stateScalarOwnerSlots.put(entry.getKey(), entry.getValue().retainCodeStateOwner(this));
        }
        for (Map.Entry<String, RuntimeScalar> entry : stateAggregateAliasOwners.entrySet()) {
            stateAggregateAliasOwnerSlots.put(entry.getKey(),
                    entry.getValue().retainCodeStateOwner(this));
        }
        for (Map.Entry<String, RuntimeArray> entry : stateArray.entrySet()) {
            if (!stateAggregateAliasOwners.containsKey("@" + entry.getKey())) {
                stateArrayOwnerSlots.put(entry.getKey(),
                        entry.getValue().retainCodeStateOwner(this));
            }
        }
        for (Map.Entry<String, RuntimeHash> entry : stateHash.entrySet()) {
            if (!stateAggregateAliasOwners.containsKey("%" + entry.getKey())) {
                stateHashOwnerSlots.put(entry.getKey(),
                        entry.getValue().retainCodeStateOwner(this));
            }
        }
    }

    boolean hasStateScalarOwner(RuntimeScalar scalar, PerlOwnerSlot ownerSlot) {
        if (scalar == null || ownerSlot == null
                || ownerSlot.kind() != PerlOwnerSlot.Kind.CODE_STATE
                || ownerSlot.captureOwner() != this || ownerSlot.referent() != scalar
                || !ownerSlot.isActive()) {
            return false;
        }
        for (Map.Entry<String, RuntimeScalar> entry : stateVariable.entrySet()) {
            if (entry.getValue() == scalar && stateScalarOwnerSlots.get(entry.getKey()) == ownerSlot) {
                return true;
            }
        }
        for (Map.Entry<String, RuntimeScalar> entry : stateAggregateAliasOwners.entrySet()) {
            if (entry.getValue() == scalar
                    && stateAggregateAliasOwnerSlots.get(entry.getKey()) == ownerSlot) {
                return true;
            }
        }
        return false;
    }

    boolean hasCurrentStateOwner(RuntimeBase value, PerlOwnerSlot ownerSlot) {
        if (value == null || ownerSlot == null
                || ownerSlot.kind() != PerlOwnerSlot.Kind.CODE_STATE
                || ownerSlot.captureOwner() != this || ownerSlot.referent() != value
                || !ownerSlot.isActive()) {
            return false;
        }
        if (value instanceof RuntimeScalar scalar) {
            return hasStateScalarOwner(scalar, ownerSlot);
        }
        if (value instanceof RuntimeArray array) {
            for (Map.Entry<String, RuntimeArray> entry : stateArray.entrySet()) {
                if (entry.getValue() == array
                        && stateArrayOwnerSlots.get(entry.getKey()) == ownerSlot) {
                    return true;
                }
            }
            return false;
        }
        if (value instanceof RuntimeHash hash) {
            for (Map.Entry<String, RuntimeHash> entry : stateHash.entrySet()) {
                if (entry.getValue() == hash
                        && stateHashOwnerSlots.get(entry.getKey()) == ownerSlot) {
                    return true;
                }
            }
        }
        return false;
    }
    public RuntimeList constantValue;
    // Field to hold the thread compiling this code
    public Supplier<Void> compilerSupplier;
    // Self-reference for __SUB__ (set after construction for InterpretedCode)
    public RuntimeScalar __SUB__;
    /** Lexical $^H flags active at this code object's entry. */
    public int lexicalHints;
    private Set<String> lexicalDisabledWarningCategories = Collections.emptySet();

    public void setLexicalDisabledWarningCategories(Set<String> categories) {
        lexicalDisabledWarningCategories = categories == null || categories.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(categories));
    }

    public Set<String> getLexicalDisabledWarningCategories() {
        return lexicalDisabledWarningCategories;
    }

    /** Assign the enclosing Perl subroutine as an implementation callback's __SUB__. */
    public static void inheritSelfReference(RuntimeScalar callbackRef, RuntimeScalar enclosingRef) {
        if (callbackRef == null || !(callbackRef.value instanceof RuntimeCode code)) {
            return;
        }
        code.__SUB__ = enclosingRef;
        Object implementation = code.codeObject != null ? code.codeObject : code.subroutine;
        if (implementation != null) {
            try {
                Field field = implementation.getClass().getDeclaredField("__SUB__");
                field.set(implementation, enclosingRef);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Unable to inherit __SUB__ for callback", e);
            }
        }
    }

    /** Restore this CODE value's own __SUB__ reference after an ithread clone. */
    void restoreClonedSelfReference(RuntimeScalar selfRef) {
        __SUB__ = selfRef;
        Object implementation = codeObject != null ? codeObject : subroutine;
        if (implementation == null || implementation instanceof org.perlonjava.backend.bytecode.InterpretedCode) {
            return;
        }
        try {
            Field field = implementation.getClass().getDeclaredField("__SUB__");
            field.set(implementation, selfRef);
        } catch (NoSuchFieldException ignored) {
            // Native/Java-backed implementations have no generated __SUB__ field.
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Unable to restore cloned __SUB__ reference", e);
        }
    }

    /**
     * Captured RuntimeScalar variables from the enclosing scope.
     * Set by {@link #makeCodeObject} for closures that capture lexical variables.
     * Used to properly track blessed object lifetimes across closure boundaries:
     * captured variables' blessed refs should not be destroyed at the inner scope
     * exit, but only when the closure itself is released.
     */
    public RuntimeScalar[] capturedScalars;

    /** One owner identity for each captured scalar pad cell. */
    public PerlOwnerSlot[] capturedScalarOwnerSlots;

    /** Generated closure fields were copied into capturedScalars/aggregates. */
    public boolean captureFieldsRecorded;

    /**
     * Captured aggregate lexicals (arrays/hashes). Their element cleanup is
     * deferred while the closure keeps the aggregate alive.
     */
    public RuntimeBase[] capturedAggregates;

    /** Owner slots that retain each captured aggregate pad for Perl closure lifetime. */
    public PerlOwnerSlot[] capturedAggregateOwnerSlots;

    /** Record Perl owner slots for an interpreted closure's explicit pad captures. */
    public void recordCapturedVariableOwners(RuntimeBase[] capturedVariables) {
        if (capturedVariables == null || capturedVariables.length == 0) return;
        List<RuntimeScalar> scalars = new ArrayList<>();
        List<PerlOwnerSlot> scalarOwnerSlots = new ArrayList<>();
        List<RuntimeBase> aggregates = new ArrayList<>();
        List<PerlOwnerSlot> aggregateOwnerSlots = new ArrayList<>();
        Set<RuntimeScalar> seenScalars = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<RuntimeBase> seenAggregates = Collections.newSetFromMap(new IdentityHashMap<>());
        for (RuntimeBase captured : capturedVariables) {
            if (captured instanceof RuntimeScalar scalar) {
                if (!seenScalars.add(scalar)) continue;
                scalars.add(scalar);
                scalarOwnerSlots.add(scalar.retainClosureCaptureSlot(this));
            } else if (captured instanceof RuntimeArray || captured instanceof RuntimeHash) {
                if (!seenAggregates.add(captured)) continue;
                aggregates.add(captured);
                aggregateOwnerSlots.add(captured.retainClosureCaptureOwner(this));
            }
        }
        if (!scalars.isEmpty()) {
            capturedScalars = scalars.toArray(new RuntimeScalar[0]);
            capturedScalarOwnerSlots = scalarOwnerSlots.toArray(new PerlOwnerSlot[0]);
        }
        if (!aggregates.isEmpty()) {
            capturedAggregates = aggregates.toArray(new RuntimeBase[0]);
            capturedAggregateOwnerSlots = aggregateOwnerSlots.toArray(new PerlOwnerSlot[0]);
        }
        if (!scalars.isEmpty() || !aggregates.isEmpty()) startRefCountTracking();
    }

    /** Bytecode bridge for a JVM subroutine that fell back to the interpreter. */
    public static InterpretedCode recordInterpretedCaptureOwners(
            InterpretedCode code, RuntimeBase[] capturedVariables) {
        code.recordCapturedVariableOwners(capturedVariables);
        return code;
    }

    private static final class RetiredCaptureEdges {
        private final RuntimeScalar[] scalars;
        private final PerlOwnerSlot[] scalarOwnerSlots;
        private final RuntimeBase[] aggregates;
        private final PerlOwnerSlot[] aggregateOwnerSlots;
        private final Set<PerlOwnerSlot> retainedOwnerSlots;

        private RetiredCaptureEdges(RuntimeCode previous, RuntimeCode replacement) {
            this(previous, captureOwnerSlots(replacement));
        }

        private RetiredCaptureEdges(
                RuntimeCode previous, Set<PerlOwnerSlot> retainedOwnerSlots) {
            scalars = previous.capturedScalars;
            scalarOwnerSlots = previous.capturedScalarOwnerSlots;
            aggregates = previous.capturedAggregates;
            aggregateOwnerSlots = previous.capturedAggregateOwnerSlots;
            this.retainedOwnerSlots = retainedOwnerSlots;
        }

        private boolean isEmpty() {
            return (scalars == null || scalars.length == 0)
                    && (aggregates == null || aggregates.length == 0);
        }
    }

    private final List<RetiredCaptureEdges> pendingRetiredCaptureEdges = new ArrayList<>();

    private static Set<PerlOwnerSlot> captureOwnerSlots(RuntimeCode code) {
        Set<PerlOwnerSlot> slots = Collections.newSetFromMap(new IdentityHashMap<>());
        if (code.capturedScalarOwnerSlots != null) {
            for (PerlOwnerSlot slot : code.capturedScalarOwnerSlots) {
                if (slot != null) slots.add(slot);
            }
        }
        if (code.capturedAggregateOwnerSlots != null) {
            for (PerlOwnerSlot slot : code.capturedAggregateOwnerSlots) {
                if (slot != null) slots.add(slot);
            }
        }
        return slots;
    }

    /**
     * Whether this CV currently owns any closure or persistent-state edges.
     * Root selection uses these slot identities directly; reflective capture
     * discovery and retired-edge history are not Perl ownership proofs.
     */
    boolean hasActiveOwnedCaptureEdges() {
        if (hasActiveCaptureEdges(capturedScalars, capturedScalarOwnerSlots)
                || hasActiveCaptureEdges(capturedAggregates, capturedAggregateOwnerSlots)) {
            return true;
        }
        for (RetiredCaptureEdges captures : pendingRetiredCaptureEdges) {
            if (hasActiveCaptureEdges(captures.scalars, captures.scalarOwnerSlots)
                    || hasActiveCaptureEdges(captures.aggregates, captures.aggregateOwnerSlots)) {
                return true;
            }
        }
        for (Map.Entry<String, RuntimeScalar> entry : stateVariable.entrySet()) {
            if (hasCurrentStateOwner(entry.getValue(), stateScalarOwnerSlots.get(entry.getKey()))) {
                return true;
            }
        }
        for (Map.Entry<String, RuntimeScalar> entry : stateAggregateAliasOwners.entrySet()) {
            if (hasCurrentStateOwner(
                    entry.getValue(), stateAggregateAliasOwnerSlots.get(entry.getKey()))) {
                return true;
            }
        }
        for (Map.Entry<String, RuntimeArray> entry : stateArray.entrySet()) {
            if (hasCurrentStateOwner(entry.getValue(), stateArrayOwnerSlots.get(entry.getKey()))) {
                return true;
            }
        }
        for (Map.Entry<String, RuntimeHash> entry : stateHash.entrySet()) {
            if (hasCurrentStateOwner(entry.getValue(), stateHashOwnerSlots.get(entry.getKey()))) {
                return true;
            }
        }
        return false;
    }

    private boolean hasActiveCaptureEdges(RuntimeBase[] values, PerlOwnerSlot[] ownerSlots) {
        if (values == null || ownerSlots == null) return false;
        int count = Math.min(values.length, ownerSlots.length);
        for (int i = 0; i < count; i++) {
            RuntimeBase value = values[i];
            PerlOwnerSlot ownerSlot = ownerSlots[i];
            PerlOwnerSlot.Kind expectedKind = value instanceof RuntimeScalar
                    ? PerlOwnerSlot.Kind.SCALAR_CAPTURE : PerlOwnerSlot.Kind.CLOSURE_PAD;
            if (value != null && ownerSlot != null && ownerSlot.isActive()
                    && ownerSlot.kind() == expectedKind
                    && ownerSlot.captureOwner() == this
                    && ownerSlot.referent() == value) {
                return true;
            }
        }
        return false;
    }

    /** Live lexical containers keyed by their Perl pad names for PadWalker. */
    public Map<String, RuntimeBase> closedOverVariables;
    private volatile long closedOverVariablesVersion;

    /** Capability marker for a guarded captured-integer addition closure. */
    public boolean directLeafIntegerAddition;
    /** Captured pad names in the source addition order. */
    private String[] directLeafIntegerAdditionCaptureNames;
    private volatile DirectLeafIntegerAdditionCaptureCache directLeafIntegerAdditionCaptureCache;

    private record DirectLeafIntegerAdditionCaptureCache(
            Map<String, RuntimeBase> owner, long version, RuntimeScalar[] cells) { }

    /** Update a closure's named capture map and invalidate cached capture cells. */
    public synchronized void putClosedOverVariable(String name, RuntimeBase value) {
        closedOverVariablesVersion++;
        directLeafIntegerAdditionCaptureCache = null;
        if (closedOverVariables == null) {
            closedOverVariables = new LinkedHashMap<>();
        }
        closedOverVariables.put(name, value);
        closedOverVariablesVersion++;
    }

    /** Lexicals declared by this CV, exposed by PadWalker::peek_sub. */
    public Set<String> lexicalVariableNames;

    /** Compile-time {@code our} aliases visible in this CV (name to package). */
    public Map<String, String> ourVariableRegistry;

    /**
     * {@code our} declarations made directly in this CV's own body (name to
     * package). Kept apart from {@link #ourVariableRegistry}, which seeds eval
     * STRING aliases and must only contain declarations visible where the CV
     * was defined. Read by PadWalker::peek_our and regex callback snapshots.
     */
    public Map<String, String> declaredOurVariables;

    /**
     * Attach the lexical names declared directly by an anonymous subroutine.
     * Returning the original scalar keeps this convenient for JVM bytecode
     * emission, where the CODE reference is already on the operand stack.
     */
    public static RuntimeScalar attachLexicalVariableNames(
            RuntimeScalar codeRef, String[] variableNames) {
        if (codeRef != null && codeRef.value instanceof RuntimeCode code) {
            code.lexicalVariableNames = variableNames == null
                    ? null
                    : new java.util.LinkedHashSet<>(java.util.Arrays.asList(variableNames));
        }
        return codeRef;
    }

    /** Mark a generated CODE value as requiring live lexical regex-source access. */
    public static RuntimeScalar markRuntimeRegexLexicals(RuntimeScalar codeRef) {
        if (codeRef != null && codeRef.value instanceof RuntimeCode code) {
            code.tracksRuntimeRegexLexicals = true;
        }
        return codeRef;
    }

    /** Mark the narrow generated closure shape accepted by the direct scalar entry. */
    public static RuntimeScalar markDirectLeafIntegerAddition(RuntimeScalar codeRef,
                                                               String[] captureNames) {
        if (codeRef != null && codeRef.value instanceof RuntimeCode code
                && !(code instanceof InterpretedCode) && captureNames != null
                && captureNames.length != 0 && code.closedOverVariables != null) {
            for (String captureName : captureNames) {
                if (!(code.closedOverVariables.get(captureName) instanceof RuntimeScalar)) return codeRef;
            }
            code.directLeafIntegerAdditionCaptureNames = captureNames.clone();
            RuntimeScalar[] captures = new RuntimeScalar[captureNames.length];
            for (int i = 0; i < captureNames.length; i++) {
                captures[i] = (RuntimeScalar) code.closedOverVariables.get(captureNames[i]);
            }
            code.directLeafIntegerAdditionCaptureCache =
                    new DirectLeafIntegerAdditionCaptureCache(
                            code.closedOverVariables, code.closedOverVariablesVersion, captures);
            code.directLeafIntegerAddition = true;
        }
        return codeRef;
    }

    /** Devel::LexAlias replacements applied when a lexical is instantiated. */
    public Map<String, RuntimeBase> lexicalAliases;

    public RuntimeBase resolveLexicalAlias(String variableName, RuntimeBase defaultValue) {
        RuntimeBase cell = defaultValue;
        // A forward goto can reach reference generation before this lexical's
        // declaration has initialized its register. The refgen path binds the
        // materialized pad cell in the active frame; retain it only when a
        // scalar reference has actually exposed that cell. Ordinary loop or
        // repeated declaration execution still receives a fresh lexical.
        RuntimeBase activeCell = findBoundActiveLexical(this, variableName);
        if (activeCell instanceof RuntimeScalar scalar
                // A tied lexical's storage is declaration-local. Reusing it
                // for a later shadowing declaration leaks the old tie into
                // the new lexical cell.
                && scalar.type != RuntimeScalarType.TIED_SCALAR
                // A prior block invocation can have exposed its lexical to
                // Internals::SvREADONLY.  That cell is no longer valid
                // writable storage for the next invocation: retain the new
                // declaration cell instead of resurrecting the readonly one.
                && !(scalar instanceof RuntimeScalarReadOnly)
                && scalar.type != RuntimeScalarType.READONLY_SCALAR
                && scalar.consumeMaterializedForwardReference()) {
            cell = scalar;
        }
        if (lexicalAliases != null) {
            RuntimeBase replacement = lexicalAliases.get(variableName);
            if (replacement != null) cell = replacement;
        }
        tagGeneratedLexicalSubCell(variableName, cell);
        registerActiveLexical(this, variableName, cell);
        return cell;
    }

    private static RuntimeBase findBoundActiveLexical(RuntimeCode code, String variableName) {
        PerlRuntime runtime = PerlRuntime.current();
        Deque<ActiveLexicalFrame> frames = activeLexicalFrames(runtime.executionState());
        ActiveLexicalFrame top = frames.peek();
        if (top != null && sameLogicalCode(top.code(), code)) {
            return top.cells().get(variableName);
        }
        for (ActiveLexicalFrame frame : frames) {
            if (sameLogicalCode(frame.code(), code)) {
                RuntimeBase cell = frame.cells().get(variableName);
                if (cell != null) return cell;
            }
        }
        return null;
    }

    /** Refresh a live lexical binding after foreach replaces its alias cell. */
    public void bindActiveLexical(String variableName, RuntimeBase cell) {
        tagGeneratedLexicalSubCell(variableName, cell);
        registerActiveLexical(this, variableName, cell);
    }

    /** Drop a binding only when the departing scope still owns that exact cell. */
    public void unbindActiveLexical(String variableName, RuntimeBase cell) {
        PerlRuntime runtime = PerlRuntime.current();
        for (ActiveLexicalFrame frame : activeLexicalFrames(runtime.executionState())) {
            if (sameLogicalCode(frame.code(), this)
                    && frame.cells().get(variableName) == cell) {
                frame.remove(variableName);
                return;
            }
        }
        if (runtime.executionState().topLevelLexicals.get(variableName) == cell) {
            runtime.executionState().topLevelLexicals.remove(variableName);
            PerlOwnerSlot ownerSlot = runtime.executionState().topLevelLexicalOwnerSlots
                    .remove(variableName);
            if (ownerSlot != null) ownerSlot.release();
        }
    }

    /**
     * Exception handler for generated subroutines whose lexicals are not
     * registered on {@link MyVarCleanupStack} (see CleanupNeededVisitor).
     * Any operator can throw, so without this a lexical that copied a
     * reference argument would keep its referent's count after the frame is
     * gone. $SIG{__DIE__} runs first because Perl calls it before unwinding,
     * while these lexicals still own their values. Non-local returns and
     * exit keep their established handling at the call boundary.
     *
     * @return the throwable the generated handler must rethrow
     */
    public static Throwable retireUnregisteredLexicalsOnThrow(
            Throwable thrown, Object[] locals, String[] scalarNames) {
        if (thrown instanceof PerlNonLocalReturnException
                || thrown instanceof PerlExitException
                || thrown instanceof PerlThreadExitException) {
            return thrown;
        }
        if (thrown instanceof RuntimeException runtimeException) {
            thrown = WarnDie.maybeInvokeUnhandledDieHandler(runtimeException);
        }
        for (int i = 0; i < locals.length; i++) {
            Object local = locals[i];
            if (local == null) continue;
            MortalList.evalExceptionScopeCleanup(local);
            if (scalarNames[i] != null && local instanceof RuntimeBase cell) {
                unbindCurrentActiveLexical(cell, scalarNames[i]);
            }
        }
        return thrown;
    }

    /** Unbind the innermost exact name/cell binding when a backend unwinds a scope. */
    public static void unbindCurrentActiveLexical(RuntimeBase cell, String variableName) {
        if (cell == null || variableName == null || PerlRuntime.currentOrNull() == null) return;
        PerlRuntime runtime = PerlRuntime.current();
        for (ActiveLexicalFrame frame : activeLexicalFrames(runtime.executionState())) {
            if (frame.cells().get(variableName) == cell) {
                frame.remove(variableName);
                return;
            }
        }
        if (runtime.executionState().topLevelLexicals.get(variableName) == cell) {
            runtime.executionState().topLevelLexicals.remove(variableName);
            PerlOwnerSlot ownerSlot = runtime.executionState().topLevelLexicalOwnerSlots
                    .remove(variableName);
            if (ownerSlot != null) ownerSlot.release();
        }
    }

    /**
     * Generated storage for a bodyless lexical sub is an undefined scalar,
     * but calls through it require Perl's named-sub diagnostic.  Normal
     * lexical declarations acquire their cell here (rather than through the
     * state-variable store), so preserve that source identity at binding time.
     */
    private void tagGeneratedLexicalSubCell(String variableName, RuntimeBase cell) {
        if (!(cell instanceof RuntimeScalar scalar) || scalar.lexicalSubName != null
                || !variableName.contains("__lexsub_")) {
            return;
        }
        String name = variableName.startsWith("$") ? variableName.substring(1) : variableName;
        int marker = name.lastIndexOf("__lexsub_");
        if (marker <= 0) {
            return;
        }
        String suffix = name.substring(marker + "__lexsub_".length());
        boolean packageCodePreexisted = suffix.startsWith("preexisting_");
        if (packageCodePreexisted) {
            suffix = suffix.substring("preexisting_".length());
        }
        if (suffix.isEmpty() || !suffix.chars().allMatch(Character::isDigit)) {
            return;
        }
        scalar.lexicalSubName = name.substring(0, marker);
        scalar.lexicalSubPackageName = packageName;
        scalar.lexicalSubPackageCodeDefinedAtDeclaration = packageCodePreexisted;
    }

    public static void bindActiveLexical(
            RuntimeBase cell, RuntimeScalar codeRef, String variableName) {
        if (codeRef != null && codeRef.value instanceof RuntimeCode code) {
            code.bindActiveLexical(variableName, cell);
            return;
        }
        RuntimeCode active = getActiveCodeAt(0);
        if (active != null) {
            active.bindActiveLexical(variableName, cell);
        }
    }

    public static RuntimeBase resolveLexicalAlias(
            RuntimeBase defaultValue, RuntimeScalar codeRef, String variableName) {
        if (codeRef != null && codeRef.value instanceof RuntimeCode code) {
            return code.resolveLexicalAlias(variableName, defaultValue);
        }
        // Top-level code has no Perl-visible __SUB__, but it still owns a real
        // active lexical frame. Runtime regex source admitted by `use re eval`
        // must capture those live cells just like eval STRING does.
        RuntimeCode active = getActiveCodeAt(0);
        if (active != null) {
            return active.resolveLexicalAlias(variableName, defaultValue);
        }
        return defaultValue;
    }

    public void setLexicalAlias(String variableName, RuntimeBase replacement) {
        if (lexicalVariableNames == null || !lexicalVariableNames.contains(variableName)) {
            return;
        }
        if (lexicalAliases == null) lexicalAliases = new HashMap<>();
        lexicalAliases.put(variableName, replacement);
    }

    /**
     * Legacy diagnostic field retained for Java source compatibility.
     * Lifecycle decisions use the current CODE_SLOT owner identities instead.
     */
    public int stashRefCount = 0;
    /** All GP/CODE edges for this CV use counted slot identities. */
    boolean hasCountedCodeSlots;
    // Conservative compatibility-index metadata survives ownership retirement
    // when embedding code still holds a CV descriptor. It retains no captures.
    boolean retiredOwnedEdges;

    /** Cached scalar constants referenced via backslash inside this CV's optree. */
    public RuntimeBase[] padConstants;
    /** One identity for each strong constant edge held by this optree. */
    private final List<PerlOwnerSlot> padConstantOwnerSlots = new ArrayList<>();
    /** Noncapturing anonymous CV templates held by their containing optree. */
    private final Map<Object, PerlOwnerSlot> codeTemplateOwnerSlots = new LinkedHashMap<>();
    /** One callable CV per noncapturing anonymous optree on the JVM backend. */
    private final Map<Class<?>, java.lang.ref.WeakReference<RuntimeCode>> noncapturingAnonymousCodeRefs =
            new IdentityHashMap<>();
    /** Strong CV edges owned by this optree's compiled direct named-call sites. */
    private final List<CompiledDirectCallSite> compiledDirectCallSiteOwners = new ArrayList<>();
    private final Map<String, Map<Integer, CompiledDirectCallSite>>
            compiledDirectCallSitesByClassName = new LinkedHashMap<>();
    /** Direct constants for this CV and embedded anonymous optrees. */
    private final Map<String, RuntimeBase[]> padConstantArraysByClassName = new LinkedHashMap<>();
    private final Map<String, Set<String>> padConstantDescendantsByClassName = new LinkedHashMap<>();
    private final Set<String> padConstantRegistryClassNames = new LinkedHashSet<>();
    private String padConstantClassName;

    /** Attach compiled constants and acquire one owner identity per optree edge. */
    public void installPadConstants(RuntimeBase[] constants) {
        installPadConstantTree(null, constants, Map.of(), Map.of());
    }

    public void installPadConstantTree(
            String className,
            RuntimeBase[] constants,
            Map<String, RuntimeBase[]> embeddedConstants,
            Map<String, Set<String>> embeddedDescendants) {
        RuntimeBase[] previousConstants = allPadConstantValues();
        Set<String> previousRegistryNames = new LinkedHashSet<>(padConstantRegistryClassNames);
        List<PerlOwnerSlot> previousSlots = new ArrayList<>(padConstantOwnerSlots);
        List<CompiledDirectCallSite> previousCallSites =
                new ArrayList<>(compiledDirectCallSiteOwners);
        List<CompiledDirectCallSite> nextCallSites = new ArrayList<>();
        Map<String, Map<Integer, CompiledDirectCallSite>> nextCallSitesByClassName =
                new LinkedHashMap<>();
        Map<Integer, CompiledDirectCallSite> directCallSitesByIndex = new LinkedHashMap<>();

        padConstants = prepareCompiledDirectCallConstants(
                constants, nextCallSites, directCallSitesByIndex);
        if (!directCallSitesByIndex.isEmpty()) {
            nextCallSitesByClassName.put(
                    className == null ? "" : className, directCallSitesByIndex);
        }
        padConstantClassName = className;
        padConstantArraysByClassName.clear();
        padConstantDescendantsByClassName.clear();
        padConstantRegistryClassNames.clear();
        if (className != null) {
            padConstantArraysByClassName.put(className,
                    padConstants == null ? new RuntimeBase[0] : padConstants);
            padConstantDescendantsByClassName.put(className,
                    embeddedConstants == null || embeddedConstants.isEmpty()
                            ? Collections.emptySet()
                            : Collections.unmodifiableSet(
                                    new LinkedHashSet<>(embeddedConstants.keySet())));
            padConstantRegistryClassNames.add(className);
        }
        if (embeddedConstants != null) {
            embeddedConstants.forEach((nestedClassName, nestedConstants) -> {
                Map<Integer, CompiledDirectCallSite> nestedCallSites =
                        new LinkedHashMap<>();
                RuntimeBase[] preparedNestedConstants =
                        prepareCompiledDirectCallConstants(
                                nestedConstants, nextCallSites, nestedCallSites);
                padConstantArraysByClassName.put(nestedClassName,
                        preparedNestedConstants == null
                                ? new RuntimeBase[0] : preparedNestedConstants);
                padConstantRegistryClassNames.add(nestedClassName);
                if (!nestedCallSites.isEmpty()) {
                    nextCallSitesByClassName.put(nestedClassName, nestedCallSites);
                }
            });
        }
        if (embeddedDescendants != null) {
            embeddedDescendants.forEach((nestedClassName, descendants) ->
                    padConstantDescendantsByClassName.put(nestedClassName,
                            descendants == null || descendants.isEmpty()
                                    ? Collections.emptySet()
                                    : Collections.unmodifiableSet(
                                            new LinkedHashSet<>(descendants))));
        }
        compiledDirectCallSiteOwners.clear();
        compiledDirectCallSiteOwners.addAll(nextCallSites);
        compiledDirectCallSitesByClassName.clear();
        compiledDirectCallSitesByClassName.putAll(nextCallSitesByClassName);
        padConstantOwnerSlots.clear();
        if (padConstantArraysByClassName.isEmpty()) {
            acquirePadConstantOwners(padConstants);
        } else {
            padConstantArraysByClassName.values().forEach(this::acquirePadConstantOwners);
            RuntimeCodeRuntimeState runtimeState = PerlRuntime.current().runtimeCodeState();
            for (String ownedClassName : padConstantArraysByClassName.keySet()) {
                runtimeState.padConstantsByClassName.put(ownedClassName,
                        padConstantArraysByClassName.get(ownedClassName).clone());
                runtimeState.embeddedPadConstantsByClassName.put(ownedClassName,
                        copyPadConstantArrays(embeddedPadConstantsForClass(ownedClassName)));
                runtimeState.embeddedPadConstantDescendantsByClassName.put(ownedClassName,
                        copyPadConstantDescendants(
                                padConstantDescendantTreesForClass(ownedClassName)));
            }
        }

        // New call-site identities are acquired while the previous optree
        // still owns its targets. Replacing a compiled body never creates a
        // zero-owner interval for a CV that both bodies call.
        for (CompiledDirectCallSite owner : previousCallSites) owner.release();
        for (PerlOwnerSlot owner : previousSlots) owner.release();
        clearUnownedPadConstantWeakRefs(previousConstants);
        removeUnownedPadConstantRegistryEntries(previousRegistryNames);
    }

    private RuntimeBase[] prepareCompiledDirectCallConstants(
            RuntimeBase[] constants,
            List<CompiledDirectCallSite> callSites,
            Map<Integer, CompiledDirectCallSite> callSitesByIndex) {
        if (constants == null) return null;
        RuntimeBase[] prepared = constants.clone();
        for (int index = 0; index < prepared.length; index++) {
            if (!(prepared[index] instanceof RuntimeScalar descriptor)
                    || descriptor.compiledDirectCallSiteName() == null) {
                continue;
            }
            String name = descriptor.compiledDirectCallSiteName();
            int siteIndex = descriptor.compiledDirectCallSiteIndex();
            if (siteIndex < 0) siteIndex = index;
            boolean compileTimePinned = descriptor.compiledDirectCallCompileTimePinned();
            boolean retainTargetIfDeletedBeforeInstall =
                    descriptor.compiledDirectCallRetainTargetIfDeletedBeforeInstall();
            RuntimeScalar initialSlot = descriptor.compiledDirectCallInitialSlot();
            RuntimeScalar pinSlot = descriptor.compiledDirectCallPinSlot();
            RuntimeScalar visibleCodeSlot = pinSlot == null ? initialSlot : pinSlot;
            RuntimeCode initialTarget = descriptor.compiledDirectCallInitialTarget();
            if (initialTarget == null && descriptor.value instanceof RuntimeCode code) {
                initialTarget = code;
            }
            if (initialTarget == null && initialSlot != null
                    && initialSlot.value instanceof RuntimeCode code && code.defined()) {
                initialTarget = code;
            }
            if (initialTarget == null) {
                RuntimeScalar visible = GlobalVariable.getVisibleGlobalCodeRefForDirectCall(name);
                if (visible != null && visible.value instanceof RuntimeCode code) {
                    initialTarget = code;
                }
            }

            RuntimeScalar cache = new RuntimeScalar();
            cache.configureCompiledDirectCallSite(
                    name, siteIndex, null, compileTimePinned, retainTargetIfDeletedBeforeInstall);
            CompiledDirectCallSite callSite =
                    new CompiledDirectCallSite(name, cache, visibleCodeSlot, initialTarget, compileTimePinned,
                            retainTargetIfDeletedBeforeInstall);
            prepared[index] = cache;
            callSites.add(callSite);
            callSitesByIndex.put(siteIndex, callSite);
            // Transfer the compiler's temporary pin only after the owning
            // RuntimeCode has acquired its callsite edge. RuntimeScalars that
            // are already installed caches (for example when cloning a CV)
            // keep their source callsite ownership untouched.
            if (descriptor.isCompiledDirectCallSiteDescriptor()) {
                descriptor.releaseCompiledDirectCallSiteDescriptorBinding();
                GlobalVariable.releaseCompiledDirectCallPin(
                        name, pinSlot == null ? initialSlot : pinSlot);
                if (descriptor.compiledDirectCallHasDeferredParseOwner()) {
                    GlobalVariable.releaseDeferredDirectCallOwner(initialSlot);
                }
            }
        }
        return prepared;
    }

    /**
     * Release parser-owned CODE edges when JVM generation abandons an optree
     * before its pad constants can be transferred to a RuntimeCode.
     */
    public static void discardUninstalledCompiledDirectCallDescriptors(
            RuntimeBase[] constants) {
        if (constants == null) return;
        for (RuntimeBase constant : constants) {
            if (!(constant instanceof RuntimeScalar descriptor)
                    || !descriptor.isCompiledDirectCallSiteDescriptor()) continue;
            String name = descriptor.compiledDirectCallSiteName();
            RuntimeScalar initialSlot = descriptor.compiledDirectCallInitialSlot();
            RuntimeScalar pinSlot = descriptor.compiledDirectCallPinSlot();
            boolean hasDeferredParseOwner = descriptor.compiledDirectCallHasDeferredParseOwner();
            descriptor.releaseCompiledDirectCallSiteDescriptorBinding();
            GlobalVariable.releaseCompiledDirectCallPin(
                    name, pinSlot == null ? initialSlot : pinSlot);
            if (hasDeferredParseOwner) {
                GlobalVariable.releaseDeferredDirectCallOwner(initialSlot);
            }
        }
    }

    private void acquirePadConstantOwners(RuntimeBase[] constants) {
        if (constants == null) return;
        for (RuntimeBase constant : constants) {
            if (constant == null) continue;
            PerlOwnerSlot owner = new PerlOwnerSlot(PerlOwnerSlot.Kind.CODE_PAD_CONSTANT);
            owner.acquireCodePadConstantIdentity(constant);
            padConstantOwnerSlots.add(owner);
        }
    }

    private RuntimeBase[] allPadConstantValues() {
        List<RuntimeBase> values = new ArrayList<>();
        if (padConstantArraysByClassName.isEmpty()) {
            if (padConstants != null) Collections.addAll(values, padConstants);
        } else {
            padConstantArraysByClassName.values().forEach(array -> {
                if (array != null) Collections.addAll(values, array);
            });
        }
        return values.toArray(new RuntimeBase[0]);
    }

    public RuntimeBase[] padConstantOwnerReferents() {
        return Arrays.stream(allPadConstantValues())
                .filter(value -> !(value instanceof RuntimeScalar scalar)
                        || scalar.compiledDirectCallSiteName() == null)
                .toArray(RuntimeBase[]::new);
    }

    /** Resolve one named-call site from this optree's compiled owner table. */
    public RuntimeScalar resolveCompiledDirectCallSite(
            String className, int siteIndex, String name) {
        Map<Integer, CompiledDirectCallSite> sites =
                compiledDirectCallSitesByClassName.get(className == null ? "" : className);
        CompiledDirectCallSite site = sites == null ? null : sites.get(siteIndex);
        if (site == null && className == null) {
            // Interpreter bytecode is emitted in a per-CV code object, while
            // embedded optrees may have registered their callsites under a
            // generated-class key. Recover the unique name/index entry from
            // this CV's owner table when the bytecode has no class-name operand.
            for (Map<Integer, CompiledDirectCallSite> candidates
                    : compiledDirectCallSitesByClassName.values()) {
                CompiledDirectCallSite candidate = candidates.get(siteIndex);
                if (candidate != null && candidate.name().equals(name)) {
                    site = candidate;
                    break;
                }
            }
        }
        if (site == null) {
            // A runtime CV with no matching callsite has no compiled target
            // edge of its own. An interpreted sub can nevertheless execute
            // through a cloned owner whose pad table was not transferred;
            // recover only a unique registered edge compiled against a slot
            // that has since been replaced by stash cleanup.
            RuntimeScalar fresh = GlobalVariable.getGlobalCodeRefForFreshLookup(name);
            if (isCodeDefined(fresh)) return fresh;
            return GlobalVariable.resolveRetainedDirectCallSite(name, siteIndex, fresh);
        }
        RuntimeScalar resolved = site.resolve();
        if (!isCodeDefined(resolved) && site.wasCompiledAgainstReplacedSlot()) {
            return GlobalVariable.resolveRetainedDirectCallSite(
                    name, siteIndex, resolved);
        }
        return resolved;
    }

    /** JVM bytecode enters here with the currently executing CV at stack depth zero. */
    public static RuntimeScalar resolveCompiledDirectCallForActive(
            String name, String className, int siteIndex) {
        RuntimeCode active = getActiveCodeAt(0);
        RuntimeScalar target = active == null
                ? GlobalVariable.getGlobalCodeRefForFreshLookup(name)
                : active.resolveCompiledDirectCallSite(className, siteIndex, name);
        return target;
    }

    static void copyPadConstantTree(
            RuntimeCode source,
            RuntimeCode target,
            java.util.function.Function<RuntimeBase[], RuntimeBase[]> copyValues) {
        RuntimeBase[] direct = source.padConstants == null
                ? null : copyValues.apply(source.padConstants);
        if (source.padConstantClassName == null) {
            target.installPadConstants(direct);
            return;
        }
        Map<String, RuntimeBase[]> embedded = new LinkedHashMap<>();
        source.embeddedPadConstantsForClass(source.padConstantClassName)
                .forEach((name, values) -> embedded.put(name, copyValues.apply(values)));
        target.installPadConstantTree(source.padConstantClassName, direct, embedded,
                source.padConstantDescendantTreesForClass(source.padConstantClassName));
    }

    /** Transfer this compiled optree's constant owners to its published CV. */
    public void transferPadConstantTreeTo(RuntimeCode target) {
        if (target == null || target == this
                || (padConstants == null && padConstantClassName == null
                    && padConstantArraysByClassName.isEmpty()
                    && codeTemplateOwnerSlots.isEmpty())) {
            return;
        }
        copyPadConstantTree(this, target, values -> values.clone());
        for (Map.Entry<Object, PerlOwnerSlot> entry : codeTemplateOwnerSlots.entrySet()) {
            PerlOwnerSlot previous = target.codeTemplateOwnerSlots.putIfAbsent(
                    entry.getKey(), entry.getValue());
            if (previous != null) entry.getValue().release();
        }
        target.noncapturingAnonymousCodeRefs.putAll(noncapturingAnonymousCodeRefs);
        noncapturingAnonymousCodeRefs.clear();
        codeTemplateOwnerSlots.clear();
        clearPadConstantWeakRefs();
    }

    private void releasePadConstantOwners() {
        RuntimeBase[] constants = allPadConstantValues();
        Set<String> registryNames = new LinkedHashSet<>(padConstantRegistryClassNames);
        List<PerlOwnerSlot> owners = new ArrayList<>(padConstantOwnerSlots);
        owners.addAll(codeTemplateOwnerSlots.values());
        List<CompiledDirectCallSite> callSites =
                new ArrayList<>(compiledDirectCallSiteOwners);
        padConstants = null;
        padConstantClassName = null;
        padConstantArraysByClassName.clear();
        padConstantDescendantsByClassName.clear();
        padConstantRegistryClassNames.clear();
        padConstantOwnerSlots.clear();
        codeTemplateOwnerSlots.clear();
        noncapturingAnonymousCodeRefs.clear();
        compiledDirectCallSiteOwners.clear();
        compiledDirectCallSitesByClassName.clear();
        for (CompiledDirectCallSite callSite : callSites) callSite.release();
        for (PerlOwnerSlot owner : owners) owner.release();
        Set<RuntimeBase> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (RuntimeBase constant : constants) {
            if (constant != null && seen.add(constant)
                    && constant.ownerSlotCount(PerlOwnerSlot.Kind.CODE_PAD_CONSTANT) == 0
                    && !constant.isPerlDestroyed()
                    && constant.refCount <= 0) {
                // A caller may retain a backslash-addressed literal through an
                // uncounted scalar reference after this CV dies. Carry the
                // final-release obligation onto that exact slot so its release
                // clears weak observers on this final owner release.
                constant.deferFinalReleaseToUncountedOwnerSlots();
            }
        }
        clearUnownedPadConstantWeakRefs(constants);
        removeUnownedPadConstantRegistryEntries(registryNames);
    }

    /** Record this optree's strong reference to a noncapturing anonymous CV template. */
    public static RuntimeScalar retainOptreeCodeTemplate(
            RuntimeCode owner, RuntimeScalar codeReference) {
        if (owner == null || codeReference == null
                || !(codeReference.value instanceof RuntimeCode template)) {
            return codeReference;
        }
        retainOptreeCodeTemplate(owner, template);
        return codeReference;
    }

    /** Record an optree owner for a nested code template stored directly in bytecode constants. */
    public static void retainOptreeCodeTemplate(RuntimeCode owner, RuntimeCode template) {
        if (owner == null || template == null) return;
        Object templateKey = template;
        if (!owner.codeTemplateOwnerSlots.containsKey(templateKey)) {
            PerlOwnerSlot slot = new PerlOwnerSlot(PerlOwnerSlot.Kind.CODE_PAD_CONSTANT);
            slot.acquireCodePadConstantIdentity(template);
            owner.codeTemplateOwnerSlots.put(templateKey, slot);
        }
    }

    /** The anonymous CV templates already owned directly by this CV's optree. */
    public List<RuntimeCode> getAnonymousCvPadTemplates() {
        ArrayList<RuntimeCode> templates = new ArrayList<>();
        for (Object key : codeTemplateOwnerSlots.keySet()) {
            if (key instanceof RuntimeCode template && template.isOptreeCodeTemplate
                    && (template.subName == null || "__ANON__".equals(template.subName))) {
                templates.add(template);
            }
        }
        return templates;
    }

    /** Bind an anonymous code literal to the currently executing optree. */
    public static RuntimeScalar retainActiveOptreeCodeTemplate(
            RuntimeScalar codeReference, boolean reuseIdentity) {
        if (codeReference != null && codeReference.value instanceof RuntimeCode template) {
            template.isOptreeCodeTemplate = true;
            template.canReuseAnonymousCodeRefIdentity = reuseIdentity;
            RuntimeCode owner = getActiveCodeAt(0);
            if (reuseIdentity && owner != null && template.subroutine != null
                    && (template.capturedScalars == null || template.capturedScalars.length == 0)
                    && (template.capturedAggregates == null
                        || template.capturedAggregates.length == 0)
                    && (template.attributes == null || !template.attributes.contains("const"))) {
                Class<?> key = template.subroutine.getClass();
                java.lang.ref.WeakReference<RuntimeCode> existingReference =
                        owner.noncapturingAnonymousCodeRefs.get(key);
                RuntimeCode existing = existingReference == null
                        ? null : existingReference.get();
                if (existing != null) return new RuntimeScalar(existing);
                owner.noncapturingAnonymousCodeRefs.put(
                        key, new java.lang.ref.WeakReference<>(template));
            }
            retainOptreeCodeTemplate(owner, template);
        }
        return codeReference;
    }

    private static void clearUnownedPadConstantWeakRefs(RuntimeBase[] constants) {
        if (constants == null) return;
        Set<RuntimeBase> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (RuntimeBase constant : constants) {
            if (constant != null && seen.add(constant)
                    && constant.ownerSlotCount(PerlOwnerSlot.Kind.CODE_PAD_CONSTANT) == 0
                    && !constant.hasPerlStrongOwner()) {
                WeakRefRegistry.clearWeakRefsTo(constant);
            }
        }
    }

    private static void removeUnownedPadConstantRegistryEntries(Set<String> classNames) {
        PerlRuntime runtime = PerlRuntime.currentOrNull();
        if (runtime == null || classNames == null || classNames.isEmpty()) return;
        RuntimeCodeRuntimeState state = runtime.runtimeCodeState();
        for (String className : classNames) {
            RuntimeBase[] constants = state.padConstantsByClassName.get(className);
            boolean stillOwned = constants != null && Arrays.stream(constants)
                    .filter(Objects::nonNull)
                    .anyMatch(constant -> constant.ownerSlotCount(
                            PerlOwnerSlot.Kind.CODE_PAD_CONSTANT) != 0);
            if (!stillOwned) {
                if (constants == null) state.padConstantsByClassName.remove(className);
                else state.padConstantsByClassName.remove(className, constants);
                state.embeddedPadConstantsByClassName.remove(className);
                state.embeddedPadConstantDescendantsByClassName.remove(className);
            }
        }
    }

    RuntimeBase[] padConstantsForClass(String className) {
        return padConstantArraysByClassName.get(className);
    }

    Map<String, RuntimeBase[]> embeddedPadConstantsForClass(String className) {
        Set<String> descendants = padConstantDescendantsByClassName.get(className);
        if (descendants == null || descendants.isEmpty()) return Collections.emptyMap();
        Map<String, RuntimeBase[]> result = new LinkedHashMap<>();
        for (String descendant : descendants) {
            RuntimeBase[] values = padConstantArraysByClassName.get(descendant);
            if (values != null) result.put(descendant, values);
        }
        return result;
    }

    Map<String, Set<String>> padConstantDescendantTreesForClass(String className) {
        Set<String> descendants = padConstantDescendantsByClassName.get(className);
        if (descendants == null || descendants.isEmpty()) return Collections.emptyMap();
        Map<String, Set<String>> result = new LinkedHashMap<>();
        for (String descendant : descendants) {
            Set<String> nested = padConstantDescendantsByClassName.get(descendant);
            if (nested != null) result.put(descendant, nested);
        }
        return result;
    }

    Map<String, RuntimeBase[]> allPadConstantArraysByClassName() {
        return Collections.unmodifiableMap(padConstantArraysByClassName);
    }

    Map<String, Set<String>> allPadConstantDescendantsByClassName() {
        return Collections.unmodifiableMap(padConstantDescendantsByClassName);
    }

    /** Release this CV's optree constant edges and clear observers after the last owner. */
    public void clearPadConstantWeakRefs() {
        releasePadConstantOwners();
    }

    /** Return whether an active CODE optree owns this compiled pad constant. */
    public static boolean isInstalledPadConstant(RuntimeBase target) {
        return target != null
                && target.ownerSlotCount(PerlOwnerSlot.Kind.CODE_PAD_CONSTANT) != 0;
    }

    /**
     * Release captured variable references. Called when this closure is being
     * discarded (scope exit, undef, or reassignment of the variable holding
     * this CODE ref). Decrements {@code captureCount} on each captured scalar,
     * and if it reaches zero, defers the blessed ref decrement via MortalList.
     * <p>
     * Handles cascading: if a captured scalar itself holds a CODE ref with
     * captures, those are released recursively.
     */
    public void releaseCaptures() {
        if (definitionAlias != null) {
            definitionAlias.releaseCaptures();
            return;
        }
        if (hasActiveCodeOwner()) {
            deferFinalReleaseToActiveCode();
            return;
        }
        captureReleaseRequested = false;
        RetiredCaptureEdges captures = new RetiredCaptureEdges(this, Collections.emptySet());
        capturedScalars = null;
        capturedScalarOwnerSlots = null;
        capturedAggregates = null;
        capturedAggregateOwnerSlots = null;
        releaseCaptureEdges(captures);
        synchronized (definitionAliases) {
            for (WeakReference<RuntimeCode> reference : definitionAliases) {
                RuntimeCode alias = reference.get();
                if (alias == null) continue;
                alias.capturedScalars = null;
                alias.capturedScalarOwnerSlots = null;
                alias.capturedAggregates = null;
                alias.capturedAggregateOwnerSlots = null;
            }
            definitionAliases.clear();
        }
    }

    private void retireReplacedCaptureEdges(RetiredCaptureEdges captures) {
        if (captures == null || captures.isEmpty()) return;
        if (hasActiveCodeOwner()) {
            pendingRetiredCaptureEdges.add(captures);
        } else {
            releaseCaptureEdges(captures);
        }
    }

    private void releasePendingCaptureEdges() {
        if (pendingRetiredCaptureEdges.isEmpty()) return;
        List<RetiredCaptureEdges> pending = new ArrayList<>(pendingRetiredCaptureEdges);
        pendingRetiredCaptureEdges.clear();
        for (RetiredCaptureEdges captures : pending) {
            releaseCaptureEdges(captures);
        }
    }

    private void releaseCaptureEdges(RetiredCaptureEdges captures) {
        if (captures == null || captures.isEmpty()) return;
        boolean retiredEdge = false;
        if (captures.scalars != null) {
            RuntimeScalar[] scalars = captures.scalars;
            PerlOwnerSlot[] ownerSlots = captures.scalarOwnerSlots;
            for (int i = 0; i < scalars.length; i++) {
                RuntimeScalar scalar = scalars[i];
                PerlOwnerSlot ownerSlot = ownerSlots != null && i < ownerSlots.length
                        ? ownerSlots[i] : null;
                if (ownerSlot != null && captures.retainedOwnerSlots.contains(ownerSlot)) continue;
                retiredEdge = true;
                if (ownerSlot != null && !ownerSlot.isActive()) continue;
                scalar.releaseClosureCaptureSlot(ownerSlot);
                if (!scalar.hasClosureCaptureOwner()) {
                    if (scalar.type == RuntimeScalarType.CODE
                            && scalar.value instanceof RuntimeCode innerCode
                            && innerCode.refCount <= 0) {
                        innerCode.releaseCaptures();
                    }
                    if (scalar.scopeExited) {
                        RuntimeScalar.releaseIoOwner(scalar);
                        if (scalar.type == RuntimeScalarType.TIED_SCALAR
                                && scalar.value instanceof TiedVariableBase tiedVariable) {
                            tiedVariable.releaseTiedObject();
                            MortalList.noteDeferredCaptureMayBeReady();
                            continue;
                        }
                        if ((scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0
                                && scalar.value instanceof RuntimeBase) {
                            MortalList.releaseCapturedDecrement(scalar);
                        }
                        MortalList.noteDeferredCaptureMayBeReady();
                    }
                }
            }
        }
        if (captures.aggregates != null) {
            RuntimeBase[] aggregates = captures.aggregates;
            PerlOwnerSlot[] ownerSlots = captures.aggregateOwnerSlots;
            for (int i = 0; i < aggregates.length; i++) {
                RuntimeBase aggregate = aggregates[i];
                PerlOwnerSlot ownerSlot = ownerSlots != null && i < ownerSlots.length
                        ? ownerSlots[i] : null;
                if (ownerSlot != null && captures.retainedOwnerSlots.contains(ownerSlot)) continue;
                retiredEdge = true;
                if (ownerSlot != null && !ownerSlot.isActive()) continue;
                if (aggregate != null) {
                    aggregate.releaseClosureCaptureOwner(ownerSlot);
                } else if (ownerSlot != null) {
                    retiredEdge = true;
                    ownerSlot.release();
                }
            }
        }
        retiredOwnedEdges |= retiredEdge;
    }

    /**
     * Constructs a RuntimeCode instance with the specified prototype and attributes.
     *
     * @param prototype  the prototype of the subroutine
     * @param attributes the attributes associated with the subroutine
     */
    public RuntimeCode(String prototype, List<String> attributes) {
        this.prototype = prototype;
        this.attributes = attributes;
    }

    /** Link a compile-time CV placeholder to its materialized interpreter CV. */
    public void setDefinitionAlias(RuntimeCode target) {
        if (target == null || target == this) return;
        definitionAlias = target;
        synchronized (target.definitionAliases) {
            target.definitionAliases.add(new WeakReference<>(this));
        }
        capturedScalars = target.capturedScalars;
        capturedScalarOwnerSlots = target.capturedScalarOwnerSlots;
        capturedAggregates = target.capturedAggregates;
        capturedAggregateOwnerSlots = target.capturedAggregateOwnerSlots;
    }

    /** Canonical RuntimeCode identity for Perl reference comparisons. */
    public RuntimeCode canonicalReferenceTarget() {
        RuntimeCode target = this;
        Set<RuntimeCode> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (target.definitionAlias != null && seen.add(target)) {
            target = target.definitionAlias;
        }
        return target;
    }

    public RuntimeCode(MethodHandle methodObject, Object codeObject, String prototype) {
        this.methodHandle = methodObject;
        this.codeObject = codeObject;
        this.prototype = prototype;
    }

    /**
     * Constructs a RuntimeCode instance with a PerlSubroutine functional interface.
     * This is the preferred constructor for generated Perl code.
     *
     * @param subroutine the functional interface implementation
     * @param prototype  the prototype of the subroutine
     */
    public RuntimeCode(PerlSubroutine subroutine, String prototype) {
        this.subroutine = subroutine;
        this.prototype = prototype;
    }

    private static void evalTrace(String msg) {
        if (EVAL_TRACE) {
            System.err.println("[eval-trace] " + msg);
        }
    }

    /**
     * Create a callable clone of this RuntimeCode for closure prototype support.
     * The original will be marked as a closure prototype (non-callable);
     * the clone is the actual closure that can be called.
     */
    public RuntimeCode cloneForClosure() {
        RuntimeCode clone;
        if (this.subroutine != null) {
            clone = new RuntimeCode(this.subroutine, this.prototype);
        } else {
            clone = new RuntimeCode(this.methodHandle, this.codeObject, this.prototype);
        }
        clone.attributes = this.attributes != null ? new java.util.ArrayList<>(this.attributes) : null;
        clone.packageName = this.packageName;
        clone.forwardReferencePackageName = this.forwardReferencePackageName;
        clone.subName = this.subName;
        clone.lexicalSubDisplayName = this.lexicalSubDisplayName;
        clone.stashInstallPackage = this.stashInstallPackage;
        clone.stashInstallSub = this.stashInstallSub;
        clone.installedViaAnonGlobAssign = this.installedViaAnonGlobAssign;
        clone.cvStartFile = this.cvStartFile;
        clone.cvStartLine = this.cvStartLine;
        clone.cvOptree = this.cvOptree;
        clone.cvEndFile = this.cvEndFile;
        clone.cvEndLine = this.cvEndLine;
        clone.isRegexCallbackPseudoBlock = this.isRegexCallbackPseudoBlock;
        clone.isSortComparator = this.isSortComparator;
        clone.isQuotedRegexCallback = this.isQuotedRegexCallback;
        clone.lexicalHints = this.lexicalHints;
        clone.lexicalDisabledWarningCategories = this.lexicalDisabledWarningCategories;
        clone.tracksRuntimeRegexLexicals = this.tracksRuntimeRegexLexicals;
        clone.deparseSourceText = this.deparseSourceText;
        clone.deparseFlags = this.deparseFlags;
        clone.deparseSourceOffset = this.deparseSourceOffset;
        clone.deparseSourceEnd = this.deparseSourceEnd;
        clone.isConstantCv = this.isConstantCv;
        clone.isLexicalConstantCv = this.isLexicalConstantCv;
        clone.isStatic = this.isStatic;
        clone.isClassMethod = this.isClassMethod;
        clone.generatedClassConstructor = this.generatedClassConstructor;
        clone.classAdjustBlock = this.classAdjustBlock;
        clone.declaringClass = this.declaringClass;
        clone.isDeclared = this.isDeclared;
        clone.hasBodyDefinition = this.hasBodyDefinition;
        clone.constantValue = this.constantValue;
        copyPadConstantTree(this, clone, values -> values.clone());
        // The closure prototype is no longer callable after this clone is
        // installed. Transfer its optree edges to the callable CV.
        clearPadConstantWeakRefs();
        clone.lexicalVariableNames = this.lexicalVariableNames == null
                ? null : new java.util.LinkedHashSet<>(this.lexicalVariableNames);
        clone.ourVariableRegistry = this.ourVariableRegistry == null
                ? null : new java.util.LinkedHashMap<>(this.ourVariableRegistry);
        clone.declaredOurVariables = this.declaredOurVariables == null
                ? null : new java.util.LinkedHashMap<>(this.declaredOurVariables);
        clone.compilerSupplier = this.compilerSupplier;
        clone.stableHashMutationMethodKeys = this.stableHashMutationMethodKeys;
        clone.signatureNamedParams = this.signatureNamedParams;
        clone.signatureRequiredNamedParams = this.signatureRequiredNamedParams;
        clone.signatureInvocants = this.signatureInvocants;
        clone.signaturePositionalRequired = this.signaturePositionalRequired;
        clone.signaturePositionalOptional = this.signaturePositionalOptional;
        clone.signatureNamedRequired = this.signatureNamedRequired;
        clone.signatureNamedOptional = this.signatureNamedOptional;
        clone.signatureParameterTypes = this.signatureParameterTypes;
        clone.signatureParameterTypeObjects = this.signatureParameterTypeObjects;
        clone.signatureParameterTypeObjectVariables = this.signatureParameterTypeObjectVariables;
        clone.signatureTypeReifier = this.signatureTypeReifier;
        clone.signaturePositionalCount = this.signaturePositionalCount;
        clone.signatureSlurpySigil = this.signatureSlurpySigil;
        clone.signatureSlurpyName = this.signatureSlurpyName;
        clone.signatureSubName = this.signatureSubName;
        clone.signatureKeyword = this.signatureKeyword;
        clone.jvmClosureFrameRequired = this.jvmClosureFrameRequired;
        clone.activeLexicalFrameRequired = this.activeLexicalFrameRequired;
        clone.callDepthTrackingRequired = this.callDepthTrackingRequired;
        clone.pristineArgsSnapshotRequired = this.pristineArgsSnapshotRequired;
        clone.attributesDispatchedAtCompileTime = this.attributesDispatchedAtCompileTime;
        clone.deferredConstAttribute = this.deferredConstAttribute;
        // isClosurePrototype stays false for the clone (it's callable)
        return clone;
    }

    /**
     * Called by CLI argument parser when --disassemble is set.
     */
    public static void setDisassemble(boolean value) {
        PerlRuntime.current().runtimeCodeState().disassemble = value;
    }

    public static boolean isDisassemble() {
        return PerlRuntime.current().runtimeCodeState().disassemble;
    }

    public static void setUseInterpreter(boolean value) {
        PerlRuntime.current().runtimeCodeState().useInterpreter = value;
    }

    public static boolean isUseInterpreter() {
        return PerlRuntime.current().runtimeCodeState().useInterpreter;
    }

    /**
     * Returns the fully-qualified name of the $AUTOLOAD variable that should
     * receive the name of the method being autoloaded.
     * <p>
     * Real Perl sets $AUTOLOAD in the package where the AUTOLOAD sub was
     * <em>compiled</em> (CvSTASH), not in the package whose glob referenced
     * it. This matters when the AUTOLOAD is aliased into a child class via
     * {@code *Child::AUTOLOAD = \&Parent::AUTOLOAD} — Perl sets
     * {@code $Parent::AUTOLOAD}, not {@code $Child::AUTOLOAD}.
     * <p>
     * Falls back to {@code lookupPackage} (the package used to find the CV)
     * when the CV has no recorded compile-time package, which preserves the
     * old behaviour for anonymous/stub cases.
     *
     * @param autoloadCoderef the AUTOLOAD coderef that was located
     * @param lookupPackage   the package name used to look it up
     *                        (e.g. "{@code Child}")
     * @return fully-qualified name of the dynamic $AUTOLOAD variable
     */
    private static String autoloadVarFor(RuntimeScalar autoloadCoderef, String lookupPackage) {
        if (autoloadCoderef != null && autoloadCoderef.value instanceof RuntimeCode rc
                && rc.packageName != null && !rc.packageName.isEmpty()) {
            return rc.packageName + "::AUTOLOAD";
        }
        return lookupPackage + "::AUTOLOAD";
    }

    /**
     * Preserve the byte/Unicode flag of a dynamically named method in
     * $AUTOLOAD. Perl treats that flag as part of string regex semantics.
     */
    private static void setAutoloadMethodName(
            String variableName, String fullMethodName, RuntimeScalar methodName) {
        RuntimeScalar value = new RuntimeScalar(fullMethodName).propagateTaint(methodName);
        if (methodName.type == RuntimeScalarType.BYTE_STRING) {
            value.type = RuntimeScalarType.BYTE_STRING;
        }
        getGlobalVariable(variableName).set(value);
    }

    private static String qualifyAutoloadMethodName(String methodName, String perlClassName) {
        return methodName.contains("::")
                ? methodName
                : perlClassName + "::" + methodName;
    }

    public static boolean isCodeDefined(RuntimeScalar codeRef) {
        return codeRef != null
                && codeRef.type == RuntimeScalarType.CODE
                && codeRef.value instanceof RuntimeCode code
                && code.defined();
    }

    /**
     * The interpreter may retain a forward glob alias's destination
     * placeholder after the source CV receives a body. Method lookup can
     * dispatch through that live alias even though the placeholder itself has
     * not been filled in place.
     */
    public static boolean isMethodCodeDefined(RuntimeScalar codeRef) {
        if (isCodeDefined(codeRef)) {
            return true;
        }
        if (codeRef == null
                || codeRef.type != RuntimeScalarType.CODE
                || !(codeRef.value instanceof RuntimeCode code)) {
            return false;
        }
        // A forward glob alias can keep a separate destination placeholder
        // while the source CV is still being compiled. Method lookup must
        // recognize the alias once that source has a body, or it rejects the
        // call before apply() can resolve the alias to the live CV.
        return resolveLateDefinedForwardCodeRef(codeRef, code) != null;
    }

    private static RuntimeScalar resolveDirectCallTarget(RuntimeScalar runtimeScalar, String subroutineName) {
        // A saved coderef may still carry its original glob name for
        // diagnostics. Only a source-level name or an actual displaced glob
        // slot identifies a direct lookup through the localized binding.
        String lookupName = "tailcall".equals(subroutineName) ? null : subroutineName;
        return GlobalVariable.getLocalizedCodeRefForDirectCall(lookupName, runtimeScalar);
    }

    private static String knownUndefinedSubroutineName(RuntimeScalar runtimeScalar, String subroutineName) {
        if (runtimeScalar != null
                && runtimeScalar.lexicalSubName != null
                && !runtimeScalar.lexicalSubName.isEmpty()) {
            return runtimeScalar.lexicalSubName;
        }
        if (runtimeScalar != null
                && runtimeScalar.globalCodeRefFqn != null
                && !runtimeScalar.globalCodeRefFqn.isEmpty()) {
            return runtimeScalar.globalCodeRefFqn;
        }
        if (subroutineName != null && !subroutineName.isEmpty() && !"tailcall".equals(subroutineName)) {
            return subroutineName;
        }
        return null;
    }

    /**
     * A bodyless lexical sub hides a package sub that already existed, but a
     * later eval-time package definition fills that lexical forward in Perl.
     * The parser stores the lexical placeholder independently, so bridge only
     * the latter case without reviving an older package CV.
     */
    private static RuntimeScalar resolveEvalFilledLexicalForward(RuntimeScalar runtimeScalar) {
        if (runtimeScalar == null
                || runtimeScalar.type != RuntimeScalarType.UNDEF
                || runtimeScalar.lexicalSubName == null
                || runtimeScalar.lexicalSubPackageName == null
                || runtimeScalar.lexicalSubPackageCodeDefinedAtDeclaration) {
            return null;
        }
        RuntimeScalar packageCode = GlobalVariable.globalCodeRefs.get(
                runtimeScalar.lexicalSubPackageName + "::" + runtimeScalar.lexicalSubName);
        return isCodeDefined(packageCode) ? packageCode : null;
    }

    private static RuntimeList undefCodeRefResultOrThrow(RuntimeScalar runtimeScalar, String subroutineName, int callContext) {
        String fullSubName = knownUndefinedSubroutineName(runtimeScalar, subroutineName);
        if (fullSubName != null) {
            throw new PerlCompilerException(undefinedSubroutineMessage(subroutineName, fullSubName));
        }
        if (RuntimeContextType.isListLike(callContext)) {
            return new RuntimeList();
        }
        return new RuntimeList(new RuntimeScalar());
    }

    private static RuntimeScalar resolveLateDefinedForwardCodeRef(RuntimeScalar current, RuntimeCode code) {
        if (code == null
                || code.defined()
                || (code.lexicalForwardGlobPlaceholder && code.lexicalForwardGlobAliasInstalled)) {
            return null;
        }

        String sourceName = code.referenceOriginFqn;
        if (sourceName != null && !sourceName.isEmpty()) {
            RuntimeScalar source = GlobalVariable.globalCodeRefs.get(sourceName);
            if (source != null
                    && source.type == RuntimeScalarType.CODE
                    && source.value instanceof RuntimeCode sourceCode
                    && sourceCode != code
                    && sourceCode.defined()) {
                return source;
            }
        }

        if (code.packageName == null || code.subName == null || code.subName.isEmpty()) {
            return null;
        }
        RuntimeScalar resolved = GlobalVariable.globalCodeRefs.get(code.packageName + "::" + code.subName);
        if (resolved != null
                && resolved.type == RuntimeScalarType.CODE
                && resolved.value instanceof RuntimeCode resolvedCode
                && resolvedCode != code
                && resolvedCode.defined()) {
            return resolved;
        }

        // The interpreter can retain a second placeholder CV for the named
        // destination of a forward glob alias. If the source slot has since
        // been defined, resolve through the explicitly marked alias group.
        if (code.requiresForwardGlobAliasGroup) {
            for (RuntimeCode alias : code.forwardGlobAliases) {
                if (alias == code || alias.packageName == null
                        || alias.subName == null || alias.subName.isEmpty()) {
                    continue;
                }
                RuntimeScalar aliasSlot = GlobalVariable.globalCodeRefs.get(
                        alias.packageName + "::" + alias.subName);
                if (aliasSlot != null
                        && aliasSlot.type == RuntimeScalarType.CODE
                        && aliasSlot.value instanceof RuntimeCode aliasCode
                        && aliasCode != code
                        && aliasCode.defined()) {
                    return aliasSlot;
                }
            }
        }
        return null;
    }

    /**
     * Preflight for generated direct subroutine calls. Perl reports an
     * undefined direct call at the line containing the function token, but
     * caller() inside a successfully entered multiline call sees the closing
     * call-site line. The emitter calls this while the bytecode line is still
     * the function-token line, then moves the real apply() instruction to the
     * call-site line.
     */
    public static void throwIfDirectCallUndefined(RuntimeScalar runtimeScalar, String subroutineName) {
        throwIfDirectCallUndefined(runtimeScalar, subroutineName, null);
    }

    /**
     * Direct-call preflight with the optional bare statement label that Perl
     * includes in an undefined-subroutine diagnostic.
     */
    public static void throwIfDirectCallUndefined(RuntimeScalar runtimeScalar,
                                                  String subroutineName,
                                                  String precedingLabel) {
        RuntimeScalar curScalar = resolveDirectCallTarget(runtimeScalar, subroutineName);
        RuntimeScalar evalFilledLexicalForward = resolveEvalFilledLexicalForward(curScalar);
        if (evalFilledLexicalForward != null) {
            curScalar = evalFilledLexicalForward;
        }

        while (curScalar != null) {
            if (curScalar.type == RuntimeScalarType.TIED_SCALAR) {
                curScalar = curScalar.tiedFetch();
                continue;
            }
            if (curScalar.type == READONLY_SCALAR) {
                curScalar = (RuntimeScalar) curScalar.value;
                continue;
            }
            if (curScalar.type == RuntimeScalarType.UNDEF) {
                String fullSubName = knownUndefinedSubroutineName(curScalar, subroutineName);
                if (fullSubName != null) {
                    throw new PerlCompilerException(undefinedDirectCallMessage(
                            subroutineName, fullSubName, precedingLabel));
                }
                return;
            }

            if (curScalar.type == RuntimeScalarType.CODE) {
                RuntimeCode code = (RuntimeCode) curScalar.value;

                if (code.isClosurePrototype) {
                    return;
                }

            if (code.compilerSupplier != null) {
                RuntimeList savedConstantValue = code.constantValue;
                java.util.List<String> savedAttributes = code.attributes;
                boolean savedIsClassMethod = code.isClassMethod;
                String savedDeclaringClass = code.declaringClass;
                String savedReferenceOriginFqn = code.referenceOriginFqn;
                code.compilerSupplier.get();
                    code = (RuntimeCode) curScalar.value;
                    if (savedConstantValue != null && code.constantValue == null) {
                        code.constantValue = savedConstantValue;
                }
                restoreLazyAttributes(code, savedAttributes);
                if (savedIsClassMethod) {
                    code.isClassMethod = true;
                    code.declaringClass = savedDeclaringClass;
                }
                if (code.referenceOriginFqn == null) {
                    code.referenceOriginFqn = savedReferenceOriginFqn;
                }
            }

                if (!code.defined() && "CORE".equals(code.packageName) && code.subName != null) {
                    if (CoreSubroutineGenerator.generateWrapper(code.subName)) {
                        curScalar = GlobalVariable.getGlobalCodeRef("CORE::" + code.subName);
                        if (curScalar.type == RuntimeScalarType.CODE) {
                            code = (RuntimeCode) curScalar.value;
                        }
                    }
                }

                RuntimeScalar lateResolved = resolveLateDefinedForwardCodeRef(curScalar, code);
                if (lateResolved != null) {
                    curScalar = lateResolved;
                    code = (RuntimeCode) curScalar.value;
                }

                if (code.defined()) {
                    return;
                }

                String fullSubName = subroutineName;
                if ((fullSubName == null || fullSubName.isEmpty()) && code.packageName != null && code.subName != null) {
                    fullSubName = code.packageName + "::" + code.subName;
                }

                if (fullSubName != null && !fullSubName.isEmpty()) {
                    RuntimeScalar importedStubAutoload = findImportedStubAutoload(code, fullSubName);
                    if (importedStubAutoload != null) {
                        return;
                    }

                    if (code.sourcePackage != null && !code.sourcePackage.isEmpty()) {
                        String sourceAutoloadString = code.sourcePackage + "::AUTOLOAD";
                        RuntimeScalar sourceAutoload = GlobalVariable.getGlobalCodeRef(sourceAutoloadString);
                        if (isCodeDefined(sourceAutoload)) {
                            return;
                        }
                    }

                    int sep = fullSubName.lastIndexOf("::");
                    if (sep >= 0) {
                        String autoloadString = fullSubName.substring(0, sep + 2) + "AUTOLOAD";
                        RuntimeScalar autoload = GlobalVariable.getGlobalCodeRef(autoloadString);
                        if (isCodeDefined(autoload)) {
                            return;
                        }
                        String packageName = fullSubName.substring(0, sep);
                        RuntimeScalar inheritedAutoload = InheritanceResolver.findMethodInHierarchy(
                                "AUTOLOAD", packageName, null, 1, false);
                        if (isCodeDefined(inheritedAutoload)) {
                            throw new PerlCompilerException(
                                    "Use of inherited AUTOLOAD for non-method "
                                            + fullSubName + "() is no longer allowed");
                        }
                    }

                    throw new PerlCompilerException(undefinedDirectCallMessage(
                            subroutineName, fullSubName, precedingLabel));
                }
                return;
            }

            if (curScalar.type == RuntimeScalarType.GLOB) {
                RuntimeGlob glob = (RuntimeGlob) curScalar.value;
                RuntimeScalar savedCode = glob.getSavedCodeSlot();
                if (savedCode != null) {
                    curScalar = savedCode;
                    continue;
                }
                if (glob.globName != null) {
                    curScalar = GlobalVariable.getGlobalCodeRef(glob.globName);
                    continue;
                }
                if (glob.codeSlot != null) {
                    curScalar = glob.codeSlot;
                    continue;
                }
                return;
            }

            if ((curScalar.type == RuntimeScalarType.REFERENCE || curScalar.type == RuntimeScalarType.GLOBREFERENCE)
                    && curScalar.value instanceof RuntimeGlob glob) {
                RuntimeScalar savedCode = glob.getSavedCodeSlot();
                if (savedCode != null) {
                    curScalar = savedCode;
                    continue;
                }
                if (glob.globName != null) {
                    curScalar = GlobalVariable.getGlobalCodeRef(glob.globName);
                    continue;
                }
                if (glob.codeSlot != null) {
                    curScalar = glob.codeSlot;
                    continue;
                }
                return;
            }

            if (curScalar.type == STRING || curScalar.type == BYTE_STRING) {
                String varName = NameNormalizer.normalizeVariableName(
                        curScalar.toString(), getActiveSymbolicCallPackage());
                curScalar = GlobalVariable.getGlobalCodeRef(varName);
                continue;
            }

            RuntimeScalar overloadedCode = handleCodeOverload(curScalar);
            if (overloadedCode != null) {
                curScalar = overloadedCode;
                continue;
            }

            return;
        }
    }

    private static String undefinedDirectCallMessage(String subroutineName,
                                                     String fullSubName,
                                                     String precedingLabel) {
        String message = gotoErrorPrefix(subroutineName)
                + "ndefined subroutine &" + fullSubName + " called";
        return precedingLabel == null || precedingLabel.isEmpty()
                ? message
                : message + ", close to label '" + precedingLabel + "'";
    }

    private static RuntimeScalar findImportedStubAutoload(RuntimeCode code, String fullSubName) {
        if (code.packageName == null || code.packageName.isEmpty()
                || fullSubName == null || fullSubName.isEmpty()) {
            return null;
        }
        int sep = fullSubName.lastIndexOf("::");
        if (sep < 0) {
            return null;
        }
        String lookupPackage = fullSubName.substring(0, sep);
        if (code.packageName.equals(lookupPackage)) {
            return null;
        }

        String shortName = fullSubName.substring(sep + 2);
        String sourceSubName = (code.subName != null
                && !code.subName.isEmpty()
                && !"__ANON__".equals(code.subName))
                ? code.subName
                : shortName;
        String sourceAutoloadString = code.packageName + "::AUTOLOAD";
        RuntimeScalar sourceAutoload = GlobalVariable.getGlobalCodeRef(sourceAutoloadString);
        if (!isCodeDefined(sourceAutoload)) {
            return null;
        }

        getGlobalVariable(autoloadVarFor(sourceAutoload, code.packageName))
                .set(code.packageName + "::" + sourceSubName);
        return sourceAutoload;
    }

    /**
     * A named forward declaration remains a method-table entry, but invoking
     * it through a subclass still consults AUTOLOAD inherited by its declaring
     * package. Imported stubs keep their source-package precedence instead.
     */
    private static RuntimeScalar findForwardStubInheritedAutoload(
            RuntimeCode code, String packageName, String targetName) {
        if (!code.isDeclared
                || packageName == null || packageName.isEmpty()
                || (code.sourcePackage != null && !code.sourcePackage.equals(code.packageName))) {
            return null;
        }
        RuntimeScalar autoload = InheritanceResolver.findMethodInHierarchy(
                "AUTOLOAD", packageName, null, 1, false);
        if (!isCodeDefined(autoload)) {
            return null;
        }
        getGlobalVariable(autoloadVarFor(autoload, packageName)).set(targetName);
        return autoload;
    }

    /**
     * Check if AUTOLOAD exists for a given RuntimeCode's package.
     * Checks source package first (for imported subs), then current package.
     *
     * @param code The RuntimeCode to check AUTOLOAD for
     * @return true if AUTOLOAD exists and is defined
     */
    public static boolean hasAutoload(RuntimeCode code) {
        if (code.packageName == null) {
            return false;
        }
        // Check source package AUTOLOAD first (for imported subs)
        if (code.sourcePackage != null && !code.sourcePackage.equals(code.packageName)) {
            String sourceAutoloadString = code.sourcePackage + "::AUTOLOAD";
            RuntimeScalar sourceAutoload = GlobalVariable.getGlobalCodeRef(sourceAutoloadString);
            if (isCodeDefined(sourceAutoload)) {
                return true;
            }
        }
        // Then check current package AUTOLOAD
        String autoloadString = code.packageName + "::AUTOLOAD";
        RuntimeScalar autoload = GlobalVariable.getGlobalCodeRef(autoloadString);
        return isCodeDefined(autoload);
    }


    /**
     * Get the current eval runtime context for accessing variable runtime values during parsing.
     * This is called by SpecialBlockParser when setting up BEGIN blocks.
     *
     * @return The current eval runtime context, or null if not in eval STRING compilation
     */
    public static EvalRuntimeContext getEvalRuntimeContext() {
        ArrayDeque<EvalRuntimeContext> stack = evalRuntimeContextStack();
        return stack.isEmpty() ? null : stack.peekFirst();
    }

    /**
     * Save and clear the eval runtime context.
     * Used by require/do to prevent inner compilations from seeing the eval's captured variables.
     * The returned value should be passed to {@link #restoreEvalRuntimeContext} to restore it.
     *
     * @return The saved eval runtime context (may be null)
     */
    public static EvalRuntimeContext saveAndClearEvalRuntimeContext() {
        ArrayDeque<EvalRuntimeContext> stack = evalRuntimeContextStack();
        if (stack.isEmpty()) {
            return null;
        }
        EvalRuntimeContext saved = stack.removeFirst();
        if (stack.isEmpty()) {
            evalRuntimeContextStack().clear();
        }
        return saved;
    }

    public static EvalRuntimeContext saveAndClearEvalRuntimeContextAndAliases() {
        EvalRuntimeContext saved = saveAndClearEvalRuntimeContext();
        if (saved != null) {
            deactivateEvalRuntimeAliases(saved);
        }
        return saved;
    }

    /**
     * Restore a previously saved eval runtime context.
     *
     * @param saved The context stack returned by {@link #saveAndClearEvalRuntimeContext}
     */
    public static void restoreEvalRuntimeContext(EvalRuntimeContext saved) {
        if (saved != null) {
            evalRuntimeContextStack().addFirst(saved);
            reactivateEvalRuntimeAliases(saved);
        }
    }

    private static void pushEvalRuntimeContext(EvalRuntimeContext context) {
        evalRuntimeContextStack().addFirst(context);
    }

    private static void popEvalRuntimeContext(EvalRuntimeContext context) {
        ArrayDeque<EvalRuntimeContext> stack = evalRuntimeContextStack();
        if (!stack.isEmpty()) {
            if (stack.peekFirst() == context) {
                stack.removeFirst();
            } else {
                for (Iterator<EvalRuntimeContext> it = stack.iterator(); it.hasNext(); ) {
                    if (it.next() == context) {
                        it.remove();
                        break;
                    }
                }
            }
        }
        if (stack.isEmpty()) {
            evalRuntimeContextStack().clear();
        }
    }

    private static void pushSyntheticEvalCallerFrame(String packageName, String filename, int line) {
        pushSyntheticCallerFrame(packageName, filename, line, "(eval)", "virtual-eval");
    }

    /**
     * Adds the Perl-visible eval frame for the file-scope body executed by require.
     *
     * <p>The host runtime executes a loaded file through an anonymous wrapper,
     * while Perl exposes the file-scope frame as {@code (eval)} to caller().
     */
    public static void pushRequiredFileCallerFrame(String packageName, String filename, int line) {
        pushSyntheticCallerFrame(packageName, filename, line, "(eval)", "required-file-eval");
    }

    /** Removes the caller frame installed for a required file. */
    public static void popRequiredFileCallerFrame() {
        popSyntheticEvalCallerFrame();
    }

    /** Updates the package of the active required-file frame at a nested compile site. */
    public static void updateRequiredFileCallerPackage(String packageName) {
        if (packageName == null || packageName.isEmpty()) return;
        for (Iterator<ArrayList<String>> it = syntheticCallerFrames().descendingIterator(); it.hasNext();) {
            ArrayList<String> frame = it.next();
            if (frame.size() > 4 && "required-file-eval".equals(frame.get(4))) {
                frame.set(0, packageName);
                return;
            }
        }
    }

    private static boolean pushEvalCompilationCallerFrame() {
        ArrayList<ArrayList<String>> callers =
                ExceptionFormatter.formatStackDetailed(
                        ExceptionFormatter.captureCurrentStack()).frames();
        if (callers.isEmpty()) return false;
        ArrayList<String> site = callers.getFirst();
        pushSyntheticCallerFrame(site.get(0), site.get(1),
                Integer.parseInt(site.get(2)), "(eval)", "eval-compile");
        return true;
    }

    public static void pushSyntheticCallerFrame(String packageName, String filename, int line, String subName) {
        pushSyntheticCallerFrame(packageName, filename, line, subName, "synthetic-own-sub");
    }

    private static void pushSyntheticCallerFrame(String packageName, String filename, int line, String subName, String marker) {
        ArrayList<String> frame = new ArrayList<>();
        frame.add(packageName != null && !packageName.isEmpty() ? packageName : "main");
        frame.add(filename != null ? filename : "(eval)");
        frame.add(String.valueOf(line));
        frame.add(subName);
        frame.add(marker);
        syntheticCallerFrames().addLast(frame);
    }

    private static void pushSignatureValidationCallerFrame(
            String packageName, String filename, int line) {
        pushSyntheticCallerFrame(packageName, filename, line,
                "(signature)", "signature-validation");
    }

    private static void popSignatureValidationCallerFrame() {
        ArrayDeque<ArrayList<String>> stack = syntheticCallerFrames();
        if (!stack.isEmpty()) {
            ArrayList<String> frame = stack.peekLast();
            if (frame.size() > 4 && "signature-validation".equals(frame.get(4))) {
                stack.removeLast();
            }
        }
        if (stack.isEmpty()) {
            stack.clear();
        }
    }

    public static void popSyntheticCallerFrame() {
        ArrayDeque<ArrayList<String>> stack = syntheticCallerFrames();
        if (!stack.isEmpty()) {
            stack.removeLast();
        }
        if (stack.isEmpty()) {
            syntheticCallerFrames().clear();
        }
    }

    private static void popSyntheticEvalCallerFrame() {
        popSyntheticCallerFrame();
    }

    private static RuntimeBase installEvalRuntimeAlias(
            char sigil, String fullName, RuntimeBase value) {
        return switch (sigil) {
            case '$' -> {
                if (value instanceof RuntimeScalar scalar) {
                    RuntimeScalar previous = GlobalVariable.scalarSlots().get(fullName);
                    GlobalVariable.aliasTemporaryGlobalVariable(fullName, scalar);
                    yield previous;
                }
                yield null;
            }
            case '@' -> value instanceof RuntimeArray array
                    ? GlobalVariable.globalArrays.put(fullName, array) : null;
            case '%' -> value instanceof RuntimeHash hash
                    ? GlobalVariable.globalHashes.put(fullName, hash) : null;
            default -> null;
        };
    }

    private static boolean isEvalRuntimeAliasPresent(EvalRuntimeAlias alias) {
        return switch (alias.sigil) {
            case '$' -> GlobalVariable.scalarSlots().get(alias.fullName) == alias.value;
            case '@' -> GlobalVariable.globalArrays.get(alias.fullName) == alias.value;
            case '%' -> GlobalVariable.globalHashes.get(alias.fullName) == alias.value;
            default -> false;
        };
    }

    private static void registerEvalRuntimeAlias(
            EvalRuntimeContext context, char sigil, String fullName,
            RuntimeBase value, RuntimeBase previousValue, boolean previousTemporary) {
        context.aliases().add(new EvalRuntimeAlias(
                sigil, fullName, value, previousValue, previousTemporary));
    }

    private static void deactivateEvalRuntimeAliases(EvalRuntimeContext context) {
        for (EvalRuntimeAlias alias : context.aliases()) {
            if (!alias.active) {
                continue;
            }
            switch (alias.sigil) {
                case '$' -> {
                    if (GlobalVariable.scalarSlots().get(alias.fullName) == alias.value) {
                        GlobalVariable.restoreTemporaryGlobalVariable(
                                alias.fullName,
                                alias.previousValue instanceof RuntimeScalar previous
                                        ? previous : null,
                                alias.previousTemporary);
                    }
                }
                case '@' -> {
                    if (GlobalVariable.globalArrays.get(alias.fullName) == alias.value) {
                        if (alias.previousValue instanceof RuntimeArray previous) {
                            GlobalVariable.globalArrays.put(alias.fullName, previous);
                        } else {
                            GlobalVariable.globalArrays.remove(alias.fullName);
                        }
                    }
                }
                case '%' -> {
                    if (GlobalVariable.globalHashes.get(alias.fullName) == alias.value) {
                        if (alias.previousValue instanceof RuntimeHash previous) {
                            GlobalVariable.globalHashes.put(alias.fullName, previous);
                        } else {
                            GlobalVariable.globalHashes.remove(alias.fullName);
                        }
                    }
                }
            }
            alias.active = false;
        }
    }

    private static void reactivateEvalRuntimeAliases(EvalRuntimeContext context) {
        for (EvalRuntimeAlias alias : context.aliases()) {
            if (alias.active) {
                continue;
            }
            alias.previousTemporary = alias.sigil == '$'
                    && GlobalVariable.isTemporaryGlobalAlias(alias.fullName);
            alias.previousValue = installEvalRuntimeAlias(alias.sigil, alias.fullName, alias.value);
            alias.active = isEvalRuntimeAliasPresent(alias);
        }
    }

    /**
     * Gets the next eval sequence number and generates a filename.
     * Used by both baseline compiler and interpreter for consistent naming.
     *
     * @return Filename like "(eval 1)", "(eval 2)", etc.
     */
    public static String getNextEvalFilename() {
        return PerlRuntime.current().runtimeCodeState().nextEvalFilename();
    }

    public static String getNextEvalFilename(String sourceName) {
        return PerlRuntime.current().runtimeCodeState().nextEvalFilename(sourceName);
    }

    private static String getNextEvalFilenameForDebugger(String sourceName) {
        String filename = getNextEvalFilename(sourceName);
        if (!DebugState.isDebugMode()) {
            return filename;
        }
        CallerStack.CallerInfo caller = CallerStack.peek(0);
        if (caller == null || caller.filename() == null || caller.filename().isEmpty()
                || caller.line() <= 0 || caller.filename().startsWith("(eval ")) {
            return filename;
        }
        return filename + "[" + caller.filename() + ":" + caller.line() + "]";
    }

    private static void warnSignatureArgsInEval(String source, String fileName) {
        if (source == null || !source.contains("@_")) return;
        // JVM-generated subroutine bodies do not always enter through a
        // RuntimeCode frame.  The small direct array-element eval is the
        // remaining signature warning form; eval-depth keeps this scoped to
        // dynamic evaluation rather than ordinary source.
        if (!isInsideSignaturedSubroutine()) return;
        String operation = source.contains("$_[") ? "array element" : "subroutine entry";
        WarnDie.warn(
                new RuntimeScalar("Use of @_ in " + operation
                        + " with signatured subroutine is experimental"),
                new RuntimeScalar(" at " + fileName + " line 1"));
    }

    // Add a method to clear caches when globals are reset
    public static void clearCaches() {
        PerlRuntime runtime = PerlRuntime.current();
        runtime.runtimeCodeState().clearCaches();
        EVAL_RUNTIME_CONTEXTS.remove();
        EVAL_BEGIN_LEXICAL_IDS.remove();
    }

    public static void copy(RuntimeCode code, RuntimeCode codeFrom) {
        code.codeReferenceUndefined = codeFrom.codeReferenceUndefined;
        code.prototype = codeFrom.prototype;
        code.attributes = codeFrom.attributes;
        code.methodHandle = codeFrom.methodHandle;
        code.subroutine = codeFrom.subroutine;
        code.stableHashMutationMethodKeys = codeFrom.stableHashMutationMethodKeys;
        code.isStatic = codeFrom.isStatic;
        code.isClassMethod = codeFrom.isClassMethod;
        code.generatedClassConstructor = codeFrom.generatedClassConstructor;
        code.classAdjustBlock = codeFrom.classAdjustBlock;
        code.declaringClass = codeFrom.declaringClass;
        code.codeObject = codeFrom.codeObject;
        code.cvStartFile = codeFrom.cvStartFile;
        code.cvStartLine = codeFrom.cvStartLine;
        code.cvOptree = codeFrom.cvOptree;
        code.cvEndFile = codeFrom.cvEndFile;
        code.cvEndLine = codeFrom.cvEndLine;
        code.deparseSourceText = codeFrom.deparseSourceText;
        code.deparseFlags = codeFrom.deparseFlags;
        code.deparseSourceOffset = codeFrom.deparseSourceOffset;
        code.deparseSourceEnd = codeFrom.deparseSourceEnd;
        copyPadConstantTree(codeFrom, code, values -> values.clone());
    }

    public void adoptDefinitionFrom(RuntimeCode codeFrom) {
        // The incoming definition already owns its capture slots. Keep those
        // identities while replacing the metadata, then retire the placeholder's
        // obsolete edges (after any active frame that still uses them returns).
        RetiredCaptureEdges replacedCaptures = new RetiredCaptureEdges(this, codeFrom);
        boolean preserveLexicalSubDisplayName = lexicalSubDisplayName
                && subName != null && !subName.isBlank();
        String preservedLexicalSubName = preserveLexicalSubDisplayName ? subName : null;
        Supplier<Void> sourceCompilerSupplier = codeFrom.compilerSupplier;
        boolean sourceNeedsDelegation = (codeFrom instanceof InterpretedCode && this.hasForwardGlobAlias)
                || (sourceCompilerSupplier != null
                && codeFrom.constantValue == null
                && codeFrom.subroutine == null
                && codeFrom.methodHandle == null
                && codeFrom.codeObject == null);

        this.methodHandle = codeFrom.methodHandle;
        this.subroutine = codeFrom.subroutine;
        this.stableHashMutationMethodKeys = codeFrom.stableHashMutationMethodKeys;
        this.isStatic = codeFrom.isStatic;
        this.isClassMethod = codeFrom.isClassMethod;
        this.generatedClassConstructor = codeFrom.generatedClassConstructor;
        this.classAdjustBlock = codeFrom.classAdjustBlock;
        this.declaringClass = codeFrom.declaringClass;
        this.autoloadVariableName = codeFrom.autoloadVariableName;
        this.codeObject = codeFrom.codeObject;
        this.prototype = codeFrom.prototype;
        this.attributes = codeFrom.attributes != null ? new ArrayList<>(codeFrom.attributes) : null;
        this.packageName = codeFrom.packageName;
        this.subName = codeFrom.subName;
        this.sourcePackage = codeFrom.sourcePackage;
        this.isSymbolicReference = codeFrom.isSymbolicReference;
        this.jvmClosureFrameRequired = codeFrom.jvmClosureFrameRequired;
        this.activeLexicalFrameRequired = codeFrom.activeLexicalFrameRequired;
        this.callDepthTrackingRequired = codeFrom.callDepthTrackingRequired;
        this.pristineArgsSnapshotRequired = codeFrom.pristineArgsSnapshotRequired;
        this.isBuiltin = codeFrom.isBuiltin;
        this.isDeclared = codeFrom.isDeclared;
        this.codeReferenceUndefined = codeFrom.codeReferenceUndefined;
        this.isClosurePrototype = codeFrom.isClosurePrototype;
        this.definitionPending = codeFrom.definitionPending;
        this.attributesDispatchedAtCompileTime = codeFrom.attributesDispatchedAtCompileTime;
        this.deferredConstAttribute = codeFrom.deferredConstAttribute;
        this.isMapGrepBlock = codeFrom.isMapGrepBlock;
        this.isSortComparator = codeFrom.isSortComparator;
        this.isRegexCallbackPseudoBlock = codeFrom.isRegexCallbackPseudoBlock;
        this.isQuotedRegexCallback = codeFrom.isQuotedRegexCallback;
        // A lazy named-CV placeholder is annotated from its parsed body before
        // the backend executable exists. Materialization must not overwrite
        // that source-policy marker with the backend object's default false.
        this.tracksRuntimeRegexLexicals = this.tracksRuntimeRegexLexicals
                || codeFrom.tracksRuntimeRegexLexicals;
        this.inheritsSelfReference = codeFrom.inheritsSelfReference;
        this.isEvalBlock = codeFrom.isEvalBlock;
        this.explicitlyRenamed = codeFrom.explicitlyRenamed;
        this.lexicalSubDisplayName = codeFrom.lexicalSubDisplayName
                || preserveLexicalSubDisplayName;
        if (!codeFrom.lexicalSubDisplayName && preserveLexicalSubDisplayName) {
            this.subName = preservedLexicalSubName;
        }
        this.deferredClosureWarning = codeFrom.deferredClosureWarning;
        this.deferredClosureWarningLocation = codeFrom.deferredClosureWarningLocation;
        this.deferredConstantCvError = codeFrom.deferredConstantCvError;
        this.cvStartFile = codeFrom.cvStartFile;
        this.cvStartLine = codeFrom.cvStartLine;
        this.cvOptree = codeFrom.cvOptree;
        this.cvEndFile = codeFrom.cvEndFile;
        this.cvEndLine = codeFrom.cvEndLine;
        this.deparseSourceText = codeFrom.deparseSourceText;
        this.deparseFlags = codeFrom.deparseFlags;
        this.deparseSourceOffset = codeFrom.deparseSourceOffset;
        this.deparseSourceEnd = codeFrom.deparseSourceEnd;
        this.isConstantCv = codeFrom.isConstantCv;
        this.isLexicalConstantCv = codeFrom.isLexicalConstantCv;
        this.stashInstallPackage = codeFrom.stashInstallPackage;
        this.stashInstallSub = codeFrom.stashInstallSub;
        this.hadStashRef = codeFrom.hadStashRef;
        this.explicitlyMaterializedGlob = codeFrom.explicitlyMaterializedGlob;
        this.installedViaAnonGlobAssign = codeFrom.installedViaAnonGlobAssign;
        this.stateVariableInitialized = codeFrom.stateVariableInitialized;
        this.stateVariable = codeFrom.stateVariable;
        this.stateArray = codeFrom.stateArray;
        this.stateHash = codeFrom.stateHash;
        this.stateAggregateAliasOwners = codeFrom.stateAggregateAliasOwners;
        this.stateScalarOwnerSlots = codeFrom.stateScalarOwnerSlots;
        this.stateArrayOwnerSlots = codeFrom.stateArrayOwnerSlots;
        this.stateHashOwnerSlots = codeFrom.stateHashOwnerSlots;
        this.stateAggregateAliasOwnerSlots = codeFrom.stateAggregateAliasOwnerSlots;
        this.constantValue = codeFrom.constantValue;
        if (sourceNeedsDelegation) {
            this.subroutine = (runtimeArgs, callContext) ->
                    RuntimeCode.apply(new RuntimeScalar(codeFrom), runtimeArgs, callContext);
            this.codeObject = codeFrom;
            this.compilerSupplier = null;
        } else {
            this.compilerSupplier = codeFrom.compilerSupplier;
        }
        this.__SUB__ = codeFrom.__SUB__;
        this.capturedScalars = codeFrom.capturedScalars;
        this.capturedScalarOwnerSlots = codeFrom.capturedScalarOwnerSlots;
        this.capturedAggregates = codeFrom.capturedAggregates;
        this.captureFieldsRecorded = codeFrom.captureFieldsRecorded;
        this.capturedAggregateOwnerSlots = codeFrom.capturedAggregateOwnerSlots;
        this.closedOverVariables = codeFrom.closedOverVariables;
        this.closedOverVariablesVersion += 2;
        this.directLeafIntegerAdditionCaptureCache = null;
        this.lexicalVariableNames = codeFrom.lexicalVariableNames;
        this.lexicalHints = codeFrom.lexicalHints;
        this.lexicalDisabledWarningCategories = codeFrom.lexicalDisabledWarningCategories;
        this.ourVariableRegistry = codeFrom.ourVariableRegistry;
        this.declaredOurVariables = codeFrom.declaredOurVariables;
        copyPadConstantTree(codeFrom, this, values -> values.clone());
        rebindCaptureOwnerSlots();
        retireReplacedCaptureEdges(replacedCaptures);
    }

    /**
     * Backwards-compatible overload for code compiled before runtimeValues parameter was added.
     * This allows pre-compiled Perl modules to continue working with the new signature.
     *
     * @param code    the RuntimeScalar containing the eval string
     * @param evalTag the tag used to retrieve the eval context
     * @return the compiled Class representing the anonymous subroutine
     * @throws Exception if an error occurs during compilation
     */
    public static Class<?> evalStringHelper(RuntimeScalar code, String evalTag) throws Exception {
        return evalStringHelper(code, evalTag, new Object[0]);
    }

    /** Shared empty-array sentinel to avoid allocation in no-capture evals. */
    public static final Class<?>[] EMPTY_CLASSES = new Class<?>[0];

    /** Per-class field metadata cached to avoid repeated getDeclaredFields() reflection. */
    public static final class EvalClassMeta {
        final java.lang.reflect.Field subField;
        final java.lang.reflect.Field[] capturedScalarFields;
        final java.lang.reflect.Field[] capturedAggregateFields;

        EvalClassMeta(java.lang.reflect.Field subField,
                      java.lang.reflect.Field[] capturedScalarFields,
                      java.lang.reflect.Field[] capturedAggregateFields) {
            this.subField = subField;
            this.capturedScalarFields = capturedScalarFields;
            this.capturedAggregateFields = capturedAggregateFields;
        }

        boolean hasCaptures() {
            return capturedScalarFields.length > 0 || capturedAggregateFields.length > 0;
        }
    }

    // Cached reference to $^P to avoid ConcurrentHashMap lookup on every eval STRING call.
    // Safe to cache: $^P is rarely localized, and the fast-path check (== 0) is low-stakes.
    // NOT caching $^{WARNING_SCOPE}: local ${^WARNING_SCOPE} REPLACES the scalar in the
    // global slot on every subroutine entry, so a cached reference becomes stale immediately.
    private static volatile RuntimeScalar cachedDebuggerFlagsScalar;
    private static int getDebuggerFlagsInt() {
        RuntimeScalar s = cachedDebuggerFlagsScalar;
        if (s == null) {
            s = GlobalVariable.getGlobalVariable(GlobalContext.DEBUGGER_FLAGS);
            cachedDebuggerFlagsScalar = s;
        }
        return s.getInt();
    }

    /** Returns a constructor cached only when its eval class has no owner constants. */
    @SuppressWarnings("unchecked")
    public static java.lang.reflect.Constructor<?> evalGetCachedConstructor(
            Class<?> clazz, Class<?>[] paramTypes) throws Exception {
        if (hasEvalPadConstantTree(clazz)) {
            return clazz.getDeclaredConstructor(paramTypes);
        }
        Map<Class<?>, java.lang.reflect.Constructor<?>> ctorCache =
                PerlRuntime.current().runtimeCodeState().evalConstructorCache;
        java.lang.reflect.Constructor<?> ctor = ctorCache.get(clazz);
        if (ctor != null) return ctor;
        ctor = clazz.getDeclaredConstructor(paramTypes);
        ctorCache.put(clazz, ctor);
        return ctor;
    }

    private static boolean hasEvalPadConstantTree(Class<?> clazz) {
        RuntimeCodeRuntimeState state = PerlRuntime.current().runtimeCodeState();
        String className = clazz.getName().replace('.', '/');
        RuntimeBase[] directConstants = state.padConstantsByClassName.get(className);
        if (directConstants != null && directConstants.length > 0) return true;
        Map<String, RuntimeBase[]> embeddedConstants =
                state.embeddedPadConstantsByClassName.get(className);
        return embeddedConstants != null && !embeddedConstants.isEmpty();
    }

    /** Create a per-invocation eval CV while reusing only its constructor. */
    public static RuntimeScalar evalMakeNoCaptureCodeRef(Class<?> clazz) throws Exception {
        java.lang.reflect.Constructor<?> ctor = evalGetCachedConstructor(clazz, EMPTY_CLASSES);
        Object instance = ctor.newInstance((Object[]) null);
        return makeCodeObject(instance);
    }

    public static boolean shouldDecodeEvalbytesUtf8Source(String source) {
        if (source == null) {
            return false;
        }
        int pos = source.indexOf("use utf8");
        while (pos >= 0) {
            boolean startsAtWordBoundary = pos == 0 || !Character.isJavaIdentifierPart(source.charAt(pos - 1));
            int after = pos + "use utf8".length();
            boolean endsAtWordBoundary = after >= source.length()
                    || Character.isWhitespace(source.charAt(after))
                    || source.charAt(after) == ';';
            if (startsAtWordBoundary && endsAtWordBoundary) {
                return true;
            }
            pos = source.indexOf("use utf8", pos + 1);
        }
        return false;
    }

    public static String decodeEvalbytesUtf8Source(String source) {
        StringBuilder decoded = new StringBuilder(source.length());
        int chunkStart = 0;
        for (int i = 0; i + 6 < source.length(); i++) {
            if ((source.charAt(i) & 0xFF) != 0xFE) {
                continue;
            }
            boolean validExtended = true;
            for (int j = 1; j <= 6; j++) {
                int continuation = source.charAt(i + j) & 0xFF;
                if (continuation < 0x80 || continuation > 0xBF) {
                    validExtended = false;
                    break;
                }
            }
            if (!validExtended) {
                continue;
            }
            decodeStandardUtf8Chunk(source, chunkStart, i, decoded);
            // Keep Perl's historical seven-byte form intact. Lexer folds this
            // sequence into the internal beyond-Unicode marker while retaining
            // its use as a quote delimiter.
            decoded.append(source, i, i + 7);
            i += 6;
            chunkStart = i + 1;
        }
        decodeStandardUtf8Chunk(source, chunkStart, source.length(), decoded);
        return decoded.toString();
    }

    private static void decodeStandardUtf8Chunk(String source, int start, int end,
                                                StringBuilder decoded) {
        if (start == end) {
            return;
        }
        byte[] bytes = new byte[end - start];
        for (int i = start; i < end; i++) {
            bytes[i - start] = (byte) (source.charAt(i) & 0xFF);
        }
        try {
            decoded.append(StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString());
        } catch (java.nio.charset.CharacterCodingException e) {
            // Keep the fatal marker location-shaped even when decoding fails
            // before the parser has constructed its normal source map.
            throw new IllegalArgumentException("Malformed UTF-8 character (fatal) at ", e);
        }
    }

    public static boolean featureFlagsContain(int featureFlags, String feature) {
        String enabled = "," + ScopedSymbolTable.stringifyFeatureFlags(featureFlags)
                .replace(" ", "") + ",";
        return enabled.contains("," + feature + ",");
    }

    /**
     * Compiles the text of an eval string into a Class that represents an anonymous subroutine.
     * After the Class is returned to the caller, an instance of the Class will be populated
     * with closure variables, and then makeCodeObject() will be called to transform the Class
     * instance into a Perl CODE object.
     * <p>
     * IMPORTANT CHANGE: This method now accepts runtime values of captured variables.
     * <p>
     * WHY THIS IS NEEDED:
     * In perl5, BEGIN blocks inside eval STRING can access outer lexical variables' runtime values.
     * For example:
     * my @imports = qw(md5 md5_hex);
     * eval q{ use Digest::MD5 @imports };  # BEGIN block sees @imports = (md5 md5_hex)
     * <p>
     * Previously in PerlOnJava, BEGIN blocks would see empty variables because they execute
     * during parsing, before the eval class is instantiated with runtime values.
     * <p>
     * NOW: We pass runtime values to this method and store them in ThreadLocal storage.
     * SpecialBlockParser can then access these values when setting up BEGIN blocks,
     * allowing lexical variables to be initialized with their runtime values.
     *
     * @param code          the RuntimeScalar containing the eval string
     * @param evalTag       the tag used to retrieve the eval context
     * @param runtimeValues the runtime values of captured variables (Object[] matching capturedEnv order)
     * @return the compiled Class representing the anonymous subroutine
     * @throws Exception if an error occurs during compilation
     */
    public static Class<?> evalStringHelper(RuntimeScalar code, String evalTag, Object[] runtimeValues) throws Exception {
        // Fast-path: skip compilation lock, binding-frame, and all save/restore overhead
        // for repeated evals of the same string. Only applies when:
        //   - not in debugger mode ($^P == 0)
        //   - source is a plain STRING (not BYTE_STRING, not evalbytes)
        // On a cache hit the method returns without modifying any state, so no save/restore is needed.
        // Per-thread cache: no synchronization needed (accessed only by one thread per PerlRuntime).
        if (code.type == RuntimeScalarType.STRING) {
            int debugFast = getDebuggerFlagsInt();
            if (debugFast == 0) {
                EmitterContext fastCtx = getEvalContext(evalTag);
                if (fastCtx != null && !fastCtx.isEvalbytes) {
                    String evalStr = code.toString();
                    // Hot-spot cache: if the eval string is the same object (common for
                    // compiled constants / interned strings) skip unicode scan, concat, and
                    // map lookup entirely.
                    if (fastCtx.lastEvalClass != null && evalStr == fastCtx.lastEvalStr) {
                        String runtimePkgHot = InterpreterState.currentPackage.get().toString();
                        String cssFast2 = fastCtx.symbolTable.getCurrentSubroutine();
                        boolean tlmFast2 = cssFast2 == null || cssFast2.isEmpty() || "main".equals(cssFast2);
                        String pkgFast2 = ClassRegistry.isClass(runtimePkgHot)
                                ? runtimePkgHot : tlmFast2 ? runtimePkgHot
                                : fastCtx.symbolTable.getCurrentPackage();
                        if (pkgFast2.equals(fastCtx.lastEvalPackage)) {
                            return fastCtx.lastEvalClass;
                        }
                    }
                    boolean hasUnicode = false;
                    for (int i = 0; i < evalStr.length(); i++) {
                        if (evalStr.charAt(i) > 127) { hasUnicode = true; break; }
                    }
                    int featureFlags = fastCtx.symbolTable.featureFlagsStack.peek();
                    String runtimePkg = InterpreterState.currentPackage.get().toString();
                    String callsiteSubFast = fastCtx.symbolTable.getCurrentSubroutine();
                    boolean topLevelMainFast = callsiteSubFast == null || callsiteSubFast.isEmpty()
                            || "main".equals(callsiteSubFast);
                    String currentPackageFast = ClassRegistry.isClass(runtimePkg)
                            ? runtimePkg : topLevelMainFast ? runtimePkg
                            : fastCtx.symbolTable.getCurrentPackage();
                    // Key must exactly match the slow-path key (all byte-string booleans are false for STRING)
                    String fastKey = evalStr + '\0' + evalTag + '\0' + hasUnicode
                            + "\0false\0false\0false\0false\0" + featureFlags + '\0' + currentPackageFast;
                    Map<String, Class<?>> fastCache = PerlRuntime.current().runtimeCodeState().evalCache;
                    Class<?> hit = fastCache.get(fastKey);
                    if (hit != null) {
                        fastCtx.lastEvalStr = evalStr;
                        fastCtx.lastEvalPackage = currentPackageFast;
                        fastCtx.lastEvalClass = hit;
                        return hit;
                    }
                }
            }
        }

        try (PerlRuntime.Binding runtimeBinding = PerlRuntime.current().bind();
             PerlLanguageProvider.CompilationLockGuard ignored =
                     PerlLanguageProvider.acquireCompilationLock()) {

        rejectTaintedEval(code);

        // Retrieve the eval context that was saved at program compile-time
        EmitterContext ctx = getEvalContext(evalTag);

        // Handle missing eval context - this can happen when compiled code (e.g., INIT blocks
        // with eval) is executed after the runtime has been reset. In JUnit parallel tests,
        // PerlLanguageProvider.resetAll() clears evalContext between tests, but compiled
        // bytecode (which references specific evalTags) survives and may be re-executed.
        if (ctx == null) {
            throw new RuntimeException(
                    "Eval context not found for tag: " + evalTag +
                    ". This can happen when eval is called from code that was compiled " +
                    "in a previous session (e.g., INIT blocks in cached modules). " +
                    "The module may need to be reloaded. " +
                    "If this occurs in tests, ensure module caches are cleared along with eval contexts.");
        }
        Set<String> capturedEvalSiteDisabledWarnings =
                Set.copyOf(ctx.symbolTable.getDisabledWarningCategories());
        // Save the current scope so we can restore it after eval compilation.
        // This is critical because eval may be called from code compiled with different
        // warning/feature flags than the caller, and we must not leak the eval's scope.
        ScopedSymbolTable savedCurrentScope = getCurrentScope();
        String savedRuntimeWarningBits = WarningBitsRegistry.getRuntimeWarningBits();
        Set<String> savedRuntimeDisabledWarningCategories =
                WarningBitsRegistry.getRuntimeDisabledWarningCategories();
        int savedCallSiteHintHashId = HintHashRegistry.getCallSiteHintHashId();

        // Store runtime values in ThreadLocal so SpecialBlockParser can access them during parsing.
        // This enables BEGIN blocks to see outer lexical variables' runtime values.
        //
        // CRITICAL: The runtimeValues array matches capturedEnv order (both skip first 3 variables).
        // SpecialBlockParser will use getRuntimeValue() to look up values by variable name.
        //
        // Example: If @imports is at capturedEnv[5], its runtime value is at runtimeValues[5-3=2]
        //          (because both arrays skip 'this', '@_', and 'wantarray')
        Map<String, RuntimeBase> activeLexicals = "DB".equals(ctx.symbolTable.getCurrentPackage())
                ? Map.of() : snapshotEvalActiveLexicals();
        runtimeValues = mergeActiveLexicalsIntoEvalValues(
                runtimeValues, ctx.capturedEnv, activeLexicals);
        EvalRuntimeContext runtimeCtx = new EvalRuntimeContext(
                runtimeValues,
                ctx.capturedEnv,  // Variable names in same order as runtimeValues
                evalTag,
                new ArrayList<>(),
                activeLexicals
        );
        pushEvalRuntimeContext(runtimeCtx);

        try {
            // Check if the eval string contains non-ASCII characters
            // If so, treat it as Unicode source to preserve Unicode characters during parsing
            // EXCEPT for evalbytes, which must treat everything as bytes
            String evalString = code.toString();
            boolean evalbytesUtf8Source = ctx.isEvalbytes && shouldDecodeEvalbytesUtf8Source(evalString);
            boolean byteStringUtf8Source = !ctx.isEvalbytes
                    && code.type == RuntimeScalarType.BYTE_STRING
                    // A byte-backed eval may enable `use utf8` inside the
                    // eval itself.  Checking only the caller's lexical hints
                    // leaves DATA payloads mojibake and makes valid UTF-8
                    // identifiers fail during eval compilation.
                    && ((ctx.symbolTable.strictOptionsStack.peek() & Strict.HINT_UTF8) != 0
                        || shouldDecodeEvalbytesUtf8Source(evalString))
                    && !ctx.symbolTable.isFeatureCategoryEnabled("unicode_eval");
            if (evalbytesUtf8Source || byteStringUtf8Source) {
                evalString = decodeEvalbytesUtf8Source(evalString);
            }
            boolean hasUnicode = false;
            if (evalbytesUtf8Source || byteStringUtf8Source) {
                hasUnicode = true;
            } else if (!ctx.isEvalbytes && code.type != RuntimeScalarType.BYTE_STRING) {
                for (int i = 0; i < evalString.length(); i++) {
                    if (evalString.charAt(i) > 127) {
                        hasUnicode = true;
                        break;
                    }
                }
            }

            // Clone compiler options and set isUnicodeSource if needed
            // This only affects string parsing, not symbol table or method resolution
            // Always clone to avoid modifying the original and to set a unique filename
            CompilerOptions evalCompilerOptions = ctx.compilerOptions.clone();
            // The eval string can originate from either a Perl STRING or BYTE_STRING scalar.
            // For BYTE_STRING source we must treat the source as raw bytes (latin-1-ish) and
            // NOT re-encode characters to UTF-8 when simulating 'non-unicode source'.
            boolean isByteStringSource = !ctx.isEvalbytes
                    && code.type == RuntimeScalarType.BYTE_STRING
                    && !byteStringUtf8Source;
            if (hasUnicode) {
                evalCompilerOptions.isUnicodeSource = true;
            }
            if (byteStringUtf8Source) {
                // The source has been decoded from its byte-backed UTF-8 form.
                // Do not let the enclosing eval site's byte-source flag make the
                // parser reinterpret the already-decoded characters as octets.
                evalCompilerOptions.isByteStringSource = false;
            }
            if (ctx.isEvalbytes && !evalbytesUtf8Source) {
                evalCompilerOptions.isEvalbytes = true;
            }
            if (isByteStringSource) {
                evalCompilerOptions.isUnicodeSource = false;
                evalCompilerOptions.isByteStringSource = true;
            }

            // Check $^P to determine if we should use caching
            // Give each eval a unique filename for correct source location tracking.
            // Previously, all evals from the same source file shared the caller's filename,
            // which caused source location info collisions when multiple evals had the same
            // tokenIndex (since each eval's tokenization starts from 0).
            // When debugging is enabled ($^P is set), we skip the cache entirely.
            int debugFlags = GlobalVariable.getGlobalVariable(GlobalContext.DEBUGGER_FLAGS).getInt();
            boolean isDebugging = debugFlags != 0;

            // Always generate a unique filename for each eval to prevent source location collisions
            String actualFileName = getNextEvalFilenameForDebugger(ctx.compilerOptions.fileName);
            evalCompilerOptions.fileName = actualFileName;
            warnSignatureArgsInEval(evalString, actualFileName);

            // Check if the result is already cached (include hasUnicode, isEvalbytes, byte-string-source, feature flags, and package in cache key)
            // Skip caching when $^P is set, so each eval gets a unique filename
            // Include package name in cache key to ensure source location info is correct per-package
            int featureFlags = ctx.symbolTable.featureFlagsStack.peek();
            String runtimePackage = InterpreterState.currentPackage.get().toString();
            String callsiteSub = ctx.symbolTable.getCurrentSubroutine();
            boolean topLevelMain = callsiteSub == null || callsiteSub.isEmpty()
                    || "main".equals(callsiteSub);
            String currentPackage = ClassRegistry.isClass(runtimePackage)
                    ? runtimePackage
                    : topLevelMain ? runtimePackage : ctx.symbolTable.getCurrentPackage();
            String cacheKey = evalString + '\0' + evalTag + '\0' + hasUnicode + '\0' + ctx.isEvalbytes + '\0' + evalbytesUtf8Source + '\0' + byteStringUtf8Source + '\0' + isByteStringSource + '\0' + featureFlags + '\0' + currentPackage;
            Class<?> cachedClass = null;
            if (!isDebugging) {
                Map<String, Class<?>> runtimeEvalCache = evalCache();
                cachedClass = runtimeEvalCache.get(cacheKey);
                if (cachedClass != null && inspectsStringEvalOptrees() && CvOptree.forClass(cachedClass) == null) {
                    cachedClass = null;
                }
                if (cachedClass != null) {
                    return cachedClass;
                }
            }

            // IMPORTANT: The eval call site (EmitEval) computes the constructor signature from
            // ctx.symbolTable (captured at compile-time). We must use that exact symbol table for
            // codegen, otherwise the generated <init>(...) descriptor may not match what the
            // call site is looking up via reflection.
            ScopedSymbolTable capturedSymbolTable = ctx.symbolTable;

            // %^H is the compile-time hints hash. eval STRING must not leak modifications to the
            // caller scope, so snapshot and restore it across compilation.
            RuntimeHash capturedHintHash = GlobalVariable.getGlobalHash(GlobalContext.encodeSpecialVar("H"));
            Map<String, RuntimeScalar> savedHintHash = new HashMap<>(capturedHintHash.elements);

            // Restore %^H from the call site's compile-time snapshot for eval STRING.
            // At runtime, %^H is normally empty. But eval STRING needs to inherit the
            // compile-time %^H that was active when the eval statement was compiled,
            // so that pragmas like 'use mypragma' are visible inside eval.
            java.util.Map<String, RuntimeScalar> scalarCallSiteHints =
                    HintHashRegistry.getCurrentCallSiteScalarHintHash();
            if (scalarCallSiteHints != null) {
                capturedHintHash.elements.putAll(scalarCallSiteHints);
            } else {
                java.util.Map<String, String> callSiteHints =
                        HintHashRegistry.getCurrentCallSiteHintHash();
                if (callSiteHints != null) {
                    for (java.util.Map.Entry<String, String> entry : callSiteHints.entrySet()) {
                        capturedHintHash.elements.put(entry.getKey(), new RuntimeScalar(entry.getValue()));
                    }
                }
            }

            // eval may include lexical pragmas (use strict/warnings/features). We need those flags
            // during codegen of the eval body, but they must NOT leak back into the caller scope.
            BitSet savedWarningFlags = (BitSet) capturedSymbolTable.warningFlagsStack.peek().clone();
            int savedFeatureFlags = capturedSymbolTable.featureFlagsStack.peek();
            int savedStrictOptions = capturedSymbolTable.strictOptionsStack.peek();

            // Parse using a mutable clone so lexical declarations inside the eval do not
            // change the captured environment / constructor signature.
            // IMPORTANT: The parseSymbolTable starts with the captured flags so that
            // the eval code is parsed with the correct feature/strict/warning context
            ScopedSymbolTable parseSymbolTable = capturedSymbolTable.snapShot();
            parseSymbolTable.setStrictOptions(Strict.forStringEval(
                    parseSymbolTable.getStrictOptions(), !capturedHintHash.elements.isEmpty(),
                    ctx.isEvalbytes));
            seedEvalOurAliases(parseSymbolTable, capturedSymbolTable);
            parseSymbolTable.setCurrentPackage(currentPackage, ClassRegistry.isClass(currentPackage));
            // BEGIN blocks execute while eval STRING is parsed. Point the
            // special-variable pragma facade at this eval's private scope so
            // assignments to $^H/${^WARNING_BITS} affect the generated body,
            // not the caller's saved compiler scope. The outer finally restores
            // the previous scope on every success/cache/error path.
            setCurrentScope(parseSymbolTable);

            // CRITICAL: Pre-create aliases for captured variables BEFORE parsing
            // This allows BEGIN blocks in the eval string to access outer lexical variables.
            //
            // When the eval string is parsed, variable references in BEGIN blocks will be
            // resolved to these special package globals that we're aliasing now.
            //
            // Example: my @arr = qw(a b); eval q{ BEGIN { say @arr } };
            // We create: globalArrays["BEGIN_PKG_x::@arr"] = (the runtime @arr object)
            // Then when "say @arr" is parsed in the BEGIN, it resolves to BEGIN_PKG_x::@arr
            // which is aliased to the runtime array with values (a, b).
            Map<Integer, SymbolTable.SymbolEntry> capturedVars = capturedSymbolTable.getAllVisibleVariables();
            for (SymbolTable.SymbolEntry entry : capturedVars.values()) {
                if (!entry.name().equals("@_") && !entry.decl().isEmpty() && !entry.name().startsWith("&")) {
                    if (!entry.decl().equals("our")) {
                        // "my" or "state" variables get special BEGIN package globals
                        Object runtimeValue = runtimeCtx.getRuntimeValue(entry.name());
                        if (runtimeValue != null) {
                            // Get or create the special package ID.
                            // IMPORTANT: Do NOT mutate the AST node (ast.id) — the AST is
                            // shared with the JVM compiler and mutation would corrupt `my`
                            // variable reinitialization in loops.
                            {
                                int beginId = evalBeginId(entry);
                                String packageName = PersistentVariable.beginPackage(beginId);
                                String varNameWithoutSigil = entry.name().substring(1);
                                String fullName = packageName + "::" + varNameWithoutSigil;
                                boolean previousTemporary = entry.name().charAt(0) == '$'
                                        && GlobalVariable.isTemporaryGlobalAlias(fullName);

                                RuntimeBase previous = installEvalRuntimeAlias(
                                        entry.name().charAt(0), fullName, (RuntimeBase) runtimeValue);
                                registerEvalRuntimeAlias(runtimeCtx, entry.name().charAt(0),
                                        fullName, (RuntimeBase) runtimeValue, previous,
                                        previousTemporary);
                            }
                        }
                    }
                }
            }

            EmitterContext evalCtx = new EmitterContext(
                    new JavaClassInfo(),  // internal java class name
                    parseSymbolTable, // symbolTable
                    null, // method visitor
                    null, // class writer
                    ctx.contextType, // call context
                    true, // is boxed
                    ctx.errorUtil, // error message utility
                    evalCompilerOptions, // possibly modified for Unicode source
                    new RuntimeArray());
            // Mark as eval string so goto &sub can emit proper error
            evalCtx.javaClassInfo.isInEvalString = true;
            // evalCtx.logDebug("evalStringHelper EmitterContext: " + evalCtx);
            // evalCtx.logDebug("evalStringHelper Code: " + code);

            // Process the string source code to create the LexerToken list
            Lexer lexer = new Lexer(evalString);
            List<LexerToken> tokens = lexer.tokenize(); // Tokenize the Perl code
            Node ast = null;
            Class<?> generatedClass;
            boolean compiledSuccessfully = false;
            try {
                // Create the AST
                // Create an instance of ErrorMessageUtil with the file name and token list
                evalCtx.errorUtil = new ErrorMessageUtil(evalCtx.compilerOptions.fileName, tokens, evalString);
                Parser parser = new Parser(evalCtx, tokens); // Parse the tokens
                parser.parsingEvalString = true;
                BHooksEndOfScope.beginFileLoad(evalCompilerOptions.fileName);
                try {
                    SpecialBlockParser.pushCompileTimeMutationScope(evalCtx.symbolTable);
                    try {
                        ast = parser.parse(); // Generate the abstract syntax tree (AST)
                    } finally {
                        SpecialBlockParser.popCompileTimeMutationScope();
                    }
                } finally {
                    BHooksEndOfScope.endFileLoad(evalCompilerOptions.fileName);
                }

                // ast = ConstantFoldingVisitor.foldConstants(ast);

                // Constant folding: inline user-defined constant subs and fold constant expressions.
                ast = ConstantFoldingVisitor.foldConstants(ast, evalCtx.symbolTable.getCurrentPackage());

                // Create a new instance of ErrorMessageUtil, resetting the line counter
                // Use evalCtx.compilerOptions.fileName (the eval's filename, e.g. "(eval 1)")
                // not ctx.compilerOptions.fileName (the outer file, e.g. "-e") so that
                // anonymous subs compiled inside eval STRING get the correct source filename
                // for #line directives and caller() reporting
                evalCtx.errorUtil = new ErrorMessageUtil(evalCtx.compilerOptions.fileName, tokens, evalString);
                ScopedSymbolTable postParseSymbolTable = evalCtx.symbolTable;
                evalCtx.symbolTable = capturedSymbolTable;
                evalCtx.symbolTable.copyFlagsFromPreservingStrictOptions(postParseSymbolTable);
                setCurrentScope(evalCtx.symbolTable);

                // Use the captured environment array from compile-time to ensure
                // constructor signature matches what EmitEval generated bytecode for
                if (ctx.capturedEnv != null) {
                    evalCtx.capturedEnv = ctx.capturedEnv;
                }

                ast.setAnnotation("blockIsSubroutine", true);
                generatedClass = EmitterMethodCreator.createClassWithMethod(
                        evalCtx,
                        ast,
                        false  // use try-catch
                );
                if (inspectsStringEvalOptrees()) {
                    CvOptree.registerClass(generatedClass, ast, evalCtx.errorUtil);
                }
                registerDisabledWarnings(
                        generatedClass.getName().replace('.', '/'),
                        evalCtx.symbolTable.getDisabledWarningCategories());
                runUnitcheckBlocks(evalCtx.unitcheckBlocks);
                compiledSuccessfully = true;
            } catch (Throwable e) {
                // A BEGIN block in an eval STRING can call exit() while the
                // string is being compiled (for example, Test::More's
                // dynamically loaded skip_all plan).  Compilation failures
                // belong in $@, but process exit must cross the eval boundary.
                Throwable current = e;
                while (current != null) {
                    if (current instanceof PerlExitException exit) {
                        throw exit;
                    }
                    Throwable next = current.getCause();
                    if (next == current) break;
                    current = next;
                }
                // Compilation error in eval-string

                // Set the global error variable "$@"
                RuntimeScalar err = GlobalVariable.getGlobalVariable("main::@");
                // A BEGIN block can die with a blessed error object (for
                // example Error::TypeTiny).  Compilation currently catches
                // that exception here, so retain its payload instead of
                // converting it through Throwable.getMessage(), which uses
                // the Java object's identity string.
                PerlDieException die = null;
                Throwable dieCause = e;
                while (dieCause != null) {
                    if (dieCause instanceof PerlDieException pde) {
                        die = pde;
                        break;
                    }
                    Throwable next = dieCause.getCause();
                    if (next == dieCause) break;
                    dieCause = next;
                }
                if (die != null && die.getPayload() != null) {
                    RuntimeScalar payload = die.getPayload().getFirst();
                    if (evalString != null && evalString.matches("(?s).*\\bUNITCHECK\\b.*")) {
                        err.set(payload + "\nUNITCHECK failed--call queue aborted.\n");
                    } else {
                        err.set(payload);
                    }
                } else {
                    err.set(withDeferredEvalPhaseDiagnostic(e, e.getMessage()));
                }

                // If EVAL_VERBOSE is set, print the error to stderr for debugging
                if (EVAL_VERBOSE) {
                    System.err.println("eval compilation error: " + e.getMessage());
                    if (e.getCause() != null) {
                        System.err.println("Caused by: " + e.getCause().getMessage());
                    }
                }

                // Check if $SIG{__DIE__} handler is defined
                RuntimeScalar sig = GlobalVariable.getGlobalHash("main::SIG").get("__DIE__");
                if (sig.getDefinedBoolean()) {
                    // Call the $SIG{__DIE__} handler (similar to what die() does)
                    RuntimeScalar sigHandler = new RuntimeScalar(sig);

                    // Undefine $SIG{__DIE__} before calling to avoid infinite recursion
                    int level = DynamicVariableManager.getLocalLevel();
                    DynamicVariableManager.pushLocalVariable(sig);

                    // Compilation failed before an eval CV could contribute
                    // its Perl caller level. Retain that boundary while the
                    // __DIE__ hook runs, rather than losing caller(1).
                    boolean pushedCompileFrame = pushEvalCompilationCallerFrame();
                    try {
                        RuntimeArray args = new RuntimeArray();
                        RuntimeArray.push(args, new RuntimeScalar(err));
                        apply(sigHandler, args, RuntimeContextType.SCALAR);
                    } catch (Throwable handlerException) {
                        // If the handler dies, use its payload as the new error
                        if (handlerException instanceof RuntimeException && handlerException.getCause() instanceof PerlDieException pde) {
                            RuntimeBase handlerPayload = pde.getPayload();
                            if (handlerPayload != null) {
                                err.set(handlerPayload.getFirst());
                            }
                        } else if (handlerException instanceof PerlDieException pde) {
                            RuntimeBase handlerPayload = pde.getPayload();
                            if (handlerPayload != null) {
                                err.set(handlerPayload.getFirst());
                            }
                        }
                        // If handler throws other exceptions, ignore them (keep original error in $@)
                    } finally {
                        if (pushedCompileFrame) popSyntheticCallerFrame();
                        // Restore $SIG{__DIE__}
                        DynamicVariableManager.popToLocalLevel(level);
                    }
                }

                // Return null to signal compilation failure (don't throw exception)
                // This prevents the exception from escaping to outer eval blocks
                return null;
            } finally {
                // Restore caller lexical flags (do not leak eval pragmas).
                capturedSymbolTable.invalidateWarningBitsCache();
                capturedSymbolTable.warningFlagsStack.pop();
                capturedSymbolTable.warningFlagsStack.push((BitSet) savedWarningFlags.clone());

                capturedSymbolTable.featureFlagsStack.pop();
                capturedSymbolTable.featureFlagsStack.push(savedFeatureFlags);

                capturedSymbolTable.strictOptionsStack.pop();
                capturedSymbolTable.strictOptionsStack.push(savedStrictOptions);

                // Restore %^H (compile-time hints hash) to the caller snapshot.
                HintHashRegistry.restoreHintHash(capturedHintHash, savedHintHash);

                // Note: Scope restoration moved to outer finally block to handle cache hits

                // Clean up BEGIN aliases for captured variables after compilation.
                // These aliases were only needed during parsing (for BEGIN blocks to access
                // outer lexicals). Leaving them in GlobalVariable would cause corruption
                // if a recursive call re-enters the same function and its `my` declaration
                // calls retrieveBeginScalar, finding the stale alias instead of creating
                // a fresh variable.
                deactivateEvalRuntimeAliases(runtimeCtx);
                runtimeCtx.aliases().clear();

                // Store source lines in symbol table if $^P flags are set
                // Do this on both success and failure paths when flags require retention
                // Use the original evalString and actualFileName; AST may be null on failure
                storeSourceLines(evalString, actualFileName, ast, tokens, compiledSuccessfully);
            }

            // Eval CV teardown releases its optree owner slots. Keep the
            // generated class cached only when there is no constant tree to
            // re-register on the next invocation.
            if (!isDebugging && !hasEvalPadConstantTree(generatedClass)) {
                evalCache().put(cacheKey, generatedClass);
            }

            return generatedClass;
        } finally {
            // Restore the original current scope, not the captured symbol table.
            // This prevents eval from leaking its compile-time scope to the caller.
            // This MUST be in the outer finally to handle both cache hits and compilation paths.
            setCurrentScope(savedCurrentScope);
            WarningBitsRegistry.setRuntimeWarningBits(savedRuntimeWarningBits);
            WarningBitsRegistry.setRuntimeDisabledWarningCategories(
                    capturedEvalSiteDisabledWarnings.isEmpty()
                            ? savedRuntimeDisabledWarningCategories
                            : capturedEvalSiteDisabledWarnings);
            HintHashRegistry.setCallSiteHintHashId(savedCallSiteHintHashId);

            // Clean up this eval's ThreadLocal stack entry to prevent memory leaks.
            // IMPORTANT: Always pop in the finally block even if compilation fails.
            popEvalRuntimeContext(runtimeCtx);
        }
        }
    }

    /**
     * Stores source lines in the symbol table for debugger support when $^P flags are set.
     *
     * <p>This method is used by both the baseline compiler and the interpreter to save
     * eval source code for debugging when $^P flags require it.
     *
     * @param evalString The source code string to store
     * @param filename   The filename (e.g., "(eval 1)")
     * @param ast        The AST to check for subroutine definitions (may be null on compilation failure)
     * @param tokens     Lexer tokens for #line directive processing
     */
    public static void storeSourceLines(String evalString, String filename, Node ast, List<LexerToken> tokens) {
        storeSourceLines(evalString, filename, ast, tokens, true);
    }

    private static String withDeferredEvalPhaseDiagnostic(Throwable failure, String message) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof SpecialBlock.DeferredPhaseException deferred
                    && "UNITCHECK".equals(deferred.phase())) {
                String suffix = "UNITCHECK failed--call queue aborted.\n";
                String result = message == null ? "" : message;
                if (!result.endsWith("\n")) result += "\n";
                return result.contains(suffix) ? result : result + suffix;
            }
            Throwable next = current.getCause();
            if (next == current) break;
            current = next;
        }
        return message;
    }

    /**
     * Store eval source using the debugger's separate retention policies for
     * successful and failed compilations.
     */
    public static void storeSourceLines(String evalString, String filename, Node ast,
                                        List<LexerToken> tokens, boolean compiledSuccessfully) {
        storeSourceLines(evalString, filename, ast, tokens, compiledSuccessfully,
                GlobalVariable.getGlobalVariable(GlobalContext.DEBUGGER_FLAGS).getInt());
    }

    /** Store eval source using the $^P value present when its compilation began. */
    public static void storeSourceLines(String evalString, String filename, Node ast,
                                        List<LexerToken> tokens, boolean compiledSuccessfully,
                                        int debugFlags) {
        // 0x02 (2): Line-by-line debugging (also saves source like 0x400)
        // 0x400 (1024): Save source code lines
        // 0x800 (2048): Include evals that generate no subroutines
        // 0x1000 (4096): Include source that did not compile
        boolean shouldSaveSource = (debugFlags & 0x02) != 0 || (debugFlags & 0x400) != 0;
        boolean saveWithoutSubs = (debugFlags & 0x800) != 0;
        boolean saveFailedSource = (debugFlags & 0x1000) != 0;

        if (shouldSaveSource) {
            // Note: We can't reliably detect subroutine definitions from the AST because
            // subroutines are processed at parse-time and removed from the AST.
            // Use a simple heuristic: check if the eval string contains "sub " followed by
            // an identifier or block.
            boolean definesSubs = evalString.matches("(?s).*\\b(?:sub|BEGIN|UNITCHECK)\\s*(?:\\w+|\\{).*");

            // #line directives populate their named debugger arrays even if
            // this eval itself is not retained as an (eval N) entry.
            if (compiledSuccessfully) {
                processLineDirectives(evalString, evalString.split("\\n"), tokens);
            }

            // 0x800 keeps successful evals without subroutines. Failed evals
            // require 0x1000, independently of 0x800.
            if ((!compiledSuccessfully && !definesSubs && !saveFailedSource)
                    || (compiledSuccessfully && !definesSubs && !saveWithoutSubs)) {
                return;  // Skip this eval
            }
            // Store in the symbol table as @{"_<(eval N)"}
            String symbolKey = "_<" + filename;

            // Split the eval string into lines (without including trailing empty strings)
            String[] lines = evalString.split("\n");

            // Create the array with the format expected by the debugger:
            // [0] = undef, [1..n] = lines with \n, [n+1] = \n, [n+2] = ;
            String arrayKey = "main::" + symbolKey;
            RuntimeArray sourceArray = GlobalVariable.getGlobalArray(arrayKey);
            sourceArray.elements.clear();

            // Index 0: undef
            sourceArray.elements.add(RuntimeScalarCache.scalarUndef);

            // Indexes 1..n: each line with "\n" appended
            for (String line : lines) {
                sourceArray.elements.add(new RuntimeScalar(line + "\n"));
            }

            // Index n+1: "\n"
            sourceArray.elements.add(new RuntimeScalar("\n"));

            // Index n+2: ";"
            sourceArray.elements.add(new RuntimeScalar(";"));

        }
    }

    /**
     * Store a compiled program's source in the debugger symbol table.
     *
     * Unlike eval STRING, a top-level program is retained by perl's debugger
     * regardless of whether it declares a subroutine or enables the eval-only
     * source-retention bits in $^P.
     */
    public static void storeProgramSourceLines(String source, String filename, List<LexerToken> tokens) {
        if (source == null || filename == null || filename.isEmpty()) {
            return;
        }
        String[] lines = source.split("\\n");
        RuntimeArray sourceArray = GlobalVariable.getGlobalArray("main::_<" + filename);
        sourceArray.elements.clear();
        sourceArray.elements.add(RuntimeScalarCache.scalarUndef);
        for (String line : lines) {
            sourceArray.elements.add(new RuntimeScalar(line + "\n"));
        }
        processLineDirectives(source, lines, tokens);
    }

    /**
     * Process #line directives in the eval string to populate @{"_<filename"} arrays.
     * This implements the debugger behavior where #line N "file" causes subsequent
     * source lines to be stored in @{"_<file"} at index N.
     *
     * @param evalString The full eval source string
     * @param lines      The split lines of the eval string
     * @param tokens     Lexer tokens (may be null on compilation failure)
     */
    private static void processLineDirectives(String evalString, String[] lines, List<LexerToken> tokens) {
        String currentFilename = null;
        int currentLineOffset = 0; // 0-based index into lines array
        int currentTargetLine = 0;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            // Simple #line directive parsing: #line N "filename"
            // Allow optional leading whitespace
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("^\\s*#line\\s+(\\d+)\\s+\"([^\"]+)\"").matcher(line);
            if (m.find()) {
                int targetLine = Integer.parseInt(m.group(1)); // 1-based line number in target file
                currentFilename = m.group(2);
                currentLineOffset = i + 1; // Next line in eval corresponds to targetLine
                currentTargetLine = targetLine;
                // Ensure the target array exists and is properly sized
                String targetKey = "main::_<" + currentFilename;
                RuntimeArray targetArray = GlobalVariable.getGlobalArray(targetKey);
                // Ensure array is large enough (sparse behavior)
                while (targetArray.elements.size() <= targetLine) {
                    targetArray.elements.add(RuntimeScalarCache.scalarUndef);
                }
                // Place the next line at the correct index
                if (i + 1 < lines.length) {
                    targetArray.elements.set(targetLine, new RuntimeScalar(lines[i + 1] + "\n"));
                }
            } else if (currentFilename != null && i >= currentLineOffset) {
                // Continue populating the current filename array
                int targetLine = currentTargetLine + (i - currentLineOffset);
                String targetKey = "main::_<" + currentFilename;
                RuntimeArray targetArray = GlobalVariable.getGlobalArray(targetKey);
                // Ensure array is large enough (sparse behavior)
                while (targetArray.elements.size() <= targetLine) {
                    targetArray.elements.add(RuntimeScalarCache.scalarUndef);
                }
                targetArray.elements.set(targetLine, new RuntimeScalar(line + "\n"));
            }
        }
    }

    /**
     * Execute eval STRING using the interpreter backend for faster compilation.
     * This method parses the eval string and compiles it to InterpretedCode instead
     * of generating JVM bytecode, which is 46x faster for workloads with many unique eval strings.
     *
     * @param code          The RuntimeScalar containing the eval string
     * @param evalTag       The unique identifier for this eval site
     * @param runtimeValues The captured variable values from the outer scope
     * @param args          The @_ arguments to pass to the eval
     * @param callContext   The calling context (SCALAR/LIST/VOID)
     * @return The result of executing the eval as a RuntimeList
     * @throws Throwable if compilation or execution fails
     */
    public static RuntimeList evalStringWithInterpreter(
            RuntimeScalar code,
            String evalTag,
            Object[] runtimeValues,
            RuntimeArray args,
            int callContext) throws Throwable {

        // Fast path: eval STRING is always invoked from inside a running Perl program that
        // has already bound the PerlRuntime.  Skipping the re-entrant bind/unbind avoids
        // two object allocations (BindingFrame + Binding) and ~6 ThreadLocal operations
        // per warm-path eval iteration.  The outer binding keeps the runtime alive.
        // Fallback: bind normally when called from a Java context with no prior binding.
        PerlRuntime pr = PerlRuntime.currentOrNull();
        try (PerlRuntime.Binding runtimeBinding = pr != null ? null : PerlRuntime.current().bind()) {
        PerlLanguageProvider.CompilationLockGuard compilationLock =
                PerlLanguageProvider.acquireCompilationLock();
        try {

        rejectTaintedEval(code);

        evalTrace("evalStringWithInterpreter enter tag=" + evalTag + " ctx=" + callContext +
                " codeType=" + code.type + " codeLen=" + (code.toString() != null ? code.toString().length() : -1));

        // Retrieve the eval context that was saved at program compile-time
        EmitterContext ctx = getEvalContext(evalTag);

        // Handle missing eval context - this can happen when compiled code (e.g., INIT blocks
        // with eval) is executed after the runtime has been reset. In JUnit parallel tests,
        // PerlLanguageProvider.resetAll() clears evalContext between tests, but compiled
        // bytecode (which references specific evalTags) survives and may be re-executed.
        if (ctx == null) {
            throw new RuntimeException(
                    "Eval context not found for tag: " + evalTag +
                    ". This can happen when eval is called from code that was compiled " +
                    "in a previous session (e.g., INIT blocks in cached modules). " +
                    "The module may need to be reloaded. " +
                    "If this occurs in tests, ensure module caches are cleared along with eval contexts.");
        }

        // Save the current scope so we can restore it after eval execution.
        // This is critical because eval may be called from code compiled with different
        // warning/feature flags than the caller, and we must not leak the eval's scope.
        ScopedSymbolTable savedCurrentScope = getCurrentScope();
        RuntimeHash activeHintHash = GlobalVariable.getGlobalHash(GlobalContext.encodeSpecialVar("H"));
        boolean hintHashEmpty = activeHintHash.elements.isEmpty();
        Map<String, RuntimeScalar> savedHintHash;
        if (hintHashEmpty) {
            savedHintHash = Collections.emptyMap();
        } else {
            savedHintHash = new HashMap<>(activeHintHash.elements.size());
            for (Map.Entry<String, RuntimeScalar> entry : activeHintHash.elements.entrySet()) {
                savedHintHash.put(entry.getKey(), new RuntimeScalar(entry.getValue()));
            }
        }
        int savedCallSiteHintHashId = HintHashRegistry.getCallSiteHintHashId();
        int savedCallSiteHints = WarningBitsRegistry.getCallSiteHints();
        Map<String, RuntimeScalar> lexicalHintHash =
                HintHashRegistry.getCurrentCallSiteScalarHintHash();
        if (lexicalHintHash != null) {
            activeHintHash.clearForHintHashContextTransfer();
            activeHintHash.elements.putAll(lexicalHintHash);
        }

        // A string eval in package DB sees the active caller's lexicals,
        // rather than the DB helper's own captured pad.
        runtimeValues = selectDbEvalRuntimeValues(runtimeValues, ctx.capturedEnv,
                ctx.symbolTable.getCurrentPackage());
        Map<String, RuntimeBase> activeLexicals = "DB".equals(ctx.symbolTable.getCurrentPackage())
                ? Map.of() : snapshotEvalActiveLexicals();
        runtimeValues = mergeActiveLexicalsIntoEvalValues(
                runtimeValues, ctx.capturedEnv, activeLexicals);

        // Store runtime values in ThreadLocal for BEGIN block support
        EvalRuntimeContext runtimeCtx = new EvalRuntimeContext(
                runtimeValues,
                ctx.capturedEnv,
                evalTag,
                new ArrayList<>(),
                activeLexicals
        );
        pushEvalRuntimeContext(runtimeCtx);

        InterpretedCode interpretedCode = null;
        RuntimeList result;

        // Declare these outside try block so they're accessible in finally block for debugger support
        Node ast = null;
        List<LexerToken> tokens = null;
        String evalFilename = null;
        boolean compiledSuccessfully = false;
        boolean sourceLinesStored = false;
        int debuggerFlagsAtEntry = GlobalVariable
                .getGlobalVariable(GlobalContext.DEBUGGER_FLAGS).getInt();

        // Save dynamic variable level to restore after eval.
        // IMPORTANT: Scope InterpreterState.currentPackage around eval execution.
        // This is the interpreter-side equivalent of the same scoping done in
        // EvalStringHandler for the JVM bytecode path. Without this, SET_PACKAGE
        // opcodes inside the eval permanently mutate the caller's package state,
        // breaking caller() and subsequent eval compilations.
        // See InterpreterState.currentPackage javadoc for the full design rationale.
        int dynamicVarLevel = DynamicVariableManager.getLocalLevel();
        String savedPkg = InterpreterState.currentPackage.get().toString();
        DynamicVariableManager.pushLocalVariable(InterpreterState.currentPackage.get());
        InterpreterState.currentPackage.get().set(savedPkg);

        try {
            String evalString = code.toString();
            // Round 32: cache the scan result to avoid a second O(n) indexOf("use utf8") pass.
            boolean decodeUtf8 = shouldDecodeEvalbytesUtf8Source(evalString);
            boolean evalbytesUtf8Source = ctx.isEvalbytes && decodeUtf8;
            boolean byteStringUtf8Source = !ctx.isEvalbytes
                    && code.type == RuntimeScalarType.BYTE_STRING
                    && ((ctx.symbolTable.strictOptionsStack.peek() & Strict.HINT_UTF8) != 0
                        || decodeUtf8)
                    && !ctx.symbolTable.isFeatureCategoryEnabled("unicode_eval");
            if (evalbytesUtf8Source || byteStringUtf8Source) {
                evalString = decodeEvalbytesUtf8Source(evalString);
            }
            evalTrace("evalStringWithInterpreter parse start tag=" + evalTag + " ctx=" + callContext +
                    " fileName=" + ctx.compilerOptions.fileName);
            // Handle Unicode source detection (same logic as evalStringHelper)
            boolean hasUnicode = false;
            if (evalbytesUtf8Source || byteStringUtf8Source) {
                hasUnicode = true;
            } else if (!ctx.isEvalbytes && code.type != RuntimeScalarType.BYTE_STRING) {
                for (int i = 0; i < evalString.length(); i++) {
                    if (evalString.charAt(i) > 127) {
                        hasUnicode = true;
                        break;
                    }
                }
            }

            // Allocate eval filename early (needed for both cached and compiled paths).
            // Defer CompilerOptions clone to compilation path to avoid allocation on cache hits.
            evalFilename = getNextEvalFilenameForDebugger(ctx.errorUtil.getFileName());
            CompilerOptions evalCompilerOptions = null;

            ScopedSymbolTable capturedSymbolTable = ctx.symbolTable;

            // Compute evalCurrentPackage early (needed for cache key)
            String runtimePackage = InterpreterState.currentPackage.get().toString();
            String callsiteSub = capturedSymbolTable.getCurrentSubroutine();
            boolean topLevelMain = callsiteSub == null || callsiteSub.isEmpty()
                    || "main".equals(callsiteSub);
            String evalCurrentPackage = ClassRegistry.isClass(runtimePackage)
                    ? runtimePackage
                    : topLevelMain ? runtimePackage : capturedSymbolTable.getCurrentPackage();

            try {
                // Parse the eval string (tokenize first so sawBegin is available for the alias gate below)
                Lexer lexer = new Lexer(evalString);
                tokens = lexer.tokenize();
                // Alias captured outer variables before parsing.
                // BEGIN/use execute during parsing, so their aliases must be in place first.
                // Named subs in eval also access outer lexicals via these aliases.
                // Skip this O(visible_vars) loop on the common path (no BEGIN or named sub).
                if (lexer.sawBeginOrSub) {
                Map<Integer, SymbolTable.SymbolEntry> capturedVars = capturedSymbolTable.getAllVisibleVariables();
                for (SymbolTable.SymbolEntry entry : capturedVars.values()) {
                    if (!entry.name().equals("@_") && !entry.decl().isEmpty() && !entry.name().startsWith("&")) {
                        if (!entry.decl().equals("our")) {
                            Object runtimeValue = runtimeCtx.getRuntimeValue(entry.name());
                            if (runtimeValue != null) {
                                {
                                    int beginId = evalBeginId(entry);
                                    String packageName = PersistentVariable.beginPackage(beginId);
                                    String varNameWithoutSigil = entry.name().substring(1);
                                    String fullName = packageName + "::" + varNameWithoutSigil;
                                    boolean previousTemporary = entry.name().charAt(0) == '$'
                                            && GlobalVariable.isTemporaryGlobalAlias(fullName);

                                    RuntimeBase previous = installEvalRuntimeAlias(
                                            entry.name().charAt(0), fullName, (RuntimeBase) runtimeValue);
                                    registerEvalRuntimeAlias(runtimeCtx, entry.name().charAt(0),
                                            fullName, (RuntimeBase) runtimeValue, previous,
                                            previousTemporary);
                                }
                            }
                        }
                    }
                }
                }
                // Clone compiler options for compilation (deferred from cache-hit fast path)
                evalCompilerOptions = ctx.compilerOptions.clone();
                boolean isByteStringSource = !ctx.isEvalbytes
                        && code.type == RuntimeScalarType.BYTE_STRING
                        && !byteStringUtf8Source;
                if (hasUnicode) {
                    evalCompilerOptions.isUnicodeSource = true;
                }
                if (byteStringUtf8Source) {
                    evalCompilerOptions.isByteStringSource = false;
                }
                if (ctx.isEvalbytes && !evalbytesUtf8Source) {
                    evalCompilerOptions.isEvalbytes = true;
                }
                if (isByteStringSource) {
                    evalCompilerOptions.isUnicodeSource = false;
                    evalCompilerOptions.isByteStringSource = true;
                }
                evalCompilerOptions.fileName = evalFilename;
                warnSignatureArgsInEval(evalString, evalFilename);
                // Create parser context.
                // Warm path: borrow the pooled SST (it is at depth 1 after the previous
                // parse() exited its scope cleanly).  Checking it out (setting to null)
                // prevents re-entrant nested evals at the same call site from sharing it
                // and prevents reusing a partially-mutated SST if parse() throws.
                ScopedSymbolTable pooledParseSst = ctx.evalCachedParseSymbolTable;
                ctx.evalCachedParseSymbolTable = null;
                ScopedSymbolTable parseSymbolTable =
                        pooledParseSst != null
                                ? pooledParseSst
                                : capturedSymbolTable.snapShot();
                parseSymbolTable.setStrictOptions(Strict.forStringEval(
                        parseSymbolTable.getStrictOptions(), !activeHintHash.elements.isEmpty(),
                        ctx.isEvalbytes));
                WarningBitsRegistry.setCallSiteHints(parseSymbolTable.getStrictOptions());
                seedEvalOurAliases(parseSymbolTable, capturedSymbolTable);
                parseSymbolTable.setCurrentPackage(
                        evalCurrentPackage, ClassRegistry.isClass(evalCurrentPackage));
                String lexicalEvalWarningBits = parseSymbolTable.getWarningBitsString();
                // Eval STRING inherits the caller's lexical warning bits. The
                // interpreter does not have JVM call-site instructions to
                // reconstruct this state later, so seed the parser scope from
                // the saved caller frame before BEGIN blocks are compiled.
                String callerWarningBits = WarningBitsRegistry.getCallerBitsAtFrame(0);
                if (callerWarningBits == null || callerWarningBits.isEmpty()) {
                    callerWarningBits = WarningBitsRegistry.getCallSiteBits();
                }
                if (callerWarningBits == null || callerWarningBits.isEmpty()) {
                    callerWarningBits = WarningBitsRegistry.getCurrent();
                }
                // An empty caller-stack entry means the interpreter had no
                // more precise runtime value.  Do not let that erase the
                // compile-time warning mask already present in the eval
                // call site's captured symbol table.
                if ((lexicalEvalWarningBits == null || lexicalEvalWarningBits.isEmpty())
                        && callerWarningBits != null && !callerWarningBits.isEmpty()) {
                    WarningFlags.setWarningBitsFromString(parseSymbolTable, callerWarningBits);
                }
                // BEGIN blocks execute while the eval string is being parsed.
                // Make their lexical pragma changes land in this eval's parser
                // scope; otherwise executePerlAST propagates them to the
                // caller's stale scope and nested subs lose warning state.
                setCurrentScope(parseSymbolTable);
                EmitterContext evalCtx = new EmitterContext(
                        new JavaClassInfo(),
                        parseSymbolTable,
                        null,
                        null,
                        callContext,  // Use the runtime calling context, not the saved one!
                        true,
                        new ErrorMessageUtil(evalCompilerOptions.fileName, tokens, evalString),
                        evalCompilerOptions,
                        new RuntimeArray());

                // Round 35: inject cached physicalLineNumbers so buildPhysicalLineNumbers() is skipped.
                // Safe only when the exact same String object is reused (reference equality).
                if (ctx.evalCachedPhysicalLineNumbers != null && evalString == ctx.evalCachedSourceStr) {
                    evalCtx.errorUtil.injectPhysicalLineNumbers(ctx.evalCachedPhysicalLineNumbers);
                }

                Parser parser = new Parser(evalCtx, tokens);
                parser.parsingEvalString = true;
                BHooksEndOfScope.beginFileLoad(evalCompilerOptions.fileName);
                String savedRegexWarningBits = RegexQuoteMeta.getParserWarningBits();
                RegexQuoteMeta.setParserWarningBits(lexicalEvalWarningBits);
                try {
                    SpecialBlockParser.pushCompileTimeMutationScope(evalCtx.symbolTable);
                    try {
                        ast = parser.parse();
                    } finally {
                        SpecialBlockParser.popCompileTimeMutationScope();
                    }
                } finally {
                    RegexQuoteMeta.setParserWarningBits(savedRegexWarningBits);
                    BHooksEndOfScope.endFileLoad(evalCompilerOptions.fileName);
                }

                // Return the parse-phase SST to the per-site pool only after parse()
                // returned cleanly at depth 1.
                if (ctx.evalCachedParseSymbolTable == null) {
                    ctx.evalCachedParseSymbolTable = parseSymbolTable;
                }

                // Round 35: populate the cache after first successful parse.
                if (ctx.evalCachedPhysicalLineNumbers == null) {
                    int[] pln = evalCtx.errorUtil.peekPhysicalLineNumbers();
                    if (pln != null) {
                        ctx.evalCachedPhysicalLineNumbers = pln;
                        ctx.evalCachedSourceStr = evalString;
                    }
                }

                // Transfer parse-time flags to the AST root so BytecodeCompiler can
                // skip analysis passes that aren't needed for this eval string.
                if (ast instanceof AbstractNode astNode) {
                    if (parser.parsedGoto)        astNode.setAnnotation("hasGoto", true);
                    if (parser.parsedLabels)      astNode.setAnnotation("hasLabels", true);
                    if (parser.parsedDefer)       astNode.setAnnotation("hasDefer", true);
                    if (parser.parsedGiven)       astNode.setAnnotation("hasGiven", true);
                    if (parser.parsedEvalOrRegex) astNode.setAnnotation("hasEvalOrRegex", true);
                    if (parser.parsedNamedSub)    astNode.setAnnotation("hasNamedSub", true);
                    if (parser.parsedLocal || parser.parsedDefer) astNode.setAnnotation("hasLocalOrDefer", true);
                }

                // Run UNITCHECK blocks
                runUnitcheckBlocks(evalCtx.unitcheckBlocks);

                // Build BytecodeCompiler for the eval body.
                // On the first call from this eval site (cold cache), build all maps from
                // capturedEnv, populate the per-site cache on ctx, and use the cached-path
                // constructor.  On subsequent calls (warm cache), skip all map building and
                // use the cached-path constructor directly.
                //
                // setCompilePackage() is safe here (unlike EvalStringHandler) because:
                //   - evalCtx.errorUtil uses evalCompilerOptions.fileName (the outer script name),
                //     not the eval string's tokens, so die/warn location baking is already
                //     relative to the outer script and is unaffected by the package change.
                //   - evalCurrentPackage is the package selected for this eval, so bare
                //     names like *named are correctly qualified to the active namespace
                //     in the bytecode string pool.
                //   - Without this call, the BytecodeCompiler defaults to "main", causing
                //     eval q[*named{CODE}] to look up main::named instead of FOO3::named.
                if (ctx.evalCachedCompilerSymbolTable == null) {
                    // ---- Cold path: build maps and populate cache ----
                    // Build adjustedRegistry (variable name → register index)
                    Map<String, Integer> adjustedRegistry = new HashMap<>();
                    adjustedRegistry.put("this", 0);
                    adjustedRegistry.put("@_", 1);
                    adjustedRegistry.put("wantarray", 2);
                    // IMPORTANT: Captured variables are loaded into registers starting at 3.
                    // Do NOT pack indices: runtimeValues[] may contain null gaps.
                    if (ctx.capturedEnv != null) {
                        for (int i = 3; i < ctx.capturedEnv.length; i++) {
                            String varName = ctx.capturedEnv[i];
                            if (varName != null) adjustedRegistry.put(varName, i);
                        }
                    }
                    // Build adjustedDecls and adjustedOurPackages
                    Map<String, String> adjustedDecls = new HashMap<>();
                    Map<String, String> adjustedOurPackages = new HashMap<>();
                    if (ctx.capturedEnv != null) {
                        for (int i = 3; i < ctx.capturedEnv.length; i++) {
                            String varName = ctx.capturedEnv[i];
                            if (varName == null) continue;
                            SymbolTable.SymbolEntry entry = capturedSymbolTable.getSymbolEntry(varName);
                            if (entry != null && !entry.decl().isEmpty()) {
                                adjustedDecls.put(varName, entry.decl());
                                if ("our".equals(entry.decl()) && entry.perlPackage() != null) {
                                    adjustedOurPackages.put(varName, entry.perlPackage());
                                }
                            }
                        }
                    }
                    // Build the SymbolTable template: 3 reserved + all captured vars
                    SymbolTable compilerSymbolTableTemplate = new SymbolTable(0);
                    compilerSymbolTableTemplate.addVariableWithIndex("this", 0, "reserved", null);
                    compilerSymbolTableTemplate.addVariableWithIndex("@_", 1, "reserved", null);
                    compilerSymbolTableTemplate.addVariableWithIndex("wantarray", 2, "reserved", null);
                    Map<String, Integer> capturedVarIndices = new HashMap<>();
                    Set<String> capturedOurVarNames = new HashSet<>();
                    int maxRegister = 2;
                    for (Map.Entry<String, Integer> entry : adjustedRegistry.entrySet()) {
                        String varName = entry.getKey();
                        int regIndex = entry.getValue();
                        if (regIndex >= 3) {
                            String decl = adjustedDecls.getOrDefault(varName, "my");
                            if (decl.isEmpty()) decl = "my";
                            if ("our".equals(decl)) capturedOurVarNames.add(varName);
                            String perlPkg = "our".equals(decl) ? adjustedOurPackages.get(varName) : null;
                            if (perlPkg != null) {
                                compilerSymbolTableTemplate.addVariableWithIndex(varName, regIndex, decl, perlPkg);
                            } else {
                                compilerSymbolTableTemplate.addVariableWithIndex(varName, regIndex, decl, null);
                            }
                            capturedVarIndices.put(varName, regIndex);
                            if (regIndex > maxRegister) maxRegister = regIndex;
                        }
                    }
                    // Populate the per-site cache (EmitterContext is per-thread, no synchronization needed)
                    ctx.evalCachedRegistry = adjustedRegistry;
                    ctx.evalCachedDecls = adjustedDecls;
                    ctx.evalCachedOurPackages = adjustedOurPackages;
                    ctx.evalCachedCompilerSymbolTable = compilerSymbolTableTemplate;
                    ctx.evalCachedCapturedVarIndices = capturedVarIndices;
                    ctx.evalCachedCapturedOurVarNames = capturedOurVarNames;
                    ctx.evalCachedNextRegister = maxRegister + 1;
                    // Build variableRegistry and ourVariableRegistry once from the template.
                    // symbolTable.getVisibleVariableRegistry() at depth-1 returns the same set;
                    // caching here avoids 2 HashMap allocations per warm-path eval.
                    Map<String, Integer> cachedVarReg =
                            new HashMap<>(compilerSymbolTableTemplate.variableIndex.size() + 4);
                    Map<String, String> cachedOurReg = new HashMap<>();
                    for (Map.Entry<String, SymbolTable.SymbolEntry> e :
                            compilerSymbolTableTemplate.variableIndex.entrySet()) {
                        cachedVarReg.put(e.getKey(), e.getValue().index());
                        SymbolTable.SymbolEntry se = e.getValue();
                        if ("our".equals(se.decl()) && se.perlPackage() != null) {
                            cachedOurReg.put(e.getKey(), se.perlPackage());
                        }
                    }
                    ctx.evalCachedVariableRegistry = cachedVarReg;
                    ctx.evalCachedOurVariableRegistry = cachedOurReg.isEmpty() ? null : cachedOurReg;
                    // Create the pooled ScopedSymbolTable once; reused on every warm-path eval.
                    ctx.evalCachedSymbolTable = new ScopedSymbolTable();
                    // Create pooled BytecodeCompiler collections once (round 21).
                    // The cached constructor clears these before each compile, keeping the
                    // backing arrays alive across 2M+ iterations instead of reallocating.
                    ctx.evalCachedBytecodeArr = new int[64];
                    ctx.evalCachedConstants = new ArrayList<>(16);
                    ctx.evalCachedStringPool = new ArrayList<>(16);
                    ctx.evalCachedScopeIndices = new ArrayDeque<>();
                    ctx.evalCachedSavedNextRegister = new ArrayDeque<>();
                    ctx.evalCachedSavedBaseRegister = new ArrayDeque<>();
                    ctx.evalCachedLoopStack = new ArrayList<>(4);
                    ctx.evalCachedEvalReturnTargetRegs = new ArrayDeque<>();
                    ctx.evalCachedEvalReturnGotoPatchPositions = new ArrayDeque<>();
                    ctx.evalCachedTryFinallyReturnTargets = new ArrayDeque<>();
                }
                BytecodeCompiler compiler = new BytecodeCompiler(
                        evalCompilerOptions.fileName,
                        1,
                        evalCtx.errorUtil,
                        ctx.evalCachedCompilerSymbolTable,
                        ctx.evalCachedCapturedVarIndices,
                        ctx.evalCachedCapturedOurVarNames,
                        ctx.evalCachedNextRegister,
                        ctx.evalCachedVariableRegistry,
                        ctx.evalCachedOurVariableRegistry,
                        ctx); // round 21: ctx supplies pooledSST + 7 pooled collections
                compiler.setCompilePackage(evalCurrentPackage);
                interpretedCode = compiler.compile(ast, evalCtx);
                if (inspectsStringEvalOptrees()) {
                    interpretedCode.cvOptree = CvOptree.fromMainBody(ast, evalCtx.errorUtil);
                }
                compiledSuccessfully = true;
                evalTrace("evalStringWithInterpreter compiled tag=" + evalTag +
                        " bytecodeLen=" + (interpretedCode != null ? interpretedCode.bytecode.length : -1) +
                        " src=" + (interpretedCode != null ? interpretedCode.sourceName : "null"));
                if (isDisassemble()) {
                    System.out.println(Disassemble.disassemble(interpretedCode));
                }

                // Retention is decided at eval compilation time.  In
                // particular, a later cleanup of a localized $^P must not
                // turn an 0x800-only failed eval into a retained source.
                storeSourceLines(evalString, evalFilename, ast, tokens, true, debuggerFlagsAtEntry);
                sourceLinesStored = true;

                // Set captured variables in-place (freshly compiled, exclusively owned here).
                if (runtimeValues.length > 0) {
                    RuntimeBase[] capturedVars2 = new RuntimeBase[runtimeValues.length];
                    for (int i = 0; i < runtimeValues.length; i++) {
                        capturedVars2[i] = (RuntimeBase) runtimeValues[i];
                    }
                    interpretedCode.setEvalCapturedVars(capturedVars2);
                }

            } catch (Throwable e) {
                // A parse or compile error may have left parseSymbolTable at
                // depth > 1 (partial scope).  Invalidate so the next call
                // gets a fresh snapshot rather than a dirty SST.
                ctx.evalCachedParseSymbolTable = null;
                // Dynamic `use Test::More skip_all => ...` executes its
                // import while this eval string is parsed. Preserve exit()
                // through the interpreter eval compiler instead of recording
                // it as a normal $@ compilation failure.
                Throwable exitCause = e;
                while (exitCause != null) {
                    if (exitCause instanceof PerlExitException exit) {
                        throw exit;
                    }
                    Throwable next = exitCause.getCause();
                    if (next == exitCause) break;
                    exitCause = next;
                }
                // Compilation error in eval-string
                // Set the global error variable "$@"
                RuntimeScalar err = GlobalVariable.getGlobalVariable("main::@");
                // Preserve blessed die payloads thrown by BEGIN blocks.  The
                // Java exception message is only a diagnostic and may be the
                // object's identity string rather than its Perl overload.
                PerlDieException die = null;
                Throwable current = e;
                while (current != null) {
                    if (current instanceof PerlDieException pde) {
                        die = pde;
                        break;
                    }
                    Throwable next = current.getCause();
                    if (next == current) break;
                    current = next;
                }
                if (die != null && die.getPayload() != null) {
                    RuntimeScalar payload = die.getPayload().getFirst();
                    if (evalString != null && evalString.matches("(?s).*\\bUNITCHECK\\b.*")) {
                        err.set(payload + "\nUNITCHECK failed--call queue aborted.\n");
                    } else {
                        err.set(payload);
                    }
                } else {
                    String evalError = e.getMessage();
                    if (evalError != null
                            && evalError.matches("(?s)^syntax error at \\(eval \\d+\\) line \\d+, at EOF\\n?$")
                            && !evalError.contains("aborted due to compilation errors")) {
                        String fileName = evalCompilerOptions.fileName;
                        evalError = evalError.replaceFirst("\\n?$", "")
                                + "\nExecution of " + fileName
                                + " aborted due to compilation errors.\n";
                    }
                    if (evalError != null && evalString != null
                            && evalString.matches("(?s).*\\n\\s*[^\\n;]+\\s*(?:<|>|\\+|-|\\*|/|%)\\s*;.*")) {
                        java.util.regex.Matcher syntax = java.util.regex.Pattern
                                .compile("(syntax error at \\(eval \\d+\\) line )(\\d+)(, near)")
                                .matcher(evalError);
                        if (syntax.find()) {
                            int line = Integer.parseInt(syntax.group(2));
                            evalError = syntax.replaceFirst(java.util.regex.Matcher.quoteReplacement(
                                    syntax.group(1) + (line - 1) + syntax.group(3)));
                        }
                    }
                    // A UNITCHECK queue failure reaches this eval boundary as
                    // its inner die payload, so retain Perl's queue-abort
                    // diagnostic even after that wrapper has been unwrapped.
                    if (evalString != null && evalString.matches("(?s).*\\bUNITCHECK\\b.*")) {
                        String suffix = "UNITCHECK failed--call queue aborted.\n";
                        if (!evalError.endsWith("\n")) evalError += "\n";
                        if (!evalError.contains(suffix)) evalError += suffix;
                    }
                    err.set(withDeferredEvalPhaseDiagnostic(e, evalError));
                }

                // If EVAL_VERBOSE is set, print the error to stderr for debugging
                if (EVAL_VERBOSE) {
                    System.err.println("eval compilation error: " + e.getMessage());
                    String src = evalString;
                    if (src != null) {
                        int maxLen = 4000;
                        if (src.length() > maxLen) {
                            src = src.substring(0, maxLen) + "\n...";
                        }
                        System.err.println("eval source:\n" + src);
                    }
                    if (e.getCause() != null) {
                        System.err.println("Caused by: " + e.getCause().getMessage());
                    }
                }

                // Check if $SIG{__DIE__} handler is defined
                RuntimeScalar sig = GlobalVariable.getGlobalHash("main::SIG").get("__DIE__");
                if (sig.getDefinedBoolean()) {
                    // Call the $SIG{__DIE__} handler (similar to what die() does)
                    RuntimeScalar sigHandler = new RuntimeScalar(sig);

                    // Undefine $SIG{__DIE__} before calling to avoid infinite recursion
                    int level = DynamicVariableManager.getLocalLevel();
                    DynamicVariableManager.pushLocalVariable(sig);

                    incrementEvalDepth();
                    boolean pushedEvalFrame = InterpreterState.pushEvalFrameForCurrentInterpreter();
                    // JVM callers also use the interpreter eval compiler, but
                    // have no active interpreter frame before compilation.
                    // Supply exactly the missing Perl boundary at its call
                    // site, not a temporary compiler-source `(eval N)` frame.
                    boolean pushedSyntheticEvalFrame = !pushedEvalFrame
                            && pushEvalCompilationCallerFrame();
                    var runtimeState = PerlRuntime.current().executionState();
                    boolean wasInsideDieHandler = runtimeState.insideDieHandler;
                    runtimeState.insideDieHandler = true;
                    try {
                        RuntimeArray handlerArgs = new RuntimeArray();
                        RuntimeArray.push(handlerArgs, new RuntimeScalar(err));
                        apply(sigHandler, handlerArgs, RuntimeContextType.SCALAR);
                    } catch (Throwable handlerException) {
                        // If the handler dies, use its payload as the new error
                        if (handlerException instanceof RuntimeException && handlerException.getCause() instanceof PerlDieException pde) {
                            RuntimeBase handlerPayload = pde.getPayload();
                            if (handlerPayload != null) {
                                err.set(handlerPayload.getFirst());
                            }
                        } else if (handlerException instanceof PerlDieException pde) {
                            RuntimeBase handlerPayload = pde.getPayload();
                            if (handlerPayload != null) {
                                err.set(handlerPayload.getFirst());
                            }
                        }
                        // If handler throws other exceptions, ignore them (keep original error in $@)
                    } finally {
                        runtimeState.insideDieHandler = wasInsideDieHandler;
                        if (pushedEvalFrame) {
                            InterpreterState.pop();
                        }
                        if (pushedSyntheticEvalFrame) {
                            popSyntheticEvalCallerFrame();
                        }
                        decrementEvalDepth();
                        // Restore $SIG{__DIE__}
                        DynamicVariableManager.popToLocalLevel(level);
                    }
                }

                // Return undef/empty list to signal compilation failure
                if (RuntimeContextType.isListLike(callContext)) {
                    storeSourceLines(evalString, evalFilename, ast, tokens, false, debuggerFlagsAtEntry);
                    sourceLinesStored = true;
                    return new RuntimeList();
                } else {
                    storeSourceLines(evalString, evalFilename, ast, tokens, false, debuggerFlagsAtEntry);
                    sourceLinesStored = true;
                    return new RuntimeList(new RuntimeScalar());
                }
            }

            // Clean up BEGIN aliases BEFORE execution. These aliases were only needed during
            // parsing/compilation (for BEGIN blocks to access outer lexicals). If left in
            // GlobalVariable during execution, a recursive call that re-enters the same
            // function would find the alias via retrieveBeginScalar, sharing the same
            // RuntimeScalar object instead of creating a fresh one.
            deactivateEvalRuntimeAliases(runtimeCtx);
            runtimeCtx.aliases().clear();
            setCurrentScope(savedCurrentScope);
            compilationLock.close();

            // Execute the interpreted code
            // evalbytes compiles with the call site's lexical hints, while its
            // runtime body observes the caller's dynamic %^H value.
            HintHashRegistry.restoreEvalbytesRuntimeHintHash(
                    ctx.isEvalbytes, activeHintHash, savedHintHash);
            // Track eval depth for $^S support
            incrementEvalDepthForCode(interpretedCode);
            pushActiveEvalSource(evalFilename, evalString);
            try {
                // Eval STRING is an execution boundary: resolve a goto &sub
                // marker here so its eval-string restriction is caught and
                // stored in $@ instead of escaping to the outer caller.
                result = resolveTailCalls(interpretedCode.apply(args, callContext), callContext);

                evalTrace("evalStringWithInterpreter exec ok tag=" + evalTag + " ctx=" + callContext +
                        " resultClass=" + (result != null ? result.getClass().getSimpleName() : "null") +
                        " resultScalar=" + (result != null ? result.scalar().toString() : "null") +
                        " resultBool=" + (result != null && result.scalar() != null && result.scalar().getBoolean()));

                // Clear $@ on successful execution
                GlobalVariable.setGlobalVariable("main::@", "");

                return result;

            } catch (PerlDieException e) {
                evalTrace("evalStringWithInterpreter exec die tag=" + evalTag + " ctx=" + callContext +
                        " payload=" + (e.getPayload() != null ? e.getPayload().getFirst().toString() : "null"));
                // Runtime error - set $@ and return undef/empty list
                RuntimeScalar err = GlobalVariable.getGlobalVariable("main::@");
                RuntimeBase payload = e.getPayload();
                if (payload != null) {
                    err.set(payload.getFirst());
                } else {
                    err.set("Died");
                }

                if (EVAL_VERBOSE) {
                    System.err.println("eval runtime error: " + err);
                    String src = evalString;
                    if (src != null) {
                        int maxLen = 4000;
                        if (src.length() > maxLen) {
                            src = src.substring(0, maxLen) + "\n...";
                        }
                        System.err.println("eval source:\n" + src);
                    }
                }

                // Return undef/empty list
                if (RuntimeContextType.isListLike(callContext)) {
                    return new RuntimeList();
                } else {
                    return new RuntimeList(new RuntimeScalar());
                }

            } catch (Throwable e) {
                evalTrace("evalStringWithInterpreter exec throwable tag=" + evalTag + " ctx=" + callContext +
                        " ex=" + e.getClass().getSimpleName() + " msg=" + e.getMessage());
                WarnDie.catchEval(e);

                // Return undef/empty list
                if (RuntimeContextType.isListLike(callContext)) {
                    return new RuntimeList();
                } else {
                    return new RuntimeList(new RuntimeScalar());
                }
            } finally {
                popActiveEvalSource();
                decrementEvalDepth();
            }

        } finally {
            PerlLanguageProvider.COMPILE_LOCK.lock();
            try {
            if (interpretedCode != null) {
                // This eval's bytecode owns its optree constants and anonymous
                // CV templates only for the duration of this eval invocation.
                // Release those exact owner slots when execution ends.
                interpretedCode.releaseCaptures();
                interpretedCode.clearPadConstantWeakRefs();
            }
            evalTrace("evalStringWithInterpreter exit tag=" + evalTag + " ctx=" + callContext +
                    " $@=" + GlobalVariable.getGlobalVariable("main::@"));
            // Restore dynamic variables (local) to their state before eval
            DynamicVariableManager.popToLocalLevel(dynamicVarLevel);

            // Restore the original current scope, not the captured symbol table.
            // This prevents eval from leaking its compile-time scope to the caller.
            setCurrentScope(savedCurrentScope);
            HintHashRegistry.restoreHintHash(activeHintHash, savedHintHash);
            HintHashRegistry.setCallSiteHintHashId(savedCallSiteHintHashId);
            WarningBitsRegistry.setCallSiteHints(savedCallSiteHints);

            // Store source lines in debugger symbol table if $^P flags are set
            // Do this on both success and failure paths when flags require retention
            // ast and tokens may be null if parsing failed early, but storeSourceLines handles that
            int debugFlags = GlobalVariable.getGlobalVariable(GlobalContext.DEBUGGER_FLAGS).getInt();
            if (!sourceLinesStored && debugFlags != 0 && tokens != null && evalFilename != null) {
                storeSourceLines(code.toString(), evalFilename, ast, tokens, compiledSuccessfully,
                        debuggerFlagsAtEntry);
            }

            // Clean up this eval's ThreadLocal stack entry.
            popEvalRuntimeContext(runtimeCtx);

            // Release eval-specific source location data accumulated during compilation.
            // All caller()/warn/die lookups happen inside the eval's execution window;
            // once the eval returns the data is unreachable and keeping it causes
            // unbounded old-generation heap growth with repeated full GC cycles.
            if (evalFilename != null) {
                ByteCodeSourceMapper.removeEvalSourceInfo(evalFilename);
            }
            } finally {
                PerlLanguageProvider.COMPILE_LOCK.unlock();
                compilationLock.close();
            }
        }
        } finally {
            compilationLock.close();
        }
        }
    }

    /** Perl forbids compiling tainted eval STRING input while -T is active. */
    public static void rejectTaintedEval(RuntimeScalar code) {
        if (code != null && code.isTainted() && GlobalContext.isTaintModeActive()) {
            throw new TaintedEvalException();
        }
    }

    // make sure we return a RuntimeScalar from __SUB__
    public static RuntimeScalar selfReferenceMaybeNull(RuntimeScalar codeRef) {
        return codeRef == null
                ? scalarUndef
                : codeRef;
    }

    /**
     * Factory method to create a CODE object (anonymous subroutine).
     * This is called right after a new Class is compiled.
     * The codeObject is an instance of the new Class, with the closure variables in place.
     *
     * @param codeObject the instance of the compiled Class
     * @return a RuntimeScalar representing the CODE object
     * @throws Exception if an error occurs during method retrieval
     */
    public static RuntimeScalar makeCodeObject(Object codeObject) throws Exception {
        return makeCodeObject(codeObject, null);
    }

    public static RuntimeScalar makeCodeObject(Object codeObject, String prototype) throws Exception {
        return makeCodeObject(codeObject, prototype, null);
    }

    /**
     * Factory method to create a CODE object with CvSTASH (package name) tracking.
     * The packageName parameter sets the CvSTASH equivalent, which determines where
     * $AUTOLOAD is set and what B::svref_2object->STASH->NAME returns.
     *
     * @param codeObject  the instance of the compiled Class
     * @param prototype   the prototype string (may be null)
     * @param packageName the compile-time package (CvSTASH equivalent, may be null)
     * @return a RuntimeScalar representing the CODE object
     * @throws Exception if an error occurs during method retrieval
     */
    public static RuntimeScalar makeCodeObject(Object codeObject, String prototype, String packageName) throws Exception {
        return makeCodeObject(codeObject, prototype, packageName, null, 0);
    }

    /**
     * Like {@link #makeCodeObject(Object, String, String)} plus COP source
     * location for {@code B::CV->START} (e.g. Fennec::Lite line filtering).
     */
    public static RuntimeScalar makeCodeObject(
            Object codeObject,
            String prototype,
            String packageName,
            String cvStartFile,
            int cvStartLine) throws Exception {
        return makeCodeObject(codeObject, prototype, packageName, cvStartFile, cvStartLine, null, 0);
    }

    public static RuntimeScalar makeCodeObject(
            Object codeObject,
            String prototype,
            String packageName,
            String cvStartFile,
            int cvStartLine,
            String deparseSourceText,
            int deparseFlags) throws Exception {
        return makeCodeObject(codeObject, prototype, packageName, cvStartFile, cvStartLine,
                deparseSourceText, deparseFlags, -1);
    }

    public static RuntimeScalar makeCodeObject(
            Object codeObject,
            String prototype,
            String packageName,
            String cvStartFile,
            int cvStartLine,
            String deparseSourceText,
            int deparseFlags,
            int deparseSourceOffset) throws Exception {
        return makeCodeObject(codeObject, prototype, packageName, cvStartFile, cvStartLine,
                deparseSourceText, deparseFlags, deparseSourceOffset, -1);
    }

    public static RuntimeScalar makeCodeObject(
            Object codeObject,
            String prototype,
            String packageName,
            String cvStartFile,
            int cvStartLine,
            String deparseSourceText,
            int deparseFlags,
            int deparseSourceOffset,
            int deparseSourceEnd) throws Exception {
        return makeCodeObject(codeObject, prototype, packageName, cvStartFile, cvStartLine,
                deparseSourceText, deparseFlags, deparseSourceOffset, deparseSourceEnd, 0);
    }

    public static RuntimeScalar makeCodeObject(
            Object codeObject,
            String prototype,
            String packageName,
            String cvStartFile,
            int cvStartLine,
            String deparseSourceText,
            int deparseFlags,
            int deparseSourceOffset,
            int deparseSourceEnd,
            int lexicalHints) throws Exception {
        // Retrieve the class of the provided code object
        Class<?> clazz = codeObject.getClass();

        // Cast to PerlSubroutine - generated classes implement this interface
        // This allows direct interface calls without MethodHandle conversion errors
        PerlSubroutine subroutine = (PerlSubroutine) codeObject;

        // Create a new RuntimeCode using the functional interface
        RuntimeCode code = new RuntimeCode(subroutine, prototype);
        code.cvOptree = CvOptree.forClass(clazz);
        code.lexicalHints = lexicalHints;
        // Set CvSTASH (the package where this sub was compiled)
        if (packageName != null) {
            code.packageName = packageName;
        }
        if (cvStartFile != null && !cvStartFile.isEmpty()) {
            code.cvStartFile = cvStartFile;
        }
        if (cvStartLine > 0) {
            code.cvStartLine = cvStartLine;
        }
        code.deparseSourceText = deparseSourceText;
        code.deparseFlags = deparseFlags;
        code.deparseSourceOffset = deparseSourceOffset;
        code.deparseSourceEnd = deparseSourceEnd;

        // Transfer the compiled optree's backslash-addressable constants to
        // this CV so they receive owner identities with the rest of its body.
        String internalClassName = clazz.getName().replace('.', '/');
        RuntimeCodeRuntimeState runtimeCodeState = PerlRuntime.current().runtimeCodeState();
        String[] stableHashKeys = runtimeCodeState.stableHashMutationMethodKeysByClassName
                .remove(internalClassName);
        if (stableHashKeys != null) {
            code.stableHashMutationMethodKeys = stableHashKeys;
        }
        RuntimeCode activeCode = getActiveCodeAt(0);
        boolean activeCodeOwnsTree = activeCode != null
                && activeCode.padConstantsForClass(internalClassName) != null;
        RuntimeBase[] padConsts = activeCodeOwnsTree
                ? activeCode.padConstantsForClass(internalClassName)
                : runtimeCodeState.padConstantsByClassName.get(internalClassName);
        Map<String, RuntimeBase[]> embeddedPadConsts = activeCodeOwnsTree
                ? activeCode.embeddedPadConstantsForClass(internalClassName)
                : runtimeCodeState.embeddedPadConstantsByClassName.get(internalClassName);
        Map<String, Set<String>> embeddedPadDescendants = activeCodeOwnsTree
                ? activeCode.padConstantDescendantTreesForClass(internalClassName)
                : runtimeCodeState.embeddedPadConstantDescendantsByClassName.get(internalClassName);
        Set<String> disabledWarnings = PerlRuntime.current().runtimeCodeState()
                .disabledWarningsByClassName.get(internalClassName);
        code.setLexicalDisabledWarningCategories(disabledWarnings);

        // Get per-class field metadata from cache; build on first encounter.
        // Avoids repeated getDeclaredFields() reflection on warm eval paths.
        // No synchronization needed — cache is per-runtime (per-thread).
        Map<Class<?>, EvalClassMeta> metaCache =
                PerlRuntime.current().runtimeCodeState().evalClassMetaCache;
        EvalClassMeta meta = metaCache.get(clazz);
        if (meta == null) {
            Field[] allFields = clazz.getDeclaredFields();
            Field subF = null;
            java.util.ArrayList<Field> scalarList = new java.util.ArrayList<>();
            java.util.ArrayList<Field> aggList = new java.util.ArrayList<>();
            for (Field f : allFields) {
                if ("__SUB__".equals(f.getName())) {
                    subF = f;
                } else if (f.getType() == RuntimeScalar.class) {
                    scalarList.add(f);
                } else if (f.getType() == RuntimeArray.class || f.getType() == RuntimeHash.class) {
                    aggList.add(f);
                }
            }
            meta = new EvalClassMeta(subF,
                    scalarList.toArray(new Field[0]),
                    aggList.toArray(new Field[0]));
            metaCache.put(clazz, meta);
        }

        code.captureFieldsRecorded = true;
        if (meta.hasCaptures()) {
            List<RuntimeScalar> captured = new ArrayList<>();
            List<PerlOwnerSlot> capturedScalarOwnerSlots = new ArrayList<>();
            List<RuntimeBase> capturedAggregates = new ArrayList<>();
            List<PerlOwnerSlot> capturedAggregateOwnerSlots = new ArrayList<>();
            Set<RuntimeScalar> seenScalars = Collections.newSetFromMap(new IdentityHashMap<>());
            Set<RuntimeBase> seenAggregates = Collections.newSetFromMap(new IdentityHashMap<>());
            for (Field f : meta.capturedScalarFields) {
                RuntimeScalar capturedVar = (RuntimeScalar) f.get(codeObject);
                if (capturedVar != null) {
                    // Tied scalar package roots have a live stash binding and
                    // may represent readonly lexical wrappers whose pad cell
                    // has already been released. A code-object field can read
                    // them directly, but must not acquire a closure-pad owner.
                    if (capturedVar.isPackageGlobalRoot
                            && capturedVar.type == RuntimeScalarType.TIED_SCALAR) continue;
                    if (!seenScalars.add(capturedVar)) continue;
                    code.putClosedOverVariable(f.getName(), capturedVar);
                    captured.add(capturedVar);
                    capturedScalarOwnerSlots.add(capturedVar.retainClosureCaptureSlot(code));
                }
            }
            for (Field f : meta.capturedAggregateFields) {
                RuntimeBase capturedAggregate = (RuntimeBase) f.get(codeObject);
                if (capturedAggregate != null) {
                    if (!seenAggregates.add(capturedAggregate)) continue;
                    code.putClosedOverVariable(f.getName(), capturedAggregate);
                    capturedAggregates.add(capturedAggregate);
                    PerlOwnerSlot ownerSlot = capturedAggregate.retainClosureCaptureOwner(code);
                    capturedAggregateOwnerSlots.add(ownerSlot);
                }
            }
            if (!captured.isEmpty()) {
                code.capturedScalars = captured.toArray(new RuntimeScalar[0]);
                code.capturedScalarOwnerSlots =
                        capturedScalarOwnerSlots.toArray(new PerlOwnerSlot[0]);
            }
            if (!capturedAggregates.isEmpty()) {
                code.capturedAggregates = capturedAggregates.toArray(new RuntimeBase[0]);
                code.capturedAggregateOwnerSlots =
                        capturedAggregateOwnerSlots.toArray(new PerlOwnerSlot[0]);
            }
            if (!captured.isEmpty() || !capturedAggregates.isEmpty()) {
                code.startRefCountTracking();
                registerJvmClosure(code);
            }
        }

        // Installing direct-call sites releases their compile-time CODE pins.
        // That release can flush pending lifecycle work, so establish this CV's
        // capture owners first. Otherwise a captured referent can reach zero
        // owners between the pin release and the closure's first capture slot.
        if (padConsts != null || embeddedPadConsts != null && !embeddedPadConsts.isEmpty()) {
            code.installPadConstantTree(internalClassName, padConsts,
                    embeddedPadConsts, embeddedPadDescendants);
        }

        // A BEGIN-installed `sub () { $lexical }` is a Perl constant CV.
        if ((deparseFlags & 0x40000000) != 0) {
            code.isConstantCv = true;
            code.isLexicalConstantCv = true;
            code.cacheConstantCvValue();
        }

        RuntimeScalar codeRef = new RuntimeScalar(code);

        // Set the __SUB__ instance field using cached Field reference
        if (meta.subField != null) {
            meta.subField.set(codeObject, codeRef);
        }

        return codeRef;
    }

    /**
     * Freeze the value of a parser-recognized constant CV after its lexical
     * captures have been attached.  The resulting payload is what later source
     * parsing consults for Perl's compile-time constant-sub inlining.
     */
    public void cacheConstantCvValue() {
        if (!isConstantCv || constantValue != null) {
            return;
        }
        RuntimeList result = apply(new RuntimeArray(), RuntimeContextType.LIST);
        RuntimeList frozen = new RuntimeList();
        for (RuntimeBase value : result.elements) {
            frozen.elements.add(value instanceof RuntimeScalar scalar
                    ? new RuntimeScalar(scalar) : value);
        }
        constantValue = frozen;
    }


    /**
     * Call a method in a Perl-like class hierarchy using the C3 linearization algorithm.
     * This version accepts a native RuntimeBase[] array for parameters.
     *
     * @param runtimeScalar The object to call the method on.
     * @param method        The method to resolve.
     * @param currentSub    The subroutine to resolve SUPER::method in.
     * @param args          The arguments to pass to the method as native array.
     * @param callContext   The call context.
     * @return The result of the method call.
     */
    public static RuntimeList call(RuntimeScalar runtimeScalar,
                                   RuntimeScalar method,
                                   RuntimeScalar currentSub,
                                   RuntimeBase[] args,
                                   int callContext) {
        return call(runtimeScalar, method, currentSub, args, callContext, null);
    }

    public static RuntimeList call(RuntimeScalar runtimeScalar,
                                   RuntimeScalar method,
                                   RuntimeScalar currentSub,
                                   RuntimeBase[] args,
                                   int callContext,
                                   String autoboxBindings) {
        // Handle tied scalars: in Perl 5, $tied->method() evaluates $tied
        // (triggering FETCH) before method dispatch
        if (runtimeScalar.type == RuntimeScalarType.TIED_SCALAR
                && method.type != RuntimeScalarType.CODE) {
            runtimeScalar = runtimeScalar.tiedFetch();
        }
        // Transform the native array to RuntimeArray of aliases (Perl variable `@_`)
        // Note: `this` (runtimeScalar) will be inserted by the RuntimeArray version
        RuntimeArray a = new RuntimeArray(args.length);
        for (RuntimeBase arg : args) {
            arg.setArrayOfAlias(a);
        }
        return call(runtimeScalar, method, currentSub, a, callContext, autoboxBindings);
    }

    /**
     * Call a method with inline caching for fast dispatch.
     * Each call site caches the resolved method for the most recent (blessId, methodName) pair.
     *
     * @param callsiteId    Unique ID for this call site (used for cache indexing).
     * @param runtimeScalar The object to call the method on.
     * @param method        The method to resolve.
     * @param currentSub    The subroutine to resolve SUPER::method in.
     * @param args          The arguments to pass to the method as native array.
     * @param callContext   The call context.
     * @return The result of the method call.
     */
    public static RuntimeList callCached(int callsiteId,
                                         RuntimeScalar runtimeScalar,
                                         RuntimeScalar method,
                                         RuntimeScalar currentSub,
                                         RuntimeBase[] args,
                                         int callContext) {
        RuntimeArray methodArgs = new RuntimeArray(args.length + 1);
        for (RuntimeBase arg : args) {
            arg.setArrayOfAlias(methodArgs);
        }
        return callCached(callsiteId, runtimeScalar, method, currentSub,
                methodArgs, callContext);
    }

    public static RuntimeList callCached(int callsiteId, RuntimeScalar runtimeScalar,
                                         RuntimeScalar method, RuntimeScalar currentSub,
                                         RuntimeBase[] args, String autoboxBindings,
                                         int callContext) {
        RuntimeArray methodArgs = new RuntimeArray(args.length + 1);
        for (RuntimeBase arg : args) {
            arg.setArrayOfAlias(methodArgs);
        }
        return callCached(callsiteId, runtimeScalar, method, currentSub,
                methodArgs, autoboxBindings, callContext);
    }

    public static RuntimeList callCached(int callsiteId, RuntimeScalar runtimeScalar,
                                         RuntimeScalar method, RuntimeScalar currentSub,
                                         CallArguments args, String autoboxBindings,
                                         int callContext) {
        boolean completed = false;
        try {
            RuntimeCode deferred = deferredCachedMethod(callsiteId, runtimeScalar, method,
                    args, autoboxBindings, callContext);
            RuntimeList result = deferred != null
                    ? invokeDeferredCachedMethod(deferred, runtimeScalar, args, callContext)
                    : callCached(callsiteId, runtimeScalar, method, currentSub,
                            args.toRuntimeArray(), autoboxBindings, callContext);
            completed = true;
            return result;
        } finally {
            args.finish();
            if (completed) recycleCallArguments(args);
        }
    }

    private static RuntimeCode deferredCachedMethod(int callsiteId, RuntimeScalar invocant,
            RuntimeScalar method, CallArguments args, String autoboxBindings, int context) {
        if (autoboxBindings != null || invocant == null || method == null
                || invocant.getClass() != RuntimeScalar.class
                || args.size >= args.values.length || !args.hasPlainScalarArguments()
                || DebugState.isDebugMode() || context == RuntimeContextType.METHOD_CODEREF) return null;
        int blessId = methodInvocantBlessId(invocant, method);
        if (blessId == 0) return null;
        PerlRuntime runtime = PerlRuntime.current();
        RuntimeCode code = runtime.runtimeCodeState().cachedInlineMethod(
                callsiteId, blessId, System.identityHashCode(method.value));
        if (code == null || code.compilerSupplier != null || code.codeObject == null
                || !(code.codeObject.getClass().getClassLoader()
                        instanceof org.perlonjava.backend.jvm.CustomClassLoader)
                || code.isBuiltin || code.isMapGrepBlock || code.isEvalBlock
                || code.isClassMethod || code.isClosurePrototype || code.constantValue != null
                || code.stableHashMutationMethodKeys != null
                || code.autoloadVariableName != null || !code.signatureNamedParams.isEmpty()
                || "%".equals(code.signatureSlurpySigil)
                || (code.boundRuntime != null && code.boundRuntime != runtime)) return null;
        return code;
    }

    private static RuntimeList invokeDeferredCachedMethod(RuntimeCode code, RuntimeScalar invocant,
            CallArguments args, int callContext) {
        PerlRuntime runtime = PerlRuntime.current();
        ExecutionRuntimeState state = runtime.executionState();
        int cleanupMark = MyVarCleanupStack.pushMark(state);
        try {
            // A variable or element cell that holds a counted edge to the
            // invocant keeps it alive like Perl's own stack entry does: the
            // referent can go away during the call only if Perl code replaces
            // that cell, and Perl destroys it then too. Its staged argument
            // alias still covers the call. Temporaries such as a chained
            // call's result keep the extra counted hold.
            boolean cellOwnsInvocant = hasCurrentCountedCellOwner(invocant)
                    && invocant.hasPersistentArgumentStorageCell();
            MethodInvocantLease hold = cellOwnsInvocant
                    ? null : acquireInternalMethodInvocantHold(invocant);
            RuntimeScalar.ArgumentAliasOwner alias = hold == null && !cellOwnsInvocant
                    ? acquireUntrackedMethodInvocantAlias(invocant, null) : null;
            try {
                RuntimeScalar invocantArgument = prepareMethodInvocantArgument(invocant);
                args.prependMethodInvocant(invocantArgument,
                        cellOwnsInvocant && invocantArgument == invocant);
                MortalList.pushMark(runtime.lifecycleState);
                try {
                    return applyCachedMethod(code, null, callContext, runtime, args);
                } finally {
                    MortalList.popMark(runtime.lifecycleState);
                }
            } finally {
                try { if (hold != null) hold.release(false); }
                finally { releaseMethodInvocantAlias(alias); }
            }
        } catch (RuntimeException e) {
            if (!(e instanceof PerlExitException)) {
                MyVarCleanupStack.unwindTo(cleanupMark, state);
                MortalList.flush();
            }
            throw e;
        } finally {
            if (state.myVarCleanupStack.size() > cleanupMark) {
                MyVarCleanupStack.popMark(cleanupMark, state);
            }
        }
    }

    public static RuntimeList callCached(int callsiteId, RuntimeScalar runtimeScalar,
                                         RuntimeScalar method, RuntimeScalar currentSub,
                                         RuntimeArray methodArgs, String autoboxBindings,
                                         int callContext) {
        String mappedClass = AutoboxRuntime.mappedClass(runtimeScalar, autoboxBindings);
        if (mappedClass != null && isNamedMethod(method, "autobox_class")) {
            return new RuntimeScalar(mappedClass).getList();
        }
        return callCachedWithAutoboxBindings(callsiteId, runtimeScalar, method,
                currentSub, methodArgs, autoboxBindings, callContext);
    }

    public static RuntimeList call(RuntimeScalar runtimeScalar,
                                   RuntimeScalar method,
                                   RuntimeScalar currentSub,
                                   CallArguments args,
                                   int callContext) {
        return call(runtimeScalar, method, currentSub, args, callContext, null);
    }

    public static RuntimeList call(RuntimeScalar runtimeScalar,
                                   RuntimeScalar method,
                                   RuntimeScalar currentSub,
                                   CallArguments args,
                                   int callContext,
                                   String autoboxBindings) {
        try {
            return call(runtimeScalar, method, currentSub, args.toRuntimeArray(),
                    callContext, autoboxBindings);
        } finally {
            args.finish();
        }
    }

    /** Cached method-call entry for call-site values protected during evaluation. */
    public static RuntimeList callCached(int callsiteId,
                                         RuntimeScalar runtimeScalar,
                                         RuntimeScalar method,
                                         RuntimeScalar currentSub,
                                         CallArguments args,
                                         int callContext) {
        try {
            return callCached(callsiteId, runtimeScalar, method, currentSub,
                    args.toRuntimeArray(), callContext);
        } finally {
            args.finish();
        }
    }

    /**
     * Cached method-call entry for JVM call sites that have already expanded
     * evaluated arguments into their Perl {@code @_} array.
     */
    public static RuntimeList callCached(int callsiteId,
                                         RuntimeScalar runtimeScalar,
                                         RuntimeScalar method,
                                         RuntimeScalar currentSub,
                                         RuntimeArray methodArgs,
                                         int callContext) {
        return callCachedWithAutoboxBindings(callsiteId, runtimeScalar, method,
                currentSub, methodArgs, null, callContext);
    }

    private static RuntimeList callCachedWithAutoboxBindings(int callsiteId,
                                         RuntimeScalar runtimeScalar,
                                         RuntimeScalar method,
                                         RuntimeScalar currentSub,
                                         RuntimeArray methodArgs,
                                         String autoboxBindings,
                                         int callContext) {
        if ((method.type == RuntimeScalarType.STRING || method.type == RuntimeScalarType.BYTE_STRING)
                && method.toString().startsWith(FIRST_ARGUMENT_METHOD_PREFIX)) {
            String actualMethod = method.toString().substring(FIRST_ARGUMENT_METHOD_PREFIX.length());
            RuntimeScalar firstArgument = methodArgs.elements.isEmpty()
                    ? new RuntimeScalar() : methodArgs.elements.removeFirst();
            return call(firstArgument, new RuntimeScalar(actualMethod), currentSub,
                    methodArgs, callContext);
        }
        // Establish a MyVarCleanupStack boundary so that my-variables
        // registered by the called method's bytecode are cleaned up if
        // the method dies. Without this, the method's my-variable entries
        // linger on the stack and their refCount decrements are lost,
        // causing blessed objects to leak (DESTROY never fires).
        PerlRuntime methodRuntime = PerlRuntime.current();
        ExecutionRuntimeState methodExecutionState = methodRuntime.executionState();
        int cleanupMark = MyVarCleanupStack.pushMark(methodExecutionState);
        try {
        int calleeContext = callContext == RuntimeContextType.METHOD_CODEREF
                ? RuntimeContextType.SCALAR : callContext;
        RuntimeList result = callCachedInner(
                callsiteId, runtimeScalar, method, currentSub, methodArgs, calleeContext,
                methodRuntime, autoboxBindings);
        return bindReturnedMethodCoderef(result, runtimeScalar, callContext);
        } catch (RuntimeException e) {
            if (!(e instanceof PerlExitException)) {
                MyVarCleanupStack.unwindTo(cleanupMark, methodExecutionState);
                MortalList.flush();
            }
            throw e;
        } finally {
            // Most method bodies do not register lexical variables. Avoid
            // entering the cleanup walker for that common case; preserve the
            // full unwind of registrations whenever the callee added any.
            if (methodExecutionState.myVarCleanupStack.size() > cleanupMark) {
                MyVarCleanupStack.popMark(cleanupMark, methodExecutionState);
            }
        }
    }

    private static RuntimeList callCachedInner(int callsiteId,
                                         RuntimeScalar runtimeScalar,
                                         RuntimeScalar method,
                                         RuntimeScalar currentSub,
                                         RuntimeArray methodArgs,
                                         int callContext,
                                         PerlRuntime methodRuntime,
                                         String autoboxBindings) {
        // Handle tied scalars: the invocant may be a TIED_SCALAR returned
        // from a tied hash / array FETCH (e.g. $tied_hash{obj}->method).
        // Dispatch sees only the TIED_SCALAR shell, so unwrap to the
        // underlying blessed reference and re-enter callCached (which
        // re-establishes a cleanup boundary for the unwrapped invocant).
        if (runtimeScalar.type == RuntimeScalarType.TIED_SCALAR
                && method.type != RuntimeScalarType.CODE) {
            return callCached(callsiteId, runtimeScalar.tiedFetch(), method,
                    currentSub, methodArgs, autoboxBindings, callContext);
        }
        int blessId = methodInvocantBlessId(runtimeScalar, method);
        int methodHash = 0;
        RuntimeCodeRuntimeState runtimeCodeState = null;
        RuntimeCode cachedCode = null;
        if (blessId != 0) {
            methodHash = System.identityHashCode(method.value);
            runtimeCodeState = methodRuntime.runtimeCodeState();
            cachedCode = runtimeCodeState.cachedInlineMethod(callsiteId, blessId, methodHash);
            if (cachedCode != null
                    && cachedCode.subroutine == null && cachedCode.methodHandle == null) {
                cachedCode = null;
            }
        }
        if (blessId == 0 && (autoboxBindings == null || autoboxBindings.isEmpty())
                && (method.type == RuntimeScalarType.STRING
                        || method.type == RuntimeScalarType.BYTE_STRING)) {
            RuntimeCode classMethod = cachedClassNameInvocantMethod(
                    callsiteId, runtimeScalar, method, currentSub, methodRuntime);
            if (classMethod != null) {
                // A class-name string owns no referent, so no invocant hold is needed.
                return invokeCachedMethodHit(classMethod, runtimeScalar, method,
                        methodArgs, callContext, 0, methodRuntime, false);
            }
        }
        boolean deferInvocantHold = cachedCode != null
                && canDeferStableHashMethodInvocantHold(cachedCode, callContext);
        MethodInvocantLease pjMethodInvHold = deferInvocantHold
                ? null : acquireInternalMethodInvocantHold(runtimeScalar);
        RuntimeScalar.ArgumentAliasOwner argumentAliasHold =
                deferInvocantHold || pjMethodInvHold != null
                        ? null : acquireUntrackedMethodInvocantAlias(runtimeScalar, null);
        try {
            if (cachedCode != null) {
                return invokeCachedMethodHit(cachedCode, runtimeScalar, method,
                        methodArgs, callContext, blessId, methodRuntime, deferInvocantHold);
            }
            return callCachedMethodMiss(callsiteId, runtimeScalar, method, currentSub,
                    methodArgs, callContext, blessId, methodHash,
                    runtimeCodeState, methodRuntime, autoboxBindings);
        } finally {
            try {
                if (pjMethodInvHold != null) pjMethodInvHold.release(false);
            } finally {
                releaseMethodInvocantAlias(argumentAliasHold);
            }
        }
    }

    /**
     * Resolve {@code "Class"->method} through the per-call-site class-name cache.
     * Returns null whenever the general dispatcher must decide: the string names
     * an open filehandle, the method is qualified or autoloaded, or the body is
     * not compiled yet. Opening a filehandle does not invalidate method caches,
     * so every hit re-probes the cached glob name.
     */
    private static RuntimeCode cachedClassNameInvocantMethod(
            int callsiteId, RuntimeScalar runtimeScalar, RuntimeScalar method,
            RuntimeScalar currentSub, PerlRuntime methodRuntime) {
        RuntimeScalar invocant = runtimeScalar;
        while (invocant.type == RuntimeScalarType.READONLY_SCALAR) {
            invocant = (RuntimeScalar) invocant.value;
        }
        if (invocant.type != RuntimeScalarType.STRING
                && invocant.type != RuntimeScalarType.BYTE_STRING) {
            return null;
        }
        String invocantName = invocant.toString();
        if (invocantName.isEmpty()) return null;
        String methodName = method.toString();
        String currentPackage = currentSub != null
                && currentSub.type == RuntimeScalarType.CODE
                && currentSub.value instanceof RuntimeCode callerCode
                ? callerCode.packageName : getActivePackageName();
        if (currentPackage == null) currentPackage = "main";
        RuntimeCodeRuntimeState state = methodRuntime.runtimeCodeState();
        int index = state.cachedClassMethodIndex(
                callsiteId, invocantName, methodName, currentPackage);
        if (index >= 0) {
            RuntimeCode code = state.classMethodCacheCode[index];
            if (code.compilerSupplier == null
                    && (code.subroutine != null || code.methodHandle != null)
                    && !GlobalVariable.isGlobalIODefined(GlobalVariable.resolveAliasedFqn(
                            state.classMethodCacheGlobName[index]))) {
                return code;
            }
            return null;
        }
        if (methodName.contains("::") || methodName.startsWith(INDIRECT_BLOCK_METHOD_PREFIX)) {
            return null;
        }
        String globName = NameNormalizer.normalizeVariableName(invocantName, currentPackage);
        if (GlobalVariable.isGlobalIODefined(GlobalVariable.resolveAliasedFqn(globName))) {
            return null;
        }
        String perlClassName = normalizeClassNameInvocant(invocantName);
        if ("__ANON__".equals(perlClassName)) return null;
        RuntimeScalar resolved = InheritanceResolver.findMethodInHierarchy(
                methodName, perlClassName, null, 0);
        if (resolved == null || resolved.type != RuntimeScalarType.CODE
                || !(resolved.value instanceof RuntimeCode code)) {
            return null;
        }
        if (code.compilerSupplier != null || code.autoloadVariableName != null
                || (code.subroutine == null && code.methodHandle == null)) {
            return null;
        }
        state.cacheClassMethod(callsiteId, invocantName, methodName, currentPackage,
                globName, code);
        return code;
    }

    /**
     * The package a non-empty class-name invocant string addresses. Perl
     * drops one leading "::" and a leading "main::" that qualifies a further
     * name, but keeps a trailing "::": the string "Foo::" names the package
     * whose symbols live in "Foo::::". Barewords such as Foo::->new are
     * stripped by the parser, not here.
     */
    private static String normalizeClassNameInvocant(String perlClassName) {
        if (perlClassName.equals("::")) {
            // The root-package spelling `"::"->method` addresses the
            // deliberately distinct main:::: namespace (perl5 op/method),
            // whose package name is "::".
            return "::";
        }
        perlClassName = NameNormalizer.canonicalPackageName(perlClassName);
        return perlClassName.isEmpty() ? "main" : perlClassName;
    }

    private static int methodInvocantBlessId(RuntimeScalar runtimeScalar, RuntimeScalar method) {
        if (method.type != RuntimeScalarType.STRING && method.type != RuntimeScalarType.BYTE_STRING) {
            return 0;
        }
        RuntimeScalar invocant = runtimeScalar;
        while (invocant.type == RuntimeScalarType.READONLY_SCALAR) {
            invocant = (RuntimeScalar) invocant.value;
        }
        return RuntimeScalarType.isReference(invocant)
                ? ((RuntimeBase) invocant.value).blessId
                : 0;
    }

    /**
     * Whether a cached stable hash method may run before its invocant hold.
     * The compiler proved that the body calls no subroutine and touches only
     * literal hash fields and an integer argument; the runtime argument check
     * then proves no overloading, tie or warning can run Perl code. Without a
     * __DIE__ handler nothing can release the invocant during the call, so the
     * hold is taken only if the call falls back to the general path.
     */
    private static boolean canDeferStableHashMethodInvocantHold(
            RuntimeCode code, int callContext) {
        boolean stableShape = code.stableHashMutationShapeFinalized
                ? code.stableHashMutationShapeEligible
                : hasStableHashMutationMethodShape(code);
        return stableShape
                && callContext == RuntimeContextType.SCALAR
                && code.autoloadVariableName == null
                && !DebugState.isDebugMode()
                && !WarnDie.dieHandlerMayRun();
    }

    private static RuntimeList invokeCachedMethodHit(
            RuntimeCode code, RuntimeScalar runtimeScalar, RuntimeScalar method,
            RuntimeArray methodArgs, int callContext, int blessId,
            PerlRuntime methodRuntime, boolean invocantHoldDeferred) {
        RuntimeArray args = methodArgs;
        String[] stableHashKeys = code.stableHashMutationMethodKeys;
        boolean stableMethodArgumentRecycle = callContext == RuntimeContextType.SCALAR
                && stableHashKeys != null && stableHashKeys.length > 0
                && stableHashKeys.length <= 2 && code.autoloadVariableName == null
                && !DebugState.isDebugMode()
                && args.enableStableMethodArgumentRecycle();
        try {
            args.prependMethodCallInvocant(prepareMethodInvocantArgument(runtimeScalar));

            String autoloadVariableName = code.autoloadVariableName;
            if (autoloadVariableName != null) {
                String methodName = method.toString();
                if (!methodName.equals("AUTOLOAD")) {
                    String perlClassName = NameNormalizer.getBlessStr(blessId);
                    String fullMethodName = qualifyAutoloadMethodName(methodName, perlClassName);
                    setAutoloadMethodName(autoloadVariableName, fullMethodName, method);
                }
            }

            boolean stableHashFastPath = canUseStableHashMutationMethodFastPath(
                    code, args, callContext, methodRuntime);
            if (!stableHashFastPath && stableMethodArgumentRecycle) {
                args.disableStableMethodArgumentRecycle();
            }
            if (stableHashFastPath) {
                return invokeStableHashMutationMethodHit(code, args, callContext, methodRuntime);
            }
            if (!invocantHoldDeferred) {
                return invokeGeneralCachedMethodHit(code, args, callContext, methodRuntime);
            }
            MethodInvocantLease hold = acquireInternalMethodInvocantHold(runtimeScalar);
            RuntimeScalar.ArgumentAliasOwner alias = hold == null
                    ? acquireUntrackedMethodInvocantAlias(runtimeScalar, null) : null;
            try {
                return invokeGeneralCachedMethodHit(code, args, callContext, methodRuntime);
            } finally {
                try { if (hold != null) hold.release(false); }
                finally { releaseMethodInvocantAlias(alias); }
            }
        } catch (Throwable e) {
            if (e instanceof RuntimeException) throw (RuntimeException) e;
            throw new RuntimeException(e);
        } finally {
            if (stableMethodArgumentRecycle) args.disableStableMethodArgumentRecycle();
        }
    }

    private static RuntimeList invokeStableHashMutationMethodHit(
            RuntimeCode code, RuntimeArray args, int callContext, PerlRuntime methodRuntime) {
        try {
            MortalList.pushMark(methodRuntime.lifecycleState);
            try {
                RuntimeList result = applyStableHashMutationMethodBody(code, args, callContext);
                args.recycleMethodCallArguments(methodRuntime.executionState());
                return result;
            } finally {
                MortalList.popMark(methodRuntime.lifecycleState);
            }
        } finally {
            args.clearVerifiedMethodHashFields();
        }
    }

    private static RuntimeList invokeGeneralCachedMethodHit(
            RuntimeCode code, RuntimeArray args, int callContext, PerlRuntime methodRuntime) {
        MortalList.pushMark(methodRuntime.lifecycleState);
        try {
            return applyCachedMethod(code, args, callContext, methodRuntime);
        } finally {
            MortalList.popMark(methodRuntime.lifecycleState);
        }
    }

    /**
     * A narrow fast call boundary for compiler-proven methods that only update
     * two plain integer hash cells and return their numeric sum.  The analyzer
     * rejects calls, aliases, and other statements; this runtime guard verifies
     * the actual receiver and cells before omitting general caller/call-depth
     * bookkeeping.
     */
    private static boolean canUseStableHashMutationMethodFastPath(
            RuntimeCode code, RuntimeArray args, int callContext, PerlRuntime runtime) {
        boolean stableShape = code.stableHashMutationShapeFinalized
                ? code.stableHashMutationShapeEligible
                : hasStableHashMutationMethodShape(code);
        if (!stableShape) return false;
        if (callContext != RuntimeContextType.SCALAR) return false;
        if (DebugState.isDebugMode()) return false;
        if (code.boundRuntime != null && code.boundRuntime != runtime) return false;
        if (code.constantValue != null) return false;
        if (isLvalueCode(code)) return false;
        String[] keys = code.stableHashMutationMethodKeys;
        return prepareStableHashMutationMethodArguments(
                code, args, keys[0], keys.length == 2 ? keys[1] : null, runtime);
    }

    private static RuntimeList applyStableHashMutationMethodBody(
            RuntimeCode code, RuntimeArray args, int callContext) {
        int effectiveContext = effectiveCallContext(code, callContext);
        try {
            RuntimeList result;
            if (code.subroutine != null) {
                result = code.subroutine.apply(args, effectiveContext);
            } else if (code.isStatic) {
                result = (RuntimeList) code.methodHandle.invoke(args, effectiveContext);
            } else {
                result = (RuntimeList) code.methodHandle.invoke(
                        code.codeObject, args, effectiveContext);
            }
            return code.detachTryExpressionLvalueResult(
                    coerceScalarCallResult(result, effectiveContext, callContext,
                            !isLvalueCode(code)),
                    callContext);
        } catch (RuntimeException e) {
            throw WarnDie.maybeInvokeUnhandledDieHandler(e);
        } catch (Throwable e) {
            Throwable cause = e instanceof InvocationTargetException invocation
                    ? invocation.getTargetException() : e;
            if (cause instanceof RuntimeException runtimeException) {
                throw WarnDie.maybeInvokeUnhandledDieHandler(runtimeException);
            }
            throw new RuntimeException(cause);
        }
    }

    private static RuntimeList callCachedMethodMiss(
            int callsiteId, RuntimeScalar runtimeScalar, RuntimeScalar method,
            RuntimeScalar currentSub, RuntimeArray methodArgs, int callContext,
            int blessId, int methodHash, RuntimeCodeRuntimeState runtimeCodeState,
            PerlRuntime methodRuntime, String autoboxBindings) {
        String autoboxClass = method.type == RuntimeScalarType.CODE
                ? null : AutoboxRuntime.mappedClass(runtimeScalar, autoboxBindings);
        if (blessId != 0 || autoboxClass != null) {
            String methodName = method.toString();
            if (!methodName.contains("::")) {
                String perlClassName = autoboxClass != null
                        ? autoboxClass : NameNormalizer.getBlessStr(blessId);
                RuntimeScalar resolvedMethod = InheritanceResolver.findMethodInHierarchy(
                        methodName, perlClassName, null, 0);
                if (resolvedMethod != null && resolvedMethod.type == RuntimeScalarType.CODE) {
                    RuntimeCode code = (RuntimeCode) resolvedMethod.value;
                    if (code.compilerSupplier != null) {
                        code.compilerSupplier.get();
                        code = (RuntimeCode) resolvedMethod.value;
                    }
                    if ((code.subroutine != null || code.methodHandle != null)
                            && runtimeCodeState != null) {
                        runtimeCodeState.cacheInlineMethod(
                                callsiteId, blessId, methodHash, code);
                    }

                    RuntimeArray args = methodArgs;
                    args.prependMethodCallInvocant(prepareMethodInvocantArgument(runtimeScalar));
                    String autoloadVariableName = code.autoloadVariableName;
                    if (autoloadVariableName != null && !methodName.equals("AUTOLOAD")) {
                        String fullMethodName = qualifyAutoloadMethodName(methodName, perlClassName);
                        setAutoloadMethodName(autoloadVariableName, fullMethodName, method);
                    }
                    MortalList.pushMark(methodRuntime.lifecycleState);
                    try {
                        return applyCachedMethod(code, args, callContext, null);
                    } finally {
                        MortalList.popMark(methodRuntime.lifecycleState);
                    }
                }
            }
        }

        // This frame already holds the invocant, so preserve the direct fallback path.
        RuntimeArray fallbackArgs = methodArgs;
        fallbackArgs.prependMethodCallInvocant(prepareMethodInvocantArgument(runtimeScalar));
        return dispatchPerlMethodAfterSelfInjected(
                runtimeScalar, method, currentSub, fallbackArgs, callContext, autoboxClass);
    }

    /**
     * Preserve the normal Perl-subroutine boundary when the method inline cache
     * invokes a resolved RuntimeCode directly. In particular, an explicit
     * return inside map/grep must cross generated block callbacks but stop at
     * the method that owns those blocks; letting the marker escape makes the
     * method's caller return as well.
     */
    private static RuntimeList applyCachedMethod(
            RuntimeCode code, RuntimeArray args, int callContext,
            PerlRuntime cachedRuntime) {
        return applyCachedMethod(code, args, callContext, cachedRuntime, null);
    }

    private static RuntimeList applyCachedMethod(
            RuntimeCode code, RuntimeArray args, int callContext,
            PerlRuntime cachedRuntime, CallArguments staged) {
        int foreachSourceOwnerDepth = MortalList.foreachSourceOwnerDepth();
        try {
            RuntimeList result;
            if (code.boundRuntime != null && PerlRuntime.currentOrNull() != code.boundRuntime) {
                result = withMethodHasArgs(code, () -> invokeCachedMethodBody(
                        code, args, callContext, cachedRuntime, staged));
            } else {
                // Same as withMethodHasArgs without a capturing Supplier per call.
                ExecutionRuntimeState hasArgsState = PerlRuntime.current().executionState();
                hasArgsState.methodCallHasArgsOverrides.push(Boolean.TRUE);
                try {
                    result = invokeCachedMethodBody(code, args, callContext, cachedRuntime, staged);
                } finally {
                    if (!hasArgsState.methodCallHasArgsOverrides.isEmpty()
                            && hasArgsState.methodCallHasArgsOverrides.peek() == Boolean.TRUE) {
                        hasArgsState.methodCallHasArgsOverrides.pop();
                    }
                }
            }
            return finishCachedMethodResult(code, callContext, result);
        } catch (PerlNonLocalReturnException e) {
            if (e.targetCode != null && e.targetCode != code) {
                throw e;
            }
            if (code.isMapGrepBlock || code.isTryExpressionWrapper) {
                throw e;
            }
            RuntimeList result = e.returnValue != null
                    ? e.returnValue.getList() : new RuntimeList();
            RuntimeList returned = coerceScalarCallResult(
                    result, effectiveCallContext(code, callContext),
                    callContext, !isLvalueCode(code));
            return finishCachedMethodResult(code, callContext, returned);
        } finally {
            MortalList.restoreForeachSourceOwnerDepth(foreachSourceOwnerDepth);
        }
    }

    /** Enter a cached method body with the caller's lexical warning and hint state saved. */
    private static RuntimeList invokeCachedMethodBody(
            RuntimeCode code, RuntimeArray args, int callContext,
            PerlRuntime cachedRuntime, CallArguments staged) {
        // Preserve LVALUE here: generated code performs the callable check
        // from the raw context. Normalizing it first would silently turn a
        // forbidden lvalue method assignment into an ordinary scalar call.
        // The cached path enters the instance apply directly, so it
        // must save the caller's lexical context exactly as the static
        // apply facades do; otherwise caller()[8..10], warnings::* and
        // the callee's runtime warning bits see a stale outer frame.
        org.perlonjava.runtime.CompilationRuntimeState compilationState =
                PerlRuntime.current().compilationState;
        int callerCallSiteHints = WarningBitsRegistry.getCallSiteHints(compilationState);
        String callerCallSiteWarningBits = WarningBitsRegistry.getCallSiteBits();
        String warningBits = getWarningBitsForCode(code, compilationState);
        if (warningBits != null) {
            WarningBitsRegistry.pushCurrent(warningBits, compilationState);
        }
        String savedRuntimeWarningBits = compilationState.runtimeWarningBits;
        compilationState.runtimeWarningBits = warningBits;
        Set<String> savedRuntimeDisabledWarnings =
                compilationState.runtimeDisabledWarningCategories;
        compilationState.runtimeDisabledWarningCategories =
                code.lexicalDisabledWarningCategories;
        RuntimeScalar warningScopeScalar =
                currentWarningScopeScalar(PerlRuntime.current());
        int savedRuntimeWarningScope = enterCalleeWarningScope(warningScopeScalar);
        WarningBitsRegistry.pushCallerBits(
                compilationState,
                callerDisabledWarningCategories(
                        compilationState,
                        savedRuntimeDisabledWarnings,
                        savedRuntimeWarningScope));
        WarningBitsRegistry.pushCallerHints(compilationState);
        HintHashRegistry.pushCallerHintHash(compilationState);
        org.perlonjava.runtime.FeatureFlagsRegistry.pushCallerFeatureFlags(compilationState);
        WarningBitsRegistry.setCompiledCallSiteHints(compilationState, code.lexicalHints);
        try {
            if (cachedRuntime != null && code.compilerSupplier == null
                    && (code.boundRuntime == null || code.boundRuntime == cachedRuntime)
                    && code.constantValue == null) {
                return code.apply(args, callContext, cachedRuntime, staged);
            }
            return code.apply(args, callContext);
        } finally {
            int restoredCallerHints = WarningBitsRegistry.getCallerHintsAtFrame(0);
            WarningBitsRegistry.setCallSiteHints(compilationState,
                    restoredCallerHints >= 0 ? restoredCallerHints : callerCallSiteHints);
            String restoredCallerBits = WarningBitsRegistry.getCallerBitsAtFrame(0);
            WarningBitsRegistry.setCallSiteBits(restoredCallerBits != null
                    ? restoredCallerBits : callerCallSiteWarningBits);
            HintHashRegistry.popCallerHintHash(compilationState);
            org.perlonjava.runtime.FeatureFlagsRegistry.popCallerFeatureFlags(compilationState);
            WarningBitsRegistry.popCallerHints(compilationState);
            WarningBitsRegistry.popCallerBits(compilationState);
            compilationState.runtimeWarningBits = savedRuntimeWarningBits;
            compilationState.runtimeDisabledWarningCategories = savedRuntimeDisabledWarnings;
            restoreCallerWarningScope(warningScopeScalar, savedRuntimeWarningScope);
            if (warningBits != null) {
                WarningBitsRegistry.popCurrent(compilationState);
            }
        }
    }

    /**
     * Inline method dispatch calls {@link RuntimeCode#apply(RuntimeArray, int)}
     * directly, bypassing the static apply boundary that retires discarded
     * results and flushes scalar-only returns. Keep the same ownership boundary
     * here for ordinary method results and consumed non-local returns.
     */
    private static RuntimeList finishCachedMethodResult(
            RuntimeCode code, int callContext, RuntimeList result) {
        if (result instanceof RuntimeControlFlowList || result == null) {
            return result;
        }
        int effectiveContext = effectiveCallContext(code, callContext);
        if (effectiveContext == RuntimeContextType.VOID) {
            MortalList.mortalizeForVoidDiscard(result);
            MortalList.flushAboveMark();
        } else if (containsNoReference(result)) {
            MortalList.flushAboveMark();
        }
        return result;
    }

    /** Preserve literal immutability when a constant becomes a method's $_[0]. */
    public static RuntimeScalar prepareMethodInvocantArgument(RuntimeScalar invocant) {
        if (invocant instanceof RuntimeScalarReadOnly && !(invocant instanceof ReadOnlyAlias)) {
            return new ReadOnlyAlias(invocant);
        }
        return invocant;
    }

    private static RuntimeList applyMethodCode(RuntimeScalar method, RuntimeArray args,
                                               int callContext) {
        RuntimeCode code = method != null && method.type == RuntimeScalarType.CODE
                && method.value instanceof RuntimeCode runtimeCode ? runtimeCode : null;
        // Carp's destructor rethrow needs the DESTROY invocation location.
        // Preserve it on the active CV so interpreter synthetic-eval frames
        // do not replace the source line with the eval block's line.
        CallerStack.CallerInfo directCallSite = code != null
                && "DESTROY".equals(code.subName) ? CallerStack.peek(0) : null;
        ExecutionRuntimeState executionState = PerlRuntime.current().executionState();
        if (directCallSite != null && directCallSite.filename() != null
                && directCallSite.line() > 0) {
            executionState.pendingDirectCallSites.push(directCallSite);
        } else {
            directCallSite = null;
        }
        try {
            return withMethodHasArgs(code, () -> apply(method, args, callContext));
        } finally {
            if (directCallSite != null
                    && executionState.pendingDirectCallSites.peek() == directCallSite) {
                executionState.pendingDirectCallSites.pop();
            }
        }
    }

    private static RuntimeList withMethodHasArgs(
            RuntimeCode code, java.util.function.Supplier<RuntimeList> invocation) {
        if (code != null && code.boundRuntime != null
                && PerlRuntime.currentOrNull() != code.boundRuntime) {
            try (PerlRuntime.Binding ignored = code.boundRuntime.bind()) {
                return withMethodHasArgs(invocation);
            }
        }
        return withMethodHasArgs(invocation);
    }

    private static RuntimeList withMethodHasArgs(
            java.util.function.Supplier<RuntimeList> invocation) {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        state.methodCallHasArgsOverrides.push(Boolean.TRUE);
        try {
            return invocation.get();
        } finally {
            if (!state.methodCallHasArgsOverrides.isEmpty()
                    && state.methodCallHasArgsOverrides.peek() == Boolean.TRUE) {
                state.methodCallHasArgsOverrides.pop();
            }
        }
    }

    /**
     * Dispatches {@code METHOD $self, ...} after {@code $self} is already element 0 of {@code args}.
     * Caller must unwrap TIED_SCALAR and apply {@link #acquireMethodInvocantHold}/{@link
     * #releaseMethodInvocantHold} unless another frame already retains the blessed invocant.
     */
    private static RuntimeList dispatchPerlMethodAfterSelfInjected(
            RuntimeScalar runtimeScalar,
            RuntimeScalar method,
            RuntimeScalar currentSub,
            RuntimeArray args,
            int callContext) {
        return dispatchPerlMethodAfterSelfInjected(
                runtimeScalar, method, currentSub, args, callContext, null);
    }

    private static RuntimeList dispatchPerlMethodAfterSelfInjected(
            RuntimeScalar runtimeScalar,
            RuntimeScalar method,
            RuntimeScalar currentSub,
            RuntimeArray args,
            int callContext,
            String autoboxClass) {

        // System.out.println("call ->" + method + " " + currentPackage + " " + args + " " + callContext);

        // Internals::SvREADONLY wraps scalar values, including coderefs.
        // Indirect method calls dispatch a CODE value directly, so unwrap it
        // before testing its runtime type.
        while (method.type == RuntimeScalarType.READONLY_SCALAR) {
            method = (RuntimeScalar) method.value;
        }

        if (method.type == RuntimeScalarType.CODE) {
            // If method is a subroutine reference, just call it
            return applyMethodCode(method, args, callContext);
        }

        String methodName = method.toString();
        boolean indirectBlockMethod = methodName.startsWith(INDIRECT_BLOCK_METHOD_PREFIX);
        if (indirectBlockMethod) {
            methodName = methodName.substring(INDIRECT_BLOCK_METHOD_PREFIX.length());
            method = new RuntimeScalar(methodName);
        }
        RuntimeScalar requestedMethod = method;

        // Unwrap READONLY_SCALAR for method dispatch.
        // Constants created via `use constant` with blessed refs go through
        // Internals::SvREADONLY which wraps the scalar in READONLY_SCALAR.
        // We must unwrap to see the actual reference type and blessId.
        RuntimeScalar invocant = runtimeScalar;
        while (invocant.type == RuntimeScalarType.READONLY_SCALAR) {
            invocant = (RuntimeScalar) invocant.value;
        }

        // Retrieve Perl class name
        String perlClassName;

        if (autoboxClass != null) {
            perlClassName = autoboxClass;
        } else if (RuntimeScalarType.isReference(invocant)) {
            // Handle all reference types (REFERENCE, ARRAYREFERENCE, HASHREFERENCE, etc.)
            int blessId = ((RuntimeBase) invocant.value).blessId;
            if (blessId == 0) {
                if ((invocant.type == GLOBREFERENCE || isReferenceToGlobInvocant(invocant))
                        && isOpenGlobInvocant(invocant)) {
                    // Auto-bless file handler to IO::File which inherits from both IO::Handle and IO::Seekable
                    // This allows GLOBs to call methods like seek, tell, etc.
                    perlClassName = "IO::File";
                    // Load the module if needed
                    // TODO - optimize by creating a flag in RuntimeIO
                    ModuleOperators.require(new RuntimeScalar("IO/File.pm"));
                } else if (invocant.type == REGEX) {
                    // qr// objects are implicitly blessed into the Regexp class in Perl 5
                    // This allows $qr->isa("Regexp"), $qr->can("..."), etc.
                    perlClassName = "Regexp";
                } else {
                    // Not auto-blessed
                    if (indirectBlockMethod && methodName.equals("new")) {
                        throw new PerlCompilerException("Can't call method \"" + methodName
                                + "\" without a package or object reference");
                    }
                    throw new PerlCompilerException("Can't call method \"" + methodName + "\" on unblessed reference");
                }
            } else {
                perlClassName = NameNormalizer.getBlessStr(blessId);
            }
        } else if (invocant.type == RuntimeScalarType.GLOB) {
            if (!isOpenGlobInvocant(invocant)) {
                throw new PerlCompilerException("Can't call method \"" + methodName
                        + "\" without a package or object reference");
            }
            // A bare filehandle method call supplies a glob reference as $self,
            // matching the explicit \*FH form.
            args.elements.removeFirst();
            return call(invocant.createReference(), method,
                    currentSub, args, callContext);
        } else if (!invocant.getDefinedBoolean()) {
            if (indirectBlockMethod) {
                throw new PerlCompilerException("Can't call method \"" + methodName
                        + "\" without a package or object reference");
            }
            throw new PerlCompilerException("Can't call method \"" + methodName + "\" on an undefined value");
        } else {
            perlClassName = invocant.toString();
            if (perlClassName.isEmpty()) {
                throw new PerlCompilerException("Can't call method \"" + methodName
                        + "\" without a package or object reference");
            }
            
            // Check if this string is a bareword filehandle (like IN, OUT, etc.)
            // If so, look up the glob and call the method on it
            String currentPackage = currentSub != null
                    && currentSub.type == RuntimeScalarType.CODE
                    && currentSub.value instanceof RuntimeCode callerCode
                    ? callerCode.packageName : getActivePackageName();
            String normalizedGlobName = NameNormalizer.normalizeVariableName(
                    perlClassName, currentPackage == null ? "main" : currentPackage);
            normalizedGlobName = GlobalVariable.resolveAliasedFqn(normalizedGlobName);
            if (GlobalVariable.isGlobalIODefined(normalizedGlobName)) {
                // This is a filehandle - get the glob reference and recurse
                RuntimeGlob glob = GlobalVariable.getGlobalIO(normalizedGlobName);
                RuntimeScalar globRef = glob.createReference();
                // Remove the invocant we already added and re-add with the glob reference
                args.elements.removeFirst();
                return call(globRef, method, currentSub, args, callContext);
            }
            
            perlClassName = normalizeClassNameInvocant(perlClassName);
        }

        // Method name can be:
        // - A short name (e.g., "new")
        // - Fully qualified name
        // - A variable or dereference (e.g., $file->${ \'save' })
        // - "SUPER::name"

        // Class name can be:
        // - A string
        // - STDOUT
        // - A subroutine (e.g., Class->new() is Class()->new() if Class is a subroutine)
        // - Class::->new() is the same as Class->new()
        // - Class->Other::new() fully qualified method name

        // System.out.println("call perlClassName: " + perlClassName + " methodName: " + methodName);

        if (methodName.contains("::")) {

            // Handle next::method calls
            if (methodName.equals("next::method")) {
                return NextMethod.nextMethodWithContext(args, currentSub, callContext);
            }

            // Handle next::can calls
            if (methodName.equals("next::can")) {
                return NextMethod.nextCanWithContext(args, currentSub, callContext);
            }

            // Handle maybe::next::method calls
            if (methodName.equals("maybe::next::method")) {
                return NextMethod.maybeNextMethodWithContext(args, currentSub, callContext);
            }

            // Handle SUPER::method calls
            if (methodName.startsWith("SUPER::")) {
                method = NextMethod.superMethod(currentSub, methodName, perlClassName);
            } else if (methodName.contains("::SUPER::")) {
                // Handle Package::SUPER::method syntax
                // This is used by Moo to explicitly specify which package's parent to use
                // Example: $class->GrandChild::SUPER::new(@_)
                int superIdx = methodName.indexOf("::SUPER::");
                String packageName = methodName.substring(0, superIdx);
                String actualMethod = methodName.substring(superIdx + 9); // skip "::SUPER::"
                method = InheritanceResolver.findMethodInHierarchy(
                        actualMethod,
                        packageName,
                        methodName,  // cache key includes the full qualified name
                        1   // start looking in the parent package
                );
            } else {
                // Fully qualified method name: $obj->Pkg::method(...)
                // Perl semantics: look up `method` starting in `Pkg` and
                // walk `@Pkg::ISA` via normal MRO. A direct symbol-table
                // lookup would miss methods inherited into Pkg from its
                // base classes (DBI.pm relies on this for
                // `$drh->DBD::_::dr::STORE(...)` to find STORE in
                // DBD::_::common via @DBD::_::dr::ISA).
                int sep = methodName.lastIndexOf("::");
                String targetPackage = methodName.substring(0, sep);
                String shortMethod   = methodName.substring(sep + 2);
                if (targetPackage.equals("CORE")) {
                    CoreSubroutineGenerator.generateWrapper(shortMethod);
                }
                method = InheritanceResolver.findMethodInHierarchy(
                        shortMethod, targetPackage, methodName, 0);
                if (method == null || !isCodeDefined(method)) {
                    // A qualified method call still performs method lookup:
                    // report it through the regular object-method diagnostic
                    // (including the package-load hint), rather than as a
                    // direct named subroutine invocation.
                    perlClassName = targetPackage;
                    methodName = shortMethod;
                    method = null;
                }
            }
        } else {
            // Regular method lookup through inheritance
            if ("__ANON__".equals(perlClassName)) {
                throw new PerlCompilerException("Can't use anonymous symbol table for method lookup");
            }
            method = InheritanceResolver.findMethodInHierarchy(methodName, perlClassName, null, 0);
        }

        if (method != null) {
            // System.out.println("call ->" + method + " " + currentPackage + " " + args + " AUTOLOAD: " + ((RuntimeCode) method.value).autoloadVariableName);

            String autoloadVariableName = ((RuntimeCode) method.value).autoloadVariableName;
            if (autoloadVariableName != null
                    && !methodName.equals("AUTOLOAD") && !methodName.endsWith("::AUTOLOAD")) {
                // The inherited method is an autoloaded subroutine
                // Set the $AUTOLOAD variable to the name of the method that was called

                // Extract class name from the original calling class (perlClassName),
                // not from the AUTOLOAD variable name. In Perl, $AUTOLOAD is set to
                // OriginalClass::method even when AUTOLOAD is inherited from a parent.
                String fullMethodName =
                        qualifyAutoloadMethodName(methodName, perlClassName);
                // Set the $AUTOLOAD variable to the fully qualified name of the method
                setAutoloadMethodName(autoloadVariableName, fullMethodName, requestedMethod);
            }

            return applyMethodCode(method, args, callContext);
        }

        // If the method is not found in any class, handle special cases
        // 'import' is special in Perl - it should not throw an exception
        if (methodName.equals("import")) {
            return new RuntimeScalar().getList();
        } else {
            String errorMethodName = methodName;
            // For SUPER:: calls, strip the prefix for error reporting to match Perl behavior
            if (methodName.startsWith("SUPER::")) {
                errorMethodName = methodName.substring(7);
            } else {
                int qualifiedSuperIndex = methodName.lastIndexOf("::SUPER::");
                if (qualifiedSuperIndex >= 0) {
                    errorMethodName = methodName.substring(
                            qualifiedSuperIndex + "::SUPER::".length());
                }
            }
            // Perl renders embedded NULs in a method name as the two visible
            // characters "\\0" in method lookup diagnostics.
            errorMethodName = errorMethodName.replace("\0", "\\0");
            if (isDefaultAutoboxReference(invocant, autoboxClass)) {
                throw new PerlCompilerException("Can't call method \"" + errorMethodName
                        + "\" on unblessed reference");
            }
            if (GlobalVariable.isPackageLoaded(perlClassName)) {
                throw new PerlCompilerException("Can't locate object method \"" + errorMethodName
                        + "\" via package \"" + perlClassName + "\"");
            }
            throw new PerlCompilerException("Can't locate object method \"" + errorMethodName
                    + "\" via package \"" + perlClassName + "\" (perhaps you forgot to load \""
                    + perlClassName + "\"?)");
        }
    }

    private static boolean isDefaultAutoboxReference(RuntimeScalar invocant, String autoboxClass) {
        if (autoboxClass == null || RuntimeScalarType.blessedId(invocant) != 0) return false;
        String type = AutoboxRuntime.autoboxType(invocant);
        return ("ARRAY".equals(type) || "HASH".equals(type) || "CODE".equals(type))
                && type.equals(autoboxClass);
    }

    /**
     * Call a method in a Perl-like class hierarchy using the C3 linearization algorithm.
     *
     * @param runtimeScalar The object to call the method on.
     * @param method        The method to resolve.
     * @param currentSub    The subroutine to resolve SUPER::method in.
     * @param args          The arguments to pass to the method.
     * @param callContext   The call context.
     * @return The result of the method call.
     */
    public static RuntimeList call(RuntimeScalar runtimeScalar,
                                   RuntimeScalar method,
                                   RuntimeScalar currentSub,
                                   RuntimeArray args,
                                   int callContext) {
        return call(runtimeScalar, method, currentSub, args, callContext, null);
    }

    public static RuntimeList call(RuntimeScalar runtimeScalar,
                                   RuntimeScalar method,
                                   RuntimeScalar currentSub,
                                   RuntimeArray args,
                                   int callContext,
                                   String autoboxBindings) {
        String mappedClass = method.type == RuntimeScalarType.CODE
                ? null : AutoboxRuntime.mappedClass(runtimeScalar, autoboxBindings);
        if (mappedClass != null && isNamedMethod(method, "autobox_class")) {
            return new RuntimeScalar(mappedClass).getList();
        }
        if ((method.type == RuntimeScalarType.STRING || method.type == RuntimeScalarType.BYTE_STRING)
                && method.toString().startsWith(FIRST_ARGUMENT_METHOD_PREFIX)) {
            String actualMethod = method.toString().substring(FIRST_ARGUMENT_METHOD_PREFIX.length());
            RuntimeScalar firstArgument = args.elements.isEmpty()
                    ? new RuntimeScalar() : args.elements.removeFirst();
            return call(firstArgument, new RuntimeScalar(actualMethod), currentSub, args,
                    callContext, autoboxBindings);
        }
        // Handle tied scalars: the invocant may be a TIED_SCALAR returned
        // from a tied hash / array FETCH. Unwrap before dispatch so
        // isReference / blessId checks see the real underlying value.
        if (runtimeScalar.type == RuntimeScalarType.TIED_SCALAR
                && method.type != RuntimeScalarType.CODE) {
            return call(runtimeScalar.tiedFetch(), method, currentSub, args,
                    callContext, autoboxBindings);
        }

        RuntimeBase invHold = acquireMethodInvocantHold(runtimeScalar);
        RuntimeScalar.ArgumentAliasOwner argumentAliasHold =
                acquireUntrackedMethodInvocantAlias(runtimeScalar, invHold);
        // Insert `this` into the parameter list. Literal class-name invocants
        // remain read-only when the callee accesses them through $_[0].
        args.prependMethodCallInvocant(prepareMethodInvocantArgument(runtimeScalar));
        try {
            int calleeContext = callContext == RuntimeContextType.METHOD_CODEREF
                    ? RuntimeContextType.SCALAR : callContext;
            RuntimeList result = dispatchPerlMethodAfterSelfInjected(
                    runtimeScalar, method, currentSub, args, calleeContext, mappedClass);
            return bindReturnedMethodCoderef(result, runtimeScalar, callContext);
        } finally {
            try {
                releaseMethodInvocantHold(invHold);
            } finally {
                releaseMethodInvocantAlias(argumentAliasHold);
            }
        }
    }

    private static boolean isNamedMethod(RuntimeScalar method, String name) {
        return (method.type == RuntimeScalarType.STRING
                || method.type == RuntimeScalarType.BYTE_STRING)
                && name.equals(method.toString());
    }

    private static RuntimeList bindReturnedMethodCoderef(
            RuntimeList result, RuntimeScalar invocant, int callContext) {
        if (callContext != RuntimeContextType.METHOD_CODEREF
                || result == null || result.elements.size() != 1) {
            return result;
        }
        RuntimeBase value = result.elements.getFirst();
        if (!(value instanceof RuntimeScalar codeRef)
                || codeRef.type != RuntimeScalarType.CODE
                || !(codeRef.value instanceof RuntimeCode target)) {
            return result;
        }
        RuntimeCode bound = new RuntimeCode((args, context) -> {
            RuntimeArray boundArgs = new RuntimeArray(args.size() + 1);
            boundArgs.elements.add(invocant);
            for (RuntimeBase arg : args.elements) {
                arg.setArrayOfAlias(boundArgs);
            }
            return target.apply(boundArgs, context);
        }, target.prototype);
        bound.packageName = target.packageName;
        bound.subName = target.subName;
        bound.startRefCountTracking();
        bound.capturedScalars = new RuntimeScalar[] { new RuntimeScalar(codeRef), invocant };
        bound.capturedScalarOwnerSlots = new PerlOwnerSlot[bound.capturedScalars.length];
        for (int i = 0; i < bound.capturedScalars.length; i++) {
                    bound.capturedScalarOwnerSlots[i] =
                    bound.capturedScalars[i].retainClosureCaptureSlot(bound);
        }
        registerJvmClosure(bound);
        return new RuntimeScalar(bound).getList();
    }


    /**
     * Implementation of Perl's caller() builtin.
     * This version doesn't have access to __SUB__, so it can't honor set_subname for JVM code.
     */
    public static RuntimeList caller(RuntimeList args, int ctx) {
        return callerWithSub(args, ctx, null);
    }

    /**
     * Implementation of Perl's caller() builtin with __SUB__ support.
     * When currentSub is provided, its subName is used for caller(0) to honor set_subname.
     *
     * @param args       The arguments (frame number)
     * @param ctx        The calling context
     * @param currentSub The __SUB__ reference from the calling subroutine (may be null)
     */
    public static RuntimeList callerWithSub(RuntimeList args, int ctx, RuntimeScalar currentSub) {
        ExecutionRuntimeState callerState = PerlRuntime.current().executionState();
        RuntimeCode hiddenCoreCaller = null;
        if (!callerState.activeCodeStack.isEmpty()) {
            RuntimeCode top = callerState.activeCodeStack.peekFirst();
            if (top != null && "CORE".equals(top.packageName) && "caller".equals(top.subName)) {
                hiddenCoreCaller = top;
                callerState.nativeFramesHiddenFromCaller.push(top);
            }
        }
        try {
            return callerWithSubImpl(args, ctx, currentSub);
        } finally {
            if (hiddenCoreCaller != null) {
                callerState.nativeFramesHiddenFromCaller.pop();
            }
        }
    }

    private static RuntimeList callerWithSubImpl(RuntimeList args, int ctx, RuntimeScalar currentSub) {
        RuntimeList res = new RuntimeList();
        boolean scalarContext = ctx == RuntimeContextType.SCALAR
                || ctx == RuntimeContextType.OBJECT;
        int frame = 0;
        boolean hasExplicitExpr = !args.isEmpty();
        if (hasExplicitExpr) {
            frame = args.getFirst().getInt();
        }
        int requestedFrame = frame;

        // Perl executes a defer block as part of the surrounding CV's scope;
        // its implementation closure does not add a caller() frame. The
        // runtime invokes that block as a code reference, so skip that
        // implementation-only frame before mapping Perl-visible depth to the
        // active code stack.
        if (frame >= 0 && DynamicVariableManager.isExecutingDefer()) {
            frame++;
        }
        frame = callerFrameIncludingRegexPseudoBlocks(frame);
        // Perl treats every negative caller depth as an out-of-range frame.
        // Return the usual empty result before indexing implementation stacks;
        // in scalar context an empty RuntimeList naturally becomes undef.
        if (frame < 0) {
            return res;
        }

        // Save the original user-supplied frame before the JVM skip adjustment.
        // This value maps directly to hasArgsStack depth: caller(0) → depth 0 (current frame),
        // caller(1) → depth 1 (caller's frame), etc. The hasArgsStack is pushed/popped in the
        // instance apply() methods, one entry per Perl subroutine call, so the Nth entry from
        // the top corresponds to the Nth caller() frame.
        int originalFrame = frame;

        ArrayDeque<ArrayList<String>> syntheticFrames = syntheticCallerFrames();
        boolean insideDieHandler = PerlRuntime.current().executionState().insideDieHandler;
        StackTraceElement[] t = null;
        ExceptionFormatter.StackTraceResult result = null;
        java.util.ArrayList<String> javaClassNames = null;
        // caller(N) reads formatted entries up to frame + 2 (own-frame skip
        // plus one entry of lookahead). A partial stack walk reproduces that
        // prefix exactly when no synthetic frames are spliced in and the
        // prefix is followed by a safety margin, so deep stacks need not be
        // walked in full for shallow caller() queries.
        if (syntheticFrames.isEmpty() && !insideDieHandler && frame < 64) {
            StackTraceElement[] partial = ExceptionFormatter.captureCurrentStack(16 + 4 * frame);
            ExceptionFormatter.StackTraceResult partialResult =
                    ExceptionFormatter.formatStackDetailed(partial);
            java.util.ArrayList<String> partialClassNames = extractJavaClassNames(partial);
            if (partialResult.frames().size() > frame + 4
                    && partialClassNames.size() > frame + 4) {
                t = partial;
                result = partialResult;
                javaClassNames = partialClassNames;
            }
        }
        if (result == null) {
            t = ExceptionFormatter.captureCurrentStack();
            result = ExceptionFormatter.formatStackDetailed(t);
            javaClassNames = extractJavaClassNames(t);
        }
        ArrayList<ArrayList<String>> stackTrace = result.frames();
        RuntimeCode executingCode = activeCodeAtCallerFrame(activeCodeFrameForCaller(originalFrame));
        if (!syntheticFrames.isEmpty()) {
            int baseSkip = result.firstFrameFromInterpreter() ? 0 : 1;
            int insertAt = Math.min(baseSkip + 1, stackTrace.size());
            ArrayList<ArrayList<String>> framesToInsert = new ArrayList<>();
            for (Iterator<ArrayList<String>> it = syntheticFrames.descendingIterator(); it.hasNext(); ) {
                ArrayList<String> syntheticFrame = new ArrayList<>(it.next());
                if (isSyntheticOwnSubFrame(syntheticFrame)) {
                    stackTrace.add(syntheticOwnSubInsertAt(stackTrace, syntheticFrame), syntheticFrame);
                } else if (isVirtualEvalFrame(syntheticFrame)) {
                    if (syntheticFrame.size() > 4
                            && "required-file-eval".equals(syntheticFrame.get(4))) {
                        if (executingCode != null && isAnonymousCallerCode(executingCode)
                                && !(executingCode.cvStartFile != null
                                    && executingCode.cvStartFile.startsWith("(eval "))) {
                            // File-scope blocks are emitted as anonymous CVs.
                            // During compile-time import, the parser's eager caller site is
                            // the package whose file-scope code is currently importing.
                            CallerStack.CallerInfo callerSite = CallerStack.peek(0);
                            if (CallerStack.countLazyFromTop(0) == 0
                                    && callerSite != null && callerSite.packageName() != null
                                    && !callerSite.packageName().isEmpty()
                                    && executingCode.packageName != null
                                    && !executingCode.packageName.isEmpty()
                                    && !executingCode.packageName.equals(syntheticFrame.getFirst())) {
                                syntheticFrame.set(0, callerSite.packageName());
                            }
                            stackTrace.add(syntheticOwnSubInsertAt(stackTrace, syntheticFrame), syntheticFrame);
                        } else {
                            // Nested imports must see the required file's
                            // source frame before its outer require boundary.
                            stackTrace.add(syntheticOwnSubInsertAt(stackTrace, syntheticFrame), syntheticFrame);
                        }
                    } else {
                        stackTrace.add(virtualEvalInsertAt(stackTrace), syntheticFrame);
                    }
                } else if (syntheticFrame.size() > 4
                        && "eval-compile".equals(syntheticFrame.get(4))) {
                    // JVM frame zero is the hook's own source position. The
                    // missing compile boundary belongs immediately after it.
                    stackTrace.add(Math.min(1, stackTrace.size()), syntheticFrame);
                } else {
                    framesToInsert.add(syntheticFrame);
                }
            }
            stackTrace.addAll(insertAt, framesToInsert);
        }
        Map<ArrayList<String>, EvalFrameSource> evalFrameSources = insideDieHandler
                ? remapEvalStringFramesToCallSites(stackTrace) : Map.of();
        int stackTraceSize = stackTrace.size();
        // Skip the first frame for JVM-compiled code, where the first frame represents
        // the sub's own location (not the call site). For interpreter code, the first
        // frame from CallerStack already IS the call site, so no skip is needed.
        int argsFrame = frame; // Save pre-skip frame for argsStack indexing
        boolean currentFrameIsInterpreter = frame < stackTraceSize
                && stackTrace.get(frame).size() > 4
                && "interpreter".equals(stackTrace.get(frame).get(4));
        if (!currentFrameIsInterpreter) {
            currentFrameIsInterpreter = frame < javaClassNames.size()
                    && javaClassNames.get(frame) != null
                    && javaClassNames.get(frame).startsWith("interpreter:");
        }
        RuntimeCode preSkipActiveCode = activeCodeAtCallerFrame(activeCodeFrameForCaller(originalFrame));
        boolean currentEvalFrameHasPerlName = preSkipActiveCode != null
                && (preSkipActiveCode.explicitlyRenamed
                    || localizedAnonymousCallerName(preSkipActiveCode) != null);
        boolean currentFrameIsVirtualEval = frame < stackTraceSize
                && isVirtualEvalFrame(stackTrace.get(frame));
        boolean currentFrameIsEvalString = currentFrameIsInterpreter
                && !DebugState.isDebugMode()
                && !currentEvalFrameHasPerlName
                && frame < stackTraceSize
                && isEvalStringImplementationFrame(stackTrace.get(frame))
                && !isSubFrameInEvalString(stackTrace.get(frame));
        boolean currentInterpreterFrameIsEval = currentFrameIsInterpreter
                && frame < stackTraceSize
                && stackTrace.get(frame).size() > 3
                && "(eval)".equals(stackTrace.get(frame).get(3));
        boolean interpreterFrameBeforeVirtualEval = currentFrameIsInterpreter
                && !currentInterpreterFrameIsEval
                && frame + 1 < stackTraceSize
                && isVirtualEvalFrame(stackTrace.get(frame + 1));
        boolean interpreterFrameBeforeEvalString = currentFrameIsInterpreter
                && !DebugState.isDebugMode()
                && frame + 1 < stackTraceSize
                && isEvalStringImplementationFrame(stackTrace.get(frame + 1));
        if (stackTraceSize > 0 && !result.firstFrameFromInterpreter()
                && !currentFrameIsVirtualEval && !currentFrameIsEvalString
                && !interpreterFrameBeforeVirtualEval && !interpreterFrameBeforeEvalString) {
            frame++;
        }

        // Check if caller() is being called from package DB (for @DB::args support).
        // In Perl 5, @DB::args is populated whenever caller() is invoked from within
        // package DB, regardless of debugger mode.
        // Two sources: (1) __SUB__.packageName for subs defined in package DB (JVM path),
        // (2) InterpreterState.currentPackage for `package DB;` inside sub body (both paths).
        boolean calledFromDB = false;
        if (currentSub != null && currentSub.type == RuntimeScalarType.CODE) {
            RuntimeCode code = (RuntimeCode) currentSub.value;
            calledFromDB = "DB".equals(code.packageName);
        }
        if (!stackTrace.isEmpty()) {
            // The innermost source location records the lexical package of
            // this caller operator. The interpreter package variable can
            // still describe an outer frame while JVM code is executing.
            calledFromDB = "DB".equals(stackTrace.get(0).get(0));
        } else if (!calledFromDB) {
            calledFromDB = "DB".equals(InterpreterState.currentPackage.get().toString());
        }

        if (frame >= 0 && frame < stackTraceSize) {
            // An interpreted subroutine immediately inside an eval BLOCK has
            // its own frame directly before the synthetic eval frame.  Keep
            // the interpreted frame for caller()[3] (the callee name), but
            // take caller()[0..2] from the eval frame, which is the actual
            // Perl call site.  Advancing the whole frame would instead report
            // `(eval)` as the called subroutine.
            ArrayList<String> frameInfo = stackTrace.get(frame);
            ArrayList<String> locationFrameInfo = interpreterFrameBeforeVirtualEval
                    || interpreterFrameBeforeEvalString
                    ? stackTrace.get(frame + 1)
                    : frameInfo;
            String callerFramePackage = locationFrameInfo.getFirst();
            int syntheticOwnSubFramesBefore = countSyntheticOwnSubFramesBefore(stackTrace, frame);
            int trackedOriginalFrame = Math.max(0, originalFrame - syntheticOwnSubFramesBefore);
            // Interpreter stack traces may contain a synthetic entry for the
            // current subroutine. That entry is already represented by the
            // active-code stack, so do not subtract it when selecting the
            // logical caller frame.
            int interpreterEvalFramesBefore = countInterpreterVirtualEvalFramesBefore(stackTrace, frame);
            int trackedLogicalCodeFrame = result.firstFrameFromInterpreter()
                    ? Math.max(0, originalFrame - interpreterEvalFramesBefore)
                    : Math.max(0, trackedOriginalFrame - interpreterEvalFramesBefore);
            int trackedActiveCodeFrame = activeCodeFrameForCaller(trackedLogicalCodeFrame);
            // Required-file eval frames also have an `(eval N)` host filename,
            // but their package belongs to the required file, not the eval caller.
            if (!isRequiredFileCallerFrame(locationFrameInfo)
                    && isEvalStringImplementationFrame(locationFrameInfo)
                    && locationFrameInfo.size() > 3
                    && "(eval)".equals(locationFrameInfo.get(3))) {
                // Eval code can change package before calling a subroutine.
                // Its compiled frame keeps the package used to start the eval,
                // while the call-site frame records the package active at the
                // actual call (including a package statement inside the eval).
                String evalCallSitePackage = getCallerPackageAtCallerFrame(trackedActiveCodeFrame);
                if (evalCallSitePackage != null && !evalCallSitePackage.isEmpty()) {
                    callerFramePackage = evalCallSitePackage;
                }
            }
            // Runtime stack trace
            if (scalarContext) {
                String pkg = callerFramePackage;
                RuntimeCode reportedCode = activeCodeAtCallerFrame(trackedActiveCodeFrame);
                if (isAnonymousCallerCode(reportedCode)
                        && pkg.equals(reportedCode.packageName)
                        && !(isEvalStringImplementationFrame(locationFrameInfo)
                            && isSubFrameInEvalString(locationFrameInfo))) {
                    String callSitePackage = null;
                    if (currentFrameIsInterpreter) {
                        for (int sourceFrameIndex = frame + 1;
                                sourceFrameIndex < stackTraceSize; sourceFrameIndex++) {
                            ArrayList<String> sourceFrame = stackTrace.get(sourceFrameIndex);
                            if (sourceFrame.size() > 4
                                    && "required-file-eval".equals(sourceFrame.get(4))) {
                                callSitePackage = sourceFrame.getFirst();
                                break;
                            }
                        }
                        for (int sourceFrameIndex = frame + 1;
                                callSitePackage == null && sourceFrameIndex < stackTraceSize;
                                sourceFrameIndex++) {
                            ArrayList<String> sourceFrame = stackTrace.get(sourceFrameIndex);
                            String sourcePackage = sourceFrame.getFirst();
                            if (sourcePackage != null && !sourcePackage.isEmpty()
                                    && !"main".equals(sourcePackage)
                                    && !sourcePackage.equals(reportedCode.packageName)) {
                                callSitePackage = sourcePackage;
                                break;
                            }
                        }
                    } else {
                        for (int sourceFrameIndex = frame + 1;
                                sourceFrameIndex < stackTraceSize; sourceFrameIndex++) {
                            String sourcePackage = stackTrace.get(sourceFrameIndex).getFirst();
                            if (sourcePackage != null && !sourcePackage.isEmpty()
                                    && !sourcePackage.equals(reportedCode.packageName)) {
                                callSitePackage = sourcePackage;
                                break;
                            }
                        }
                    }
                    if (callSitePackage == null) {
                        callSitePackage = getCallerPackageAtCallerFrame(trackedActiveCodeFrame);
                    }
                    if (callSitePackage != null && !callSitePackage.isEmpty()) {
                        pkg = callSitePackage;
                    }
                }
                if (isEvalClosureSandboxPackage(pkg)) {
                    CallerStack.CallerInfo compileSite = CallerStack.peek(0);
                    if (compileSite != null && compileSite.packageName() != null
                            && !compileSite.packageName().isEmpty()
                            && !isEvalClosureSandboxPackage(compileSite.packageName())) {
                        pkg = compileSite.packageName();
                    }
                }
                boolean carpTrustedFrame = isCarpStackActive() && reportedCode != null
                        && isCarpTrustedCallerPackage(reportedCode.packageName);
                if (currentFrameIsVirtualEval && carpTrustedFrame) {
                    // The interpreter's synthetic eval frame can be formatted
                    // as main even though the active eval CV retains the
                    // package Carp uses to decide whether to skip this frame.
                    pkg = reportedCode.packageName;
                }
                if ((reportedCode != null && "DESTROY".equals(reportedCode.subName))
                        || (isCarpStackActive() && !carpTrustedFrame)) {
                    String callSitePackage = getCallerPackageAtCallerFrame(trackedActiveCodeFrame);
                    if (callSitePackage != null && !callSitePackage.isEmpty()) {
                        pkg = callSitePackage;
                    }
                }
                if (requestedFrame == 0 && isExecutingBeginCallSite(trackedActiveCodeFrame)) {
                    String callSitePackage = getCallerPackageAtCallerFrame(trackedActiveCodeFrame);
                    if (callSitePackage != null && !callSitePackage.isEmpty()) {
                        pkg = callSitePackage;
                    }
                }
                res.add(new RuntimeScalar(normalizeCallerPackage(pkg)));
            } else {
                int trackedArgsFrame = callerFrameIncludingHiddenNativeFrames(
                        Math.max(0, argsFrame - syntheticOwnSubFramesBefore));
                String pkg = callerFramePackage;
                String callSitePackage = getCallerPackageAtCallerFrame(trackedActiveCodeFrame);
                RuntimeCode reportedCode = activeCodeAtCallerFrame(trackedActiveCodeFrame);
                if (!currentFrameIsInterpreter && isAnonymousCallerCode(reportedCode)
                        && pkg.equals(reportedCode.packageName)
                        && !(isEvalStringImplementationFrame(locationFrameInfo)
                            && isSubFrameInEvalString(locationFrameInfo))
                        && callSitePackage != null && !callSitePackage.isEmpty()) {
                    pkg = callSitePackage;
                }
                if (requestedFrame == 0 && isExecutingBeginCallSite(trackedActiveCodeFrame)
                        && callSitePackage != null && !callSitePackage.isEmpty()) {
                    pkg = callSitePackage;
                }
                if (isEvalClosureSandboxPackage(pkg)) {
                    CallerStack.CallerInfo compileSite = CallerStack.peek(0);
                    if (compileSite != null && compileSite.packageName() != null
                            && !compileSite.packageName().isEmpty()
                            && !isEvalClosureSandboxPackage(compileSite.packageName())) {
                        pkg = compileSite.packageName();
                    }
                }
                if (reportedCode != null && "DESTROY".equals(reportedCode.subName)
                        && callSitePackage != null && !callSitePackage.isEmpty()) {
                    pkg = callSitePackage;
                }
                if (isCarpStackActive() && isDestroyActiveOnStack()
                        && trackedActiveCodeFrame >= 0) {
                    String carpCallSitePackage = getCallerPackageAtCallerFrame(
                            activeCodeFrameForCaller(trackedLogicalCodeFrame + 1));
                    if (carpCallSitePackage != null && !carpCallSitePackage.isEmpty()) {
                        pkg = carpCallSitePackage;
                    }
                }
                RuntimeCode callSiteOwner = activeCodeAtCallerFrame(
                        activeCodeFrameForCaller(trackedLogicalCodeFrame + 1));
                if (callSiteOwner != null && callSiteOwner.isQuotedRegexCallback) {
                    // Calls made by a qr// callback are compiled from the
                    // regex fragment's private token stream. Use the lexical
                    // matcher package for caller() rather than a stale raw
                    // interpreter or compiler-wrapper call-site frame.
                    String callbackPackage = PerlRuntime.current().executionState()
                            .activeRegexCallbackPackages.peek();
                    if (callbackPackage != null && !callbackPackage.isEmpty()) {
                        pkg = callbackPackage;
                    } else if (callSiteOwner.packageName != null
                            && !callSiteOwner.packageName.isEmpty()) {
                        pkg = callSiteOwner.packageName;
                    }
                }
                res.add(new RuntimeScalar(normalizeCallerPackage(pkg)));  // package
                String locationFile = locationFrameInfo.get(1);
                String locationLine = locationFrameInfo.get(2);
                boolean hasInterpreterEvalEntryLocation = locationFrameInfo.size() > 7
                        && "interpreter-virtual-eval".equals(locationFrameInfo.get(4));
                EvalFrameSource evalSource = currentFrameIsVirtualEval
                        ? null : evalFrameSources.get(locationFrameInfo);
                if (evalSource != null) {
                    locationFile = evalSource.filename();
                    locationLine = evalSource.line();
                } else if (hasInterpreterEvalEntryLocation) {
                    locationFile = locationFrameInfo.get(6);
                    locationLine = locationFrameInfo.get(7);
                }
                if (requestedFrame > 0 && isCarpStackActive()
                        && isDestroyActiveOnStack()) {
                    // Carp walks caller frames while formatting errors. In a
                    // fully interpreted eval, that walk can expose the
                    // synthetic eval location instead of the preserved
                    // DESTROY call site. Leave caller(0) untouched because
                    // user die handlers rely on its immediate caller.
                    CallerStack.CallerInfo carpCallSite =
                            activeCallerSiteForSubroutine("DESTROY");
                    if (carpCallSite != null && carpCallSite.filename() != null
                            && carpCallSite.line() > 0) {
                        locationFile = carpCallSite.filename();
                        locationLine = Integer.toString(carpCallSite.line());
                    }
                }
                int reportedLine;
                try {
                    reportedLine = Integer.parseInt(locationLine);
                } catch (NumberFormatException ignored) {
                    reportedLine = 0;
                }
                CallerStack.CallerInfo uplevelCallSite = subUplevelCallSite(
                        trackedActiveCodeFrame, locationFile, reportedLine);
                if (!hasInterpreterEvalEntryLocation && uplevelCallSite != null
                        && uplevelCallSite.filename() != null && uplevelCallSite.line() > 0) {
                    locationFile = uplevelCallSite.filename();
                    locationLine = Integer.toString(uplevelCallSite.line());
                }
                res.add(new RuntimeScalar(locationFile));  // filename
                if (callSiteOwner != null && callSiteOwner.isQuotedRegexCallback
                        && callSiteOwner.cvStartLine > 0) {
                    locationLine = Integer.toString(callSiteOwner.cvStartLine);
                }
                res.add(new RuntimeScalar(locationLine));  // line

                // Perl's caller() without EXPR returns only 3 elements: (package, filename, line).
                // caller(EXPR) returns 11 elements including subroutine name, hasargs, etc.
                if (hasExplicitExpr) {

                // The subroutine name at frame N is actually stored at frame N-1
                // because it represents the sub that IS CALLING frame N
                String subName = null;
                String frameSubName = frameInfo.size() > 3 ? frameInfo.get(3) : null;
                boolean virtualEvalFrame = isVirtualEvalFrame(frameInfo);
                boolean interpreterVirtualEvalFrame = frameInfo.size() > 4
                        && "interpreter-virtual-eval".equals(frameInfo.get(4));
                boolean syntheticOwnSubFrame = frameInfo.size() > 4
                        && "synthetic-own-sub".equals(frameInfo.get(4));

                // A JVM-compiled sub's own formatted frame is skipped to reach
                // its call site. When that call site is an interpreter eval
                // BLOCK, the eval entry supplies the location, but the callee
                // at this level is still the skipped sub: (eval) belongs to
                // the next level out.
                boolean evalSlotOfSkippedJvmSub = false;
                if (interpreterVirtualEvalFrame && frame == argsFrame + 1
                        && frame > 0 && frame - 1 < stackTraceSize) {
                    ArrayList<String> skippedFrame = stackTrace.get(frame - 1);
                    String skippedName = skippedFrame.size() > 3 ? skippedFrame.get(3) : null;
                    evalSlotOfSkippedJvmSub = skippedFrame.size() == 4
                            && (skippedName == null ? evalFrameSources.containsKey(frameInfo)
                                : !skippedName.isEmpty() && !skippedName.startsWith("("));
                }

                // Synthetic frames such as eval blocks describe the frame itself,
                // not the previous caller, so preserve their own subroutine name.
                if (!evalSlotOfSkippedJvmSub && (syntheticOwnSubFrame || virtualEvalFrame
                        && frameSubName != null && frameSubName.startsWith("("))) {
                    subName = frameSubName;
                }

                // The active-code stack can describe the anonymous wrapper
                // used to execute an eval.  Preserve the stack trace's Perl
                // `(eval)` marker before applying the generic __ANON__
                // fallback, otherwise caller()[3] and caller()[4] both acquire
                // ordinary-sub semantics for eval BLOCK and eval STRING.
                String previousFrameSubName = null;
                if (frame > 0 && frame - 1 < stackTraceSize) {
                    ArrayList<String> previousFrame = stackTrace.get(frame - 1);
                    if (previousFrame.size() > 3) {
                        previousFrameSubName = previousFrame.get(3);
                    }
                }
                boolean previousFrameIsEval = previousFrameSubName != null
                        && previousFrameSubName.startsWith("(eval");

                // Ordinary interpreter entries describe the subroutine whose
                // own bytecode produced that frame. After the normal own-frame
                // skip, the previous formatted entry is therefore the Perl
                // caller name. The frame immediately before a virtual eval is
                // deliberately not skipped, so its own name is authoritative.
                // Prefer this source-level metadata over activeCodeStack, whose
                // eval compiler wrappers can be one logical frame out of phase.
                if (subName == null && currentFrameIsInterpreter) {
                    String interpreterSubName = interpreterFrameBeforeVirtualEval
                            || interpreterFrameBeforeEvalString
                            ? frameSubName : previousFrameSubName;
                    RuntimeCode deletedActiveCode = deletedStashCodeForCallerName(interpreterSubName);
                    if (deletedActiveCode != null) {
                        subName = callerSubNameForCode(deletedActiveCode);
                    } else if (interpreterSubName != null && !interpreterSubName.startsWith("(eval")) {
                        subName = interpreterSubName;
                    }
                }

                RuntimeCode activeCode = activeCodeAtCallerFrame(trackedActiveCodeFrame);
                if (activeCode != null && !previousFrameIsEval && !virtualEvalFrame
                        && callerFrameIncludingHiddenNativeFrames(trackedLogicalCodeFrame)
                                != trackedLogicalCodeFrame) {
                    // The formatted stack omits native provider code. Use
                    // the visible CV at this depth for its Perl sub name.
                    String activeName = callerSubNameForCode(activeCode);
                    if (activeName != null) subName = activeName;
                }
                if (currentFrameIsInterpreter && (frameSubName == null || frameSubName.isEmpty())
                        && !currentFrameIsVirtualEval && !currentFrameIsEvalString
                        && isAnonymousCallerCode(activeCode)) {
                    // Around eval callbacks, the formatted interpreter stack
                    // can name the frame using the preceding helper's package
                    // and subroutine. The active CV identifies the anonymous
                    // callback at this logical caller depth.
                    String activeName = callerSubNameForCode(activeCode);
                    if (activeName == null && activeCode.packageName != null
                            && !activeCode.packageName.isBlank()) {
                        activeName = normalizeCallerPackage(activeCode.packageName) + "::__ANON__";
                    }
                    if (activeName != null && activeName.endsWith("::__ANON__")) {
                        subName = activeName;
                    }
                }
                // A lexical sub deliberately has no package-CV identity, so
                // its declaration metadata is more specific than a name
                // synthesized from either backend's frame representation.
                if (activeCode != null && activeCode.lexicalSubDisplayName) {
                    subName = callerSubNameForCode(activeCode);
                }
                if (requestedFrame == 0 && currentSub != null
                        && currentSub.type == RuntimeScalarType.CODE
                        && currentSub.value instanceof RuntimeCode currentCode
                        && currentCode.lexicalSubDisplayName) {
                    // The generated JVM frame for a lexical sub can map back
                    // to its enclosing optree. The direct __SUB__ value names
                    // the executing lexical CV and is authoritative for
                    // caller(0) in that case.
                    subName = callerSubNameForCode(currentCode);
                }
                if (currentFrameIsInterpreter && activeCode != null
                        && subName != null && !subName.startsWith("(eval")
                        && activeCode.subName != null && !activeCode.subName.isBlank()
                        && !activeCode.subName.startsWith("(")
                        && activeCode.packageName != null && !activeCode.packageName.isBlank()) {
                    String activeName = callerSubNameForCode(activeCode);
                    // The interpreter frame can retain the package used when
                    // its bytecode was first compiled (often main) even after
                    // a fully qualified named CV is installed in another
                    // stash. The active CV is authoritative when both names
                    // identify the same final subroutine component.
                    int reportedSeparator = subName.lastIndexOf("::");
                    int activeSeparator = activeName == null ? -1 : activeName.lastIndexOf("::");
                    if (reportedSeparator >= 0 && activeSeparator >= 0
                            && !activeName.endsWith("::__ANON__")
                            && subName.substring(reportedSeparator + 2)
                                    .equals(activeName.substring(activeSeparator + 2))) {
                        subName = activeName;
                    }
                }
                if (virtualEvalFrame && !interpreterVirtualEvalFrame && activeCode != null
                        && !PerlRuntime.current().executionState().insideDieHandler) {
                    // A synthetic eval frame can occupy the formatted slot for
                    // a still-active named subroutine. At that same logical
                    // depth the active-code stack is authoritative; only keep
                    // `(eval)` when no named Perl code exists (the next outer
                    // caller really is the eval itself).
                    String activeSubName = callerSubNameForCode(activeCode);
                    if (activeSubName != null && !activeSubName.startsWith("(eval")) {
                        subName = activeSubName;
                    }
                }
                if (subName == null && activeCode != null) {
                    subName = callerSubNameForCode(activeCode);
                    if (subName == null && !activeCode.explicitlyRenamed
                            && activeCode.packageName != null && !previousFrameIsEval) {
                        subName = normalizeCallerPackage(activeCode.packageName) + "::__ANON__";
                    }
                }

                if (activeCode != null && activeCode.isQuotedRegexCallback
                        && !previousFrameIsEval) {
                    // The interpreter may retain the package of an earlier qr//
                    // compiler wrapper in its formatted frame.  The callback is
                    // nevertheless an anonymous CV in the package where this
                    // regex was quoted, which the matcher records for the whole
                    // callback invocation.
                    String callbackPackage = PerlRuntime.current().executionState()
                            .activeRegexCallbackPackages.peek();
                    if (callbackPackage != null && !callbackPackage.isEmpty()) {
                        subName = normalizeCallerPackage(callbackPackage) + "::__ANON__";
                    }
                }
                
                // For the innermost frame (frame == 1 after skip), check currentSub first
                // to honor set_subname() which modifies RuntimeCode.subName at runtime
                if (subName == null && frame == 1 && currentSub != null && currentSub.type == RuntimeScalarType.CODE) {
                    RuntimeCode code = (RuntimeCode) currentSub.value;
                    if (code.subName != null && !code.subName.isEmpty()) {
                        String codePkg = code.packageName != null ? code.packageName : "main";
                        subName = codePkg + "::" + code.subName;
                    } else if (!code.explicitlyRenamed && code.packageName != null) {
                        // Anonymous sub: honor `local *PKG::__ANON__ = 'name'`
                        // by reading the package's *__ANON__ glob's nameOverride.
                        // See dev/modules/anon_sub_naming.md.
                        RuntimeGlob anonGlob = GlobalVariable.peekGlobalIO(
                                code.packageName + "::__ANON__");
                        if (anonGlob != null && anonGlob.nameOverride != null
                                && !anonGlob.nameOverride.isEmpty()) {
                            subName = qualifiedAnonName(code.packageName, anonGlob.nameOverride);
                        }
                    }
                }
                
                // Fall back to stack trace info
                if (subName == null && previousFrameSubName != null) {
                    subName = previousFrameSubName;
                }

                // In Perl, caller() always returns a defined subroutine name.
                // For anonymous code blocks (closures, callbacks), use __ANON__.
                if (subName == null || subName.isEmpty()) {
                    if (frame > 0 && frame - 1 < stackTraceSize) {
                        String prevPkg = stackTrace.get(frame - 1).getFirst();
                        subName = (prevPkg != null && !prevPkg.isEmpty() ? prevPkg : "main") + "::__ANON__";
                    } else {
                        // Compile-time and deferred special blocks can be the
                        // outermost formatted frame.  They have no previous
                        // frame from which to derive a CV name, but caller's
                        // package/file/line tuple is still valid.  Keep element
                        // 3 defined, as Perl does, using that frame's package.
                        subName = normalizeCallerPackage(pkg) + "::__ANON__";
                    }
                }

                if (subName != null && subName.endsWith("::__ANON__")
                        && previousFrameIsEval
                        && activeCode instanceof org.perlonjava.backend.bytecode.InterpretedCode) {
                    String activeSubName = callerSubNameForCode(activeCode);
                    if (activeSubName != null && activeSubName.endsWith("::__ANON__")) {
                        subName = activeSubName;
                    } else if (activeCode.subName == null && !activeCode.explicitlyRenamed
                            && activeCode.packageName != null) {
                        subName = normalizeCallerPackage(activeCode.packageName) + "::__ANON__";
                    }
                }

                // Honor `local *PKG::__ANON__ = 'name'` for any anonymous-sub
                // frame, not just the innermost one. After both fallbacks,
                // an anon frame ends up as "Pkg::__ANON__"; if the package's
                // *__ANON__ glob currently has a name override active, swap
                // it in. See dev/modules/anon_sub_naming.md.
                subName = applyAnonNameOverride(subName);
                if (currentFrameIsEvalString) {
                    subName = "(eval)";
                }
                String localizedAnonName = localizedAnonymousCallerName(activeCode);
                if (localizedAnonName != null && (subName.endsWith("::__ANON__")
                        || insideDieHandler && subName.equals("(eval)"))) {
                    subName = localizedAnonName;
                }
                subName = normalizeCallerSubName(subName);

                if (subName != null && !subName.isEmpty()) {
                    res.add(new RuntimeScalar(subName));  // subroutine
                } else {
                    res.add(RuntimeScalarCache.scalarUndef);
                }

                // Populate @DB::args when caller() is called from package DB
                // Carp.pm relies on this to get function arguments for stack traces
                //
                // Phase 2 (refcount_alignment_plan.md): populate with
                // setFromListAliased so @DB::args entries are aliases (non-counting
                // references). This matches Perl 5's semantics — @DB::args shares
                // SV slots with the caller's @_, not counted copies — and allows
                // user code like `push @kept, @DB::args` to create real counted
                // refs in @kept while the @DB::args slots remain aliases. Required
                // for DBIC's Devel::StackTrace-resurrection test (txn_scope_guard
                // test 18).
                RuntimeArray dbArgs = calledFromDB
                        ? GlobalVariable.getGlobalArray("DB::args") : null;
                if (calledFromDB) {
                    // Debugger arguments are borrowed slots, not an ordinary
                    // array assignment. Perl rejects a tie rather than calling
                    // its CLEAR/STORE methods while inspecting the stack.
                    if (dbArgs.type == RuntimeArray.TIED_ARRAY) {
                        throw new PerlCompilerException("Cannot set tied @DB::args");
                    }
                    if (DebugState.isDebugMode()) {
                        RuntimeArray frameArgs = DebugState.getArgsForFrame(frame);
                        if (frameArgs != null) {
                            frameArgs.clearStaleLocalArrayAliases();
                            dbArgs.setFromListAliased(new RuntimeList(frameArgs.elements));
                        } else {
                            dbArgs.setFromListAliased(new RuntimeList());
                        }
                    } else {
                        // Not in debug mode — use the pristineArgsStack snapshot
                        // (via getOriginalArgsAt) instead of the live argsStack, so
                        // that callees which do `shift(@_)` don't clear @DB::args
                        // out from under the caller. Perl preserves the invocation
                        // args here — critical for DBIC TxnScopeGuard double-DESTROY
                        // detection.
                        int dbArgsFrame = trackedArgsFrame;
                        if (currentFrameIsInterpreter
                                && (interpreterFrameBeforeVirtualEval
                                        || interpreterFrameBeforeEvalString)) {
                            // The interpreter's eval call site is represented
                            // as a separate Perl-visible frame in the caller
                            // trace, but it has no independent @_ snapshot.
                            // Select the enclosing invocation's arguments.
                            dbArgsFrame++;
                        }
                        RuntimeArray frameArgs = getOriginalArgsAt(dbArgsFrame);
                        RuntimeArray codeFrameArgs = getOriginalArgsForCode(activeCode);
                        // The formatted interpreter trace and active-code stack
                        // do not share a one-to-one depth mapping around eval
                        // callbacks. In that case the code-object lookup can
                        // select an adjacent frame; retain the caller-depth
                        // snapshot, whose indexing follows Perl's caller(N).
                        if (!currentFrameIsInterpreter && codeFrameArgs != null) {
                            frameArgs = codeFrameArgs;
                        }
                        if (currentFrameIsInterpreter) {
                            RuntimeArray namedFrameArgs = getOriginalArgsForCallerName(
                                    subName, trackedActiveCodeFrame);
                            if (namedFrameArgs != null) frameArgs = namedFrameArgs;
                        }
                        if (WarnDie.isInsideUnhandledDieHandler() && syntheticOwnSubFramesBefore > 0) {
                            RuntimeArray activeFrameArgs = getOriginalArgsAt(trackedActiveCodeFrame);
                            if (activeFrameArgs != null) {
                                frameArgs = activeFrameArgs;
                            }
                        } else if (frameArgs == null && WarnDie.isInsideUnhandledDieHandler()) {
                            frameArgs = getOriginalArgsAt(trackedActiveCodeFrame);
                        }
                        if (frameArgs != null) {
                            frameArgs.clearStaleLocalArrayAliases();
                            dbArgs.setFromListAliased(new RuntimeList(frameArgs.elements));
                        } else {
                            dbArgs.setFromListAliased(new RuntimeList());
                        }
                    }
                }

                // Add hasargs (element 4): whether @_ was freshly created for this call.
                // In Perl 5, this is 1 for func(args) and &func(args), but false/empty
                // for &func (no parens) which inherits the caller's @_.
                // We consult hasArgsStack which is pushed in the instance apply() methods:
                //   - apply(RuntimeArray, int) pushes false  (shared args / &func)
                //   - apply(String, RuntimeArray, int) pushes true  (fresh args / func())
                // Fall back to the name-based heuristic for frames outside our tracking
                // (e.g., top-level code, eval frames).
                boolean evalCallerFrame = subName != null
                        && (subName.equals("(eval)") || subName.endsWith("::(eval)"));
                int invocationFrame = callerFrameIncludingHiddenNativeFrames(trackedLogicalCodeFrame);
                Boolean hasArgsFromStack = (virtualEvalFrame && evalCallerFrame)
                        ? Boolean.FALSE : getHasArgsAt(invocationFrame);
                if (calledFromDB && (hasArgsFromStack == null || !hasArgsFromStack)
                        && previousFrameSubName != null
                        && previousFrameSubName.endsWith("::__ANON__")
                        && dbArgs != null && !dbArgs.elements.isEmpty()) {
                    // Java stack formatting can represent a glob-installed
                    // anonymous callback twice: once as its defining frame and
                    // again as the caller frame. @DB::args is still captured
                    // from that callback, but the second formatted frame is
                    // one slot beyond the callback's hasargs entry.
                    hasArgsFromStack = true;
                }
                if (WarnDie.isInsideUnhandledDieHandler() && syntheticOwnSubFramesBefore > 0) {
                    Boolean activeHasArgs = getHasArgsAt(trackedActiveCodeFrame);
                    if (activeHasArgs != null) {
                        hasArgsFromStack = activeHasArgs;
                    }
                } else if (hasArgsFromStack == null && WarnDie.isInsideUnhandledDieHandler()) {
                    hasArgsFromStack = getHasArgsAt(trackedActiveCodeFrame);
                }
                if (hasArgsFromStack != null) {
                    res.add(hasArgsFromStack ? RuntimeScalarCache.scalarTrue
                            : evalCallerFrame ? RuntimeScalarCache.scalarZero : RuntimeScalarCache.scalarUndef);
                } else {
                    // Fallback: assume hasargs=true for named subs, false for eval
                    boolean hasArgs = subName != null && !subName.isEmpty() && !evalCallerFrame;
                    res.add(hasArgs ? RuntimeScalarCache.scalarTrue
                            : evalCallerFrame ? RuntimeScalarCache.scalarZero : RuntimeScalarCache.scalarUndef);
                }

                // Add wantarray (element 5): undef for void, 0 for scalar, 1 for list.
                Integer frameCallContext = getCallContextAtCallerFrame(invocationFrame);
                if (WarnDie.isInsideUnhandledDieHandler() && syntheticOwnSubFramesBefore > 0) {
                    Integer activeCallContext = getCallContextAtCallerFrame(trackedActiveCodeFrame);
                    if (activeCallContext != null) {
                        frameCallContext = activeCallContext;
                    }
                } else if (frameCallContext == null && WarnDie.isInsideUnhandledDieHandler()) {
                    frameCallContext = getCallContextAtCallerFrame(trackedActiveCodeFrame);
                }
                res.add(callerWantarrayScalar(frameCallContext));

                String filename = frameInfo.get(1);
                // The eval frame reports its call site's file/line, while
                // element 6 belongs to the currently executing eval source.
                // Therefore `(eval)` is the authoritative marker here rather
                // than the reported filename (which can be the outer script).
                // Element 6 describes eval STRING frames only. Eval STRING's
                // implementation frame can sit immediately before the logical
                // `(eval)` caller frame; eval BLOCK frames share the same name
                // but have no such implementation frame of their own.
                boolean evalStringSourceFrame = !virtualEvalFrame
                        && (currentFrameIsEvalString
                        || subName != null && subName.startsWith("(eval")
                        && (isEvalStringImplementationFrame(frameInfo)
                        || frame > 0 && isEvalStringImplementationFrame(stackTrace.get(frame - 1))));
                String evalText = evalStringSourceFrame
                        ? activeEvalText(filename) : null;
                if (evalStringSourceFrame && evalText == null) {
                    evalText = currentActiveEvalText();
                }
                res.add(evalText != null ? new RuntimeScalar(evalText)
                        : RuntimeScalarCache.scalarUndef);

                // Add is_require (element 7): 1 if inside require/use, undef otherwise
                // We don't currently distinguish require from regular code
                res.add(RuntimeScalarCache.scalarUndef);

                // Add hints (element 8): Compile-time $^H value
                // Use per-call-site hints from callerHintsStack
                int callerHintsFrame = currentFrameIsInterpreter
                        ? originalFrame - countInterpreterVirtualEvalFramesBefore(
                                stackTrace, originalFrame)
                        : frame - 1;
                int hints = WarningBitsRegistry.getCallerHintsAtFrame(
                        callerFrameIncludingHiddenNativeFrames(callerHintsFrame));
                res.add(new RuntimeScalar(hints >= 0 ? hints : 0));

                // Add bitmask (element 9): Compile-time warnings bitmask
                // First try per-call-site bits from callerBitsStack (accurate per-statement)
                // frame is 1-based here (after skip increment), callerBitsStack is 0-based
                int warningBitsFrame = currentFrameIsInterpreter
                        ? originalFrame - countInterpreterVirtualEvalFramesBefore(stackTrace, originalFrame)
                        : frame - 1;
                String warningBits = interpreterVirtualEvalFrame && frameInfo.size() > 5
                        ? frameInfo.get(5)
                        : WarningBitsRegistry.getCallerBitsAtFrame(
                                callerFrameIncludingHiddenNativeFrames(warningBitsFrame));
                if (warningBits == null) {
                    // Fall back to per-class bits
                    if (frame < javaClassNames.size()) {
                        String className = javaClassNames.get(frame);
                        if (className != null) {
                            if (className.startsWith("interpreter_wbs:")) {
                                // Interpreter frame: bits are embedded in the token (no registry lookup).
                                String embedded = className.substring("interpreter_wbs:".length());
                                warningBits = embedded.isEmpty() ? null : embedded;
                            } else {
                                warningBits = WarningBitsRegistry.get(className);
                            }
                        }
                    }
                }
                if (warningBits != null) {
                    res.add(new RuntimeScalar(warningBits));
                } else {
                    res.add(RuntimeScalarCache.scalarUndef);
                }

                // Add hinthash (element 10): Compile-time %^H hash reference
                // Use the per-call-site hint hash registry to get the %^H snapshot
                // that was active when the calling code was compiled.
                // Falls back to the global %^H for compile-time calls (BEGIN blocks).
                java.util.Map<String, RuntimeScalar> callerHintHash = HintHashRegistry
                        .getCallerScalarHintHashAtFrame(callerFrameIncludingHiddenNativeFrames(frame - 1));
                if (callerHintHash != null) {
                    RuntimeHash snapshot = new RuntimeHash();
                    for (java.util.Map.Entry<String, RuntimeScalar> entry : callerHintHash.entrySet()) {
                        snapshot.elements.put(entry.getKey(), new RuntimeScalar(entry.getValue()));
                    }
                    res.add(snapshot.createReference());
                } else {
                    // Fallback: check global %^H (for compile-time calls in BEGIN blocks)
                    RuntimeHash hintHash = GlobalVariable.getGlobalHash(GlobalContext.encodeSpecialVar("H"));
                    if (!hintHash.elements.isEmpty()) {
                        RuntimeHash snapshot = new RuntimeHash();
                        snapshot.setFromList(hintHash.getList());
                        res.add(snapshot.createReference());
                    } else {
                        res.add(RuntimeScalarCache.scalarUndef);
                    }
                }
                } // end if (hasExplicitExpr)
            }
        } else if (frame >= stackTraceSize) {
            int trackedOriginalFrame = Math.max(0, originalFrame - countSyntheticOwnSubFramesBefore(stackTrace, stackTrace.size()));
            int activeCodeFrame = activeCodeFrameForCaller(
                    result.firstFrameFromInterpreter() ? originalFrame : trackedOriginalFrame);
            RuntimeCode activeCode = hasExplicitExpr
                    ? activeCodeAtCallerFrame(activeCodeFrame)
                    : null;
            if (activeCode != null
                    && activeCode instanceof org.perlonjava.backend.bytecode.InterpretedCode interpreted
                    && interpreted.sourceName != null
                    && interpreted.sourceName.startsWith("(eval ")
                    && PerlRuntime.current().executionState().insideDieHandler) {
                // For eval STRING, the first active interpreter code at this
                // caller depth is the temporary eval implementation itself.
                // That CV has no Perl caller level; advance to the enclosing
                // interpreted CV which the remapped stack trace omitted.
                activeCode = activeCodeAtCallerFrame(activeCodeFrame + 1);
            }
            String activeSubName = activeCode != null
                    ? applyAnonNameOverride(callerSubNameForCode(activeCode))
                    : null;
            boolean missingInterpreterDieFrame = activeCode != null
                    && activeCode != getMainCode()
                    && activeCode instanceof org.perlonjava.backend.bytecode.InterpretedCode
                    && frame == stackTraceSize + 1
                    && PerlRuntime.current().executionState().insideDieHandler;
            if (missingInterpreterDieFrame
                    && (activeSubName == null || activeSubName.isEmpty())) {
                activeSubName = normalizeCallerPackage(activeCode.packageName) + "::__ANON__";
            }
            if (activeCode != null && !calledFromDB
                    && (hasExplicitlyRenamedActiveCode() || missingInterpreterDieFrame)
                    && activeSubName != null && !activeSubName.isEmpty()) {
                String pkg = normalizeCallerPackage(activeCode.packageName);
                if (scalarContext) {
                    res.add(new RuntimeScalar(pkg));
                } else {
                    String activeFile = activeCode.cvStartFile != null
                            ? activeCode.cvStartFile : "";
                    int activeLine = activeCode.cvStartLine;
                    if (missingInterpreterDieFrame && stackTraceSize > 0) {
                        ArrayList<String> evalFrame = stackTrace.get(stackTraceSize - 1);
                        if (evalFrame.size() > 3 && "(eval)".equals(evalFrame.get(3))) {
                            // The omitted anonymous CV is called at the same
                            // source site as this remapped eval-string frame;
                            // its own start metadata may be synthetic here.
                            activeFile = evalFrame.get(1);
                            activeLine = Integer.parseInt(evalFrame.get(2));
                        }
                    }
                    res.add(new RuntimeScalar(pkg));
                    res.add(new RuntimeScalar(activeFile));
                    res.add(new RuntimeScalar(activeLine));
                    res.add(new RuntimeScalar(activeSubName));
                    Boolean hasArgsFromStack = getHasArgsAt(trackedOriginalFrame);
                    res.add(hasArgsFromStack != null && hasArgsFromStack
                            ? RuntimeScalarCache.scalarTrue
                            : RuntimeScalarCache.scalarUndef);
                    res.add(RuntimeScalarCache.scalarUndef);
                    res.add(RuntimeScalarCache.scalarUndef);
                    res.add(RuntimeScalarCache.scalarUndef);
                    int hints = WarningBitsRegistry.getCallerHintsAtFrame(frame - 1);
                    res.add(new RuntimeScalar(hints >= 0 ? hints : 0));
                    String warningBits = WarningBitsRegistry.getCallerBitsAtFrame(frame - 1);
                    res.add(warningBits != null
                            ? new RuntimeScalar(warningBits)
                            : RuntimeScalarCache.scalarUndef);
                    java.util.Map<String, RuntimeScalar> callerHintHash = HintHashRegistry.getCallerScalarHintHashAtFrame(frame - 1);
                    if (callerHintHash != null) {
                        RuntimeHash snapshot = new RuntimeHash();
                        for (java.util.Map.Entry<String, RuntimeScalar> entry : callerHintHash.entrySet()) {
                            snapshot.elements.put(entry.getKey(), new RuntimeScalar(entry.getValue()));
                        }
                        res.add(snapshot.createReference());
                    } else {
                        res.add(RuntimeScalarCache.scalarUndef);
                    }
                }
                return res;
            }
            // Fallback: check CallerStack for synthetic frames pushed during compile-time
            // operations (e.g., MODIFY_*_ATTRIBUTES called from Java).
            // The excess frames beyond the Java stack trace are served from CallerStack.
            // Skip entries already consumed by ExceptionFormatter to avoid duplicates.
            int callerStackFrame = frame - stackTraceSize + result.callerStackConsumed();
            CallerStack.CallerInfo info = CallerStack.peek(callerStackFrame);
            if (info != null) {
                String pkg = normalizeCallerPackage(info.packageName());
                if (scalarContext) {
                    res.add(new RuntimeScalar(pkg));
                } else {
                    res.add(new RuntimeScalar(pkg));
                    res.add(new RuntimeScalar(info.filename()));
                    res.add(new RuntimeScalar(info.line()));
                    if (hasExplicitExpr) {
                        String subName = activeSubName != null && !activeSubName.isEmpty()
                                ? activeSubName : pkg + "::__ANON__";
                        res.add(new RuntimeScalar(subName));
                        Boolean hasArgsFromStack = getHasArgsAt(trackedOriginalFrame);
                        res.add(hasArgsFromStack != null && hasArgsFromStack
                                ? RuntimeScalarCache.scalarTrue
                                : RuntimeScalarCache.scalarUndef);
                        res.add(callerWantarrayScalar(getCallContextAt(trackedOriginalFrame)));
                        res.add(RuntimeScalarCache.scalarUndef); // eval text
                        res.add(RuntimeScalarCache.scalarUndef); // is require
                        int hints = WarningBitsRegistry.getCallerHintsAtFrame(frame - 1);
                        res.add(new RuntimeScalar(hints >= 0 ? hints : 0));
                        String warningBits = WarningBitsRegistry.getCallerBitsAtFrame(frame - 1);
                        res.add(warningBits != null
                                ? new RuntimeScalar(warningBits)
                                : RuntimeScalarCache.scalarUndef);
                        java.util.Map<String, RuntimeScalar> callerHintHash =
                                HintHashRegistry.getCallerScalarHintHashAtFrame(frame - 1);
                        if (callerHintHash != null) {
                            RuntimeHash snapshot = new RuntimeHash();
                            for (java.util.Map.Entry<String, RuntimeScalar> entry : callerHintHash.entrySet()) {
                                snapshot.elements.put(entry.getKey(), new RuntimeScalar(entry.getValue()));
                            }
                            res.add(snapshot.createReference());
                        } else {
                            res.add(RuntimeScalarCache.scalarUndef);
                        }
                    }
                }
            }
        }
        return res;
    }

    private static String callerSubNameForCode(RuntimeCode code) {
        if (code != null && code.lexicalSubDisplayName
                && code.subName != null && !code.subName.isEmpty()) {
            return code.subName;
        }
        // Installing an anonymous CV in a named glob does not turn it into a
        // named subroutine in Perl.  Keep the stash slot name available for
        // method dispatch, but expose the anonymous identity through caller().
        if (code != null && code.installedViaAnonGlobAssign
                && !code.explicitlyRenamed && !code.explicitlyMaterializedGlob) {
            return normalizeCallerPackage(code.packageName) + "::__ANON__";
        }
        if (code == null || code.subName == null || code.subName.isEmpty()
                || code.subName.startsWith("(")) {
            if (code != null) {
                String registeredName = registeredCodeName(code);
                if (registeredName != null) {
                    return registeredName;
                }
            }
            return null;
        }
        if (code.hadStashRef && code.explicitlyMaterializedGlob && !code.explicitlyRenamed
                && GlobalVariable.findGlobalCodeRefName(code) == null) {
            // A CV whose name was captured from an explicitly materialized
            // glob can outlive its stash entry. Ordinary named CVs retain
            // their compiled sub name after deletion.
            return normalizeCallerPackage(code.packageName) + "::__ANON__";
        }
        if (code.subName.contains("::")) {
            return code.subName;
        }
        if (code.lexicalSubDisplayName) {
            return code.subName;
        }
        String pkg = normalizeCallerPackage(code.packageName);
        return pkg + "::" + code.subName;
    }

    private static RuntimeCode deletedStashCodeForCallerName(String callerName) {
        if (callerName == null || callerName.startsWith("(")
                || !callerName.contains("::")) {
            return null;
        }
        for (RuntimeCode active : activeCodeStack()) {
            String activeName = active.referenceOriginFqn;
            if (activeName == null && active.packageName != null && active.subName != null) {
                activeName = active.packageName + "::" + active.subName;
            }
            if (active.hadStashRef && active.explicitlyMaterializedGlob && !active.explicitlyRenamed
                    && callerName.equals(activeName)
                    && GlobalVariable.findGlobalCodeRefName(active) == null) {
                return active;
            }
        }
        return null;
    }

    /** Attach a lexical declaration's display name without installing a package CV. */
    public static RuntimeScalar setLexicalSubDisplayName(RuntimeScalar codeRef, String name) {
        if (codeRef != null && codeRef.value instanceof RuntimeCode code
                && name != null && !name.isEmpty()) {
            code.subName = name;
            code.lexicalSubDisplayName = true;
        }
        return codeRef;
    }

    /** Emits a parser-validated closure warning at the closure-creation boundary. */
    public static RuntimeScalar emitDeferredClosureWarning(RuntimeScalar codeRef,
            String warning, String location) {
        if (warning != null && !warning.isEmpty()) {
            WarnDie.warn(new RuntimeScalar(warning),
                    new RuntimeScalar(location == null ? "" : location));
        }
        return codeRef;
    }

    /** Raise a parser-proven constant-CV incompatibility when the CV is created. */
    public static RuntimeScalar throwDeferredConstantCvError(RuntimeScalar codeRef, String error) {
        if (error != null && !error.isEmpty()) {
            throw new PerlCompilerException(error);
        }
        return codeRef;
    }



    /** Marks a generated code reference as a parser-recognized constant CV. */
    public static RuntimeScalar setConstantCv(RuntimeScalar codeRef) {
        if (codeRef != null && codeRef.value instanceof RuntimeCode code) {
            code.isConstantCv = true;
        }
        return codeRef;
    }

    /**
     * Interpreter calls through imported or prototyped aliases may retain the
     * code object without retaining its declared subName.  Recover the Perl
     * name from the live symbol table before reporting an anonymous frame.
     */
    private static String registeredCodeName(RuntimeCode code) {
        long codeRefVersion = GlobalVariable.codeRefVersion();
        if (code.registeredCodeNameCacheVersion == codeRefVersion) {
            return code.registeredCodeNameCache;
        }
        // Anonymous callbacks have no stash slot to resolve. In particular,
        // event-loop callbacks commonly enter through an unnamed CODE scalar;
        // scanning every installed sub for a name on each callback adds work
        // to dispatch without changing the frame name (the caller supplies
        // the anonymous fallback when no registered name is found).
        if (!code.hadStashRef) {
            code.registeredCodeNameCache = null;
            code.registeredCodeNameCacheVersion = codeRefVersion;
            return null;
        }
        String packagePrefix = code.packageName == null || code.packageName.isEmpty()
                ? null : code.packageName + "::";
        String fallback = verifiedRegisteredCodeName(code, code.registeredCodeNameCache);
        if (fallback != null && (packagePrefix == null || fallback.startsWith(packagePrefix))) {
            code.registeredCodeNameCacheVersion = codeRefVersion;
            return fallback;
        }
        for (Map.Entry<String, RuntimeScalar> entry : GlobalVariable.globalCodeRefs.entrySet()) {
            RuntimeScalar value = entry.getValue();
            if (value == null || value.type != RuntimeScalarType.CODE || value.value != code) {
                continue;
            }
            String name = entry.getKey();
            if (packagePrefix != null && name.startsWith(packagePrefix)) {
                code.registeredCodeNameCache = name;
                code.registeredCodeNameCacheVersion = codeRefVersion;
                return name;
            }
            if (fallback == null) {
                fallback = name;
            }
        }
        code.registeredCodeNameCache = fallback;
        code.registeredCodeNameCacheVersion = codeRefVersion;
        return fallback;
    }

    private static String verifiedRegisteredCodeName(RuntimeCode code, String name) {
        if (name == null) return null;
        RuntimeScalar value = GlobalVariable.globalCodeRefs.get(name);
        if (value != null && value.type == RuntimeScalarType.CODE && value.value == code) {
            return name;
        }
        code.registeredCodeNameCache = null;
        return null;
    }

    /**
     * Exclude the current native provider frame from Perl caller metadata.
     * The provider's Java implementation must also live outside the source
     * stack formatter's Perl-module namespace.
     */
    public static RuntimeList withoutCurrentNativeCallerFrame(Supplier<RuntimeList> callback) {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        RuntimeCode code = state.activeCodeStack.peek();
        if (code == null) return callback.get();
        state.nativeFramesHiddenFromCaller.push(code);
        try {
            return callback.get();
        } finally {
            state.nativeFramesHiddenFromCaller.pop();
        }
    }

    private static int callerFrameIncludingHiddenNativeFrames(int logicalFrame) {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        if (logicalFrame < 0 || state.nativeFramesHiddenFromCaller.isEmpty()) return logicalFrame;

        RuntimeCode previous = null;
        int physicalFrame = 0;
        int visibleFrame = 0;
        for (RuntimeCode active : state.activeCodeStack) {
            if (isCompilerWrapperPair(active, previous)) continue;
            previous = active;
            if (!state.nativeFramesHiddenFromCaller.contains(active) && visibleFrame++ == logicalFrame) {
                return physicalFrame;
            }
            physicalFrame++;
        }
        return logicalFrame + physicalFrame - visibleFrame;
    }

    private static int activeCodeFrameForCaller(int originalFrame) {
        int activeFrame = originalFrame + (WarnDie.isInsideUnhandledDieHandler() ? 1 : 0);
        return callerFrameIncludingHiddenNativeFrames(activeFrame);
    }

    private static CallerStack.CallerInfo subUplevelCallSite(
            int logicalFrame, String sourceFile, int reportedLine) {
        if (isSubUplevelCallerActive()) {
            CallerStack.CallerInfo activeSite = activeCallerSiteAt(logicalFrame);
            if (activeSite != null && activeSite.filename() != null
                    && activeSite.line() > 0) return activeSite;

            // Some indirect calls leave no source location on the active
            // frame. If the adjacent anonymous CV begins at the stack trace's
            // reported line, Perl reports the line after that CV closes.
            RuntimeCode nextCode = activeCodeAtCallerFrame(logicalFrame + 1);
            if (nextCode != null
                    && (nextCode.subName == null || nextCode.subName.isBlank())
                    && sourceFile != null && sourceFile.equals(nextCode.cvStartFile)
                    && nextCode.cvStartLine == reportedLine) {
                CallerStack.CallerInfo anonymousEndSite =
                        activeAnonymousEndSiteAt(logicalFrame + 1);
                if (anonymousEndSite != null && anonymousEndSite.line() > 0) {
                    return anonymousEndSite;
                }
            }
        }
        return null;
    }

    private static CallerStack.CallerInfo activeAnonymousEndSiteAt(int logicalFrame) {
        if (logicalFrame < 0) return null;
        ExecutionRuntimeState executionState = PerlRuntime.current().executionState();
        Iterator<RuntimeCode> codeIterator = executionState.activeCodeStack.iterator();
        Iterator<CallerStack.CallerInfo> siteIterator = executionState.activeCodeCallSites.iterator();
        RuntimeCode previous = null;
        int logicalIndex = 0;
        while (codeIterator.hasNext() && siteIterator.hasNext()) {
            RuntimeCode active = codeIterator.next();
            siteIterator.next();
            if (isCompilerWrapperPair(active, previous)) continue;
            if (logicalIndex++ == logicalFrame) {
                if ((active.subName == null || active.subName.isBlank())
                        && active.cvEndFile != null && active.cvEndLine > 0) {
                    return new CallerStack.CallerInfo(
                            active.packageName, active.cvEndFile, active.cvEndLine);
                }
                return null;
            }
            previous = active;
        }
        return null;
    }

    private static boolean isSubUplevelCallerActive() {
        for (RuntimeCode active : activeCodeStack()) {
            if ("Sub::Uplevel".equals(active.packageName)
                    && "_uplevel_caller".equals(active.subName)) return true;
        }
        return false;
    }

    private static CallerStack.CallerInfo activeCallerSiteAt(int logicalFrame) {
        if (logicalFrame < 0) return null;
        ExecutionRuntimeState executionState = PerlRuntime.current().executionState();
        Iterator<RuntimeCode> codeIterator = executionState.activeCodeStack.iterator();
        Iterator<CallerStack.CallerInfo> siteIterator = executionState.activeCodeCallSites.iterator();
        RuntimeCode previous = null;
        int logicalIndex = 0;
        while (codeIterator.hasNext() && siteIterator.hasNext()) {
            RuntimeCode active = codeIterator.next();
            CallerStack.CallerInfo site = siteIterator.next();
            if (isCompilerWrapperPair(active, previous)) continue;
            if (logicalIndex++ == logicalFrame) {
                return site;
            }
            previous = active;
        }
        return null;
    }

    static int callerOperationTokenForTailCall() {
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        Iterator<RuntimeCode> codes = state.activeCodeStack.iterator();
        Iterator<CallerStack.CallerInfo> sites = state.activeCodeCallSites.iterator();
        RuntimeCode code = codes.hasNext() ? codes.next() : null;
        while (code != null && sites.hasNext()) {
            int token = sites.next().operationToken();
            if (token >= 0) return token;
            RuntimeCode outer = codes.hasNext() ? codes.next() : null;
            if (!isCompilerWrapperPair(outer, code)) return -1;
            code = outer;
        }
        return -1;
    }

    public record CallerOperations(RuntimeCode owner, int statement, int resume) {}

    /** Get the actual source call and continuation for a visible Perl frame. */
    public static CallerOperations callerOperations(int level) {
        if (level < 0) return null;
        ExecutionRuntimeState state = PerlRuntime.current().executionState();
        Iterator<RuntimeCode> codes = state.activeCodeStack.iterator();
        Iterator<CallerStack.CallerInfo> sites = state.activeCodeCallSites.iterator();
        RuntimeCode previous = null;
        int visible = -1;
        int operationToken = -1;
        while (codes.hasNext() && sites.hasNext()) {
            RuntimeCode code = codes.next();
            CallerStack.CallerInfo site = sites.next();
            if (isCompilerWrapperPair(code, previous)) {
                if (visible == level && operationToken < 0) operationToken = site.operationToken();
                continue;
            }
            previous = code;
            if (code.isBuiltin || code.isMapGrepBlock) continue;
            if (++visible == level) {
                operationToken = site.operationToken();
            } else if (visible == level + 1) {
                if (operationToken < 0 || code.cvOptree == null) return null;
                CvOptree.CallSite callSite = code.cvOptree.callSites().get(operationToken);
                if (callSite == null || callSite.entersub() == 0) return null;
                int next = code.cvOptree.operations().get(callSite.entersub() - 1).next();
                return new CallerOperations(code, callSite.statement(), next);
            }
        }
        return null;
    }

    private static boolean isExecutingBeginCallSite(int logicalFrame) {
        CallerStack.CallerInfo site = activeCallerSiteAt(logicalFrame);
        return site != null && SpecialBlockParser.isExecutingBeginCallSite(
                site.filename(), Integer.toString(site.line()));
    }

    private static CallerStack.CallerInfo activeCallerSiteForSubroutine(String subName) {
        ExecutionRuntimeState executionState = PerlRuntime.current().executionState();
        Iterator<RuntimeCode> codeIterator = executionState.activeCodeStack.iterator();
        Iterator<CallerStack.CallerInfo> siteIterator =
                executionState.activeCodeCallSites.iterator();
        RuntimeCode previous = null;
        int logicalFrame = 0;
        String callerPackage = null;
        while (codeIterator.hasNext() && siteIterator.hasNext()) {
            RuntimeCode active = codeIterator.next();
            CallerStack.CallerInfo site = siteIterator.next();
            if (isCompilerWrapperPair(active, previous)) continue;
            if (subName.equals(active.subName)) {
                if (site != null && site.filename() != null && site.line() > 0) {
                    return site;
                }
                callerPackage = getCallerPackageAtCallerFrame(logicalFrame);
                break;
            }
            logicalFrame++;
            previous = active;
        }
        if (callerPackage != null) {
            List<CallerStack.CallerInfo> callerSites = CallerStack.getStack();
            for (int i = callerSites.size() - 1; i >= 0; i--) {
                CallerStack.CallerInfo site = callerSites.get(i);
                if (callerPackage.equals(site.packageName())
                        && site.filename() != null && site.line() > 0) {
                    return site;
                }
            }
        }
        return null;
    }

    /**
     * Return the active code for a logical Perl caller frame.
     *
     * The interpreter can enter the same InterpretedCode through both the
     * compiler-supplied wrapper and the interpreted body.  That leaves
     * adjacent wrapper/body entries on activeCodeStack, even though Perl sees
     * one call frame. Collapse only confirmed wrapper/body pairs here so
     * recursive invocations of the same RuntimeCode remain distinct frames and
     * caller(N) remains expressed in Perl frames without changing the stack
     * used by lifetime tracking.
     */
    private static RuntimeCode activeCodeAtCallerFrame(int logicalFrame) {
        if (logicalFrame < 0) {
            return null;
        }
        RuntimeCode previous = null;
        int logicalIndex = 0;
        for (RuntimeCode active : activeCodeStack()) {
            if (isCompilerWrapperPair(active, previous)) {
                continue;
            }
            if (logicalIndex++ == logicalFrame) {
                return active;
            }
            previous = active;
        }
        return null;
    }

    private static boolean isAnonymousCallerCode(RuntimeCode code) {
        return code != null && (code.subName == null || code.subName.isEmpty()
                || "__ANON__".equals(code.subName));
    }

    private static boolean isCarpStackActive() {
        for (RuntimeCode active : activeCodeStack()) {
            if ("Carp".equals(active.packageName)) return true;
        }
        return false;
    }

    private static boolean isDestroyActiveOnStack() {
        for (RuntimeCode active : activeCodeStack()) {
            if ("DESTROY".equals(active.subName)) return true;
        }
        return false;
    }

    /**
     * Carp honors a caller package's @CARP_NOT list while walking through
     * wrappers. Keep that package visible to Carp even when the dynamic
     * call-site package tracker differs from the wrapper's source package.
     */
    private static boolean isCarpTrustedCallerPackage(String packageName) {
        if (packageName == null || packageName.isEmpty()) return false;
        for (RuntimeCode active : activeCodeStack()) {
            if (active.packageName == null || active.packageName.isEmpty()) continue;
            RuntimeArray carpNot = GlobalVariable.globalArrays.get(active.packageName + "::CARP_NOT");
            if (carpNot == null) continue;
            for (RuntimeScalar trustedPackage : carpNot.elements) {
                if (packageName.equals(trustedPackage.toString())) return true;
            }
        }
        return false;
    }

    /** Map a Perl-visible caller depth to the implementation stack depth. */
    private static int callerFrameIncludingRegexPseudoBlocks(int logicalFrame) {
        if (logicalFrame < 0) return logicalFrame;
        RuntimeCode previous = null;
        int physical = 0;
        int visible = 0;
        for (RuntimeCode active : activeCodeStack()) {
            if (isCompilerWrapperPair(active, previous)) {
                continue;
            }
            previous = active;
            if ((active.isRegexCallbackPseudoBlock && !active.isQuotedRegexCallback)
                    || active.isTryExpressionWrapper) {
                physical++;
                continue;
            }
            if (visible++ == logicalFrame) return physical;
            physical++;
        }
        return logicalFrame + (physical - visible);
    }

    public static RuntimeCode getActiveCodeAtCallerFrame(int logicalFrame) {
        return activeCodeAtCallerFrame(logicalFrame);
    }

    /**
     * Return the outermost runtime frame implementing one logical Perl caller.
     * Lvalue/interpreted subs can have an adjacent body + compiler-wrapper pair;
     * non-local returns must cross both before they have left the Perl sub.
     */
    public static RuntimeCode getOutermostActiveCodeAtCallerFrame(int logicalFrame) {
        if (logicalFrame < 0) return null;
        RuntimeCode previous = null;
        RuntimeCode candidate = null;
        int logicalIndex = -1;
        for (RuntimeCode active : activeCodeStack()) {
            boolean sameFrame = previous != null
                    && isCompilerWrapperPair(active, previous);
            if (!sameFrame) {
                logicalIndex++;
                if (logicalIndex > logicalFrame) break;
            }
            if (logicalIndex == logicalFrame) candidate = active;
            previous = active;
        }
        return candidate;
    }

    /**
     * Resolve a PadWalker caller level from inside its Perl wrapper.
     * Java builtins and map/grep block CVs are runtime implementation frames,
     * not Perl subroutine levels, and therefore must not shift LEVEL.
     */
    public static RuntimeCode getActiveCodeAtPadWalkerFrame(int level) {
        if (level < 0) return null;
        RuntimeCode previous = null;
        int logicalIndex = 0;
        for (RuntimeCode active : activeCodeStack()) {
            if (isCompilerWrapperPair(active, previous)) {
                continue;
            }
            previous = active;
            if (active.isBuiltin || active.isMapGrepBlock || isPadWalkerBridgeFrame(active)) continue;
            if (logicalIndex++ == level) return active;
        }
        return null;
    }

    /** Java bridge and Perl shim frames do not count as PadWalker caller levels. */
    private static boolean isPadWalkerBridgeFrame(RuntimeCode code) {
        if (code == null || code.packageName == null || code.subName == null) return false;
        if ("Internals".equals(code.packageName)) {
            return "jperl_peek_my".equals(code.subName)
                    || "jperl_peek_our".equals(code.subName)
                    || "jperl_var_name".equals(code.subName);
        }
        return "PadWalker".equals(code.packageName)
                && ("peek_my".equals(code.subName)
                || "peek_our".equals(code.subName)
                || "var_name".equals(code.subName));
    }

    private static boolean isCompilerWrapperPair(RuntimeCode left, RuntimeCode right) {
        if (left == null || right == null) return false;
        if ((left instanceof org.perlonjava.backend.bytecode.InterpretedCode)
                == (right instanceof org.perlonjava.backend.bytecode.InterpretedCode)) {
            return false;
        }
        if (!Objects.equals(left.packageName, right.packageName)
                || !Objects.equals(left.subName, right.subName)) {
            return false;
        }
        if (left.subName != null && !left.subName.isEmpty()) {
            return true;
        }
        return left.cvStartFile != null
                && Objects.equals(left.cvStartFile, right.cvStartFile)
                && left.cvStartLine > 0
                && left.cvStartLine == right.cvStartLine;
    }

    /** True when two adjacent active-code entries implement one Perl caller frame. */
    public static boolean isSameLogicalCallerFrame(RuntimeCode left, RuntimeCode right) {
        return isCompilerWrapperPair(left, right);
    }

    private static boolean isSyntheticOwnSubFrame(ArrayList<String> frame) {
        return frame.size() > 4 && "synthetic-own-sub".equals(frame.get(4));
    }

    private static boolean isVirtualEvalFrame(ArrayList<String> frame) {
        return frame.size() > 4
                && ("virtual-eval".equals(frame.get(4))
                || "required-file-eval".equals(frame.get(4))
                || "interpreter-virtual-eval".equals(frame.get(4)));
    }

    private static boolean isRequiredFileCallerFrame(ArrayList<String> frame) {
        return frame.size() > 4 && "required-file-eval".equals(frame.get(4));
    }

    /**
     * A sub compiled by eval STRING keeps the (eval N) source name. The
     * interpreter formats the eval body's own frame as (eval), and a sub
     * defined inside it with that sub's name (empty for an anonymous sub).
     * Only the former is the eval frame.
     */
    private static boolean isSubFrameInEvalString(ArrayList<String> frame) {
        String name = frame.size() > 3 ? frame.get(3) : null;
        return name != null && !name.startsWith("(");
    }

    private static boolean isEvalStringImplementationFrame(ArrayList<String> frame) {
        return frame.size() > 1
                && frame.get(1) != null && frame.get(1).startsWith("(eval ");
    }

    private record EvalFrameSource(String filename, String line) {}

    /**
     * A frame from an eval STRING names the temporary source ((eval N)), but
     * caller() inside __DIE__ reports the eval expression at its Perl call
     * site. Reuse the following Perl frame's location while retaining one
     * explicit (eval) level ahead of that caller. Keep the original eval
     * location for the handler's own caller entry.
     */
    private static Map<ArrayList<String>, EvalFrameSource> remapEvalStringFramesToCallSites(
            ArrayList<ArrayList<String>> stackTrace) {
        Map<ArrayList<String>, EvalFrameSource> evalFrameSources = new IdentityHashMap<>();
        for (int i = 0; i < stackTrace.size(); i++) {
            ArrayList<String> frame = stackTrace.get(i);
            if (!isEvalStringImplementationFrame(frame) || isSubFrameInEvalString(frame)) {
                continue;
            }
            int callSiteIndex = i + 1;
            while (callSiteIndex < stackTrace.size()
                    && isEvalStringImplementationFrame(stackTrace.get(callSiteIndex))
                    && !isSubFrameInEvalString(stackTrace.get(callSiteIndex))) {
                callSiteIndex++;
            }
            if (callSiteIndex >= stackTrace.size()) {
                stackTrace.subList(i, stackTrace.size()).clear();
                break;
            }
            ArrayList<String> callSite = stackTrace.get(callSiteIndex);
            if (callSite.size() < 3) {
                stackTrace.subList(i, callSiteIndex).clear();
                i--;
                continue;
            }
            evalFrameSources.put(frame, new EvalFrameSource(frame.get(1), frame.get(2)));
            frame.set(0, callSite.get(0));
            frame.set(1, callSite.get(1));
            frame.set(2, callSite.get(2));
            frame.set(3, "(eval)");
            // Keep the virtual-eval tag. caller() uses it to preserve the
            // explicit `(eval)` subroutine name when this implementation frame
            // has been remapped to its Perl call site, especially on the
            // interpreter backend where active-code frames otherwise supply
            // the enclosing named subroutine's name.
            if (callSiteIndex > i + 1) {
                stackTrace.subList(i + 1, callSiteIndex).clear();
            }
        }
        for (int i = 0; i + 1 < stackTrace.size(); i++) {
            ArrayList<String> frame = stackTrace.get(i);
            ArrayList<String> next = stackTrace.get(i + 1);
            if (frame.size() > 3 && next.size() > 3
                    && "(eval)".equals(frame.get(3)) && "(eval)".equals(next.get(3))
                    && Objects.equals(frame.get(1), next.get(1))
                    && Objects.equals(frame.get(2), next.get(2))) {
                stackTrace.remove(i + 1);
                i--;
            }
        }
        return evalFrameSources;
    }

    /** Place an eval outside the contiguous interpreted calls executing inside it. */
    private static int virtualEvalInsertAt(ArrayList<ArrayList<String>> stackTrace) {
        int index = 0;
        while (index < stackTrace.size()) {
            ArrayList<String> frame = stackTrace.get(index);
            if (frame.size() <= 4 || !"interpreter".equals(frame.get(4))) {
                break;
            }
            index++;
        }
        return index;
    }

    private static int syntheticOwnSubInsertAt(ArrayList<ArrayList<String>> stackTrace, ArrayList<String> syntheticFrame) {
        String syntheticPackage = syntheticFrame.isEmpty() ? null : syntheticFrame.get(0);
        String syntheticFile = syntheticFrame.size() > 1 ? syntheticFrame.get(1) : null;
        if (isRequiredFileCallerFrame(syntheticFrame)) {
            for (int i = stackTrace.size() - 1; i >= 0; i--) {
                ArrayList<String> frame = stackTrace.get(i);
                String framePackage = !frame.isEmpty() ? frame.get(0) : null;
                String frameFile = frame.size() > 1 ? frame.get(1) : null;
                if (Objects.equals(syntheticFile, frameFile)
                        && (Objects.equals(syntheticPackage, framePackage)
                        || syntheticPackage == null || syntheticPackage.isEmpty())) {
                    return i;
                }
            }
            for (int i = stackTrace.size() - 1; i >= 0; i--) {
                ArrayList<String> frame = stackTrace.get(i);
                String frameFile = frame.size() > 1 ? frame.get(1) : null;
                if (Objects.equals(syntheticFile, frameFile)) {
                    return i;
                }
            }
            return stackTrace.size();
        }
        for (int i = 0; i < stackTrace.size(); i++) {
            ArrayList<String> frame = stackTrace.get(i);
            String framePackage = !frame.isEmpty() ? frame.get(0) : null;
            String frameFile = frame.size() > 1 ? frame.get(1) : null;
            if (Objects.equals(syntheticFile, frameFile)
                    && (Objects.equals(syntheticPackage, framePackage)
                    || syntheticPackage == null || syntheticPackage.isEmpty())) {
                return i;
            }
        }
        for (int i = 0; i < stackTrace.size(); i++) {
            ArrayList<String> frame = stackTrace.get(i);
            String frameFile = frame.size() > 1 ? frame.get(1) : null;
            if (Objects.equals(syntheticFile, frameFile)) {
                return i;
            }
        }
        return stackTrace.size();
    }

    private static int countSyntheticOwnSubFramesBefore(ArrayList<ArrayList<String>> stackTrace, int frame) {
        int count = 0;
        int end = Math.min(frame, stackTrace.size());
        for (int i = 0; i < end; i++) {
            if (isSyntheticOwnSubFrame(stackTrace.get(i))) {
                count++;
            }
        }
        return count;
    }

    /** Virtual eval frames have no matching entry in the ordinary caller-bits stack. */
    private static int countInterpreterVirtualEvalFramesBefore(
            ArrayList<ArrayList<String>> stackTrace, int frame) {
        int count = 0;
        int end = Math.min(frame, stackTrace.size());
        for (int i = 0; i < end; i++) {
            ArrayList<String> candidate = stackTrace.get(i);
            if (candidate.size() > 4
                    && "interpreter-virtual-eval".equals(candidate.get(4))) {
                count++;
            }
        }
        return count;
    }

    private static boolean hasExplicitlyRenamedActiveCode() {
        for (RuntimeCode active : activeCodeStack()) {
            if (active.explicitlyRenamed) {
                return true;
            }
        }
        return false;
    }

    static String localizedAnonymousCallerName(RuntimeCode code) {
        if (!isAnonymousCallerCode(code) || code.explicitlyRenamed || code.packageName == null) {
            return null;
        }
        String anonymousName = code.packageName + "::__ANON__";
        String localizedName = applyAnonNameOverride(anonymousName);
        return anonymousName.equals(localizedName) ? null : localizedName;
    }

    private static String applyAnonNameOverride(String subName) {
        if (subName != null && subName.endsWith("::__ANON__")) {
            String anonPkg = subName.substring(0,
                    subName.length() - "::__ANON__".length());
            RuntimeGlob anonGlob = GlobalVariable.peekGlobalIO(
                    anonPkg + "::__ANON__");
            if (anonGlob != null && anonGlob.nameOverride != null
                    && !anonGlob.nameOverride.isEmpty()) {
                return qualifiedAnonName(anonPkg, anonGlob.nameOverride);
            }
        }
        return subName;
    }

    private static String qualifiedAnonName(String packageName, String override) {
        return override.contains("::") ? override : packageName + "::" + override;
    }

    private static String normalizeCallerPackage(String packageName) {
        if (packageName == null || packageName.isEmpty()) return "main";
        return NameNormalizer.isAnonymizedPackage(packageName)
                || GlobalVariable.isAnonymousStashPackage(packageName) ? "__ANON__" : packageName;
    }

    private static boolean isEvalClosureSandboxPackage(String packageName) {
        return packageName != null && packageName.matches("Eval::Closure::Sandbox_[0-9]+");
    }

    private static String normalizeCallerSubName(String subName) {
        if (subName == null) return null;
        if (subName.matches("eval\\s+['\"].*['\"]")) return "(eval)";
        int separator = subName.lastIndexOf("::");
        if (separator <= 0) return subName;
        String packageName = subName.substring(0, separator);
        return NameNormalizer.isAnonymizedPackage(packageName)
                || GlobalVariable.isAnonymousStashPackage(packageName)
                ? "__ANON__" + subName.substring(separator) : subName;
    }

    /**
     * Returns the appropriate error prefix for undefined subroutine errors.
     * For tail calls (goto &sub), returns "Goto u" so message is "Goto undefined...".
     * For regular calls, returns "U" so message is "Undefined...".
     */
    private static String gotoErrorPrefix(String subroutineName) {
        return "tailcall".equals(subroutineName) ? "Goto u" : "U";
    }

    private static String undefinedSubroutineMessage(String subroutineName, String fullSubName) {
        if ((fullSubName == null || fullSubName.isEmpty())
                && !"tailcall".equals(subroutineName)) {
            return "Undefined subroutine called";
        }
        String message = gotoErrorPrefix(subroutineName) + "ndefined subroutine &" + fullSubName;
        return "tailcall".equals(subroutineName) ? message : message + " called";
    }

    /** Build Perl's undefined-subroutine diagnostic for a cleared CV. */
    public static PerlCompilerException undefinedCodeReferenceException(
            RuntimeCode code, String subroutineName) {
        String fullSubName = code.referenceOriginFqn;
        if ((fullSubName == null || fullSubName.isEmpty())
                && code.packageName != null && code.subName != null) {
            fullSubName = code.packageName + "::" + code.subName;
        }
        return new PerlCompilerException(undefinedSubroutineMessage(subroutineName, fullSubName));
    }

    /**
     * Extracts Java class names from a Throwable's stack trace, parallel to
     * how ExceptionFormatter.formatException produces Perl frames.
     * This allows caller() to look up warning bits from WarningBitsRegistry.
     * <p>
     * For interpreter frames, warning bits are embedded directly in the entry
     * using the prefix {@code "interpreter_wbs:"} to avoid a global registry
     * lookup (which would grow unboundedly for repeated eval STRING calls).
     * JVM-compiled frames still use the full class name for registry lookup.
     *
     * @param t The Throwable containing the stack trace
     * @return List of class-name tokens, one per Perl frame in same order as formatException
     */
    private static java.util.ArrayList<String> extractJavaClassNames(StackTraceElement[] stack) {
        java.util.ArrayList<String> classNames = new java.util.ArrayList<>();
        java.util.HashSet<String> seenLocations = new java.util.HashSet<>();
        
        // Track interpreter frames similar to ExceptionFormatter
        var interpreterFrames = InterpreterState.getStack();
        int interpreterFrameIndex = 0;
        boolean addedFrameForCurrentLevel = false;
        
        for (var element : stack) {
            if (element.getClassName().equals("org.perlonjava.frontend.parser.StatementParser") &&
                    element.getMethodName().equals("parseUseDeclaration")) {
                // Use statement - no class name for warning bits lookup
                classNames.add(null);
            } else if (element.getClassName().equals("org.perlonjava.backend.bytecode.InterpretedCode") &&
                    element.getMethodName().equals("apply")) {
                // InterpretedCode.apply marks the END of a Perl call level
                if (addedFrameForCurrentLevel) {
                    interpreterFrameIndex++;
                    addedFrameForCurrentLevel = false;
                }
            } else if (element.getClassName().equals("org.perlonjava.backend.bytecode.BytecodeInterpreter") &&
                    element.getMethodName().equals("execute")) {
                // Keep this positional list aligned with ExceptionFormatter's
                // formatted frames. Inline eval BLOCK entries do not have a
                // matching Java execute() frame, so emit and consume them
                // before the ordinary frame represented by this execute().
                while (!addedFrameForCurrentLevel && interpreterFrameIndex < interpreterFrames.size()) {
                    var frame = interpreterFrames.get(interpreterFrameIndex);
                    if (frame != null && frame.code() != null) {
                        if (frame.virtualEvalFrame()) {
                            // Synthetic eval frames have no Java class whose
                            // registry entry can supply fallback warning bits.
                            // Keep the positional slot without making caller()
                            // classify the eval as an ordinary interpreter CV.
                            classNames.add(null);
                            interpreterFrameIndex++;
                        } else {
                            // For interpreter, embed the warning bits string directly in the
                            // entry using the "interpreter_wbs:" prefix.  This avoids a global
                            // registry lookup that would grow unboundedly for repeated eval STRING
                            // calls (ConcurrentHashMap.transfer was ~22 % of eval microbench time).
                            InterpretedCode interpCode = (InterpretedCode) frame.code();
                            String wbs = interpCode.warningBitsString;
                            classNames.add(wbs != null ? "interpreter_wbs:" + wbs : "interpreter_wbs:");
                            addedFrameForCurrentLevel = true;
                        }
                    } else {
                        interpreterFrameIndex++;
                    }
                }
            } else if (element.getClassName().contains("org.perlonjava.anon") ||
                    element.getClassName().contains("org.perlonjava.runtime.perlmodule")) {
                // JVM frame - use the actual class name for warning bits lookup
                // Use source location key to avoid duplicates (same logic as ExceptionFormatter)
                String locationKey = element.getFileName() + ":" + element.getLineNumber();
                if (!seenLocations.contains(locationKey)) {
                    seenLocations.add(locationKey);
                    classNames.add(element.getClassName());
                }
            }
        }
        
        return classNames;
    }

    // Method to apply (execute) a subroutine reference
    //
    // Iterative trampoline: all dispatch-chain cases (TIED_SCALAR, READONLY,
    // GLOB, STRING, overload, AUTOLOAD, TAILCALL from `goto &func`) loop
    // back to the top of this method instead of recursing, so long chains
    // of `goto &func` (common in Moo/DBIC/Sub::Defer) stay O(1) in Java
    // stack depth. Previously the tailcall path recursed into apply() which
    // grew the stack O(N) in the chain length and overflowed on large
    // DBIC test runs (t/60core.t, t/96_is_deteministic_value.t,
    // t/cdbi/68-inflate_has_a.t).
    public static RuntimeList apply(RuntimeScalar runtimeScalar, RuntimeArray a, int callContext) {
        return applyWithHintInheritance(runtimeScalar, a, callContext, false);
    }

    /** Execute an eval block with the caller's active lexical %^H snapshot. */
    public static RuntimeList applyEvalBlock(
            RuntimeScalar runtimeScalar, RuntimeArray a, int callContext) {
        return applyWithHintInheritance(runtimeScalar, a, callContext, true);
    }

    private static RuntimeList applyWithHintInheritance(
            RuntimeScalar runtimeScalar, RuntimeArray a, int callContext,
            boolean inheritCallerHintHash) {
        // Java/native callback entry points normally dispatch through this
        // static facade.  Bind before any warning/caller/cleanup facade is
        // consulted; binding only inside RuntimeCode.apply(instance) is too
        // late for a callback arriving on an otherwise unbound provider thread.
        if (runtimeScalar != null && runtimeScalar.type == RuntimeScalarType.CODE
                && runtimeScalar.value instanceof RuntimeCode callback
                && callback.boundRuntime != null
                && PerlRuntime.currentOrNull() != callback.boundRuntime) {
            try (PerlRuntime.Binding ignored = callback.boundRuntime.bind()) {
                return applyWithHintInheritance(
                        runtimeScalar, a, callContext, inheritCallerHintHash);
            }
        }
        // Keep debugger subroutine dispatch at the common invocation boundary.
        // Some named CVs use a JVM implementation while their callers use the
        // bytecode interpreter, so an interpreter-opcode-only hook misses them.
        RuntimeList debuggerResult = DebugHooks.dispatchSubroutine(runtimeScalar, a, callContext);
        if (debuggerResult != null) {
            return debuggerResult;
        }
        // NOTE: flush() was removed from here. Return values from nested calls
        // (e.g., receiver(coerce => quote_sub(...))) may have pending refCount
        // decrements from their scope exits. Flushing here would decrement them
        // to 0 and call clearWeakRefsTo before the callee captures them, breaking
        // weak ref tracking (Sub::Quote/Sub::Defer pattern). DESTROY still fires
        // at the next setLarge() or popAndFlush() — typically inside the callee.

        // Local copies that the trampoline can mutate across iterations.
        RuntimeScalar curScalar = runtimeScalar;
        RuntimeArray curArgs = a;
        boolean curArgsFromTailCall = false;
        TailCallArgumentOwners curTailCallArgumentOwners = null;

        while (true) {
        RuntimeScalar evalFilledLexicalForward = resolveEvalFilledLexicalForward(curScalar);
        if (evalFilledLexicalForward != null) {
            curScalar = evalFilledLexicalForward;
            continue;
        }
        // Handle tied scalars - fetch the underlying value first
        if (curScalar.type == RuntimeScalarType.TIED_SCALAR) {
            curScalar = curScalar.tiedFetch();
            continue;
        }
        if (curScalar.type == READONLY_SCALAR) {
            curScalar = (RuntimeScalar) curScalar.value;
            continue;
        }
        // Check if the type of this RuntimeScalar is CODE
        if (curScalar.type == RuntimeScalarType.CODE) {
            RuntimeCode code = (RuntimeCode) curScalar.value;

            // Check for closure prototype — calling one should die
            if (code.isClosurePrototype) {
                throw new PerlDieException(new RuntimeScalar("Closure prototype called"));
            }

            // CRITICAL: Run compilerSupplier BEFORE checking defined()
            // The compilerSupplier may replace curScalar.value with InterpretedCode
            if (code.compilerSupplier != null) {
                RuntimeList savedConstantValue = code.constantValue;
                java.util.List<String> savedAttributes = code.attributes;
                boolean savedIsClassMethod = code.isClassMethod;
                String savedDeclaringClass = code.declaringClass;
                String savedReferenceOriginFqn = code.referenceOriginFqn;
                code.compilerSupplier.get();
                // Reload code from curScalar.value in case it was replaced
                code = (RuntimeCode) curScalar.value;
                // Transfer fields that were set on the old code (e.g., by :const attribute)
                if (savedConstantValue != null && code.constantValue == null) {
                    code.constantValue = savedConstantValue;
                }
                restoreLazyAttributes(code, savedAttributes);
                if (savedIsClassMethod) {
                    code.isClassMethod = true;
                    code.declaringClass = savedDeclaringClass;
                }
                if (code.referenceOriginFqn == null) {
                    code.referenceOriginFqn = savedReferenceOriginFqn;
                }
            }

            // Check if it's an unfilled forward declaration (not defined)
            if (!code.defined()) {
                // Lazily generate CORE:: subroutine wrappers on first call
                if ("CORE".equals(code.packageName) && code.subName != null) {
                    boolean generated = CoreSubroutineGenerator.generateWrapper(code.subName);
                    if (generated) {
                        // Reload code after wrapper generation
                        curScalar = GlobalVariable.getGlobalCodeRef("CORE::" + code.subName);
                        code = (RuntimeCode) curScalar.value;
                        if (code.defined()) {
                            // Fall through to normal execution below
                        }
                    }
                }
            }
            RuntimeScalar lateResolved = resolveLateDefinedForwardCodeRef(curScalar, code);
            if (lateResolved != null) {
                curScalar = lateResolved;
                continue;
            }
            if (!code.defined()) {
                // Try to find AUTOLOAD for this subroutine
                String autoloadPackage = code.packageName;
                String autoloadSubName = code.subName;
                // A bodyless lexical CV can be made visible through a named
                // glob.  Its lexical identity remains useful for direct calls,
                // but a method dispatch through that glob must report the
                // named slot where the stub was found to AUTOLOAD.
                if (code.lexicalForwardGlobPlaceholder
                        && code.stashInstallPackage != null
                        && code.stashInstallSub != null) {
                    autoloadPackage = code.stashInstallPackage;
                    autoloadSubName = code.stashInstallSub;
                }
                String autoloadTargetName = autoloadPackage + "::" + autoloadSubName;
                if (autoloadPackage != null && autoloadSubName != null && !autoloadTargetName.isEmpty()) {
                    RuntimeScalar inheritedStubAutoload = findForwardStubInheritedAutoload(
                            code, autoloadPackage, autoloadTargetName);
                    if (inheritedStubAutoload != null) {
                        curScalar = inheritedStubAutoload;
                        continue;
                    }
                    // If this is an imported forward declaration, check AUTOLOAD in the source package FIRST
                    // This matches Perl semantics where imported subs resolve via the exporting package's AUTOLOAD
                    if (code.sourcePackage != null && !code.sourcePackage.equals(code.packageName)) {
                        String sourceAutoloadString = code.sourcePackage + "::AUTOLOAD";
                        RuntimeScalar sourceAutoload = GlobalVariable.getGlobalCodeRef(sourceAutoloadString);
                        if (isCodeDefined(sourceAutoload)) {
                            // Set $AUTOLOAD name to the original package function name
                            String sourceSubroutineName = code.sourcePackage + "::" + code.subName;
                            getGlobalVariable(sourceAutoloadString).set(sourceSubroutineName);
                            // Call AUTOLOAD from the source package (iterative)
                            curScalar = sourceAutoload;
                            continue;
                        }
                    }

                    // Then check if AUTOLOAD exists in the current package
                    String autoloadString = autoloadPackage + "::AUTOLOAD";
                    RuntimeScalar autoload = GlobalVariable.getGlobalCodeRef(autoloadString);
                    if (isCodeDefined(autoload)) {
                        // Set $AUTOLOAD — in the package where the AUTOLOAD sub
                        // was compiled, not in the package we looked it up from
                        // (see autoloadVarFor() for details).
                        getGlobalVariable(autoloadVarFor(autoload, autoloadPackage)).set(autoloadTargetName);
                        // Call AUTOLOAD (iterative — continue the outer dispatch
                        // loop rather than recursing into apply(), to avoid
                        // Java-stack growth on long AUTOLOAD chains).
                        curScalar = autoload;
                        continue;
                    }
                    // A bare call never dispatches through @ISA.  Perl still
                    // diagnoses the presence of an inherited AUTOLOAD
                    // specifically, rather than treating it as an ordinary
                    // missing subroutine.
                    RuntimeScalar inheritedAutoload = InheritanceResolver.findMethodInHierarchy(
                            "AUTOLOAD", autoloadPackage, null, 1, false);
                    if (isCodeDefined(inheritedAutoload)) {
                        throw new PerlCompilerException(
                                "Use of inherited AUTOLOAD for non-method "
                                        + autoloadTargetName + "() is no longer allowed");
                    }
                }
                if (PerlRuntime.current().executionState().tailCallTrampolineDepth > 0) {
                    throw new PerlCompilerException("Goto undefined subroutine &"
                            + code.packageName + "::" + code.subName);
                }
                String displayName = code.lexicalForwardGlobPlaceholder && code.subName != null
                        ? code.subName : code.referenceOriginFqn != null
                                ? code.referenceOriginFqn : autoloadTargetName;
                if (displayName == null || displayName.isEmpty()) {
                    throw new PerlCompilerException("Undefined subroutine called");
                }
                throw new PerlCompilerException("Undefined subroutine &" + displayName + " called");
            }
            String resolvedSubroutineName = code.packageName != null && code.subName != null
                    ? code.packageName + "::" + code.subName
                    : null;
            requireClassMethodInstance(code, curArgs);
            requireLvalueCallable(code, callContext, resolvedSubroutineName);
            int effectiveContext = effectiveCallContext(code, callContext);
            // Look up warning bits for the code's class and push to context stack
            // This enables FATAL warnings to work even at top-level (no caller frame)
            org.perlonjava.runtime.CompilationRuntimeState compilationState =
                    PerlRuntime.current().compilationState;
            int callerCallSiteHints = WarningBitsRegistry.getCallSiteHints(compilationState);
            String callerCallSiteWarningBits = WarningBitsRegistry.getCallSiteBits();
            String warningBits = getWarningBitsForCode(code, compilationState);
            if (warningBits != null) {
                WarningBitsRegistry.pushCurrent(warningBits, compilationState);
            }
            String savedRuntimeWarningBits = compilationState.runtimeWarningBits;
            compilationState.runtimeWarningBits = warningBits;
            Set<String> savedRuntimeDisabledWarnings =
                    compilationState.runtimeDisabledWarningCategories;
            compilationState.runtimeDisabledWarningCategories =
                    code.lexicalDisabledWarningCategories;
            RuntimeScalar warningScopeScalar = currentWarningScopeScalar(PerlRuntime.current());
            int savedRuntimeWarningScope = enterCalleeWarningScope(warningScopeScalar);
            // Save caller's call-site warning bits so caller()[9] can retrieve them
            WarningBitsRegistry.pushCallerBits(
                    compilationState,
                    callerDisabledWarningCategories(
                            compilationState,
                            savedRuntimeDisabledWarnings,
                            savedRuntimeWarningScope));
            // Save caller's $^H so caller()[8] can retrieve them
            WarningBitsRegistry.pushCallerHints(compilationState);
            // Save caller's call-site hint hash so caller()[10] can retrieve them
            int callerHintHashId = HintHashRegistry.getCallSiteHintHashId();
            HintHashRegistry.pushCallerHintHash(compilationState);
            if (inheritCallerHintHash) {
                HintHashRegistry.setCallSiteHintHashId(callerHintHashId);
            }
            org.perlonjava.runtime.FeatureFlagsRegistry.pushCallerFeatureFlags(compilationState);
            WarningBitsRegistry.setCompiledCallSiteHints(compilationState, code.lexicalHints);
            int cleanupMark = MyVarCleanupStack.pushMark();
            // Establish a function-scoped mortal boundary so that
            // statement-boundary flushAboveMark() inside this function
            // only processes entries from this scope, not entries from
            // the caller (e.g., bless mortal entries for method chain
            // temporaries like Foo->new()->method()).
            MortalList.pushMark();
            int temporaryRootDepth = MortalList.temporaryRootDepth();
            int foreachSourceOwnerDepth = MortalList.foreachSourceOwnerDepth();
            // Holds the tailcall target if the body returns one. Populated
            // inside the try block; after the finally runs we loop back
            // to the top of apply() instead of recursing, preventing
            // Java-stack growth on long `goto &func` chains.
            RuntimeScalar nextTailCode = null;
            RuntimeArray nextTailArgs = null;
            TailCallArgumentOwners nextTailArgumentOwners = null;
            boolean returnedTailCall = false;
            boolean flushAfterScopeExit = false;
            boolean cleanupArgsAfterCall = curArgsFromTailCall;
            RuntimeScalar codeRefForCall = curScalar;
            RuntimeArray argsForCall = curArgs;
            try {
                // Cast the value to RuntimeCode and call apply()
                RuntimeList result;
                if (curTailCallArgumentOwners == null) {
                    result = code.apply(argsForCall, callContext);
                } else {
                    ExecutionRuntimeState executionState =
                            PerlRuntime.current().executionState();
                    executionState.pendingTailCallArgumentOwners.push(
                            curTailCallArgumentOwners);
                    try {
                        result = code.apply(argsForCall, callContext);
                    } finally {
                        if (!executionState.pendingTailCallArgumentOwners.isEmpty()
                                && executionState.pendingTailCallArgumentOwners.peek()
                                        == curTailCallArgumentOwners) {
                            executionState.pendingTailCallArgumentOwners.pop();
                        }
                        curTailCallArgumentOwners.releaseRemaining();
                    }
                }
                if (code.isSortComparator && result instanceof RuntimeControlFlowList flow) {
                    if (flow.getControlFlowType() == ControlFlowType.TAILCALL
                            && flow.marker.tailCallFromSortComparator) {
                        throw sortTailCallError();
                    }
                    String message = flow.getControlFlowType() == ControlFlowType.GOTO
                            || flow.getControlFlowType() == ControlFlowType.TAILCALL
                            ? "Can't \"goto\" out of a pseudo block at "
                                    + flow.marker.fileName + " line " + flow.marker.lineNumber
                            : flow.marker.buildErrorMessage();
                    throw new PerlCompilerException(message + ".\n");
                }
                // Handle tail calls (goto &func).
                // JVM-generated bytecode has its own trampoline; this handles calls from Java code.
                if (result instanceof RuntimeControlFlowList cfList
                        && cfList.getControlFlowType() == ControlFlowType.TAILCALL) {
                    returnedTailCall = true;
                    ControlFlowMarker marker = cfList.marker;
                    nextTailCode = cfList.getTailCallCodeRef();
                    RuntimeArray tailArgs = cfList.getTailCallArgs();
                    nextTailArgs = tailArgs != null ? tailArgs : curArgs;
                    nextTailArgumentOwners = marker.argumentOwners;
                    // The external resolver retires ownedArgs itself after the
                    // replacement call. This internal trampoline transfers that
                    // cleanup into the argument-owner handoff so it survives until
                    // the next frame has adopted the argument cells.
                    if (marker.ownedArgs != null) {
                        if (nextTailArgumentOwners == null) {
                            nextTailArgumentOwners = new TailCallArgumentOwners(
                                    nextTailArgs, List.of());
                        }
                        nextTailArgumentOwners.attachOwnedArgs(marker.ownedArgs);
                    }
                    // Retire only deferred owners belonging to the source
                    // argument frame before its replacement runs.  The broad
                    // scope flush below deliberately cannot do this: it must
                    // leave caller-owned weak-schema aliases intact.
                    try {
                        MortalList.drainPendingTailCallArgs(
                                tailArgs, marker.argumentFrame, null);
                        MortalList.releaseLastOwnedTailCallArgs(tailArgs);
                    } finally {
                        // The consumed marker is transient control flow. It
                        // must not retain the abandoned @_ cells or pristine
                        // frame snapshot if a surrounding runtime root keeps
                        // the control-flow list alive briefly.
                        marker.clearTailCallHandoff();
                    }
                    // Fall through to finally; outer loop will re-enter apply()
                    // with the new code ref. We stay inside this apply()
                    // invocation, so enterCall/exitCall depth tracking is
                    // not re-entered (no inTailCallTrampoline bump needed).
                } else {
                    if (result instanceof RuntimeControlFlowList flow) {
                        if (flow.getControlFlowType() == ControlFlowType.GOTO
                                && DynamicVariableManager.isExecutingDefer()) {
                            throw new PerlCompilerException("Can't \"goto\" out of a \"defer\" block at "
                                    + flow.marker.fileName + " line " + flow.marker.lineNumber + ".\n");
                        }
                        if (code.classAdjustBlock) {
                            flow.markClassAdjustOrigin();
                        }
                        handleEscapingLoopControl(result, code.generatedClassConstructor,
                                code.classAdjustBlock);
                        ControlFlowType flowType = flow.getControlFlowType();
                        if (DynamicVariableManager.isExecutingDefer()
                                && (flowType == ControlFlowType.LAST
                                || flowType == ControlFlowType.NEXT
                                || flowType == ControlFlowType.REDO)) {
                            int line = flow.marker.fileName != null
                                    && flow.marker.fileName.startsWith("(eval ")
                                    ? 1 : flow.marker.lineNumber;
                            throw new PerlCompilerException("Can't \""
                                    + flowType.name().toLowerCase()
                                    + "\" out of a \"defer\" block at "
                                    + flow.marker.fileName + " line " + line + ".\n");
                        }
                        MyVarCleanupStack.unwindTo(cleanupMark);
                        // A non-local return still transfers its value through
                        // the enclosing call. Its mortals cannot be drained
                        // until that receiving boundary has acquired them.
                        if (flowType != ControlFlowType.RETURN) {
                            MortalList.flush();
                        }
                    }
                    // Mortal-ize blessed refs with refCount==0 in void-context calls.
                    // These are objects that were created but never stored in a named
                    // variable (e.g., discarded return values from constructors).
                    if (effectiveContext == RuntimeContextType.VOID) {
                        MortalList.mortalizeForVoidDiscard(result);
                        // Flush deferred DESTROY decrements from the sub's scope exit.
                        // Sub bodies use flush=false in emitScopeExitNullStores to protect
                        // return values on the stack, but in void context there is no return
                        // value to protect. Without this flush, DESTROY fires outside the
                        // caller's dynamic scope — e.g., after local $SIG{__WARN__} unwinds,
                        // causing Test::Warn to miss warnings from DESTROY.
                        MortalList.flushAboveMark();
                        MyVarCleanupStack.releaseOrTransferSocketOwnersOnReturn(
                                cleanupMark, result);
                        return result;
                    }
                    RuntimeList returned = coerceScalarCallResult(
                            result, effectiveContext, callContext, !isLvalueCode(code));
                    // A scalar result that carries no reference cannot be invalidated by
                    // draining this frame's deferred scope exits.  Do so before the
                    // caller evaluates the next part of its expression: Perl destroys
                    // a lexical such as `my $x = bless []` before `f(g())` enters f,
                    // even when g returns only a boolean derived from $x.
                    // Reference-valued results deliberately remain deferred until the
                    // caller has materialized them into their destination.
                    if (containsNoReference(returned)) {
                        flushAfterScopeExit = true;
                    }
                    MyVarCleanupStack.releaseOrTransferSocketOwnersOnReturn(
                            cleanupMark, returned);
                    return returned;
                }
            } catch (PerlNonLocalReturnException e) {
                // A non-local return exits this invocation even when it is
                // propagated to an enclosing subroutine. Retire this frame's
                // lexicals before deciding which boundary consumes the value.
                try {
                    MyVarCleanupStack.unwindTo(cleanupMark);
                } catch (RuntimeException | Error cleanupFailure) {
                    // The transfer stopped propagating because cleanup failed.
                    MortalList.restoreTemporaryRootDepth(temporaryRootDepth);
                    throw cleanupFailure;
                }
                if (e.targetCode != null && e.targetCode != code) {
                    throw e;
                }
                // Non-local return from map/grep block
                if (code.isMapGrepBlock || code.isTryExpressionWrapper) {
                    throw e;  // Propagate through nested map/grep blocks
                }
                // Consume at normal subroutine and eval-block boundaries.
                // Perl treats `return` inside eval { ... } as the eval value,
                // including when it originates from a nested map/grep block.
                try {
                    RuntimeList result = e.returnValue != null ? e.returnValue.getList() : new RuntimeList();
                    RuntimeList returned = coerceScalarCallResult(
                            result, effectiveContext, callContext, !isLvalueCode(code));
                    if (effectiveContext == RuntimeContextType.VOID) {
                        MortalList.mortalizeForVoidDiscard(returned);
                        flushAfterScopeExit = true;
                    } else if (containsNoReference(returned)) {
                        flushAfterScopeExit = true;
                    }
                    MyVarCleanupStack.releaseOrTransferSocketOwnersOnReturn(
                            cleanupMark, returned);
                    return returned;
                } finally {
                    // The matching frame has materialized the transfer into
                    // its outgoing return slots. Trim roots only after that
                    // ownership is established, before the frame's final flush.
                    MortalList.restoreTemporaryRootDepth(temporaryRootDepth);
                }
            } catch (RuntimeException e) {
                try {
                    e = WarnDie.maybeInvokeUnhandledDieHandler(e);
                    // On die: run scopeExitCleanup for my-variables whose normal
                    // SCOPE_EXIT_CLEANUP bytecodes were skipped by the exception.
                    // PerlExitException (exit()) is excluded — global destruction handles it.
                    if (!(e instanceof PerlExitException)
                            && !(e instanceof PerlThreadExitException)) {
                        MyVarCleanupStack.unwindTo(cleanupMark);
                        MortalList.flush();
                    }
                } finally {
                    // A generated return block can install a temporary root
                    // before lexical cleanup. If cleanup itself throws, its
                    // normal emitted pop is skipped; do not leak that root
                    // into the caller's later object-GC checks.
                    MortalList.restoreTemporaryRootDepth(temporaryRootDepth);
                }
                throw e;
            } finally {
                if (returnedTailCall) {
                    flushAfterScopeExit = true;
                }
                if (cleanupArgsAfterCall) {
                    cleanupTailCallArgs(argsForCall);
                    cleanupTailCallCodeRef(codeRefForCall);
                }
                if (flushAfterScopeExit) {
                    // Release the frame's lexical owners before processing the
                    // decrements they queued, so a stale registration cannot
                    // keep an explicitly returned capture alive.
                    MyVarCleanupStack.popMark(cleanupMark);
                    MortalList.flushAboveMark();
                    MortalList.popMark();
                } else {
                    // Entries added by ordinary scope exit fall to the caller.
                    MortalList.popMark();
                    MyVarCleanupStack.popMark(cleanupMark);
                }
                MortalList.restoreForeachSourceOwnerDepth(foreachSourceOwnerDepth);
                int restoredCallerHints = WarningBitsRegistry.getCallerHintsAtFrame(0);
                WarningBitsRegistry.setCallSiteHints(compilationState,
                        restoredCallerHints >= 0 ? restoredCallerHints : callerCallSiteHints);
                String restoredCallerBits = WarningBitsRegistry.getCallerBitsAtFrame(0);
                WarningBitsRegistry.setCallSiteBits(restoredCallerBits != null
                        ? restoredCallerBits : callerCallSiteWarningBits);
                HintHashRegistry.popCallerHintHash(compilationState);
                org.perlonjava.runtime.FeatureFlagsRegistry.popCallerFeatureFlags(compilationState);
                WarningBitsRegistry.popCallerHints(compilationState);
                WarningBitsRegistry.popCallerBits(compilationState);
                compilationState.runtimeWarningBits = savedRuntimeWarningBits;
                compilationState.runtimeDisabledWarningCategories = savedRuntimeDisabledWarnings;
                restoreCallerWarningScope(warningScopeScalar, savedRuntimeWarningScope);
                if (warningBits != null) {
                    WarningBitsRegistry.popCurrent(compilationState);
                }
                // eval BLOCK is compiled as an immediately-invoked anonymous sub
                // (sub { ... }->()) that captures outer lexicals, incrementing their
                // captureCount. Unlike a normal closure that may be stored and reused,
                // eval BLOCK executes once and is discarded. Release captures eagerly
                // so captureCount is decremented promptly, allowing scopeExitCleanup
                // to properly decrement refCount when the outer scope exits.
                // (eval STRING uses applyEval() which already does this.)
                if (code.isEvalBlock) {
                    code.releaseCaptures();
                }
            }
            // If we get here, the body returned a tailcall. Iterate
            // with the new code ref / args instead of recursing.
            curScalar = nextTailCode;
            curArgs = nextTailArgs;
            curArgsFromTailCall = true;
            curTailCallArgumentOwners = nextTailArgumentOwners;
            continue;
        }

        // Handle GLOB type - extract CODE slot from the glob
        if (curScalar.type == RuntimeScalarType.GLOB) {
            RuntimeGlob glob = (RuntimeGlob) curScalar.value;
            RuntimeScalar savedCode = glob.getSavedCodeSlot();
            if (savedCode != null) {
                curScalar = savedCode;
                continue;
            }
            if (glob.globName != null) {
                curScalar = GlobalVariable.getGlobalCodeRef(glob.globName);
                continue;
            } else if (glob.codeSlot != null) {
                curScalar = glob.codeSlot;
                continue;
            }
        }

        // Handle REFERENCE to GLOB (e.g., \*Foo) - dereference to get the glob, then extract CODE
        if ((curScalar.type == RuntimeScalarType.REFERENCE || curScalar.type == RuntimeScalarType.GLOBREFERENCE)
                && curScalar.value instanceof RuntimeGlob glob) {
            RuntimeScalar savedCode = glob.getSavedCodeSlot();
            if (savedCode != null) {
                curScalar = savedCode;
                continue;
            }
            if (glob.globName != null) {
                curScalar = GlobalVariable.getGlobalCodeRef(glob.globName);
                continue;
            } else if (glob.codeSlot != null) {
                curScalar = glob.codeSlot;
                continue;
            }
        }

        if (curScalar.type == STRING || curScalar.type == BYTE_STRING) {
            String varName = NameNormalizer.normalizeVariableName(
                    curScalar.toString(), getActiveSymbolicCallPackage());
            curScalar = GlobalVariable.getGlobalCodeRef(varName);
            continue;
        }

        RuntimeScalar overloadedCode = handleCodeOverload(curScalar);
        if (overloadedCode != null) {
            curScalar = overloadedCode;
            continue;
        }

        if (curScalar.type == RuntimeScalarType.UNDEF
                && curScalar.lexicalSubName != null
                && !curScalar.lexicalSubName.isEmpty()) {
            throw new PerlCompilerException("Undefined subroutine &"
                    + curScalar.lexicalSubName + " called");
        }

        // If the type is not CODE, throw an exception indicating an invalid state
        throw invalidCodeReference(curScalar);
        } // end while(true)
    }

    /** Interpreter entry for arguments staged as their expressions were evaluated. */
    public static RuntimeList apply(RuntimeScalar runtimeScalar,
                                    CallArguments args,
                                    int callContext) {
        try {
            return apply(runtimeScalar, args.toRuntimeArray(), callContext);
        } finally {
            args.finish();
        }
    }

    /** Marks a direct {@code @array} argument source before a generated call. */
    public static RuntimeBase markDirectArrayCallArgument(RuntimeBase argument) {
        if (argument instanceof RuntimeArray array) {
            array.markDirectCallArgument();
        } else if (argument instanceof RuntimeList list && list.elements.size() == 1
                && list.elements.getFirst() instanceof RuntimeArray array) {
            array.markDirectCallArgument();
        }
        return argument;
    }
    /** Warn when loop control crosses a subroutine boundary, as Perl does. */
    private static void warnOnEscapingLoopControl(RuntimeControlFlowList flow) {
        if (flow.suppressEscapingLoopControlWarning()) {
            return;
        }
        // The loop-control statement's own lexical warnings decide, as in Perl:
        // a lexical `no warnings 'exiting'` there suppresses the warning even
        // under -w.  Without any lexical warnings at that statement, $^W decides.
        if (WarningFlags.areWarningsForcedOff()) {
            return;
        }
        String warningBits = flow.warningBitsAtSite();
        boolean enabled = WarningFlags.areWarningsForcedOn();
        if (!enabled && !flow.exitingWarningDisabledAtSite()) {
            if (warningBits == null) {
                // The statement's bits were never installed at runtime (for example a
                // class ADJUST block run by the generated constructor), so there is no
                // site decision to make: keep the boundary check used before the site
                // was captured.
                enabled = Warnings.warningManager.isWarningEnabled("exiting");
            } else if (hasAnyWarningBitSet(warningBits)) {
                enabled = WarningFlags.isEnabledInBits(warningBits, "exiting");
            } else {
                enabled = Warnings.isWarnFlagSet();
            }
        }
        if (!enabled) {
            return;
        }
        String operation = flow.getControlFlowType().name().toLowerCase();
        String source = flow.marker.fileName;
        String scope = flow.marker.evalScope != null
                || (source != null && source.startsWith("(eval ")) ? "eval" : "subroutine";
        WarnDie.warn(new RuntimeScalar("Exiting " + scope + " via " + operation),
                new RuntimeScalar(" at " + flow.marker.fileName + " line "
                        + flow.marker.lineNumber));
    }

    private static boolean hasAnyWarningBitSet(String warningBits) {
        for (int i = 0; i < warningBits.length(); i++) {
            if (warningBits.charAt(i) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Error assigned to {@code $@} when loop control from eval cannot reach a loop. */
    public static String evalLoopControlError(ControlFlowMarker marker) {
        if (!DynamicVariableManager.isExecutingDefer()) {
            return marker.buildErrorMessage();
        }
        int line = marker.fileName != null && marker.fileName.startsWith("(eval ")
                ? 1 : marker.lineNumber;
        return "Can't \"" + marker.type.name().toLowerCase()
                + "\" out of a \"defer\" block at " + marker.fileName + " line " + line + ".\n";
    }

    public static RuntimeScalar markGeneratedClassConstructor(RuntimeScalar codeRef) {
        if (codeRef != null && codeRef.value instanceof RuntimeCode code) {
            code.generatedClassConstructor = true;
        }
        return codeRef;
    }

    public static RuntimeScalar markClassAdjustBlock(RuntimeScalar codeRef) {
        if (codeRef != null && codeRef.value instanceof RuntimeCode code) {
            code.classAdjustBlock = true;
        }
        return codeRef;
    }

    /**
     * Apply the subroutine-boundary semantics for loop control that escaped a
     * called subroutine.  A generated class constructor is a hard boundary:
     * its field initializers and ADJUST blocks must not target the caller's
     * loop.  ADJUST already emitted the exiting-subroutine warning, so carry
     * that provenance to avoid issuing it a second time at the constructor.
     */
    public static RuntimeList handleEscapingLoopControl(
            RuntimeList result, boolean generatedConstructor, boolean classAdjust) {
        if (!(result instanceof RuntimeControlFlowList flow)) {
            return result;
        }
        ControlFlowType type = flow.getControlFlowType();
        if (type != ControlFlowType.LAST && type != ControlFlowType.NEXT
                && type != ControlFlowType.REDO) {
            return result;
        }
        // `break` is a switch-only control marker. Its subroutine form is
        // intentionally non-local, like the `CORE::break` code reference;
        // it must reach the enclosing given/when dispatcher without the
        // ordinary loop-control escape warning or constructor boundary.
        if (flow.isSwitchControl()) {
            return result;
        }
        if (classAdjust) {
            flow.markClassAdjustOrigin();
        }
        if (!generatedConstructor || !flow.hasClassAdjustOrigin()) {
            warnOnEscapingLoopControl(flow);
        }
        if (generatedConstructor) {
            String message = flow.marker.buildErrorMessage();
            if (!message.endsWith(".")) {
                message += ".";
            }
            throw new PerlCompilerException(message + "\n");
        }
        return result;
    }

    /** Execute a CORE::evalbytes code reference using the active caller's lexical hints. */
    public static RuntimeList evalbytesCodeReference(RuntimeScalar code, RuntimeArray args,
                                                      int callContext) {
        rejectTaintedEval(code);
        ScalarUtils.assertBytes(code);

        RuntimeCode caller = getActiveCodeAt(1);
        ScopedSymbolTable currentScope = getCurrentScope();
        ScopedSymbolTable evalScope = currentScope == null
                ? new ScopedSymbolTable() : currentScope.snapShot();
        if (caller != null && caller.packageName != null) {
            evalScope.setCurrentPackage(caller.packageName, false);
        }
        if (!evalScope.strictOptionsStack.isEmpty()) {
            int lexicalHints = WarningBitsRegistry.getCallerLexicalHintsAtFrame(0);
            if (lexicalHints < 0) {
                lexicalHints = WarningBitsRegistry.getCallerHintsAtFrame(0);
            }
            evalScope.strictOptionsStack.set(evalScope.strictOptionsStack.size() - 1,
                    lexicalHints);
        }
        if (!evalScope.featureFlagsStack.isEmpty()) {
            evalScope.featureFlagsStack.set(evalScope.featureFlagsStack.size() - 1,
                    org.perlonjava.runtime.FeatureFlagsRegistry
                            .getCallerFeatureFlagsAtFrame(0));
        }

        CompilerOptions options = new CompilerOptions();
        options.fileName = caller != null && caller.cvStartFile != null
                ? caller.cvStartFile : "(evalbytes)";
        options.isEvalbytes = true;
        options.useInterpreter = true;
        EmitterContext evalContext = new EmitterContext(
                null, evalScope, null, null, callContext, true,
                new ErrorMessageUtil(options.fileName, List.of()), options,
                new RuntimeArray());
        evalContext.capturedEnv = new String[0];
        evalContext.isEvalbytes = true;
        String evalTag = "coreEvalbytes" + CORE_EVALBYTES_TAGS.incrementAndGet();
        putEvalContext(evalTag, evalContext);
        int callerHintHashId = HintHashRegistry.getCallerHintHashIdAtFrame(0);
        HintHashRegistry.setCallSiteHintHashId(callerHintHashId);
        try {
            return evalStringWithInterpreter(code, evalTag, new Object[0], args, callContext);
        } catch (Throwable failure) {
            WarnDie.catchEval(failure);
            return RuntimeContextType.isListLike(callContext)
                    ? new RuntimeList() : new RuntimeList(new RuntimeScalar());
        } finally {
            removeEvalContext(evalTag);
        }
    }

    // Method to apply (execute) a subroutine reference for eval/evalbytes.
    // Eval STRING must allow next/last/redo to propagate to the enclosing scope.
    // The caller is responsible for handling RuntimeControlFlowList markers.
    public static RuntimeList applyEval(RuntimeScalar runtimeScalar, RuntimeArray a, int callContext) {
        incrementEvalDepthForCode(runtimeScalar != null && runtimeScalar.type == RuntimeScalarType.CODE
                && runtimeScalar.value instanceof RuntimeCode code ? code : null);
        try {
            RuntimeList result = apply(runtimeScalar, a, callContext);
            result = resolveTailCalls(result, callContext);
            if (DynamicVariableManager.isExecutingDefer()
                    && result instanceof RuntimeControlFlowList flow
                    && (flow.getControlFlowType() == ControlFlowType.LAST
                    || flow.getControlFlowType() == ControlFlowType.NEXT
                    || flow.getControlFlowType() == ControlFlowType.REDO)) {
                int line = flow.marker.fileName != null
                        && flow.marker.fileName.startsWith("(eval ")
                        ? 1 : flow.marker.lineNumber;
                throw new PerlCompilerException("Can't \""
                        + flow.getControlFlowType().name().toLowerCase()
                        + "\" out of a \"defer\" block at "
                        + flow.marker.fileName + " line " + line + ".\n");
            }
            // Perl clears $@ on successful eval (even if nested evals previously set it).
            GlobalVariable.setGlobalVariable("main::@", "");
            return result;
        } catch (PerlNonLocalReturnException e) {
            // Non-local return from map/grep inside eval STRING - propagate, don't catch
            throw e;
        } catch (Throwable t) {
            // Perl eval catches exceptions; set $@ and return undef / empty list.
            WarnDie.catchEval(t);

            // If $@ is set and $^P flags require source retention, we may need to retain lines
            // for runtime errors (e.g., BEGIN/UNITCHECK die) where storeSourceLines wasn't called.
            // Try to extract the eval string from the codeRef if available
            String evalString = null;
            String filename = null;
            if (runtimeScalar.type == RuntimeScalarType.CODE) {
                RuntimeCode code = (RuntimeCode) runtimeScalar.value;
                // Use the evalString if it was captured in the codeRef
                // Note: This is a best-effort fallback; the primary path is evalStringHelper
                if (code.packageName != null && code.packageName.startsWith("(eval")) {
                    filename = code.packageName;
                    // We cannot reconstruct the exact eval string here, so skip retention
                }
            }

            if (RuntimeContextType.isListLike(callContext)) {
                return new RuntimeList();
            }
            return new RuntimeList(new RuntimeScalar());
        } finally {
            decrementEvalDepth();
            // Release captured variable references from the eval's code object.
            // After eval STRING finishes executing, its captures are no longer needed.
            if (runtimeScalar != null && runtimeScalar.type == RuntimeScalarType.CODE
                    && runtimeScalar.value instanceof RuntimeCode code) {
                code.releaseCaptures();
                code.releasePadConstantOwners();
            }
        }
    }

    private static RuntimeScalar handleCodeOverload(RuntimeScalar runtimeScalar) {
        // Check if object is eligible for overloading
        int blessId = blessedId(runtimeScalar);
        if (blessId < 0) {
            // Prepare overload context and check if object is eligible for overloading
            OverloadContext ctx = OverloadContext.prepare(blessId);
            if (ctx != null) {
                // Try overload method
                RuntimeScalar result = ctx.tryOverload("(&{}", new RuntimeArray(
                        runtimeScalar, RuntimeScalarCache.scalarUndef, RuntimeScalarCache.scalarFalse));
                // If the subroutine returns the object itself then it will not be called again
                if (result != null && (result.type == RuntimeScalarType.CODE
                        || (result != runtimeScalar && result.value != runtimeScalar.value))) {
                    return result;
                }
            }
        }
        return null;
    }

    /**
     * Gets the warning bits string for a RuntimeCode.
     * For InterpretedCode, uses the stored warningBitsString field.
     * For JVM-compiled code, looks up in WarningBitsRegistry by class name.
     *
     * @param code The RuntimeCode to get warning bits for
     * @return The warning bits string, or null if not available
     */
    public static String getWarningBitsForCode(RuntimeCode code) {
        return getWarningBitsForCode(code, PerlRuntime.current().compilationState);
    }

    private static String getWarningBitsForCode(
            RuntimeCode code,
            org.perlonjava.runtime.CompilationRuntimeState compilationState) {
        // For InterpretedCode, use the stored field directly
        if (code instanceof org.perlonjava.backend.bytecode.InterpretedCode interpCode) {
            return interpCode.warningBitsString;
        }
        
        // For JVM-compiled code, look up by class name in the registry
        // The methodHandle's class is the generated class that has WARNING_BITS field
        if (code.methodHandle != null) {
            // Get the declaring class of the method handle
            try {
                // The type contains the declaring class as the first parameter type for instance methods
                // For our generated apply methods, we use the class that was loaded
                Class<?> codeClass = code.methodHandle.type().parameterType(0);
                return warningBitsForClass(code, codeClass, compilationState);
            } catch (Exception e) {
                // If we can't get the class name, fall back to null
                return null;
            }
        }

        // Lazily compiled named subs keep their stable RuntimeCode placeholder
        // and install the materialized implementation into subroutine/codeObject.
        // The interpreter implementation owns its warning string directly.
        if (code.subroutine instanceof org.perlonjava.backend.bytecode.InterpretedCode interpCode) {
            return interpCode.warningBitsString;
        }
        if (code.codeObject instanceof org.perlonjava.backend.bytecode.InterpretedCode interpCode) {
            return interpCode.warningBitsString;
        }

        // A generated JVM implementation has no placeholder methodHandle even
        // though its class registered the authoritative definition-time bits.
        if (code.codeObject != null) {
            return warningBitsForClass(code, code.codeObject.getClass(), compilationState);
        }
        
        return null;
    }

    private static String warningBitsForClass(
            RuntimeCode code, Class<?> codeClass,
            org.perlonjava.runtime.CompilationRuntimeState compilationState) {
        WarningBitsCache cached = code.warningBitsCache;
        if (cached != null && cached.codeClass() == codeClass
                && (cached.bits() != null
                    || (cached.state() == compilationState
                        && cached.version() == compilationState.warningBitsByClassVersion))) {
            return cached.bits();
        }
        // Read the version first: a registration racing with this lookup then
        // leaves a stale version behind and the miss is retried.
        int version = compilationState.warningBitsByClassVersion;
        String bits = compilationState.warningBitsByClass.get(codeClass.getName());
        // Class-local warning bits are immutable for the lifetime of generated
        // code. A generated class can register its bits lazily during first
        // invocation, so a miss is reused only until the registry changes.
        code.warningBitsCache = new WarningBitsCache(codeClass, bits, compilationState, version);
        return bits;
    }

    /**
     * Return the fresh scalar result for a compiler-proven captured-integer
     * addition closure, or {@code null} when the ordinary Perl call boundary
     * is required. Cached capture cells are guarded by the live capture-map
     * identity and revision so PadWalker rebinding falls back to fresh lookup.
     */
    public static RuntimeScalar tryDirectLeafIntegerAddition(RuntimeScalar runtimeScalar) {
        if (runtimeScalar == null || runtimeScalar.type != RuntimeScalarType.CODE
                || !(runtimeScalar.value instanceof RuntimeCode code)
                || !code.directLeafIntegerAddition || code.subroutine == null
                || DebugState.isDebugMode() || isLvalueCode(code)
                || code.directLeafIntegerAdditionCaptureNames == null
                || code.closedOverVariables == null) return null;

        Map<String, RuntimeBase> captureMap = code.closedOverVariables;
        long captureVersion = code.closedOverVariablesVersion;
        if ((captureVersion & 1L) != 0) return null;
        DirectLeafIntegerAdditionCaptureCache cache =
                code.directLeafIntegerAdditionCaptureCache;
        RuntimeScalar[] captures;
        if (cache != null && cache.owner() == captureMap && cache.version() == captureVersion) {
            captures = cache.cells();
        } else {
            captures = new RuntimeScalar[code.directLeafIntegerAdditionCaptureNames.length];
            for (int i = 0; i < captures.length; i++) {
                RuntimeBase value = captureMap.get(code.directLeafIntegerAdditionCaptureNames[i]);
                if (!(value instanceof RuntimeScalar scalar)) return null;
                captures[i] = scalar;
            }
            if (captureMap != code.closedOverVariables
                    || captureVersion != code.closedOverVariablesVersion) return null;
            cache = new DirectLeafIntegerAdditionCaptureCache(
                    captureMap, captureVersion, captures);
            code.directLeafIntegerAdditionCaptureCache = cache;
        }

        if (captureMap != code.closedOverVariables
                || captureVersion != code.closedOverVariablesVersion) return null;
        for (RuntimeScalar scalar : captures) {
            if (scalar.type != INTEGER || RuntimeScalar.isWideIntegerValue(scalar.value)
                    || scalar.tainted || scalar.blessId != 0) return null;
        }
        try {
            long sum = captures[0].getLong();
            for (int i = 1; i < captures.length; i++) sum = Math.addExact(sum, captures[i].getLong());
            if (captureMap != code.closedOverVariables
                    || captureVersion != code.closedOverVariablesVersion) return null;
            return new RuntimeScalar(sum);
        } catch (ArithmeticException overflow) {
            return null;
        }
    }

    // Method to apply (execute) a subroutine reference using native array for parameters
    private static RuntimeList applyDirectCallWithStagedArguments(
            RuntimeScalar runtimeScalar, String subroutineName,
            CallArguments stagedArguments, int callContext) {
        try {
            stagedArguments.deferredTarget = null;
            if (!"tailcall".equals(subroutineName) && runtimeScalar != null
                    && runtimeScalar.type == RuntimeScalarType.CODE
                    && runtimeScalar.value instanceof RuntimeCode code
                    && code.compilerSupplier == null && code.codeObject != null
                    && code.codeObject.getClass().getClassLoader()
                            instanceof org.perlonjava.backend.jvm.CustomClassLoader
                    && !code.isBuiltin && !code.isMapGrepBlock && !code.isEvalBlock
                    && !code.isClassMethod && !code.isClosurePrototype
                    && code.constantValue == null && code.signatureNamedParams.isEmpty()
                    && !"%".equals(code.signatureSlurpySigil)
                    && (code.boundRuntime == null || code.boundRuntime == PerlRuntime.current())
                    && !DebugState.isDebugMode() && stagedArguments.hasPlainScalarArguments()) {
                stagedArguments.deferredTarget = code;
            }
            // Preserve argument-alias side effects before the apply path
            // rechecks the direct-call target.
            if (stagedArguments.deferredTarget == null) stagedArguments.toRuntimeArray();
            return apply(runtimeScalar, subroutineName,
                    (RuntimeBase) stagedArguments, callContext);
        } finally {
            stagedArguments.finish();
        }
    }

    /** Compatibility entry for callers which already evaluated a native argument array. */
    public static RuntimeList applyAtLocation(RuntimeScalar runtimeScalar, String subroutineName,
                                              RuntimeBase[] args, int callContext,
                                              String callerPackage, String callerFile,
                                              int callerLine) {
        return applyAtLocation(runtimeScalar, subroutineName, args, callContext,
                callerPackage, callerFile, callerLine, PerlRuntime.current().executionState());
    }

    public static RuntimeList applyAtLocation(RuntimeScalar runtimeScalar, String subroutineName,
                                              RuntimeBase[] args, int callContext,
                                              String callerPackage, String callerFile,
                                              int callerLine, ExecutionRuntimeState executionState) {
        return applyAtLocation(runtimeScalar, subroutineName, args, callContext,
                callerPackage, callerFile, callerLine, -1, executionState);
    }

    public static RuntimeList applyAtLocation(RuntimeScalar runtimeScalar, String subroutineName,
                                              RuntimeBase[] args, int callContext,
                                              String callerPackage, String callerFile,
                                              int callerLine, int operationToken,
                                              ExecutionRuntimeState executionState) {
        CallArguments stagedArguments = args.length == 0
                ? executionState.recycledEmptyCallArguments : null;
        if (stagedArguments == null) {
            stagedArguments = newCallArguments(args.length, executionState);
        } else {
            executionState.recycledEmptyCallArguments = null;
            stagedArguments.restartEmpty();
        }
        boolean completed = false;
        try {
            for (RuntimeBase arg : args) {
                stagedArguments.add(arg);
            }
            RuntimeList result = applyAtLocation(runtimeScalar, subroutineName, stagedArguments,
                    callContext, callerPackage, callerFile, callerLine, operationToken, executionState);
            completed = true;
            return result;
        } finally {
            stagedArguments.finish();
            if (completed && args.length == 0 && executionState.recycledEmptyCallArguments == null) {
                executionState.recycledEmptyCallArguments = stagedArguments;
            }
        }
    }

    /** Invoke a generated direct call while retaining its Perl source callsite. */
    public static RuntimeList applyAtLocation(RuntimeScalar runtimeScalar, String subroutineName,
                                              CallArguments args, int callContext,
                                              String callerPackage, String callerFile,
                                              int callerLine) {
        return applyAtLocation(runtimeScalar, subroutineName, args, callContext,
                callerPackage, callerFile, callerLine, PerlRuntime.current().executionState());
    }

    public static RuntimeList applyAtLocation(RuntimeScalar runtimeScalar, String subroutineName,
                                              CallArguments args, int callContext,
                                              String callerPackage, String callerFile,
                                              int callerLine, ExecutionRuntimeState executionState) {
        return applyAtLocation(runtimeScalar, subroutineName, args, callContext,
                callerPackage, callerFile, callerLine, -1, executionState);
    }

    public static RuntimeList applyAtLocation(RuntimeScalar runtimeScalar, String subroutineName,
                                              CallArguments args, int callContext,
                                              String callerPackage, String callerFile,
                                              int callerLine, int operationToken,
                                              ExecutionRuntimeState executionState) {
        String pkg = callerPackage == null ? "main" : callerPackage;
        CallerStack.CallerInfo directCallSite =
                new CallerStack.CallerInfo(pkg, callerFile, callerLine, operationToken);
        executionState.pendingDirectCallSites.push(directCallSite);
        RuntimeScalar resolved = resolveDirectCallTarget(runtimeScalar, subroutineName);
        RuntimeScalar target = resolved;
        while (target != null && target.type == RuntimeScalarType.READONLY_SCALAR) {
            target = (RuntimeScalar) target.value;
        }
        boolean needsSignatureLocation = target != null
                && target.type == RuntimeScalarType.CODE
                && target.value instanceof RuntimeCode code
                && (!code.signatureNamedParams.isEmpty()
                || "%".equals(code.signatureSlurpySigil));
        if (!needsSignatureLocation) {
            try {
                return applyDirectCallWithStagedArguments(
                        resolved, subroutineName, args, callContext);
            } finally {
                if (executionState.pendingDirectCallSites.peek() == directCallSite) {
                    executionState.pendingDirectCallSites.pop();
                }
            }
        }

        pushSignatureValidationCallerFrame(pkg, callerFile, callerLine);
        try {
            return applyDirectCallWithStagedArguments(
                    resolved, subroutineName, args, callContext);
        } finally {
            popSignatureValidationCallerFrame();
            if (executionState.pendingDirectCallSites.peek() == directCallSite) {
                executionState.pendingDirectCallSites.pop();
            }
        }
    }

    public static RuntimeList apply(RuntimeScalar runtimeScalar, String subroutineName, RuntimeBase[] args, int callContext) {
        runtimeScalar = resolveDirectCallTarget(runtimeScalar, subroutineName);

        // Handle tied scalars - fetch the underlying value first
        if (runtimeScalar.type == RuntimeScalarType.TIED_SCALAR) {
            return apply(runtimeScalar.tiedFetch(), subroutineName, args, callContext);
        }
        if (runtimeScalar.type == READONLY_SCALAR) {
            return apply((RuntimeScalar) runtimeScalar.value, subroutineName, args, callContext);
        }
        // WORKAROUND for eval-defined subs not filling lexical forward declarations:
        // If the RuntimeScalar is undef (forward declaration never filled),
        // silently return undef so tests can continue running.
        // This is a temporary workaround for the architectural limitation that eval        // contexts are captured at compile time.
        if (runtimeScalar.type == RuntimeScalarType.UNDEF) {
            RuntimeScalar evalFilledLexicalForward = resolveEvalFilledLexicalForward(runtimeScalar);
            if (evalFilledLexicalForward != null) {
                return apply(evalFilledLexicalForward, subroutineName, args, callContext);
            }
            return undefCodeRefResultOrThrow(runtimeScalar, subroutineName, callContext);
        }

        // Check if the type of this RuntimeScalar is CODE
        if (runtimeScalar.type == RuntimeScalarType.CODE) {
            // Transform the native array to RuntimeArray of aliases (Perl variable `@_`)
            RuntimeArray a = new RuntimeArray(args.length);
            for (RuntimeBase arg : args) {
                arg.setArrayOfAlias(a);
            }

            RuntimeList debuggerResult = DebugHooks.dispatchSubroutine(runtimeScalar, a, callContext);
            if (debuggerResult != null) {
                return debuggerResult;
            }

            RuntimeCode code = (RuntimeCode) runtimeScalar.value;

            // The interpreter's shared-argument call opcode intentionally does
            // not carry a source-level name. Recover it from the registered
            // code reference so stack traces retain the called subroutine.
            if ((subroutineName == null || subroutineName.isEmpty())
                    && (code.subName == null || code.subName.isEmpty())) {
                String registeredName = registeredCodeName(code);
                if (registeredName != null) {
                    subroutineName = registeredName;
                }
            }

            // Check for closure prototype — calling one should die
            if (code.isClosurePrototype) {
                throw new PerlDieException(new RuntimeScalar("Closure prototype called"));
            }

            // CRITICAL: Run compilerSupplier BEFORE checking defined()
            // The compilerSupplier may replace runtimeScalar.value with InterpretedCode
            if (code.compilerSupplier != null) {
                RuntimeList savedConstantValue = code.constantValue;
                java.util.List<String> savedAttributes = code.attributes;
                boolean savedIsClassMethod = code.isClassMethod;
                String savedDeclaringClass = code.declaringClass;
                code.compilerSupplier.get();
                // Reload code from runtimeScalar.value in case it was replaced
                code = (RuntimeCode) runtimeScalar.value;
                // Transfer fields that were set on the old code (e.g., by :const attribute)
                if (savedConstantValue != null && code.constantValue == null) {
                    code.constantValue = savedConstantValue;
                }
                restoreLazyAttributes(code, savedAttributes);
                if (savedIsClassMethod) {
                    code.isClassMethod = true;
                    code.declaringClass = savedDeclaringClass;
                }
            }

            // Lazily generate CORE:: subroutine wrappers on first call
            if (!code.defined() && "CORE".equals(code.packageName) && code.subName != null) {
                if (CoreSubroutineGenerator.generateWrapper(code.subName)) {
                    runtimeScalar = GlobalVariable.getGlobalCodeRef("CORE::" + code.subName);
                    code = (RuntimeCode) runtimeScalar.value;
                }
            }

            RuntimeScalar lateResolved = resolveLateDefinedForwardCodeRef(runtimeScalar, code);
            if (lateResolved != null) {
                return apply(lateResolved, subroutineName, args, callContext);
            }

            if (code.defined()) {
                requireClassMethodInstance(code, a);
                requireLvalueCallable(code, callContext, subroutineName);
                int effectiveContext = effectiveCallContext(code, callContext);
                // Look up warning bits for the code's class and push to context stack
                org.perlonjava.runtime.CompilationRuntimeState compilationState =
                        PerlRuntime.current().compilationState;
                int callerCallSiteHints = WarningBitsRegistry.getCallSiteHints(compilationState);
                String callerCallSiteWarningBits = WarningBitsRegistry.getCallSiteBits();
                String warningBits = getWarningBitsForCode(code, compilationState);
                if (warningBits != null) {
                    WarningBitsRegistry.pushCurrent(warningBits, compilationState);
                }
                // Interpreter statement boundaries expose their lexical warning
                // bits through runtimeWarningBits. A call into JVM-compiled Perl
                // must replace that value with the callee's definition-time bits
                // (or null when it has none), otherwise caller warnings leak into
                // helpers such as test.pl::skip despite `local $^W = 0`.
                String savedRuntimeWarningBits = compilationState.runtimeWarningBits;
                compilationState.runtimeWarningBits = warningBits;
                Set<String> savedRuntimeDisabledWarnings =
                        compilationState.runtimeDisabledWarningCategories;
                compilationState.runtimeDisabledWarningCategories =
                        code.lexicalDisabledWarningCategories;
                RuntimeScalar warningScopeScalar = currentWarningScopeScalar(PerlRuntime.current());
            int savedRuntimeWarningScope = enterCalleeWarningScope(warningScopeScalar);
                // Save caller's call-site warning bits so caller()[9] can retrieve them
                WarningBitsRegistry.pushCallerBits(
                        compilationState,
                        callerDisabledWarningCategories(
                                compilationState,
                                savedRuntimeDisabledWarnings,
                                savedRuntimeWarningScope));
                // Save caller's $^H so caller()[8] can retrieve them
                WarningBitsRegistry.pushCallerHints(compilationState);
                // Save caller's call-site hint hash so caller()[10] can retrieve them
                HintHashRegistry.pushCallerHintHash(compilationState);
                org.perlonjava.runtime.FeatureFlagsRegistry.pushCallerFeatureFlags(compilationState);
                WarningBitsRegistry.setCompiledCallSiteHints(compilationState, code.lexicalHints);
                int cleanupMark = MyVarCleanupStack.pushMark();
                MortalList.pushMark();
                boolean returnedTailCall = false;
                boolean flushAfterScopeExit = false;
                try {
                    // Cast the value to RuntimeCode and call apply()
                    RuntimeList result = code.apply(subroutineName, a, callContext);
                    returnedTailCall = result instanceof RuntimeControlFlowList cfList
                            && cfList.getControlFlowType() == ControlFlowType.TAILCALL;
                    if (result instanceof RuntimeControlFlowList flow
                            && flow.getControlFlowType() != ControlFlowType.TAILCALL) {
                        MyVarCleanupStack.unwindTo(cleanupMark);
                        if (flow.getControlFlowType() != ControlFlowType.RETURN) {
                            MortalList.flush();
                        }
                    }
                    // Flush deferred DESTROY decrements for void-context calls.
                    // See the 3-arg apply() overload for detailed rationale.
                    if (effectiveContext == RuntimeContextType.VOID) {
                        MortalList.mortalizeForVoidDiscard(result);
                        flushAfterScopeExit = true;
                    } else if (containsNoReference(result)) {
                        flushAfterScopeExit = true;
                    }
                    MyVarCleanupStack.releaseOrTransferSocketOwnersOnReturn(
                            cleanupMark, result);
                    return result;
                } catch (PerlNonLocalReturnException e) {
                    // The exception unwinds this Perl frame even when it is
                    // only being relayed to the frame that owns the return.
                    MyVarCleanupStack.unwindTo(cleanupMark);
                    if (e.targetCode != null && e.targetCode != code) {
                        throw e;
                    }
                    // Non-local return from map/grep block
                    if (code.isMapGrepBlock || code.isTryExpressionWrapper) {
                        throw e;  // Propagate through nested map/grep blocks
                    }
                    // Consume at normal subroutine and eval-block boundaries.
                    RuntimeList result = e.returnValue != null ? e.returnValue.getList() : new RuntimeList();
                    RuntimeList returned = coerceScalarCallResult(
                            result, effectiveContext, callContext, !isLvalueCode(code));
                    if (effectiveContext == RuntimeContextType.VOID
                            || containsNoReference(returned)) {
                        flushAfterScopeExit = true;
                    }
                    MyVarCleanupStack.releaseOrTransferSocketOwnersOnReturn(
                            cleanupMark, returned);
                    return returned;
                } catch (RuntimeException e) {
                    e = WarnDie.maybeInvokeUnhandledDieHandler(e);
                    if (!(e instanceof PerlExitException)) {
                        MyVarCleanupStack.unwindTo(cleanupMark);
                        MortalList.flush();
                    }
                    throw e;
                } finally {
                    if (returnedTailCall) {
                        flushAfterScopeExit = true;
                    }
                    if ("tailcall".equals(subroutineName)) {
                        cleanupTailCallArgs(a);
                        cleanupTailCallCodeRef(runtimeScalar);
                    }
                    if (flushAfterScopeExit) {
                        // Drain return-path decrements only after the callee's
                        // lexical registrations are gone. Otherwise a captured
                        // blessed referent can be counted as a live lexical
                        // owner during this flush and survive until the
                            // deferred scope-exit cleanup.
                        MyVarCleanupStack.popMark(cleanupMark);
                        MortalList.flushAboveMark();
                        MortalList.popMark();
                    } else {
                        MortalList.popMark();
                        MyVarCleanupStack.popMark(cleanupMark);
                    }
                    int restoredCallerHints = WarningBitsRegistry.getCallerHintsAtFrame(0);
                    WarningBitsRegistry.setCallSiteHints(compilationState,
                            restoredCallerHints >= 0 ? restoredCallerHints : callerCallSiteHints);
                    String restoredCallerBits = WarningBitsRegistry.getCallerBitsAtFrame(0);
                    WarningBitsRegistry.setCallSiteBits(restoredCallerBits != null
                            ? restoredCallerBits : callerCallSiteWarningBits);
                    HintHashRegistry.popCallerHintHash(compilationState);
                    org.perlonjava.runtime.FeatureFlagsRegistry.popCallerFeatureFlags(compilationState);
                    WarningBitsRegistry.popCallerHints(compilationState);
                    WarningBitsRegistry.popCallerBits(compilationState);
                    compilationState.runtimeWarningBits = savedRuntimeWarningBits;
                    compilationState.runtimeDisabledWarningCategories = savedRuntimeDisabledWarnings;
                    restoreCallerWarningScope(warningScopeScalar, savedRuntimeWarningScope);
                    if (warningBits != null) {
                        WarningBitsRegistry.popCurrent(compilationState);
                    }
                }
            }

            // Does AUTOLOAD exist?
            // If subroutineName is empty, construct it from the RuntimeCode's package and sub name
            String fullSubName = subroutineName != null && subroutineName.contains("::")
                    ? subroutineName : code.referenceOriginFqn;
            if ((fullSubName == null || fullSubName.isEmpty())
                    && code.packageName != null && code.subName != null) {
                fullSubName = code.packageName + "::" + code.subName;
            }

            if (!fullSubName.isEmpty()) {
                RuntimeScalar importedStubAutoload = findImportedStubAutoload(code, fullSubName);
                if (importedStubAutoload != null) {
                    return apply(importedStubAutoload, a, callContext);
                }

                // If this is an imported forward declaration, check AUTOLOAD in the source package FIRST
                // This matches Perl semantics where imported subs resolve via the exporting package's AUTOLOAD
                if (code.sourcePackage != null && !code.sourcePackage.isEmpty()) {
                    String sourceAutoloadString = code.sourcePackage + "::AUTOLOAD";
                    RuntimeScalar sourceAutoload = GlobalVariable.getGlobalCodeRef(sourceAutoloadString);
                    if (isCodeDefined(sourceAutoload)) {
                        // Set $AUTOLOAD name to the original package function name
                        String sourceSubroutineName = code.sourcePackage + "::" + code.subName;
                        getGlobalVariable(sourceAutoloadString).set(sourceSubroutineName);
                        // Call AUTOLOAD from the source package
                        return apply(sourceAutoload, a, callContext);
                    }
                }

                // Then check if AUTOLOAD exists in the current package
                String autoloadString = fullSubName.substring(0, fullSubName.lastIndexOf("::") + 2) + "AUTOLOAD";
                RuntimeScalar autoload = GlobalVariable.getGlobalCodeRef(autoloadString);
                if (isCodeDefined(autoload)) {
                    // Set $AUTOLOAD in the AUTOLOAD sub's compile-time package
                    // (see autoloadVarFor() for the reasoning).
                    String lookupPkg = fullSubName.substring(0, fullSubName.lastIndexOf("::"));
                    getGlobalVariable(autoloadVarFor(autoload, lookupPkg)).set(fullSubName);
                    // Call AUTOLOAD
                    return apply(autoload, a, callContext);
                }
                String packageName = fullSubName.substring(0, fullSubName.lastIndexOf("::"));
                RuntimeScalar inheritedAutoload = InheritanceResolver.findMethodInHierarchy(
                        "AUTOLOAD", packageName, null, 1, false);
                if (isCodeDefined(inheritedAutoload)) {
                    throw new PerlCompilerException(
                            "Use of inherited AUTOLOAD for non-method "
                                    + fullSubName + "() is no longer allowed");
                }
                throw new PerlCompilerException(undefinedSubroutineMessage(subroutineName, fullSubName));
            } else {
                throw new PerlCompilerException(undefinedSubroutineMessage(subroutineName, fullSubName));
            }
        }

        // Handle GLOB type - extract CODE slot from the glob
        if (runtimeScalar.type == RuntimeScalarType.GLOB) {
            RuntimeGlob glob = (RuntimeGlob) runtimeScalar.value;
            RuntimeScalar savedCode = glob.getSavedCodeSlot();
            if (savedCode != null) {
                return apply(savedCode, subroutineName, args, callContext);
            }
            if (glob.globName != null) {
                RuntimeScalar resolved = GlobalVariable.getGlobalCodeRef(glob.globName);
                return apply(resolved, subroutineName, args, callContext);
            } else if (glob.codeSlot != null) {
                return apply(glob.codeSlot, subroutineName, args, callContext);
            }
        }

        // Handle REFERENCE to GLOB (e.g., \*Foo) - dereference to get the glob, then extract CODE
        if ((runtimeScalar.type == RuntimeScalarType.REFERENCE || runtimeScalar.type == RuntimeScalarType.GLOBREFERENCE)
                && runtimeScalar.value instanceof RuntimeGlob glob) {
            RuntimeScalar savedCode = glob.getSavedCodeSlot();
            if (savedCode != null) {
                return apply(savedCode, subroutineName, args, callContext);
            }
            if (glob.globName != null) {
                RuntimeScalar resolved = GlobalVariable.getGlobalCodeRef(glob.globName);
                return apply(resolved, subroutineName, args, callContext);
            } else if (glob.codeSlot != null) {
                return apply(glob.codeSlot, subroutineName, args, callContext);
            }
        }

        if (runtimeScalar.type == STRING || runtimeScalar.type == BYTE_STRING) {
            String varName = NameNormalizer.normalizeVariableName(
                    runtimeScalar.toString(), getActiveSymbolicCallPackage());
            RuntimeScalar resolved = GlobalVariable.getGlobalCodeRef(varName);
            return apply(resolved, subroutineName, args, callContext);
        }

        RuntimeScalar overloadedCode = handleCodeOverload(runtimeScalar);
        if (overloadedCode != null) {
            return apply(overloadedCode, subroutineName, args, callContext);
        }

        throw invalidCodeReference(runtimeScalar);
    }

    /** Interpreter entry for an explicitly named call with staged arguments. */
    public static RuntimeList apply(RuntimeScalar runtimeScalar,
                                    String subroutineName,
                                    CallArguments args,
                                    int callContext) {
        try {
            // Let the general named call materialize the staging array once
            // so its active frame can recognize the original argument owner.
            return apply(runtimeScalar, subroutineName, (RuntimeBase) args, callContext);
        } finally {
            args.finish();
        }
    }

    /**
     * Resolve any pending TAILCALL markers in {@code result}, looping until
     * the call chain terminates or a non-TAILCALL marker is returned.
     *
     * <p>This is the runtime companion to the inline trampoline that was previously
     * emitted at every JVM call site by {@code EmitSubroutine.handleApplyOperator()}.
     * Moving the loop here reduces generated bytecode by ~65 bytes per Perl sub call.
     *
     * @param result      the {@code RuntimeList} returned by the most recent {@code apply()} call
     * @param callContext the call context (SCALAR / LIST / VOID) of the original site
     * @return  the final non-TAILCALL result, or a non-TAILCALL control-flow marker
     *          (LAST / NEXT / REDO / GOTO / RETURN) ready for the call-site dispatcher
     */
    public static RuntimeList resolveTailCalls(RuntimeList result, int callContext) {
        while (result instanceof RuntimeControlFlowList cfList
                && cfList.getControlFlowType() == ControlFlowType.TAILCALL) {
            ControlFlowMarker marker = cfList.marker;
            RuntimeScalar tailCodeRef = cfList.getTailCallCodeRef();
            RuntimeScalar codeRef = tailCodeRef;
            RuntimeArray args = cfList.getTailCallArgs();
            // args may theoretically be null (defensive); treat as empty args list
            RuntimeArray tailArgs = args != null ? args : new RuntimeArray();
            Object argumentFrame = marker.argumentFrame;
            RuntimeArray ownedArgs = marker.ownedArgs;
            String namedTarget = marker.namedTarget;
            if (namedTarget != null) {
                // A named goto must see runtime changes made while unwinding.
                // Stash deletion leaves already compiled references callable.
                boolean retainedTarget = GlobalVariable.isCodeRefRemovedByStashDelete(namedTarget)
                        && !isCodeDefined(GlobalVariable.getVisibleGlobalCodeRefForDirectCall(namedTarget))
                        && isCodeDefined(tailCodeRef);
                if (!retainedTarget) {
                    codeRef = GlobalVariable.getGlobalCodeRefForFreshLookup(namedTarget);
                }
                // A fresh missing stash entry can be represented either by an
                // undefined CV or by a plain UNDEF scalar.  Both are an
                // undefined named goto target; only an undefined CV with an
                // available AUTOLOAD is allowed to continue to apply().
                boolean hasTargetAutoload = codeRef.type == RuntimeScalarType.CODE
                        && codeRef.value instanceof RuntimeCode code
                        && hasAutoload(code);
                if (!isCodeDefined(codeRef) && !hasTargetAutoload) {
                    try {
                        cleanupTailCallArgs(ownedArgs);
                        cleanupTailCallCodeRef(tailCodeRef);
                    } finally {
                        marker.clearTailCallHandoff();
                    }
                    throw new PerlCompilerException("Goto undefined subroutine &" + namedTarget
                            + " at " + marker.fileName + " line " + marker.lineNumber);
                }
            }
            try {
                if (isCurrentSortComparatorBlock()
                        && marker.tailCallFromSortComparator) {
                    throw sortTailCallError();
                }
                if (marker.evalScope != null) {
                    throw new PerlCompilerException("Can't goto subroutine from an " + marker.evalScope);
                }
                TailCallArgumentOwners argumentOwners = marker.argumentOwners;
                ExecutionRuntimeState executionState =
                        PerlRuntime.current().executionState();
                executionState.pendingTailCallArgumentOwners.push(argumentOwners);
                CallerStack.CallerInfo operationSite = marker.tailCallerOperationToken < 0 ? null
                        : new CallerStack.CallerInfo(null, null, 0, marker.tailCallerOperationToken);
                if (operationSite != null) executionState.pendingDirectCallSites.push(operationSite);
                try {
                    result = apply(codeRef, "tailcall", tailArgs, callContext);
                } finally {
                    if (operationSite != null && executionState.pendingDirectCallSites.peek() == operationSite) {
                        executionState.pendingDirectCallSites.pop();
                    }
                    if (!executionState.pendingTailCallArgumentOwners.isEmpty()
                            && executionState.pendingTailCallArgumentOwners.peek()
                                    == argumentOwners) {
                        executionState.pendingTailCallArgumentOwners.pop();
                    }
                    argumentOwners.releaseRemaining();
                }
            } catch (RuntimeException e) {
                try {
                    cleanupTailCallArgs(ownedArgs);
                    cleanupTailCallCodeRef(tailCodeRef);
                } finally {
                    marker.clearTailCallHandoff();
                }
                throw e;
            }
            // Drain only queued decrements whose original owner is an alias
            // in the abandoned source @_ frame. This keeps caller-owned
            // referents (including DBIC schema aliases) out of the handoff.
            try {
                MortalList.drainPendingTailCallArgs(tailArgs, argumentFrame, result);
                MortalList.releaseLastOwnedTailCallArgs(tailArgs);
                cleanupTailCallArgs(ownedArgs);
                cleanupTailCallCodeRef(tailCodeRef);
            } finally {
                marker.clearTailCallHandoff();
            }
        }
        return result;
    }

    public static void cleanupTailCallArgs(RuntimeArray tailArgs) {
        if (tailArgs == null) return;
        // Tail-call args may be a pure alias array for the caller's @_.
        MortalList.releaseTailCallArgs(tailArgs);
    }

    public static void cleanupTailCallCodeRef(RuntimeScalar tailCodeRef) {
        if (tailCodeRef == null) return;
        MortalList.releaseTailCallCodeRef(tailCodeRef);
    }

    // Method to apply (execute) a subroutine reference (legacy method for compatibility)
    public static RuntimeList apply(RuntimeScalar runtimeScalar, String subroutineName, RuntimeBase list, int callContext) {
        int foreachSourceOwnerDepth = MortalList.foreachSourceOwnerDepth();
        try {
            // If this is a tail-call trampoline re-entry (emitted by the JVM bytecode
            // trampoline for `goto &sub`), mark it so enterCall/exitCall skip depth
            // tracking. See enterCall() / inTailCallTrampoline for the rationale.
            boolean isTailCall = "tailcall".equals(subroutineName);
            if (isTailCall) {
                PerlRuntime.current().executionState().tailCallTrampolineDepth++;
                try {
                    return applyImpl(runtimeScalar, subroutineName, list, callContext);
                } finally {
                    PerlRuntime.current().executionState().tailCallTrampolineDepth--;
                }
            }
            return applyImpl(runtimeScalar, subroutineName, list, callContext);
        } finally {
            MortalList.restoreForeachSourceOwnerDepth(foreachSourceOwnerDepth);
        }
    }

    private static RuntimeList applyImpl(RuntimeScalar runtimeScalar, String subroutineName, RuntimeBase list, int callContext) {
        runtimeScalar = resolveDirectCallTarget(runtimeScalar, subroutineName);

        // Handle tied scalars - fetch the underlying value first
        if (runtimeScalar.type == RuntimeScalarType.TIED_SCALAR) {
            return apply(runtimeScalar.tiedFetch(), subroutineName, list, callContext);
        }
        if (runtimeScalar.type == READONLY_SCALAR) {
            return apply((RuntimeScalar) runtimeScalar.value, subroutineName, list, callContext);
        }

        // WORKAROUND for eval-defined subs not filling lexical forward declarations:
        // If the RuntimeScalar is undef (forward declaration never filled),
        // silently return undef so tests can continue running.
        // This is a temporary workaround for the architectural limitation that eval
        // contexts are captured at compile time.
        if (runtimeScalar.type == RuntimeScalarType.UNDEF) {
            RuntimeScalar evalFilledLexicalForward = resolveEvalFilledLexicalForward(runtimeScalar);
            if (evalFilledLexicalForward != null) {
                return apply(evalFilledLexicalForward, subroutineName, list, callContext);
            }
            return undefCodeRefResultOrThrow(runtimeScalar, subroutineName, callContext);
        }

        // Check if the type of this RuntimeScalar is CODE
        if (runtimeScalar.type == RuntimeScalarType.CODE) {

            // Transform the value in the stack to RuntimeArray of aliases (Perl variable `@_`)
            RuntimeCode initialCode = (RuntimeCode) runtimeScalar.value;
            CallArguments staged = list instanceof CallArguments candidate
                    && candidate.deferredTarget == initialCode ? candidate : null;
            RuntimeArray a = staged == null ? list.getArrayOfAlias() : null;

            RuntimeList debuggerResult = DebugHooks.dispatchSubroutine(runtimeScalar, a, callContext);
            if (debuggerResult != null) {
                return debuggerResult;
            }

            RuntimeCode code = (RuntimeCode) runtimeScalar.value;

            // Check for closure prototype — calling one should die
            if (code.isClosurePrototype) {
                throw new PerlDieException(new RuntimeScalar("Closure prototype called"));
            }

            // CRITICAL: Run compilerSupplier BEFORE checking defined()
            // The compilerSupplier may replace runtimeScalar.value with InterpretedCode
            if (code.compilerSupplier != null) {
                RuntimeList savedConstantValue = code.constantValue;
                java.util.List<String> savedAttributes = code.attributes;
                boolean savedIsClassMethod = code.isClassMethod;
                String savedDeclaringClass = code.declaringClass;
                String savedReferenceOriginFqn = code.referenceOriginFqn;
                code.compilerSupplier.get();
                // Reload code from runtimeScalar.value in case it was replaced
                code = (RuntimeCode) runtimeScalar.value;
                // Transfer fields that were set on the old code (e.g., by :const attribute)
                if (savedConstantValue != null && code.constantValue == null) {
                    code.constantValue = savedConstantValue;
                }
                restoreLazyAttributes(code, savedAttributes);
                if (savedIsClassMethod) {
                    code.isClassMethod = true;
                    code.declaringClass = savedDeclaringClass;
                }
                if (code.referenceOriginFqn == null) {
                    code.referenceOriginFqn = savedReferenceOriginFqn;
                }
            }

            // Lazily generate CORE:: subroutine wrappers on first call
            if (!code.defined() && "CORE".equals(code.packageName) && code.subName != null) {
                if (CoreSubroutineGenerator.generateWrapper(code.subName)) {
                    runtimeScalar = GlobalVariable.getGlobalCodeRef("CORE::" + code.subName);
                    code = (RuntimeCode) runtimeScalar.value;
                }
            }

            RuntimeScalar lateResolved = resolveLateDefinedForwardCodeRef(runtimeScalar, code);
            if (lateResolved != null) {
                return apply(lateResolved, subroutineName, list, callContext);
            }

            if (code.defined()) {
                requireClassMethodInstance(code, a);
                requireLvalueCallable(code, callContext, subroutineName);
                int effectiveContext = effectiveCallContext(code, callContext);
                // Look up warning bits for the code's class and push to context stack
                org.perlonjava.runtime.CompilationRuntimeState compilationState =
                        PerlRuntime.current().compilationState;
                int callerCallSiteHints = WarningBitsRegistry.getCallSiteHints(compilationState);
                String callerCallSiteWarningBits = WarningBitsRegistry.getCallSiteBits();
                String warningBits = getWarningBitsForCode(code, compilationState);
                if (warningBits != null) {
                    WarningBitsRegistry.pushCurrent(warningBits, compilationState);
                }
                String savedRuntimeWarningBits = compilationState.runtimeWarningBits;
                compilationState.runtimeWarningBits = warningBits;
                Set<String> savedRuntimeDisabledWarnings =
                        compilationState.runtimeDisabledWarningCategories;
                compilationState.runtimeDisabledWarningCategories =
                        code.lexicalDisabledWarningCategories;
                RuntimeScalar warningScopeScalar = currentWarningScopeScalar(PerlRuntime.current());
            int savedRuntimeWarningScope = enterCalleeWarningScope(warningScopeScalar);
                // Save caller's call-site warning bits so caller()[9] can retrieve them
                WarningBitsRegistry.pushCallerBits(
                        compilationState,
                        callerDisabledWarningCategories(
                                compilationState,
                                savedRuntimeDisabledWarnings,
                                savedRuntimeWarningScope));
                // Save caller's $^H so caller()[8] can retrieve them
                WarningBitsRegistry.pushCallerHints(compilationState);
                // Save caller's call-site hint hash so caller()[10] can retrieve them
                HintHashRegistry.pushCallerHintHash(compilationState);
                org.perlonjava.runtime.FeatureFlagsRegistry.pushCallerFeatureFlags(compilationState);
                WarningBitsRegistry.setCompiledCallSiteHints(compilationState, code.lexicalHints);
                int cleanupMark = MyVarCleanupStack.pushMark();
                MortalList.pushMark();
                boolean returnedTailCall = false;
                try {
                    // Cast the value to RuntimeCode and call apply()
                    RuntimeList result = staged == null
                            ? code.apply(subroutineName, a, callContext)
                            : code.apply(subroutineName, a, staged, callContext);
                    returnedTailCall = result instanceof RuntimeControlFlowList cfList
                            && cfList.getControlFlowType() == ControlFlowType.TAILCALL;
                    if (result instanceof RuntimeControlFlowList flow
                            && flow.getControlFlowType() != ControlFlowType.TAILCALL) {
                        MyVarCleanupStack.unwindTo(cleanupMark);
                        if (flow.getControlFlowType() != ControlFlowType.RETURN) {
                            MortalList.flushAboveMark();
                        }
                    }
                    // Flush deferred DESTROY decrements for void-context calls.
                    // See the 3-arg apply() overload for detailed rationale.
                    if (effectiveContext == RuntimeContextType.VOID) {
                        MortalList.mortalizeForVoidDiscard(result);
                        MortalList.flushAboveMark();
                    } else if (containsNoReference(result)) {
                        MortalList.flushAboveMark();
                    }
                    return result;
                } catch (PerlNonLocalReturnException e) {
                    MyVarCleanupStack.unwindTo(cleanupMark);
                    if (e.targetCode != null && e.targetCode != code) {
                        throw e;
                    }
                    // Non-local return from map/grep block
                    if (code.isMapGrepBlock || code.isTryExpressionWrapper) {
                        throw e;  // Propagate through nested map/grep blocks
                    }
                    // Consume at normal subroutine and eval-block boundaries.
                    RuntimeList result = e.returnValue != null ? e.returnValue.getList() : new RuntimeList();
                    RuntimeList returned = coerceScalarCallResult(
                            result, effectiveContext, callContext, !isLvalueCode(code));
                    if (effectiveContext == RuntimeContextType.VOID
                            || containsNoReference(returned)) {
                        MortalList.flushAboveMark();
                    }
                    MyVarCleanupStack.releaseOrTransferSocketOwnersOnReturn(
                            cleanupMark, returned);
                    return returned;
                } catch (RuntimeException e) {
                    e = WarnDie.maybeInvokeUnhandledDieHandler(e);
                    if (!(e instanceof PerlExitException)) {
                        MyVarCleanupStack.unwindTo(cleanupMark);
                        MortalList.flush();
                    }
                    throw e;
                } finally {
                    if (returnedTailCall) {
                        MortalList.flushAboveMark();
                    }
                    if ("tailcall".equals(subroutineName)) {
                        cleanupTailCallArgs(a);
                        cleanupTailCallCodeRef(runtimeScalar);
                    }
                    MortalList.popMark();
                    MyVarCleanupStack.popMark(cleanupMark);
                    int restoredCallerHints = WarningBitsRegistry.getCallerHintsAtFrame(0);
                    WarningBitsRegistry.setCallSiteHints(compilationState,
                            restoredCallerHints >= 0 ? restoredCallerHints : callerCallSiteHints);
                    String restoredCallerBits = WarningBitsRegistry.getCallerBitsAtFrame(0);
                    WarningBitsRegistry.setCallSiteBits(restoredCallerBits != null
                            ? restoredCallerBits : callerCallSiteWarningBits);
                    HintHashRegistry.popCallerHintHash(compilationState);
                    org.perlonjava.runtime.FeatureFlagsRegistry.popCallerFeatureFlags(compilationState);
                    WarningBitsRegistry.popCallerHints(compilationState);
                    WarningBitsRegistry.popCallerBits(compilationState);
                    compilationState.runtimeWarningBits = savedRuntimeWarningBits;
                    compilationState.runtimeDisabledWarningCategories = savedRuntimeDisabledWarnings;
                    restoreCallerWarningScope(warningScopeScalar, savedRuntimeWarningScope);
                    if (warningBits != null) {
                        WarningBitsRegistry.popCurrent(compilationState);
                    }
                }
            }

            // Does AUTOLOAD exist?
            String fullSubName = subroutineName != null && subroutineName.contains("::")
                    ? subroutineName
                    : code.referenceOriginFqn != null
                            ? code.referenceOriginFqn
                            : (code.packageName != null && code.subName != null)
                                    ? code.packageName + "::" + code.subName : "";

            if (!fullSubName.isEmpty() && fullSubName.contains("::")) {
                RuntimeScalar importedStubAutoload = findImportedStubAutoload(code, fullSubName);
                if (importedStubAutoload != null) {
                    return apply(importedStubAutoload, a, callContext);
                }

                // If this is an imported forward declaration, check AUTOLOAD in the source package FIRST
                if (code.sourcePackage != null && !code.sourcePackage.isEmpty()) {
                    String sourceAutoloadString = code.sourcePackage + "::AUTOLOAD";
                    RuntimeScalar sourceAutoload = GlobalVariable.getGlobalCodeRef(sourceAutoloadString);
                    if (isCodeDefined(sourceAutoload)) {
                        String sourceSubroutineName = code.sourcePackage + "::" + code.subName;
                        getGlobalVariable(sourceAutoloadString).set(sourceSubroutineName);
                        return apply(sourceAutoload, a, callContext);
                    }
                }

                // Check if AUTOLOAD exists in the current package
                String autoloadString = fullSubName.substring(0, fullSubName.lastIndexOf("::") + 2) + "AUTOLOAD";
                RuntimeScalar autoload = GlobalVariable.getGlobalCodeRef(autoloadString);
                if (isCodeDefined(autoload)) {
                    // Set $AUTOLOAD in the AUTOLOAD sub's compile-time package
                    // (see autoloadVarFor() for the reasoning).
                    String lookupPkg = fullSubName.substring(0, fullSubName.lastIndexOf("::"));
                    getGlobalVariable(autoloadVarFor(autoload, lookupPkg)).set(fullSubName);
                    return apply(autoload, a, callContext);
                }
                String packageName = fullSubName.substring(0, fullSubName.lastIndexOf("::"));
                RuntimeScalar inheritedAutoload = InheritanceResolver.findMethodInHierarchy(
                        "AUTOLOAD", packageName, null, 1, false);
                if (isCodeDefined(inheritedAutoload)) {
                    throw new PerlCompilerException(
                            "Use of inherited AUTOLOAD for non-method "
                                    + fullSubName + "() is no longer allowed");
                }
                throw new PerlCompilerException(undefinedSubroutineMessage(subroutineName, fullSubName));
            }
            throw new PerlCompilerException(undefinedSubroutineMessage(subroutineName, fullSubName));
        }

        // Handle GLOB type - extract CODE slot from the glob
        if (runtimeScalar.type == RuntimeScalarType.GLOB) {
            RuntimeGlob glob = (RuntimeGlob) runtimeScalar.value;
            RuntimeScalar savedCode = glob.getSavedCodeSlot();
            if (savedCode != null) {
                return apply(savedCode, subroutineName, list, callContext);
            }
            if (glob.globName != null) {
                RuntimeScalar resolved = GlobalVariable.getGlobalCodeRef(glob.globName);
                return apply(resolved, subroutineName, list, callContext);
            } else if (glob.codeSlot != null) {
                return apply(glob.codeSlot, subroutineName, list, callContext);
            }
        }

        // Handle REFERENCE to GLOB (e.g., \*Foo) - dereference to get the glob, then extract CODE
        if ((runtimeScalar.type == RuntimeScalarType.REFERENCE || runtimeScalar.type == RuntimeScalarType.GLOBREFERENCE)
                && runtimeScalar.value instanceof RuntimeGlob glob) {
            RuntimeScalar savedCode = glob.getSavedCodeSlot();
            if (savedCode != null) {
                return apply(savedCode, subroutineName, list, callContext);
            }
            if (glob.globName != null) {
                RuntimeScalar resolved = GlobalVariable.getGlobalCodeRef(glob.globName);
                return apply(resolved, subroutineName, list, callContext);
            } else if (glob.codeSlot != null) {
                return apply(glob.codeSlot, subroutineName, list, callContext);
            }
        }

        if (runtimeScalar.type == STRING || runtimeScalar.type == BYTE_STRING) {
            String varName = NameNormalizer.normalizeVariableName(
                    runtimeScalar.toString(), getActiveSymbolicCallPackage());
            RuntimeScalar resolved = GlobalVariable.getGlobalCodeRef(varName);
            return apply(resolved, subroutineName, list, callContext);
        }

        RuntimeScalar overloadedCode = handleCodeOverload(runtimeScalar);
        if (overloadedCode != null) {
            return apply(overloadedCode, subroutineName, list, callContext);
        }

        throw invalidCodeReference(runtimeScalar);
    }

    private static PerlCompilerException invalidCodeReference(RuntimeScalar scalar) {
        if (scalar.type == RuntimeScalarType.UNDEF) {
            return new PerlCompilerException("Can't use an undefined value as a subroutine reference");
        }
        return new PerlCompilerException("Not a CODE reference");
    }

    // Handle \$var where $var might be a CODE reference (for lexical subs)
    // If the value is a CODE reference, return it directly
    // Otherwise, create a scalar reference to it
    public static RuntimeScalar maybeUnwrapCodeReference(RuntimeBase base) {
        if (base instanceof RuntimeScalar scalar) {
            // If it's already a CODE reference, return it directly
            // This handles \&foo where foo is a lexical sub
            if (scalar.type == RuntimeScalarType.CODE) {
                return scalar;
            }
        }
        // For all other cases, create a normal reference
        return base.createReference();
    }

    /**
     * CORE:: subroutine wrappers are generated lazily on the first named
     * reference. Returns the generated CV's slot when {@code name} is a CORE
     * builtin whose wrapper is not yet defined, otherwise {@code codeRef}.
     */
    public static RuntimeScalar materializeCoreWrapper(String name, RuntimeScalar codeRef) {
        if (name.startsWith("CORE::") && codeRef.type == RuntimeScalarType.CODE
                && codeRef.value instanceof RuntimeCode rc && !rc.defined()) {
            String opName = name.substring(6);
            if (org.perlonjava.runtime.CoreSubroutineGenerator.generateWrapper(opName)) {
                return GlobalVariable.getGlobalCodeRef(name);
            }
        }
        return codeRef;
    }

    // Return a reference to the subroutine with this name: \&$a
    public static RuntimeScalar createCodeReference(RuntimeScalar runtimeScalar, String packageName) {
        return createCodeReference(runtimeScalar, packageName, null);
    }

    /** Resolve a named code reference against the current stash, with its compiled CV as fallback. */
    public static RuntimeScalar createCodeReference(RuntimeScalar runtimeScalar,
                                                    String packageName,
                                                    RuntimeScalar compiledFallback) {
        // Special case: if the scalar already contains a CODE reference (lexical sub hidden variable),
        // just return it directly
        if (runtimeScalar.type == RuntimeScalarType.CODE) {
            if (runtimeScalar.globalCodeRefFqn != null) {
                ((RuntimeCode) runtimeScalar.value).referenceOriginFqn = runtimeScalar.globalCodeRefFqn;
            }
            // Ensure the subroutine is fully compiled before returning the reference
            // This is important for compile-time usage (e.g., use overload qr => \&lexical_sub)
            RuntimeCode code = (RuntimeCode) runtimeScalar.value;
            if (code.referenceOriginFqn == null) {
                code.referenceOriginFqn = GlobalVariable.findGlobalCodeRefName(code);
                if (code.referenceOriginFqn == null) {
                    code.referenceOriginFqn = GlobalVariable.findPseudoConstantCodeRefName(code);
                }
            }
            if (code.compilerSupplier != null) {
                code.compilerSupplier.get(); // Wait for compilation to finish
            }
            return runtimeScalar;
        }

        // A bodyless lexical sub is normally represented by an undef scalar
        // so direct calls retain Perl's undefined-sub diagnostic. Taking a
        // coderef is different: a typeglob can retain that reference and a
        // later eval-installed definition must fill it in place. Promote the
        // lexical storage to a private undefined CV, never a package CV.
        if (runtimeScalar.type == RuntimeScalarType.UNDEF
                && runtimeScalar.lexicalSubName != null
                && !runtimeScalar.lexicalSubName.isEmpty()) {
            RuntimeCode placeholder = new RuntimeCode(null, new ArrayList<>());
            placeholder.packageName = runtimeScalar.lexicalSubPackageName != null
                    ? runtimeScalar.lexicalSubPackageName : packageName;
            placeholder.subName = runtimeScalar.lexicalSubName;
            placeholder.hasForwardGlobAlias = true;
            placeholder.requiresForwardGlobAliasGroup = true;
            placeholder.forwardGlobAliases.add(placeholder);
            placeholder.lexicalForwardGlobPlaceholder = true;
            // Promotion of the lexical cell is a real CODE reference store.
            // Route it through the scalar transition so its current lexical or
            // state-slot owner is attached to the placeholder CV.
            runtimeScalar.set(new RuntimeScalar(placeholder));
            return runtimeScalar;
        }

        // Check if object is eligible for &{} overloading (e.g., blessed object with &{} operator)
        // This handles cases like \&{$constraint_obj} where $constraint_obj overloads &{}
        // blessId: negative = blessed with overload, positive = blessed without overload, 0 = not blessed
        int blessId = blessedId(runtimeScalar);
        // System.err.println("DEBUG createCodeReference: type=" + runtimeScalar.type + " blessId=" + blessId + " value=" + runtimeScalar.value);
        if (blessId != 0) {
            // Object is blessed
            if (blessId < 0) {
                // Has overloading - try to get &{} overload
                OverloadContext ctx = OverloadContext.prepare(blessId);
                if (ctx != null) {
                    RuntimeScalar result = ctx.tryOverload("(&{}", new RuntimeArray(
                            runtimeScalar, RuntimeScalarCache.scalarUndef, RuntimeScalarCache.scalarFalse));
                    if (result != null && (result.type == RuntimeScalarType.CODE
                            || (result != runtimeScalar && result.value != runtimeScalar.value))) {
                        RuntimeScalar replacement = result;
                        // Successfully got a CODE reference via overload, return it
                        if (replacement.type == RuntimeScalarType.CODE) {
                            return replacement;
                        }
                        // Recursively handle if not CODE yet
                        return createCodeReference(replacement, packageName);
                    }
                }
            }
            // Blessed reference without &{} overload - this is an error in Perl
            // "Not a subroutine reference"
            throw new PerlCompilerException("Not a subroutine reference");
        }

        // Check if this is a reference type that isn't CODE - error "Not a subroutine reference"
        // This catches cases like \&{$hashref} where $hashref is an unblessed reference.
        if (runtimeScalar.type == RuntimeScalarType.REFERENCE) {
            RuntimeScalar deref = (RuntimeScalar) runtimeScalar.value;
            if (deref.type != RuntimeScalarType.CODE) {
                throw new PerlCompilerException("Not a subroutine reference");
            }
        }
        if (runtimeScalar.type == RuntimeScalarType.ARRAYREFERENCE
                || runtimeScalar.type == RuntimeScalarType.HASHREFERENCE
                || runtimeScalar.type == RuntimeScalarType.REGEX) {
            throw new PerlCompilerException("Not a subroutine reference");
        }

        // Handle glob values and references: \&{*glob} - get the code slot directly from the glob
        // Globs stringify with a "*" prefix (e.g., "*main::test_sub") which would
        // cause normalizeVariableName to look up the wrong name
        if ((runtimeScalar.type == RuntimeScalarType.GLOB
                || runtimeScalar.type == RuntimeScalarType.GLOBREFERENCE)
                && runtimeScalar.value instanceof RuntimeGlob glob) {
            RuntimeScalar savedCode = glob.getSavedCodeSlot();
            if (savedCode != null) {
                return savedCode;
            }
            // For detached globs (null globName, from stash delete), use local code slot
            if (glob.globName == null) {
                if (glob.codeSlot != null) {
                    RuntimeScalar snapshot = new RuntimeScalar();
                    snapshot.type = glob.codeSlot.type;
                    snapshot.value = glob.codeSlot.value;
                    return snapshot;
                }
                return new RuntimeScalar(); // undef
            }
            // A constant.pm proxy occupies the stash hash as a scalar
            // reference while also providing a callable code slot.  Preserve
            // that origin for \&{*glob}: a later `*dest = \&source` must keep
            // the destination's compact stash representation.
            RuntimeScalar pseudoConstantCodeRef =
                    GlobalVariable.createPseudoConstantCodeRef(glob.globName);
            if (pseudoConstantCodeRef != null) {
                if (pseudoConstantCodeRef.value instanceof RuntimeCode pseudoConstantCode) {
                    pseudoConstantCode.referenceOriginFqn = glob.globName;
                }
                return pseudoConstantCodeRef;
            }
            RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef(glob.globName);
            
            // Return a snapshot of the current code reference
            RuntimeScalar snapshot = new RuntimeScalar();
            snapshot.type = codeRef.type;
            snapshot.value = codeRef.value;
            return snapshot;
        }

        String name = NameNormalizer.normalizeVariableName(runtimeScalar.toString(), packageName);
        RuntimeScalar compactStashValue = GlobalVariable.getGlobalCompactStashValue(name);
        if (compactStashValue != null) {
            String compactType = switch (compactStashValue.type) {
                case HASHREFERENCE -> "HASH";
                case GLOBREFERENCE -> compactStashValue.value instanceof RuntimeIO ? "IO" : null;
                case FORMAT -> "FORMAT";
                default -> null;
            };
            if (compactType != null) {
                throw new PerlCompilerException(
                        "Cannot convert a reference to " + compactType + " to typeglob");
            }
        }
        // System.out.println("Creating code reference: " + name + " got: " + GlobalContext.getGlobalCodeRef(name));
        RuntimeScalar pseudoConstantCodeRef = compiledFallback == null
                ? GlobalVariable.createPseudoConstantCodeRef(name)
                : GlobalVariable.getGlobalCodeRefForNamedReference(name, compiledFallback);
        if (pseudoConstantCodeRef != null) {
            if (pseudoConstantCodeRef.value instanceof RuntimeCode pseudoConstantCode) {
                pseudoConstantCode.referenceOriginFqn = name;
            }
            return pseudoConstantCodeRef;
        }
        RuntimeScalar codeRef = compiledFallback == null
                ? GlobalVariable.getGlobalCodeRefForNamedReference(name)
                : pseudoConstantCodeRef;

        codeRef = materializeCoreWrapper(name, codeRef);

        if (codeRef.type == RuntimeScalarType.CODE && codeRef.value instanceof RuntimeCode runtimeCode
                && !runtimeCode.defined()) {
            runtimeCode.isDeclared = true;
            // A named coderef creates a forward CV whose CvSTASH and source
            // COP belong to the reference site, rather than the package in
            // the referenced name. Keep this here instead of the generic
            // global-CV lookup path: Exporter performs ordinary lookups while
            // installing imported symbols and must not retag those slots.
            if (packageName != null && !packageName.isEmpty()) {
                runtimeCode.forwardReferencePackageName = packageName;
            }
            CallerStack.CallerInfo caller = CallerStack.peek(0);
            if (caller != null && caller.filename() != null && !caller.filename().isEmpty()) {
                runtimeCode.cvStartFile = caller.filename();
                runtimeCode.cvStartLine = caller.line();
            }
        }

        // Note: We used to return a reference to the constant value here, but that
        // breaks Exporter which does `*{$pkg::$sym} = \&{$src::$sym}`. The glob
        // assignment expects a CODE reference, not a scalar reference.
        // The constant value optimization is handled separately when calling the sub.

        // Return a snapshot of the current code reference, not the global entry itself.
        // This ensures that saved code references (\&sub) point to the current RuntimeCode
        // and won't be affected if the subroutine is later redefined.
        // This matches Perl's behavior where $orig = \&foo; sub foo {...} leaves $orig
        // pointing to the old version.
        RuntimeScalar snapshot = new RuntimeScalar();
        snapshot.type = codeRef.type;
        snapshot.value = codeRef.value;
        if (codeRef.value instanceof RuntimeCode referencedCode) {
            referencedCode.referenceOriginFqn = name;
        }
        return snapshot;
    }

    public static RuntimeScalar prototype(RuntimeScalar runtimeScalar, String packageName) {
        RuntimeScalar code = runtimeScalar;
        if (code.type == RuntimeScalarType.CODE && code.value instanceof RuntimeCode runtimeCode
                && runtimeCode.referenceOriginFqn != null) {
            RuntimeScalar compact = GlobalVariable.getGlobalCompactStashValue(
                    runtimeCode.referenceOriginFqn);
            String compactType = compact == null ? null : switch (compact.type) {
                case HASHREFERENCE -> "HASH";
                case GLOBREFERENCE -> compact.value instanceof RuntimeIO ? "IO" : null;
                case FORMAT -> "FORMAT";
                default -> null;
            };
            if (compactType != null) {
                throw new PerlCompilerException(
                        "Cannot convert a reference to " + compactType + " to typeglob");
            }
        }
        if (code.type != RuntimeScalarType.CODE) {
            String name = NameNormalizer.normalizeVariableName(code.toString(), packageName);
            // System.out.println("Looking for prototype: " + name);

            if (name.startsWith("CORE::")) {
                String key = name.substring(6);
                if (!CORE_PROTOTYPES.containsKey(key)) {
                    throw new PerlCompilerException("Can't find an opnumber for \"" + key + "\"");
                }
                return new RuntimeScalar(CORE_PROTOTYPES.get(key));
            }

            code = GlobalVariable.getGlobalCodeRef(name);
        }
        // System.out.println("type: " + code.type);
        if (code.type == RuntimeScalarType.CODE) {
            if (code.value instanceof RuntimeCode runtimeCode
                    && runtimeCode.prototype == null) {
                String coreName = null;
                if (runtimeCode.referenceOriginFqn != null
                        && runtimeCode.referenceOriginFqn.startsWith("CORE::")) {
                    coreName = runtimeCode.referenceOriginFqn.substring("CORE::".length());
                } else if ("CORE".equals(runtimeCode.packageName)) {
                    // A CORE CV may have been aliased into another glob after
                    // its origin metadata was set. Its defining package/name
                    // still identify the prototype when the alias origin does
                    // not.
                    coreName = runtimeCode.subName;
                }
                if (coreName != null && CORE_PROTOTYPES.containsKey(coreName)) {
                    return new RuntimeScalar(CORE_PROTOTYPES.get(coreName));
                }
            }
            // System.out.println("prototype: " + ((RuntimeCode) code.value).prototype);
            return new RuntimeScalar(((RuntimeCode) code.value).prototype);
        }
        return scalarUndef;
    }

    /**
     * Gets the current package name using caller() information
     *
     * @return The current package name with "::" suffix
     */
    public static String getCurrentPackage() {
        // Use caller() to get the current package
        RuntimeList callerInfo = caller(new RuntimeList(), RuntimeContextType.LIST);

        if (!callerInfo.isEmpty()) {
            String packageName = callerInfo.getFirst().toString();
            // Ensure it ends with "::" for prefix matching
            return packageName.endsWith("::") ? packageName : packageName + "::";
        }

        // Fallback to main package if caller info is not available
        return "main::";
    }

    /**
     * Replace lazy {@link ScalarSpecialVariable} references ($1, $&amp;, etc.) and
     * {@link RuntimeArray} references in a return list with concrete copies.
     * Must be called BEFORE {@link RegexState#restore()} and local variable restoration
     * so that the values reflect the subroutine's state, not the caller's.
     *
     * <p>This is critical for returning localized arrays (e.g., {@code local @ARGV}).
     * Without this, the array reference in the return list would point to the restored
     * (original) values after the local scope exits.</p>
     */
    public static void materializeSpecialVarsInResult(RuntimeList result) {
        materializeSpecialVarsInResult(result, RuntimeContextType.LIST);
    }

    public static void materializeSpecialVarsInResult(RuntimeList result, int callContext) {
        if (callContext == RuntimeContextType.VOID) {
            return;
        }
        boolean preserveAggregateLvalues = callContext == RuntimeContextType.LVALUE_LIST;
        List<RuntimeBase> elems = result.elements;
        for (int i = 0; i < elems.size(); i++) {
            RuntimeBase elem = elems.get(i);
            if (elem instanceof ScalarSpecialVariable ssv) {
                RuntimeScalar resolved = ssv.getValueAsScalar();
                elems.set(i, new RuntimeScalar(resolved));
            } else if (callContext != RuntimeContextType.LVALUE
                    && callContext != RuntimeContextType.LVALUE_LIST
                    && callContext != RuntimeContextType.OBJECT
                    && elem instanceof RuntimeScalar scalar
                    && scalar.type == RuntimeScalarType.TIED_SCALAR) {
                // FETCH before RegexState/local teardown. A tied return can
                // depend on captures produced inside the callee; deferring its
                // magic until the caller consumes the value exposes the
                // restored caller capture state instead.
                elems.set(i, new RuntimeScalar(scalar));
            } else if (!preserveAggregateLvalues && elem instanceof RuntimeArray arr) {
                // Copy array elements to ensure independence from local restoration.
                // For tied arrays, use getList() which dispatches through FETCHSIZE/FETCH,
                // since TieArray.elements (the ArrayList) is empty — data lives in the tied object.
                // For regular arrays, copy elements directly.
                if (arr.type == RuntimeArray.TIED_ARRAY) {
                    RuntimeList arrList = arr.getList();
                    elems.set(i, arrList);
                } else {
                    RuntimeArray copy = new RuntimeArray();
                    for (RuntimeScalar arrElem : arr.elements) {
                        copy.elements.add(arrElem == null ? null : new RuntimeScalar(arrElem));
                    }
                    elems.set(i, copy);
                }
            } else if (!preserveAggregateLvalues && elem instanceof RuntimeHash hash) {
                // Copy hash elements for the same reason as arrays.
                // For tied hashes, use getList() which dispatches through FIRSTKEY/NEXTKEY/FETCH.
                if (hash.type == RuntimeHash.TIED_HASH) {
                    RuntimeList hashList = hash.getList();
                    elems.set(i, hashList);
                } else {
                    RuntimeHash copy = new RuntimeHash();
                    for (var entry : hash.elements.entrySet()) {
                        copy.elements.put(entry.getKey(), new RuntimeScalar(entry.getValue()));
                    }
                    elems.set(i, copy);
                }
            }
        }
    }

    /**
     * Materialize a block's return value if it contains a lazy special variable proxy.
     * Must be called BEFORE {@link RegexState#restore()} at block exit so that
     * regex capture variables ($1, $&amp;, etc.) reflect the block's state, not the
     * restored caller state.
     *
     * <p>Uses {@code RuntimeScalar} parameter/return type (not {@code RuntimeBase})
     * to preserve JVM stack type information — the verifier needs the narrower type
     * when downstream code calls {@code RuntimeScalar}-specific methods.</p>
     *
     * @param result The block's return value (on the JVM operand stack)
     * @return A concrete copy if the value was a special variable proxy, otherwise the original
     */
    public static RuntimeScalar materializeBlockResult(RuntimeScalar result) {
        if (result instanceof ScalarSpecialVariable ssv) {
            RuntimeScalar resolved = ssv.getValueAsScalar();
            return new RuntimeScalar(resolved);
        }
        return result;
    }

    /**
     * A do-block returns a mortal copy of its last scalar expression, not the
     * underlying lvalue. In particular, a deleted hash element must stop
     * aliasing its former storage when it crosses the do-block boundary.
     */
    public static RuntimeScalar copyDoBlockResult(RuntimeScalar result) {
        if ((result.type & RuntimeScalarType.REFERENCE_BIT) != 0) {
            return RuntimeScalar.copyToMortalReturnSlot(result);
        }
        return new RuntimeScalar(result);
    }

    /** Copy a do-block result used in list context without collapsing the list. */
    public static RuntimeBase copyDoBlockListResult(RuntimeBase result) {
        if (result instanceof RuntimeScalar scalar) {
            return copyDoBlockScalarResult(scalar);
        }
        if (result instanceof RuntimeCode code) {
            return RuntimeScalar.copyToMortalReturnSlot(new RuntimeScalar(code));
        }
        if (result instanceof RuntimeList list) {
            RuntimeList copy = new RuntimeList();
            for (RuntimeBase element : list.elements) {
                if (element instanceof RuntimeScalar scalar) {
                    copy.elements.add(copyDoBlockScalarResult(scalar));
                } else if (element instanceof RuntimeCode code) {
                    copy.elements.add(RuntimeScalar.copyToMortalReturnSlot(
                            new RuntimeScalar(code)));
                } else {
                    copy.elements.add(element);
                }
            }
            return copy;
        }
        return result;
    }

    private static RuntimeScalar copyDoBlockScalarResult(RuntimeScalar scalar) {
        return (scalar.type & RuntimeScalarType.REFERENCE_BIT) != 0
                ? RuntimeScalar.copyToMortalReturnSlot(scalar)
                : new RuntimeScalar(scalar);
    }

    public boolean defined() {
        // Built-in operators are always considered "defined"
        if (this.isBuiltin) {
            return true;
        }
        // Note: isDeclared is NOT checked here. In Perl 5, defined(&foo) returns
        // false for forward declarations (sub foo;). The isDeclared flag is used
        // by RuntimeGlob.getGlobSlot("CODE") and exists(&foo), both of which see
        // a declared-but-undefined CODE slot.
        return this.constantValue != null || this.compilerSupplier != null 
                || this.subroutine != null || this.methodHandle != null;
    }

    /**
     * Undefines a CODE reference without replacing its RuntimeCode object.
     *
     * <p>{@code undef &$coderef} preserves the CV identity: a later named
     * declaration through an aliased typeglob fills the same CV, so every
     * saved coderef observes the new body. Replacing the scalar's value would
     * instead leave those saved references calling the old implementation.</p>
     */
    public static RuntimeScalar undefineCodeReference(RuntimeScalar codeRef) {
        if (codeRef == null || codeRef.type != RuntimeScalarType.CODE
                || !(codeRef.value instanceof RuntimeCode code)) {
            return codeRef != null ? codeRef.undefine() : new RuntimeScalar();
        }
        if (isActiveCode(code)) {
            throw new PerlCompilerException("Can't undef active subroutine");
        }
        // Lexical constant subs retain their existing scalar-undef path: it
        // emits Perl's required "Constant subroutine ... undefined" warning.
        if (code.isConstantCv && code.lexicalSubDisplayName) {
            return codeRef.undefine();
        }
        if (!code.hadStashRef
                && ("__ANON__".equals(code.subName)
                || (code.referenceOriginFqn != null
                && code.referenceOriginFqn.endsWith("::__ANON__")))) {
            // Anonymous CVs are sometimes tagged with the conventional
            // __ANON__ spelling even though they are not the stash's CV. Do
            // not let an unrelated named __ANON__ sub capture later calls.
            code.referenceOriginFqn = null;
            code.packageName = null;
            code.subName = null;
        }
        if (code.referenceOriginFqn == null) {
            code.referenceOriginFqn = GlobalVariable.findGlobalCodeRefName(code);
            // A scalar can carry a stale global name that belongs to a
            // different CV (notably main::__ANON__). Retain that name only
            // for CVs which were actually installed in a stash.
            if (code.referenceOriginFqn == null && code.hadStashRef
                    && codeRef.globalCodeRefFqn != null) {
                code.referenceOriginFqn = codeRef.globalCodeRefFqn;
            }
            if (code.referenceOriginFqn == null && code.hadStashRef) {
                code.referenceOriginFqn = GlobalVariable.findPseudoConstantCodeRefName(code);
            }
        }
        if (code.referenceOriginFqn != null) {
            int separator = code.referenceOriginFqn.lastIndexOf("::");
            if (separator >= 0) {
                code.packageName = code.referenceOriginFqn.substring(0, separator);
                code.subName = code.referenceOriginFqn.substring(separator + 2);
            }
        } else if (!code.hadStashRef) {
            // An anonymous CV must stay anonymous after undef. Otherwise an
            // unrelated named __ANON__ slot can be late-resolved on the next
            // call through the saved code reference.
            code.packageName = null;
            code.subName = null;
        }
        // `undef &named_sub` retains a declared CODE slot even after its
        // callable body is cleared.
        code.isDeclared = true;
        code.codeReferenceUndefined = true;
        code.releaseCaptures();
        code.clearPadConstantWeakRefs();
        code.methodHandle = null;
        code.subroutine = null;
        code.codeObject = null;
        code.constantValue = null;
        code.compilerSupplier = null;
        code.definitionPending = false;
        code.isBuiltin = false;
        InheritanceResolver.invalidateCache();
        return codeRef;
    }

    /**
     * Invokes the JVM-compiled method associated with this code object.
     *
     * <p>Regex state scoping ($1, $&amp;, etc.) is handled by {@link RegexState#save()}
     * at subroutine entry, restored by {@link DynamicVariableManager#popToLocalLevel} at exit.
     *
     * @param a           the RuntimeArray containing the arguments for the subroutine
     * @param callContext the context in which the subroutine is called
     * @return the result of the subroutine execution as a RuntimeList
     */
    protected static int enterCalleeWarningScope(RuntimeScalar scope) {
        int savedScope = scope.getInt();
        if (savedScope != 0 && !scope.setUnobservedInteger(0)) {
            scope.set(0);
        }
        return savedScope;
    }

    /**
     * Read the live warning-scope scalar at JVM call entry without routing the
     * common no-stash-alias case through the current-runtime map proxy. The
     * slot is read on every call because {@code local} may replace it; unusual
     * stash aliases retain the general name-resolution path.
     */
    private static RuntimeScalar currentWarningScopeScalar(PerlRuntime runtime) {
        return runtime.globalState.warningScopeScalar();
    }

    private static Set<String> callerDisabledWarningCategories(
            org.perlonjava.runtime.CompilationRuntimeState compilationState,
            Set<String> runtimeDisabled,
            int warningScope) {
        Set<String> scopeDisabled = warningScope > 0
                ? compilationState.disabledWarningsInScope(warningScope)
                : null;
        if ((runtimeDisabled == null || runtimeDisabled.isEmpty())
                && (scopeDisabled == null || scopeDisabled.isEmpty())) {
            return Collections.emptySet();
        }
        LinkedHashSet<String> combined = new LinkedHashSet<>();
        if (runtimeDisabled != null) combined.addAll(runtimeDisabled);
        if (scopeDisabled != null) combined.addAll(scopeDisabled);
        return combined;
    }

    protected static void restoreCallerWarningScope(RuntimeScalar scope, int savedScope) {
        if (scope.getInt() != savedScope && !scope.setUnobservedInteger(savedScope)) {
            scope.set(savedScope);
        }
    }

    private static void requireClassMethodInstance(RuntimeCode code, RuntimeArray args) {
        if (!code.isClassMethod) {
            return;
        }
        RuntimeScalar self = args.elements.isEmpty() ? null : args.elements.getFirst();
        if (self == null || !RuntimeScalarType.isReference(self)
                || !(((RuntimeBase) self.value).blessId != 0)) {
            String methodName = code.subName;
            if (methodName == null && code.referenceOriginFqn != null) {
                int separator = code.referenceOriginFqn.lastIndexOf("::");
                methodName = separator >= 0
                        ? code.referenceOriginFqn.substring(separator + 2)
                        : code.referenceOriginFqn;
            }
            throw new PerlCompilerException("Cannot invoke method \"" + methodName
                    + "\" on a non-instance");
        }
        String actualClass = NameNormalizer.getBlessStr(((RuntimeBase) self.value).blessId);
        if (actualClass.equals(code.declaringClass)) {
            return;
        }
        RuntimeArray isaArgs = new RuntimeArray();
        isaArgs.elements.add(self);
        isaArgs.elements.add(new RuntimeScalar(code.declaringClass));
        if (!Universal.isa(isaArgs, RuntimeContextType.SCALAR).scalar().getBoolean()) {
            throw new PerlCompilerException("Cannot invoke a method of \"" + code.declaringClass
                    + "\" on an instance of \"" + actualClass + "\"");
        }
    }

    public RuntimeList apply(RuntimeArray a, int callContext) {
        return apply(a, callContext, null);
    }

    private RuntimeList apply(RuntimeArray a, int callContext, PerlRuntime cachedRuntime) {
        return apply(a, callContext, cachedRuntime, null);
    }

    private RuntimeList apply(RuntimeArray a, int callContext, PerlRuntime cachedRuntime,
            CallArguments staged) {
        if (definitionAlias != null && definitionAlias != this) {
            return definitionAlias.apply(a, callContext, cachedRuntime, staged);
        }
        if (boundRuntime != null && cachedRuntime != boundRuntime
                && PerlRuntime.currentOrNull() != boundRuntime) {
            try (PerlRuntime.Binding ignored = boundRuntime.bind()) {
                return apply(a, callContext, null, staged);
            }
        }
        requireClassMethodInstance(this, a);
        if (constantValue != null) {
            requireLvalueCallable(this, callContext, null);
            if (callContext == RuntimeContextType.LVALUE
                    || callContext == RuntimeContextType.LVALUE_LIST) {
                return lvalueConstantValue();
            }
            // A stash-installed array constant is a list-returning CV.  In
            // scalar context Perl returns the list length, while scalar
            // constants (one element) retain their value.
            if (callContext == RuntimeContextType.SCALAR && constantValue.size() > 1) {
                return new RuntimeList(new RuntimeScalar(constantValue.size()));
            }
            return isConstantCv
                    ? constantValue.cloneScalars() : new RuntimeList(constantValue);
        }
        try {
            if (this.compilerSupplier != null) {
                this.compilerSupplier.get();
            }

            // Check if subroutine is defined (prefer functional interface over methodHandle)
            if (this.subroutine == null && this.methodHandle == null) {
                // Lazily generate CORE:: subroutine wrappers on first call
                if ("CORE".equals(this.packageName) && this.subName != null) {
                    if (CoreSubroutineGenerator.generateWrapper(this.subName)) {
                        RuntimeScalar codeRef = GlobalVariable.getGlobalCodeRef("CORE::" + this.subName);
                        if (codeRef.type == RuntimeScalarType.CODE) {
                            RuntimeCode generated = (RuntimeCode) codeRef.value;
                            if (generated.defined()) {
                                return generated.apply(a, callContext);
                            }
                        }
                    }
                }
                RuntimeScalar lateResolved = resolveLateDefinedForwardCodeRef(null, this);
                if (lateResolved != null) {
                    return apply(lateResolved, a, callContext);
                }
                String fullSubName = this.referenceOriginFqn == null ? "" : this.referenceOriginFqn;
                if (fullSubName.isEmpty() && this.packageName != null && this.subName != null) {
                    fullSubName = this.packageName + "::" + this.subName;
                }
                if (!fullSubName.isEmpty()) {
                    if (this.sourcePackage != null && !this.sourcePackage.isEmpty()) {
                        String sourceAutoloadString = this.sourcePackage + "::AUTOLOAD";
                        RuntimeScalar sourceAutoload = GlobalVariable.getGlobalCodeRef(sourceAutoloadString);
                        if (isCodeDefined(sourceAutoload)) {
                            String sourceSubroutineName = this.sourcePackage + "::" + this.subName;
                            getGlobalVariable(sourceAutoloadString).set(sourceSubroutineName);
                            return apply(sourceAutoload, a, callContext);
                        }
                    }
                    String autoloadString = fullSubName.substring(0, fullSubName.lastIndexOf("::") + 2) + "AUTOLOAD";
                    RuntimeScalar autoload = GlobalVariable.getGlobalCodeRef(autoloadString);
                    if (isCodeDefined(autoload)) {
                        // Set $AUTOLOAD in the AUTOLOAD sub's compile-time package
                        // (see autoloadVarFor() for the reasoning).
                        String lookupPkg = fullSubName.substring(0, fullSubName.lastIndexOf("::"));
                        getGlobalVariable(autoloadVarFor(autoload, lookupPkg)).set(fullSubName);
                        return apply(autoload, a, callContext);
                    }
                    if (PerlRuntime.current().executionState().tailCallTrampolineDepth > 0) {
                        throw new PerlCompilerException("Goto undefined subroutine &" + fullSubName);
                    }
                    throw new PerlCompilerException("Undefined subroutine &" + fullSubName + " called");
                }
                throw new PerlCompilerException("Undefined subroutine called");
            }

            requireLvalueCallable(this, callContext, null);
            int effectiveContext = effectiveCallContext(this, callContext);

            // Debug mode: push args and track subroutine entry
            if (DebugState.isDebugMode()) {
                String debugSubName = (this.subName != null)
                        ? NameNormalizer.normalizeVariableName(this.subName, this.packageName != null ? this.packageName : "main")
                        : "";
                DebugState.pushArgs(a);
                DebugHooks.enterSubroutine(debugSubName);
            }
            PerlRuntime runtime = cachedRuntime != null
                    ? cachedRuntime : PerlRuntime.current();
            ExecutionRuntimeState executionState = runtime.executionState();
            org.perlonjava.runtime.CompilationRuntimeState compilationState =
                    runtime.compilationState;
            // Perl's delayed <$fh> diagnostic context belongs to the active
            // subroutine; a read in a helper must not leak after it returns.
            RuntimeIO.ReadlineDiagnosticContext callerReadlineContext =
                    RuntimeIO.captureReadlineDiagnosticContext();
            // Always push args for getCurrentArgs() support (used by List::Util::any/all/etc.)
            if (staged == null) {
                pushArgs(a, pristineArgsSnapshotRequired, isMapGrepBlock, executionState);
            } else {
                pushStagedArgs(staged, executionState);
            }
            pushCallContext(callContext, executionState);
            pushActiveCode(this, executionState);

            // A normal shared-args call inherits @_; a method dispatch is an
            // explicit call with a fresh argument frame even though it reaches
            // this same entry point. The dispatcher supplies a one-shot marker
            // so we can report Perl's caller()[4] value without changing the
            // invocation or argument-ownership path.
            boolean methodHasArgs = !executionState.methodCallHasArgsOverrides.isEmpty()
                    && executionState.methodCallHasArgsOverrides.pop();
            executionState.hasArgsStack.push(methodHasArgs);

            // Check deep recursion BEFORE pushing the callee's warning bits,
            // so the "Deep recursion on subroutine" warning is gated on the
            // caller's lexical warning bits (matching Perl's ckWARN at the
            // call site, not inside the callee).
            enterCall(executionState);
            // Push warning bits for FATAL warnings support
            String warningBits = getWarningBitsForCode(this, compilationState);
            if (warningBits != null) {
                WarningBitsRegistry.pushCurrent(warningBits, compilationState);
            }
            String savedRuntimeWarningBits = compilationState.runtimeWarningBits;
            compilationState.runtimeWarningBits = warningBits;
            Set<String> savedRuntimeDisabledWarnings =
                    compilationState.runtimeDisabledWarningCategories;
            compilationState.runtimeDisabledWarningCategories = lexicalDisabledWarningCategories;
            RuntimeScalar warningScopeScalar = currentWarningScopeScalar(runtime);
            int savedRuntimeWarningScope = enterCalleeWarningScope(warningScopeScalar);
            JvmClosureFrame closureFrame = jvmClosureFrameRequired
                    ? pushJvmClosureFrame() : null;
            boolean signatureCall = enterSignatureCall();
            int cleanupMark = MyVarCleanupStack.pushMark(executionState);
            try {
                validateNamedSignatureArguments(a);
                if (!signatureNamedParams.isEmpty() || "%".equals(signatureSlurpySigil)) {
                    popSignatureValidationCallerFrame();
                }
                RuntimeList result;
                // Prefer functional interface over MethodHandle for better performance
                if (this.subroutine != null) {
                    result = this.subroutine.apply(a, effectiveContext);
                } else if (isStatic) {
                    result = (RuntimeList) this.methodHandle.invoke(a, effectiveContext);
                } else {
                    result = (RuntimeList) this.methodHandle.invoke(this.codeObject, a, effectiveContext);
                }
                if (result instanceof RuntimeControlFlowList flow
                        && flow.getControlFlowType() != ControlFlowType.TAILCALL) {
                    // A non-local loop transfer can leave this generated CV
                    // through a returned marker instead of an exception. Retire
                    // its locals before finally discards the cleanup-stack mark.
                    MyVarCleanupStack.unwindTo(cleanupMark, executionState);
                }
                // Explicit return statements bypass the generated block's
                // ordinary return-list conversion. Validate the actual value
                // here so readonly literals remain invalid lvalue-sub returns
                // on both backends, including returns carried by map/grep
                // control-flow markers.
                if (isLvalueCode(this)) {
                    requireWritableLvalueReturn(callContext, result);
                }
                RuntimeList returned = detachTryExpressionLvalueResult(
                        coerceScalarCallResult(result, effectiveContext, callContext, !isLvalueCode(this)),
                        callContext);
                if (closureFrame != null) {
                    protectReturnedJvmClosures(closureFrame, returned);
                }
                return returned;
            } catch (PerlNonLocalReturnException e) {
                MyVarCleanupStack.unwindTo(cleanupMark, executionState);
                throw e;
            } catch (RuntimeException e) {
                if (!(e instanceof PerlExitException)) {
                    MyVarCleanupStack.unwindTo(cleanupMark, executionState);
                    MortalList.flush();
                }
                throw WarnDie.maybeInvokeUnhandledDieHandler(e);
            } finally {
                exitSignatureCall(signatureCall);
                compilationState.runtimeWarningBits = savedRuntimeWarningBits;
                compilationState.runtimeDisabledWarningCategories = savedRuntimeDisabledWarnings;
                restoreCallerWarningScope(warningScopeScalar, savedRuntimeWarningScope);
                if (warningBits != null) {
                    WarningBitsRegistry.popCurrent(compilationState);
                }
                if (executionState.myVarCleanupStack.size() > cleanupMark) {
                    MyVarCleanupStack.popMark(cleanupMark, executionState);
                }
                exitCall(executionState);
                if (closureFrame != null) {
                    popJvmClosureFrame(closureFrame);
                }
                popActiveCode(this, executionState, runtime.lifecycleState);
                // Eval blocks share their caller's diagnostic readline scope.
                // A normal subroutine restores it unless a newer input handle
                // was closed, which explicitly invalidates the old context.
                if (!isEvalBlock) callerReadlineContext.restoreUnlessClosed();
                popArgs(executionState); // also pops hasArgsStack — see popArgs() implementation
                finishActiveCodeOwnerRelease();
                if (DebugState.isDebugMode()) {
                    DebugHooks.exitSubroutine();
                    DebugState.popArgs();
                }
            }
        } catch (InvocationTargetException e) {
            Throwable targetException = e.getTargetException();
            // Handle fork-open completion (from exec in fork-open emulation)
            if (targetException instanceof ForkOpenCompleteException forkEx) {
                if (forkEx.boundaryCode != null && forkEx.boundaryCode != this) {
                    throw forkEx;
                }
                return forkOpenResult(forkEx, callContext);
            }
            if (targetException instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(targetException);
        } catch (ForkOpenCompleteException e) {
            // Handle fork-open completion (from exec in fork-open emulation)
            if (e.boundaryCode != null && e.boundaryCode != this) {
                throw e;
            }
            return forkOpenResult(e, callContext);
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    public RuntimeList apply(String subroutineName, RuntimeArray a, int callContext) {
        return apply(subroutineName, a, null, callContext);
    }

    private RuntimeList apply(String subroutineName, RuntimeArray a,
            CallArguments staged, int callContext) {
        if (boundRuntime != null && PerlRuntime.currentOrNull() != boundRuntime) {
            try (PerlRuntime.Binding ignored = boundRuntime.bind()) {
                return apply(subroutineName, a, staged, callContext);
            }
        }
        if (constantValue != null) {
            requireLvalueCallable(this, callContext, subroutineName);
            if (callContext == RuntimeContextType.LVALUE
                    || callContext == RuntimeContextType.LVALUE_LIST) {
                return lvalueConstantValue();
            }
            if (callContext == RuntimeContextType.SCALAR && constantValue.size() > 1) {
                return new RuntimeList(new RuntimeScalar(constantValue.size()));
            }
            return isConstantCv
                    ? constantValue.cloneScalars() : new RuntimeList(constantValue);
        }
        try {
            if (this.compilerSupplier != null) {
                this.compilerSupplier.get();
            }

            // Check if subroutine is defined (prefer functional interface over methodHandle)
            if (this.subroutine == null && this.methodHandle == null) {
                RuntimeScalar lateResolved = resolveLateDefinedForwardCodeRef(null, this);
                if (lateResolved != null) {
                    return apply(lateResolved, a, callContext);
                }
                String fullSubName = this.referenceOriginFqn != null
                        ? this.referenceOriginFqn
                        : (this.packageName != null && this.subName != null)
                                ? this.packageName + "::" + this.subName
                                : subroutineName;
                if (fullSubName != null && !fullSubName.isEmpty() && fullSubName.contains("::")) {
                    if (this.sourcePackage != null && !this.sourcePackage.isEmpty()) {
                        String sourceAutoloadString = this.sourcePackage + "::AUTOLOAD";
                        RuntimeScalar sourceAutoload = GlobalVariable.getGlobalCodeRef(sourceAutoloadString);
                        if (isCodeDefined(sourceAutoload)) {
                            String sourceSubroutineName = this.sourcePackage + "::" + this.subName;
                            getGlobalVariable(sourceAutoloadString).set(sourceSubroutineName);
                            return apply(sourceAutoload, a, callContext);
                        }
                    }
                    String autoloadString = fullSubName.substring(0, fullSubName.lastIndexOf("::") + 2) + "AUTOLOAD";
                    RuntimeScalar autoload = GlobalVariable.getGlobalCodeRef(autoloadString);
                    if (isCodeDefined(autoload)) {
                        // Set $AUTOLOAD in the AUTOLOAD sub's compile-time package
                        // (see autoloadVarFor() for the reasoning).
                        String lookupPkg = fullSubName.substring(0, fullSubName.lastIndexOf("::"));
                        getGlobalVariable(autoloadVarFor(autoload, lookupPkg)).set(fullSubName);
                        return apply(autoload, a, callContext);
                    }
                    throw new PerlCompilerException(undefinedSubroutineMessage(subroutineName, fullSubName));
                }
            throw new PerlCompilerException(undefinedSubroutineMessage(subroutineName, fullSubName));
            }

            requireLvalueCallable(this, callContext, subroutineName);
            int effectiveContext = effectiveCallContext(this, callContext);

            // Debug mode: push args and track subroutine entry
            if (DebugState.isDebugMode()) {
                String debugSubName;
                if (this.subName != null) {
                    debugSubName = NameNormalizer.normalizeVariableName(this.subName, this.packageName != null ? this.packageName : "main");
                } else if (subroutineName != null) {
                    debugSubName = subroutineName;
                } else {
                    debugSubName = "";
                }
                DebugState.pushArgs(a);
                DebugHooks.enterSubroutine(debugSubName);
            }
            // Always push args for getCurrentArgs() support (used by List::Util::any/all/etc.)
            if (staged == null) {
                pushArgs(a, pristineArgsSnapshotRequired, isMapGrepBlock);
            } else {
                pushStagedArgs(staged, PerlRuntime.current().executionState());
            }
            pushCallContext(callContext);
            // Keep delayed readline diagnostics scoped to this call frame.
            RuntimeIO.ReadlineDiagnosticContext callerReadlineContext =
                    RuntimeIO.captureReadlineDiagnosticContext();
            pushActiveCode(this);

            // hasArgs tracking for caller()[4]:
            // This is the 3-arg instance method, called from the 4-arg static apply(scalar, name, args[], ctx).
            // That static method is the "fresh args" path — used for normal func(args) and &func(args) calls,
            // which create a new @_ from the supplied arguments.
            // Perl's caller()[4] (hasargs) should be true (1) for these calls.
            // See also: the 2-arg instance method apply(array, ctx) which pushes false.
            hasArgsStack().push(true);

            // Check deep recursion BEFORE pushing the callee's warning bits,
            // so the "Deep recursion on subroutine" warning is gated on the
            // caller's lexical warning bits.
            enterCall();
            // Push warning bits for FATAL warnings support
            String warningBits = getWarningBitsForCode(this);
            if (warningBits != null) {
                WarningBitsRegistry.pushCurrent(warningBits);
            }
            String savedRuntimeWarningBits = WarningBitsRegistry.getRuntimeWarningBits();
            WarningBitsRegistry.setRuntimeWarningBits(warningBits);
            Set<String> savedRuntimeDisabledWarnings =
                    WarningBitsRegistry.getRuntimeDisabledWarningCategories();
            WarningBitsRegistry.setRuntimeDisabledWarningCategories(
                    lexicalDisabledWarningCategories);
            RuntimeScalar warningScopeScalar = currentWarningScopeScalar(PerlRuntime.current());
            int savedRuntimeWarningScope = enterCalleeWarningScope(warningScopeScalar);
            JvmClosureFrame closureFrame = jvmClosureFrameRequired
                    ? pushJvmClosureFrame() : null;
            boolean signatureCall = enterSignatureCall();
            // This overload can bind a callback to another PerlRuntime above.
            // Keep the mark here so its lexicals unwind before that binding ends.
            int cleanupMark = MyVarCleanupStack.pushMark();
            try {
                validateNamedSignatureArguments(a);
                if (!signatureNamedParams.isEmpty() || "%".equals(signatureSlurpySigil)) {
                    popSignatureValidationCallerFrame();
                }
                RuntimeList result;
                // Prefer functional interface over MethodHandle for better performance
                if (this.subroutine != null) {
                    result = this.subroutine.apply(a, effectiveContext);
                } else if (isStatic) {
                    result = (RuntimeList) this.methodHandle.invoke(a, effectiveContext);
                } else {
                    result = (RuntimeList) this.methodHandle.invoke(this.codeObject, a, effectiveContext);
                }
                if (result instanceof RuntimeControlFlowList flow
                        && flow.getControlFlowType() != ControlFlowType.TAILCALL) {
                    // This named-call overload is used by generated direct calls.
                    // A non-local loop transfer can return a marker through the
                    // generated CV, bypassing its ordinary scope teardown.
                    MyVarCleanupStack.unwindTo(cleanupMark);
                }
                RuntimeList returned = detachTryExpressionLvalueResult(
                        coerceScalarCallResult(result, effectiveContext, callContext, !isLvalueCode(this)),
                        callContext);
                if (closureFrame != null) {
                    protectReturnedJvmClosures(closureFrame, returned);
                }
                return returned;
            } catch (PerlNonLocalReturnException e) {
                MyVarCleanupStack.unwindTo(cleanupMark);
                throw e;
            } catch (RuntimeException e) {
                if (!(e instanceof PerlExitException)) {
                    MyVarCleanupStack.unwindTo(cleanupMark);
                    MortalList.flush();
                }
                throw WarnDie.maybeInvokeUnhandledDieHandler(e);
            } finally {
                exitSignatureCall(signatureCall);
                WarningBitsRegistry.setRuntimeWarningBits(savedRuntimeWarningBits);
                WarningBitsRegistry.setRuntimeDisabledWarningCategories(
                        savedRuntimeDisabledWarnings);
                restoreCallerWarningScope(warningScopeScalar, savedRuntimeWarningScope);
                if (warningBits != null) {
                    WarningBitsRegistry.popCurrent();
                }
                MyVarCleanupStack.popMark(cleanupMark);
                exitCall();
                if (closureFrame != null) {
                    popJvmClosureFrame(closureFrame);
                }
                popActiveCode(this);
                // Eval blocks share their caller's diagnostic readline scope.
                // A normal subroutine restores it unless a newer input handle
                // was closed, which explicitly invalidates the old context.
                if (!isEvalBlock) callerReadlineContext.restoreUnlessClosed();
                popArgs(); // also pops hasArgsStack — see popArgs() implementation
                finishActiveCodeOwnerRelease();
                if (DebugState.isDebugMode()) {
                    DebugHooks.exitSubroutine();
                    DebugState.popArgs();
                }
            }
        } catch (InvocationTargetException e) {
            Throwable targetException = e.getTargetException();
            // Handle fork-open completion (from exec in fork-open emulation)
            if (targetException instanceof ForkOpenCompleteException forkEx) {
                if (forkEx.boundaryCode != null && forkEx.boundaryCode != this) {
                    throw forkEx;
                }
                return forkOpenResult(forkEx, callContext);
            }
            if (targetException instanceof RuntimeException re) {
                throw re;
            }
            throw new RuntimeException(targetException);
        } catch (ForkOpenCompleteException e) {
            // Handle fork-open completion (from exec in fork-open emulation)
            if (e.boundaryCode != null && e.boundaryCode != this) {
                throw e;
            }
            return forkOpenResult(e, callContext);
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Converts fork-open captured output to a RuntimeList.
     * In list context, splits output into lines (like readline {@code <FH>}).
     * In scalar context, returns the entire output as a single scalar.
     */
    private static RuntimeList forkOpenOutputToList(String capturedOutput, int callContext) {
        if (RuntimeContextType.isListLike(callContext) && capturedOutput != null && !capturedOutput.isEmpty()) {
            // Split into lines preserving newlines (like Perl's <FH> in list context)
            RuntimeArray arr = new RuntimeArray();
            int start = 0;
            int len = capturedOutput.length();
            while (start < len) {
                int nlPos = capturedOutput.indexOf('\n', start);
                if (nlPos >= 0) {
                    arr.push(new RuntimeScalar(capturedOutput.substring(start, nlPos + 1)));
                    start = nlPos + 1;
                } else {
                    // Last line without trailing newline
                    arr.push(new RuntimeScalar(capturedOutput.substring(start)));
                    break;
                }
            }
            return new RuntimeList(arr);
        }
        return new RuntimeList(new RuntimeScalar(capturedOutput));
    }

    private static RuntimeList forkOpenResult(ForkOpenCompleteException exception, int callContext) {
        if (exception.boundaryCode == null) {
            return forkOpenOutputToList(exception.capturedOutput, callContext);
        }
        RuntimeList result = new RuntimeList();
        result.add(exception.fileHandle);
        return result;
    }

    /**
     * Returns a string representation of the CODE reference.
     *
     * @return a string representing the CODE reference
     */
    public String toStringRef() {
        RuntimeCode canonical = canonicalReferenceTarget();
        canonical.registerReferenceAddress();
        String ref = "CODE(0x" + canonical.referenceAddressHex() + ")";
        return (blessId == 0
                ? ref
                : NameNormalizer.getBlessDisplayStr(blessId) + "=" + ref);
    }

    /**
     * Returns an integer representation of the CODE reference.
     *
     * @return an integer representing the CODE reference
     */
    public int getIntRef() {
        return canonicalReferenceTarget().hashCode();
    }

    /**
     * Returns a double representation of the CODE reference.
     *
     * @return a double representing the CODE reference
     */
    public double getDoubleRef() {
        return canonicalReferenceTarget().hashCode();
    }

    /**
     * Returns a boolean representation of the CODE reference.
     *
     * @return true, indicating the presence of the CODE reference
     */
    public boolean getBooleanRef() {
        return true;
    }

    // Get the Scalar alias into an Array
    public RuntimeArray setArrayOfAlias(RuntimeArray arr) {
        arr.elementsAliased = true;
        RuntimeScalar alias = new RuntimeScalar(this);
        arr.elements.add(alias);
        arr.markOwnedAliasElement(alias);
        return arr;
    }

    public int countElements() {
        return 1;
    }

    public RuntimeList getList() {
        return new RuntimeList(this);
    }

    public RuntimeScalar scalar() {
        return new RuntimeScalar(this);
    }

    public boolean getBoolean() {
        return true;
    }

    public boolean getDefinedBoolean() {
        return true;
    }

    public RuntimeScalar createReference() {
        RuntimeScalar result = new RuntimeScalar();
        result.type = RuntimeScalarType.REFERENCE;  // Fixed: should be REFERENCE, not CODE
        result.value = this;
        return result;
    }

    public void addToArray(RuntimeArray array) {
        List<RuntimeScalar> elements = array.elements;
        elements.add(new RuntimeScalar(this));
    }

    public RuntimeScalar addToScalar(RuntimeScalar scalar) {
        return scalar.set(this);
    }

    public Iterator<RuntimeScalar> iterator() {
        return this.scalar().iterator();
    }

    public RuntimeArray setFromList(RuntimeList value) {
        throw new PerlCompilerException("Can't modify constant item in list assignment");
    }

    public RuntimeArray keys() {
        throw PerlCompilerException.atCurrentExecutionLocation(
                "Experimental keys on scalar is now forbidden at line 1.\n"
                + "Type of arg 1 to keys must be hash or array (not scalar) at line 1,");
    }

    public RuntimeArray values() {
        throw PerlCompilerException.atCurrentExecutionLocation(
                "Experimental values on scalar is now forbidden at line 1.\n"
                + "Type of arg 1 to values must be hash or array (not scalar) at line 1,");
    }

    public RuntimeList each(int ctx) {
        throw PerlCompilerException.atCurrentExecutionLocation(
                "Experimental each on scalar is now forbidden at line 1.\n"
                + "Type of arg 1 to each must be hash or array (not scalar) at line 1,");
    }

    public RuntimeScalar chop() {
        throw new PerlCompilerException("Can't modify anonymous subroutine");
    }

    public RuntimeScalar chomp() {
        throw new PerlCompilerException("Can't modify anonymous subroutine");
    }

    public RuntimeGlob undefine() {
        throw new PerlCompilerException("Can't modify anonymous subroutine");
    }

    public void dynamicSaveState() {
        throw new PerlCompilerException("Can't modify anonymous subroutine");
    }

    public void dynamicRestoreState() {
        throw new PerlCompilerException("Can't modify anonymous subroutine");
    }

    /**
     * Tracks one temporary BEGIN-package alias installed for eval STRING parsing.
     */
    public static final class EvalRuntimeAlias {
        final char sigil;
        final String fullName;
        final RuntimeBase value;
        RuntimeBase previousValue;
        boolean previousTemporary;
        boolean active = true;

        EvalRuntimeAlias(
                char sigil, String fullName, RuntimeBase value,
                RuntimeBase previousValue, boolean previousTemporary) {
            this.sigil = sigil;
            this.fullName = fullName;
            this.value = value;
            this.previousValue = previousValue;
            this.previousTemporary = previousTemporary;
        }
    }

    private record EvalBeginLexicalKey(String evalTag, Integer index, String name) {}

    /**
     * Container for runtime context during eval STRING compilation.
     * Holds both the runtime values and variable names so SpecialBlockParser can
     * match variables to their values.
     */
    public record EvalRuntimeContext(Object[] runtimeValues, String[] capturedEnv, String evalTag,
                                     List<EvalRuntimeAlias> aliases,
                                     Map<String, RuntimeBase> activeLexicals) {

        public EvalRuntimeContext(Object[] runtimeValues, String[] capturedEnv, String evalTag) {
            this(runtimeValues, capturedEnv, evalTag, new ArrayList<>(), Map.of());
        }

        /**
         * Get the runtime value for a variable by name.
         * <p>
         * IMPORTANT: The capturedEnv array includes all variables (including 'this', '@_', 'wantarray'),
         * but runtimeValues array skips the first skipVariables (currently 3).
         * So if @imports is at capturedEnv[5], its value is at runtimeValues[5-3=2].
         *
         * @param varName The variable name (e.g., "@imports", "$scalar")
         * @return The runtime value, or null if not found
         */
        public Object getRuntimeValue(String varName) {
            int skipVariables = 3; // 'this', '@_', 'wantarray'
            for (int i = skipVariables; i < capturedEnv.length; i++) {
                if (varName.equals(capturedEnv[i])) {
                    int runtimeIndex = i - skipVariables;
                    if (runtimeIndex >= 0 && runtimeIndex < runtimeValues.length) {
                        Object value = runtimeValues[runtimeIndex];
                        return value != null ? value : activeLexicals.get(varName);
                    }
                    return activeLexicals.get(varName);
                }
            }
            return null;
        }
    }

}
