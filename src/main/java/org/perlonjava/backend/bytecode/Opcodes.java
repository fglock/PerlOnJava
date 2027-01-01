package org.perlonjava.backend.bytecode;

// To check for duplicate or out-of-order opcode numbers, run:
//   perl dev/tools/check_opcodes.pl src/main/java/org/perlonjava/backend/bytecode/Opcodes.java
// To renumber the absolute block (284+) to fill gaps, add --renumber.

/**
 * Bytecode opcodes for the PerlOnJava interpreter.
 * <p>
 * Design: Pure register machine with 3-address code format.
 * Uses SHORT opcodes (0-32767) to support unlimited operation space.
 * <p>
 * CRITICAL: Keep opcodes CONTIGUOUS within functional groups for JVM
 * tableswitch optimization (O(1) vs O(log n) lookupswitch).
 * <p>
 * Register architecture is REQUIRED for control flow correctness:
 * Perl's GOTO/last/next/redo would corrupt a stack-based architecture.
 * <p>
 * Opcode Ranges:
 * - 0-113: Core operations (current)
 * - 114-199: Reserved for expansion
 * - 200-299: Reserved
 * - 300+: Future operator promotions (CONTIGUOUS blocks!)
 * <p>
 * Infrastructure: Bytecode already uses short[] array, compiler already
 * emits short values. Only the opcode type definitions changed.
 */
public class Opcodes {
    /** Metadata bit carried in a system/exec context operand for the
     * indirect-command form: {@code system/exec { PROGRAM } LIST}. */
    public static final int COMMAND_WITH_HANDLE_FLAG = 1 << 16;

    // =================================================================
    // CONTROL FLOW (0-4)
    // =================================================================

    /**
     * No operation (padding/alignment)
     */
    public static final short NOP = 0;

    /**
     * Return from subroutine: return rd
     * May return RuntimeControlFlowList for last/next/redo/goto
     */
    public static final short RETURN = 1;

    /**
     * Unconditional jump: pc = offset (absolute bytecode offset)
     */
    public static final short GOTO = 2;

    /**
     * Conditional jump: if (!rs) pc = offset
     */
    public static final short GOTO_IF_FALSE = 3;

    /**
     * Conditional jump: if (rs) pc = offset
     */
    public static final short GOTO_IF_TRUE = 4;

    // =================================================================
    // REGISTER OPERATIONS (5-9)
    // =================================================================

    /**
     * Register alias: rd = rs (shares reference, does NOT copy value)
     */
    public static final short ALIAS = 5;

    /**
     * Load from constant pool: rd = constants[index]
     */
    public static final short LOAD_CONST = 6;

    /**
     * Load cached integer: rd = RuntimeScalarCache.getScalarInt(immediate32)
     */
    public static final short LOAD_INT = 7;

    /**
     * Load string: rd = new RuntimeScalar(stringPool[index])
     */
    public static final short LOAD_STRING = 8;

    /**
     * Load undef: rd = new RuntimeScalar()
     */
    public static final short LOAD_UNDEF = 9;

    // =================================================================
    // VARIABLE ACCESS - GLOBAL (10-16)
    // =================================================================

    /**
     * Load global scalar: rd = GlobalVariable.getGlobalScalar(stringPool[index])
     */
    public static final short LOAD_GLOBAL_SCALAR = 10;

    /**
     * Store global scalar: GlobalVariable.getGlobalScalar(stringPool[index]).set(rs)
     */
    public static final short STORE_GLOBAL_SCALAR = 11;

    /**
     * Load global array: rd = GlobalVariable.getGlobalArray(stringPool[index])
     */
    public static final short LOAD_GLOBAL_ARRAY = 12;

    /**
     * Store global array: GlobalVariable.getGlobalArray(stringPool[index]).elements = rs
     */
    public static final short STORE_GLOBAL_ARRAY = 13;

    /**
     * Load global hash: rd = GlobalVariable.getGlobalHash(stringPool[index])
     */
    public static final short LOAD_GLOBAL_HASH = 14;

    /**
     * Store global hash: GlobalVariable.getGlobalHash(stringPool[index]).elements = rs
     */
    public static final short STORE_GLOBAL_HASH = 15;

    /**
     * Load global code: rd = GlobalVariable.getGlobalCodeRef(stringPool[index])
     */
    public static final short LOAD_GLOBAL_CODE = 16;

    // =================================================================
    // ARITHMETIC OPERATORS (17-26) - call org.perlonjava.runtime.operators.MathOperators
    // =================================================================

    /**
     * Addition: rd = MathOperators.add(rs1, rs2)
     */
    public static final short ADD_SCALAR = 17;

    /**
     * Subtraction: rd = MathOperators.subtract(rs1, rs2)
     */
    public static final short SUB_SCALAR = 18;

    /**
     * Multiplication: rd = MathOperators.multiply(rs1, rs2)
     */
    public static final short MUL_SCALAR = 19;

    /**
     * Division: rd = MathOperators.divide(rs1, rs2)
     */
    public static final short DIV_SCALAR = 20;

    /**
     * Modulus: rd = MathOperators.modulus(rs1, rs2)
     */
    public static final short MOD_SCALAR = 21;

    /**
     * Exponentiation: rd = MathOperators.power(rs1, rs2)
     */
    public static final short POW_SCALAR = 22;

    /**
     * Negation: rd = MathOperators.negate(rs)
     */
    public static final short NEG_SCALAR = 23;

    // Specialized unboxed operations (optimized for pure int math)

    /**
     * Addition with immediate: rd = rs + immediate32 (unboxed int fast path)
     */
    public static final short ADD_SCALAR_INT = 24;

    /**
     * Subtraction with immediate: rd = rs - immediate32 (unboxed int fast path)
     */
    public static final short SUB_SCALAR_INT = 25;

    /**
     * Multiplication with immediate: rd = rs * immediate32 (unboxed int fast path)
     */
    public static final short MUL_SCALAR_INT = 26;

    // =================================================================
    // STRING OPERATORS (27-30) - call org.perlonjava.runtime.operators.StringOperators
    // =================================================================

    /**
     * String concatenation: rd = StringOperators.concat(rs1, rs2)
     */
    public static final short CONCAT = 27;

    /**
     * String/list repetition: rd = Operator.repeat(rs1, rs2, ctx)
     */
    public static final short REPEAT = 28;

    /**
     * Substring: rd = StringOperators.substr(str_reg, offset_reg, length_reg)
     */
    public static final short SUBSTR = 29;

    /**
     * String length: rd = StringOperators.length(rs)
     */
    public static final short LENGTH = 30;

    // =================================================================
    // COMPARISON OPERATORS (31-38) - call org.perlonjava.runtime.operators.CompareOperators
    // =================================================================

    /**
     * Numeric comparison: rd = CompareOperators.compareNum(rs1, rs2)
     */
    public static final short COMPARE_NUM = 31;

    /**
     * String comparison: rd = CompareOperators.compareStr(rs1, rs2)
     */
    public static final short COMPARE_STR = 32;

    /**
     * Numeric equality: rd = CompareOperators.numericEqual(rs1, rs2)
     */
    public static final short EQ_NUM = 33;

    /**
     * Numeric inequality: rd = CompareOperators.numericNotEqual(rs1, rs2)
     */
    public static final short NE_NUM = 34;

    /**
     * Less than: rd = CompareOperators.numericLessThan(rs1, rs2)
     */
    public static final short LT_NUM = 35;

    /**
     * Greater than: rd = CompareOperators.numericGreaterThan(rs1, rs2)
     */
    public static final short GT_NUM = 36;

    /**
     * String equality: rd = CompareOperators.stringEqual(rs1, rs2)
     */
    public static final short EQ_STR = 37;

    /**
     * String inequality: rd = CompareOperators.stringNotEqual(rs1, rs2)
     */
    public static final short NE_STR = 38;

    /** Defined string equality: equ. */
    public static final short EQU_STR = 547;

    /** Defined string inequality: neu. */
    public static final short NEU_STR = 548;

    /** Defined numeric equality: ===. */
    public static final short STRICT_EQ_NUM = 552;

    /** Defined numeric inequality: !==. */
    public static final short STRICT_NE_NUM = 553;

    /** Defined numeric equality under {@code use integer}. */
    public static final short INTEGER_STRICT_EQ_NUM = 628;

    /** Defined numeric inequality under {@code use integer}. */
    public static final short INTEGER_STRICT_NE_NUM = 629;

    // =================================================================
    // LOGICAL OPERATORS (39-41)
    // =================================================================

    /**
     * Logical NOT: rd = !rs
     */
    public static final short NOT = 39;

    /**
     * Logical AND: rd = rs1 && rs2 (short-circuit handled in bytecode compiler)
     */
    public static final short AND = 40;

    /**
     * Logical OR: rd = rs1 || rs2 (short-circuit handled in bytecode compiler)
     */
    public static final short OR = 41;

    // =================================================================
    // ARRAY OPERATIONS (42-49) - use RuntimeArray API
    // =================================================================

    /**
     * Array element access: rd = array_reg.get(index_reg)
     */
    public static final short ARRAY_GET = 42;

    /**
     * Array element store with lvalue return: rd = array_reg[index_reg] = value_reg
     * Format: ARRAY_SET rd arrayReg indexReg valueReg
     * Returns the lvalue (array element) in rd for chained operations.
     */
    public static final short ARRAY_SET = 43;

    /**
     * Array push: array_reg.push(value_reg)
     */
    public static final short ARRAY_PUSH = 44;

    /**
     * Array pop: rd = array_reg.pop()
     */
    public static final short ARRAY_POP = 45;

    /**
     * Array shift: rd = array_reg.shift()
     */
    public static final short ARRAY_SHIFT = 46;

    /**
     * Array unshift: array_reg.unshift(value_reg)
     */
    public static final short ARRAY_UNSHIFT = 47;

    /**
     * Array size: rd = new RuntimeScalar(array_reg.size())
     */
    public static final short ARRAY_SIZE = 48;

    /**
     * Create array: rd = new RuntimeArray()
     */
    public static final short CREATE_ARRAY = 49;

    // =================================================================
    // HASH OPERATIONS (50-56) - use RuntimeHash API
    // =================================================================

    /**
     * Hash element access: rd = hash_reg.get(key_reg)
     */
    public static final short HASH_GET = 50;

    /**
     * Hash element store with lvalue return: rd = hash_reg{key_reg} = value_reg
     * Format: HASH_SET rd hashReg keyReg valueReg
     * Returns the lvalue (hash element) in rd for chained operations.
     */
    public static final short HASH_SET = 51;

    /**
     * Hash exists: rd = hash_reg.exists(key_reg)
     */
    public static final short HASH_EXISTS = 52;

    /**
     * Hash delete: rd = hash_reg.delete(key_reg, callContext)
     * The callContext operand is -1 when resolved from runtime context register r2.
     */
    public static final short HASH_DELETE = 53;

    /**
     * Hash keys: rd = hash_reg.keys()
     */
    public static final short HASH_KEYS = 54;

    /**
     * Hash values: rd = hash_reg.values()
     */
    public static final short HASH_VALUES = 55;

    /**
     * Create hash reference from list: rd = RuntimeHash.createHash(rs_list).createReference()
     */
    public static final short CREATE_HASH = 56;

    // =================================================================
    // SUBROUTINE CALLS (57-59) - RuntimeCode.apply
    // =================================================================

    /**
     * Call subroutine: rd = RuntimeCode.apply(coderef_reg, args_reg, context)
     * May return RuntimeControlFlowList for last/next/redo/goto
     */
    public static final short CALL_SUB = 57;

    /**
     * Call method: rd = RuntimeCode.call(obj_reg, method_name, args_reg, context, autobox_bindings)
     */
    public static final short CALL_METHOD = 58;

    /**
     * Call builtin: rd = BuiltinRegistry.call(builtin_id, args_reg, context)
     */
    public static final short CALL_BUILTIN = 59;

    // =================================================================
    // CONTEXT OPERATIONS (60-61)
    // =================================================================

    /**
     * Convert list/array to count in scalar context: rd = list.size()
     * Format: LIST_TO_COUNT rd rs
     */
    public static final short LIST_TO_COUNT = 60;

    /**
     * Scalar to list: rd = new RuntimeList(scalar_reg)
     */
    public static final short SCALAR_TO_LIST = 61;

    // =================================================================
    // CONTROL FLOW - SPECIAL (62-67) - RuntimeControlFlowList
    // =================================================================

    /**
     * Create LAST control flow: rd = new RuntimeControlFlowList(LAST, label_index)
     */
    public static final short CREATE_LAST = 62;

    /**
     * Create NEXT control flow: rd = new RuntimeControlFlowList(NEXT, label_index)
     */
    public static final short CREATE_NEXT = 63;

    /**
     * Create REDO control flow: rd = new RuntimeControlFlowList(REDO, label_index)
     */
    public static final short CREATE_REDO = 64;

    /**
     * Create GOTO control flow: rd = new RuntimeControlFlowList(GOTO, label_index)
     */
    public static final short CREATE_GOTO = 65;

    /**
     * Check if return value is control flow: rd = (rs instanceof RuntimeControlFlowList)
     */
    public static final short IS_CONTROL_FLOW = 66;

    /**
     * Get control flow type: rd = ((RuntimeControlFlowList)rs).getControlFlowType().ordinal()
     */
    public static final short GET_CONTROL_FLOW_TYPE = 67;

    // =================================================================
    // REFERENCE OPERATIONS (68-70)
    // =================================================================

    /**
     * Create scalar reference: rd = new RuntimeScalar(rs)
     */
    public static final short CREATE_REF = 68;

    /** Create a reference without vivifying a missing aggregate proxy. */
    public static final short CREATE_REF_NO_VIVIFY = 567;

    /**
     * Dereference: rd = rs.dereference()
     */
    public static final short DEREF = 69;

    /**
     * Type check: rd = new RuntimeScalar(rs.type.name())
     */
    public static final short GET_TYPE = 70;

    // =================================================================
    // MISCELLANEOUS (71-74)
    // =================================================================

    /**
     * Print to filehandle: print(rs_content, rs_filehandle)
     */
    public static final short PRINT = 71;

    /**
     * Say to filehandle: say(rs_content, rs_filehandle)
     */
    public static final short SAY = 72;

    /**
     * Die with message: die(rs)
     */
    public static final short DIE = 73;

    /**
     * Warn with message: warn(rs)
     */
    public static final short WARN = 74;

    // =================================================================
    // SUPERINSTRUCTIONS (75-90) - Combine common opcode sequences
    // These eliminate ALIAS overhead by doing operation + store in one step
    // =================================================================

    /**
     * Increment register in-place: rd = rd + 1 (combines ADD_SCALAR_INT + ALIAS)
     */
    public static final short INC_REG = 75;

    /**
     * Decrement register in-place: rd = rd - 1 (combines SUB_SCALAR_INT + ALIAS)
     */
    public static final short DEC_REG = 76;

    /**
     * Add and assign: rd = rd + rs (combines ADD_SCALAR + ALIAS when dest == src1)
     */
    public static final short ADD_ASSIGN = 77;

    /**
     * Add immediate and assign: rd = rd + imm (combines ADD_SCALAR_INT + ALIAS when dest == src)
     */
    public static final short ADD_ASSIGN_INT = 78;

    /**
     * Pre-increment: ++rd (calls RuntimeScalar.preAutoIncrement)
     */
    public static final short PRE_AUTOINCREMENT = 79;

    /**
     * Post-increment: rd++ (calls RuntimeScalar.postAutoIncrement)
     */
    public static final short POST_AUTOINCREMENT = 80;

    /**
     * Pre-decrement: --rd (calls RuntimeScalar.preAutoDecrement)
     */
    public static final short PRE_AUTODECREMENT = 81;

    /**
     * Post-decrement: rd-- (calls RuntimeScalar.postAutoDecrement)
     */
    public static final short POST_AUTODECREMENT = 82;

    // =================================================================
    // EVAL BLOCK SUPPORT (83-85) - Exception handling for eval blocks
    // =================================================================

    /**
     * EVAL_TRY: Mark start of eval block with exception handling
     * Format: [EVAL_TRY] [catch_offset_high] [catch_offset_low]
     * Effect: Sets up exception handler. If exception occurs, jump to catch_offset.
     * At start: Set $@ = ""
     */
    public static final short EVAL_TRY = 83;

    /**
     * EVAL_CATCH: Mark start of catch block
     * Format: [EVAL_CATCH] [rd] [context]
     * Effect: Exception object is captured, WarnDie.catchEval() is called to set $@,
     * and the context-appropriate eval result is stored in rd.
     */
    public static final short EVAL_CATCH = 84;

    /**
     * EVAL_END: Mark end of successful eval block
     * Format: [EVAL_END] [resultReg]
     * Effect: Flush eval temporaries while retaining the result, then clear $@.
     */
    public static final short EVAL_END = 85;

    /**
     * CREATE_LIST: Create RuntimeList from registers
     * Format: [CREATE_LIST] [rd] [count] [rs1] [rs2] ... [rsN]
     * Effect: rd = new RuntimeList(registers[rs1], registers[rs2], ..., registers[rsN])
     * <p>
     * Highly optimized for common cases:
     * - count=0: Creates empty RuntimeList
     * - count=1: Creates RuntimeList with single element
     * - count>1: Creates RuntimeList and adds all elements
     * <p>
     * This is the most performance-critical opcode for list operations.
     */
    public static final short CREATE_LIST = 86;

    // =================================================================
    // SLOW OPERATIONS (87) - Single opcode for rarely-used operations
    // =================================================================

    /**
     * SLOW_OP: Dispatch to rarely-used operation handler
     * Format: [SLOW_OP] [slow_op_id] [operands...]
     * Effect: Dispatches to SlowOpcodeHandler based on slow_op_id
     * <p>
     * This uses only ONE opcode number but supports 256 slow operations
     * via the slow_op_id byte parameter. Keeps main switch compact for
     * CPU i-cache optimization while allowing unlimited rare operations.
     * <p>
     * Philosophy:
     * - Fast operations (0-90): Direct opcodes in main switch
     * - Slow operations (via SLOW_OP): Delegated to SlowOpcodeHandler
     * <p>
     * Performance: Adds ~5ns overhead but keeps main loop ~10-15% faster.
     */
    public static final short SLOW_OP = 87;

    // =================================================================
    // STRING OPERATIONS (88)
    // =================================================================

    /**
     * Join list elements with separator: rd = join(rs_separator, rs_list)
     */
    public static final short JOIN = 88;

    // =================================================================
    // I/O OPERATIONS (89)
    // =================================================================

    /**
     * Select default output filehandle: rd = IOOperator.select(rs_list, SCALAR)
     */
    public static final short SELECT = 89;

    /**
     * Create range: rd = PerlRange.createRange(rs_start, rs_end)
     */
    public static final short RANGE = 90;

    /**
     * Random number: rd = Random.rand(rs_max)
     */
    public static final short RAND = 91;

    /**
     * Map operator: rd = ListOperators.map(list_reg, closure_reg, context)
     */
    public static final short MAP = 92;

    /**
     * Create empty array: rd = new RuntimeArray()
     */
    public static final short NEW_ARRAY = 93;

    /**
     * Create empty hash: rd = new RuntimeHash()
     */
    public static final short NEW_HASH = 94;

    /**
     * Set array from list: array_reg.setFromList(list_reg)
     */
    public static final short ARRAY_SET_FROM_LIST = 95;

    /** Replace array slots with the referents in a ref-alias RHS list. */
    public static final short ARRAY_SET_FROM_REFERENCE_LIST = 583;

    /**
     * Set hash from list: hash_reg = RuntimeHash.createHash(list_reg) then copy elements
     */
    public static final short HASH_SET_FROM_LIST = 96;

    /**
     * Store global code: GlobalVariable.getGlobalCodeRef().put(stringPool[nameIdx], codeRef)
     */
    public static final short STORE_GLOBAL_CODE = 97;

    /**
     * Create closure with captured variables: rd = createClosure(template, registers[rs1], registers[rs2], ...)
     * Format: CREATE_CLOSURE rd template_const_idx num_captures reg1 reg2 ...
     */
    public static final short CREATE_CLOSURE = 98;

    /**
     * Set scalar value: ((RuntimeScalar)registers[rd]).set((RuntimeScalar)registers[rs])
     * Format: SET_SCALAR rd rs
     * Used to set the value in a persistent scalar without overwriting the reference
     */
    public static final short SET_SCALAR = 99;

    /**
     * Grep operator: rd = ListOperators.grep(list_reg, closure_reg, context)
     */
    public static final short GREP = 100;

    /**
     * Sort operator: rd = ListOperators.sort(list_reg, closure_reg, package_name, context)
     */
    public static final short SORT = 101;

    /**
     * Defined operator: rd = defined(rs) - check if value is defined
     */
    public static final short DEFINED = 102;

    /**
     * Ref operator: rd = ref(rs) - get reference type as string
     */
    public static final short REF = 103;

    /**
     * Bless operator: rd = bless(rs_ref, rs_package) - bless a reference into a package
     */
    public static final short BLESS = 104;

    /**
     * ISA operator: rd = isa(rs_obj, rs_package) - check if object is instance of package
     */
    public static final short ISA = 105;

    // =================================================================
    // ITERATOR OPERATIONS - For efficient foreach loops
    // =================================================================

    /**
     * Create iterator: rd = rs.iterator() - get Iterator from Iterable
     */
    public static final short ITERATOR_CREATE = 106;

    /**
     * Check iterator: rd = iterator.hasNext() - returns boolean as RuntimeScalar
     */
    public static final short ITERATOR_HAS_NEXT = 107;

    /**
     * Get next element: rd = iterator.next() - returns RuntimeScalar
     */
    public static final short ITERATOR_NEXT = 108;

    /**
     * Superinstruction for foreach loops: check hasNext, get next element, or jump to target if done
     * Format: FOREACH_NEXT_OR_EXIT rd iter_reg exit_target(int)
     * If iterator.hasNext(): rd = iterator.next(), continue to next instruction
     * Else: pc = exit_target (absolute address, like GOTO)
     */
    public static final short FOREACH_NEXT_OR_EXIT = 109;

    // Compound assignment operators with overload support
    public static final short SUBTRACT_ASSIGN = 110;
    public static final short MULTIPLY_ASSIGN = 111;
    public static final short DIVIDE_ASSIGN = 112;
    public static final short MODULUS_ASSIGN = 113;

    // =================================================================
    // PHASE 2: SLOW_OP PROMOTIONS (114-154) - CONTIGUOUS RANGES
    // =================================================================
    // These operations were previously handled by SLOW_OP (opcode 87).
    // Now promoted to direct opcodes for better performance (~5ns saved).
    // IMPORTANT: Keep ranges CONTIGUOUS for JVM tableswitch optimization!

    // Group 1: Dereferencing (114-115) - CONTIGUOUS
    /**
     * Dereference array for multidimensional access: rd = deref_array(rs)
     */
    public static final short DEREF_ARRAY = 114;
    /**
     * Dereference hash for hashref access: rd = deref_hash(rs)
     */
    public static final short DEREF_HASH = 115;

    // Group 2: Slice Operations (116-121) - CONTIGUOUS
    /**
     * Array slice: rd = array.getSlice(indices_list)
     */
    public static final short ARRAY_SLICE = 116;
    /**
     * Array slice assignment: array.setSlice(indices, values)
     */
    public static final short ARRAY_SLICE_SET = 117;
    /**
     * Hash slice: rd = hash.getSlice(keys_list)
     */
    public static final short HASH_SLICE = 118;
    /**
     * Hash slice assignment: hash.setSlice(keys, values)
     */
    public static final short HASH_SLICE_SET = 119;
    /**
     * Hash slice delete: rd = hash.deleteSlice(keys_list, callContext)
     * The callContext operand is -1 when resolved from runtime context register r2.
     */
    public static final short HASH_SLICE_DELETE = 120;
    /**
     * List slice from index: rd = list[start..]
     */
    public static final short LIST_SLICE_FROM = 121;

    // Group 3: Array/String Ops (122-125) - CONTIGUOUS
    /**
     * Splice array: rd = Operator.splice(array, args_list)
     */
    public static final short SPLICE = 122;
    /**
     * Reverse array or string: rd = Operator.reverse(ctx, args...)
     */
    public static final short REVERSE = 123;
    /**
     * Split string into array: rd = Operator.split(pattern, args, ctx,
     * implicit_unicode_strings_u, bytes_mode)
     */
    public static final short SPLIT = 124;
    /**
     * String length: rd = length(string)
     */
    public static final short LENGTH_OP = 125;

    // Group 4: Exists/Delete (126-127) - CONTIGUOUS
    /**
     * Exists operator: rd = exists(key)
     */
    public static final short EXISTS = 126;
    /**
     * Delete operator: rd = delete(key)
     */
    public static final short DELETE = 127;

    // Group 5: Closure/Scope (128-131) - CONTIGUOUS
    /**
     * Retrieve BEGIN scalar: rd = PersistentVariable.retrieveBeginScalar(var_name, begin_id)
     */
    public static final short RETRIEVE_BEGIN_SCALAR = 128;
    /**
     * Retrieve BEGIN array: rd = PersistentVariable.retrieveBeginArray(var_name, begin_id)
     */
    public static final short RETRIEVE_BEGIN_ARRAY = 129;
    /**
     * Retrieve BEGIN hash: rd = PersistentVariable.retrieveBeginHash(var_name, begin_id)
     */
    public static final short RETRIEVE_BEGIN_HASH = 130;
    /**
     * Localize global variable: rd = GlobalRuntimeScalar.makeLocal(var_name)
     */
    public static final short LOCAL_SCALAR = 131;
    /**
     * Localize global array: rd = GlobalVariable.getGlobalArray(var_name) (dynamicSaveState via DynamicVariableManager)
     */
    public static final short LOCAL_ARRAY = 343;
    /**
     * Localize global hash: rd = GlobalVariable.getGlobalHash(var_name) (dynamicSaveState via DynamicVariableManager)
     */
    public static final short LOCAL_HASH = 344;

    // Group 6: System Calls (132-141) - CONTIGUOUS
    /**
     * chown(list, uid, gid)
     */
    public static final short CHOWN = 132;
    /**
     * rd = waitpid(pid, flags)
     */
    public static final short WAITPID = 133;
    /**
     * rd = fork()
     */
    public static final short FORK = 134;
    /**
     * rd = getppid()
     */
    public static final short GETPPID = 135;
    /**
     * rd = getpgrp(pid)
     */
    public static final short GETPGRP = 136;
    /**
     * setpgrp(pid, pgrp)
     */
    public static final short SETPGRP = 137;
    /**
     * rd = getpriority(which, who)
     */
    public static final short GETPRIORITY = 138;
    /**
     * setpriority(which, who, priority)
     */
    public static final short SETPRIORITY = 139;
    /**
     * rd = getsockopt(socket, level, optname)
     */
    public static final short GETSOCKOPT = 140;
    /**
     * setsockopt(socket, level, optname, optval)
     */
    public static final short SETSOCKOPT = 141;

    // Group 7: IPC Operations (142-148) - CONTIGUOUS
    /**
     * rd = syscall(number, args...)
     */
    public static final short SYSCALL = 142;
    /**
     * rd = semget(key, nsems, flags)
     */
    public static final short SEMGET = 143;
    /**
     * rd = semop(semid, opstring)
     */
    public static final short SEMOP = 144;
    /**
     * rd = msgget(key, flags)
     */
    public static final short MSGGET = 145;
    /**
     * rd = msgsnd(id, msg, flags)
     */
    public static final short MSGSND = 146;
    /**
     * rd = msgrcv(id, size, type, flags)
     */
    public static final short MSGRCV = 147;
    /**
     * rd = shmget(key, size, flags)
     */
    public static final short SHMGET = 148;

    // Group 8: Shared Memory (149-150) - CONTIGUOUS
    /**
     * rd = shmread(id, pos, size)
     */
    public static final short SHMREAD = 149;
    /**
     * shmwrite(id, pos, string)
     */
    public static final short SHMWRITE = 150;

    // Group 9: Special I/O (151-154) - CONTIGUOUS
    /**
     * rd = eval(string) - dynamic code evaluation
     */
    public static final short EVAL_STRING = 151;
    /**
     * rd = select(list) - set/get default output filehandle
     */
    public static final short SELECT_OP = 152;
    /**
     * rd = getGlobalIO(name) - load glob/filehandle from global variables
     */
    public static final short LOAD_GLOB = 153;
    /**
     * rd = Time.sleep(seconds) - sleep for specified seconds
     */
    public static final short SLEEP_OP = 154;
    /**
     * rd = Time.alarm(seconds) - set alarm timer
     */
    public static final short ALARM_OP = 155;

    // =================================================================
    // PHASE 3: OPERATORHANDLER PROMOTIONS (400-499) - Math Operators
    // =================================================================
    // IMPORTANT: Keep CONTIGUOUS for JVM tableswitch optimization!

    // Math Operators (400-409) - CONTIGUOUS
    /**
     * Power operator: rd = MathOperators.pow(rs1, rs2) - equivalent to rs1 ** rs2
     */
    public static final short OP_POW = 310;
    /**
     * Absolute value: rd = MathOperators.abs(rs) - equivalent to abs(rs)
     */
    public static final short OP_ABS = 156;
    /**
     * Integer conversion: rd = MathOperators.integer(rs) - equivalent to int(rs)
     */
    public static final short OP_INT = 157;

    /**
     * Prototype operator: rd = RuntimeCode.prototype(rs_coderef, package_name)
     * Format: PROTOTYPE rd rs package_name_idx(int)
     */
    public static final short PROTOTYPE = 158;

    /**
     * Quote regex operator: rd = RuntimeRegex.getQuotedRegex(pattern_reg, flags_reg)
     * Format: QUOTE_REGEX rd pattern_reg flags_reg implicit_unicode_strings_u warning_state warning_bits_index quote_construction named_character_metadata_index
     * quote_construction: 0 = match, 1 = scalar coercion, 2 = syntactic qr//.
     */
    public static final short QUOTE_REGEX = 159;

    /**
     * Less than or equal: rd = CompareOperators.numericLessThanOrEqual(rs1, rs2)
     */
    public static final short LE_NUM = 160;

    /**
     * Greater than or equal: rd = CompareOperators.numericGreaterThanOrEqual(rs1, rs2)
     */
    public static final short GE_NUM = 161;

    /**
     * String concatenation assignment: rd .= rs (appends rs to rd)
     * Format: STRING_CONCAT_ASSIGN rd rs
     */
    public static final short STRING_CONCAT_ASSIGN = 162;

    /**
     * Push variable to local stack: DynamicVariableManager.pushLocalVariable(rs)
     * Format: PUSH_LOCAL_VARIABLE rs
     */
    public static final short PUSH_LOCAL_VARIABLE = 163;

    /**
     * Store to glob: glob.set(rs)
     * Format: STORE_GLOB globReg valueReg
     */
    public static final short STORE_GLOB = 164;

    /**
     * Localize a typeglob: rd = DynamicVariableManager.pushLocalVariable(LOAD_GLOB(nameIdx))
     * Saves current glob state and returns the glob for potential assignment.
     * Format: LOCAL_GLOB rd nameIdx
     */
    public static final short LOCAL_GLOB = 340;

    /**
     * Localize a typeglob with dynamic name: rd = DynamicVariableManager.pushLocalVariable(LOAD_GLOB(normalize(rs)))
     * Like LOCAL_GLOB but the name comes from a register instead of the string pool.
     * Used for: local *{$name}
     * Format: LOCAL_GLOB_DYNAMIC rd rs
     */
    public static final short LOCAL_GLOB_DYNAMIC = 387;

    /**
     * Localize a typeglob through a glob reference: rd = pushLocalVariable(*rs).
     * Used for: local *$globref
     * Format: LOCAL_GLOB_REF rd rs
     */
    public static final short LOCAL_GLOB_REF = 549;

    /**
     * Localize a package scalar whose name is supplied at runtime.
     * Format: LOCAL_SCALAR_DYNAMIC rd rs
     * Used for: local $$name
     */
    public static final short LOCAL_SCALAR_DYNAMIC = 554;

    /**
     * Flip-flop operator: rd = ScalarFlipFlopOperator.evaluate(flipFlopId, rs1, rs2)
     * flipFlopId is a unique per-call-site int constant.
     * Format: FLIP_FLOP rd flipFlopId rs1 rs2 leftIsLineNumber rightIsLineNumber
     */
    public static final short FLIP_FLOP = 341;

    /**
     * Open file: rd = IOOperator.open(ctx, args...)
     * Format: OPEN rd ctx argsReg
     */
    public static final short OPEN = 165;

    /**
     * Read line from filehandle: rd = Readline.readline(fh_ref, ctx)
     * Format: READLINE rd fhReg ctx
     */
    public static final short READLINE = 166;

    /**
     * Match regex: rd = RuntimeRegex.matchRegex(string, regex, ctx)
     * Format: MATCH_REGEX rd stringReg regexReg ctx bytesMode target_name_index
     */
    public static final short MATCH_REGEX = 167;

    /**
     * Chomp: rd = rs.chomp()
     * Format: CHOMP rd rs
     */
    public static final short CHOMP = 168;

    /**
     * Get wantarray context: rd = Operator.wantarray(wantarrayReg)
     * Format: WANTARRAY rd wantarrayReg
     */
    public static final short WANTARRAY = 169;

    /**
     * Require module or version: rd = ModuleOperators.require(rs)
     * Format: REQUIRE rd rs fileScopeCallSite callSiteLine
     */
    public static final short REQUIRE = 170;

    /**
     * Get regex position: rd = rs.pos() (returns lvalue for assignment)
     * Format: POS rd rs bytes
     */
    public static final short POS = 171;

    /**
     * Find substring position: rd = StringOperators.index(str, substr, pos)
     * Format: INDEX rd str substr pos
     */
    public static final short INDEX = 172;

    /**
     * Find substring position from end: rd = StringOperators.rindex(str, substr, pos)
     * Format: RINDEX rd str substr pos
     */
    public static final short RINDEX = 173;

    /**
     * Bitwise AND assignment: target &= value
     * Format: BITWISE_AND_ASSIGN target value
     */
    public static final short BITWISE_AND_ASSIGN = 174;

    /**
     * Bitwise OR assignment: target |= value
     * Format: BITWISE_OR_ASSIGN target value
     */
    public static final short BITWISE_OR_ASSIGN = 175;

    /**
     * Bitwise XOR assignment: target ^= value
     * Format: BITWISE_XOR_ASSIGN target value
     */
    public static final short BITWISE_XOR_ASSIGN = 176;

    /**
     * String bitwise AND assignment: target &.= value
     * Format: STRING_BITWISE_AND_ASSIGN target value
     */
    public static final short STRING_BITWISE_AND_ASSIGN = 177;

    /**
     * String bitwise OR assignment: target |.= value
     * Format: STRING_BITWISE_OR_ASSIGN target value
     */
    public static final short STRING_BITWISE_OR_ASSIGN = 178;

    /**
     * String bitwise XOR assignment: target ^.= value
     * Format: STRING_BITWISE_XOR_ASSIGN target value
     */
    public static final short STRING_BITWISE_XOR_ASSIGN = 179;

    /**
     * Numeric bitwise AND: rd = rs1 binary& rs2
     * Format: BITWISE_AND_BINARY rd rs1 rs2
     */
    public static final short BITWISE_AND_BINARY = 180;

    /**
     * Numeric bitwise OR: rd = rs1 binary| rs2
     * Format: BITWISE_OR_BINARY rd rs1 rs2
     */
    public static final short BITWISE_OR_BINARY = 181;

    /**
     * Numeric bitwise XOR: rd = rs1 binary^ rs2
     * Format: BITWISE_XOR_BINARY rd rs1 rs2
     */
    public static final short BITWISE_XOR_BINARY = 182;

    /**
     * String bitwise AND: rd = rs1 &. rs2
     * Format: STRING_BITWISE_AND rd rs1 rs2
     */
    public static final short STRING_BITWISE_AND = 183;

    /**
     * String bitwise OR: rd = rs1 |. rs2
     * Format: STRING_BITWISE_OR rd rs1 rs2
     */
    public static final short STRING_BITWISE_OR = 184;

    /**
     * String bitwise XOR: rd = rs1 ^. rs2
     * Format: STRING_BITWISE_XOR rd rs1 rs2
     */
    public static final short STRING_BITWISE_XOR = 185;

    /**
     * Numeric bitwise NOT: rd = binary~ rs
     * Format: BITWISE_NOT_BINARY rd rs
     */
    public static final short BITWISE_NOT_BINARY = 186;

    /**
     * String bitwise NOT: rd = ~. rs
     * Format: BITWISE_NOT_STRING rd rs
     */
    public static final short BITWISE_NOT_STRING = 187;

    // =================================================================
    // FILE TEST AND STAT OPERATIONS
    // =================================================================

    /**
     * stat operator: rd = stat(rs) [context]
     * Format: STAT rd rs ctx
     */
    public static final short STAT = 188;

    /**
     * lstat operator: rd = lstat(rs) [context]
     * Format: LSTAT rd rs ctx
     */
    public static final short LSTAT = 189;

    // File test operators (unary operators returning boolean or value)
    /**
     * -r FILE: readable
     */
    public static final short FILETEST_R = 190;
    /**
     * -w FILE: writable
     */
    public static final short FILETEST_W = 191;
    /**
     * -x FILE: executable
     */
    public static final short FILETEST_X = 192;
    /**
     * -o FILE: owned by effective uid
     */
    public static final short FILETEST_O = 193;
    /**
     * -R FILE: readable by real uid
     */
    public static final short FILETEST_R_REAL = 194;
    /**
     * -W FILE: writable by real uid
     */
    public static final short FILETEST_W_REAL = 195;
    /**
     * -X FILE: executable by real uid
     */
    public static final short FILETEST_X_REAL = 196;
    /**
     * -O FILE: owned by real uid
     */
    public static final short FILETEST_O_REAL = 197;
    /**
     * -e FILE: exists
     */
    public static final short FILETEST_E = 198;
    /**
     * -z FILE: zero size
     */
    public static final short FILETEST_Z = 199;
    /**
     * -s FILE: size in bytes
     */
    public static final short FILETEST_S = 200;
    /**
     * -f FILE: plain file
     */
    public static final short FILETEST_F = 201;
    /**
     * -d FILE: directory
     */
    public static final short FILETEST_D = 202;
    /**
     * -l FILE: symbolic link
     */
    public static final short FILETEST_L = 203;
    /**
     * -p FILE: named pipe
     */
    public static final short FILETEST_P = 204;
    /**
     * -S FILE: socket
     */
    public static final short FILETEST_S_UPPER = 205;
    /**
     * -b FILE: block special
     */
    public static final short FILETEST_B = 206;
    /**
     * -c FILE: character special
     */
    public static final short FILETEST_C = 207;
    /**
     * -t FILE: tty
     */
    public static final short FILETEST_T = 208;
    /**
     * -u FILE: setuid
     */
    public static final short FILETEST_U = 209;
    /**
     * -g FILE: setgid
     */
    public static final short FILETEST_G = 210;
    /**
     * -k FILE: sticky bit
     */
    public static final short FILETEST_K = 211;
    /**
     * -T FILE: text file
     */
    public static final short FILETEST_T_UPPER = 212;
    /**
     * -B FILE: binary file
     */
    public static final short FILETEST_B_UPPER = 213;
    /**
     * -M FILE: modification age (days)
     */
    public static final short FILETEST_M = 214;
    /**
     * -A FILE: access age (days)
     */
    public static final short FILETEST_A = 215;
    /**
     * -C FILE: inode change age (days)
     */
    public static final short FILETEST_C_UPPER = 216;

    /**
     * Match regex (negated): rd = !RuntimeRegex.matchRegex(string, regex, ctx)
     * Format: MATCH_REGEX_NOT rd stringReg regexReg ctx
     */
    public static final short MATCH_REGEX_NOT = 217;

    // =================================================================
    // LOOP CONTROL OPERATIONS - last/next/redo
    // =================================================================

    /**
     * Loop last: Jump to end of loop or return RuntimeControlFlowList for non-local
     * Format: LAST labelIndex
     * labelIndex: index into stringPool for label name (or -1 for unlabeled)
     */
    public static final short LAST = 218;

    /**
     * Loop next: Jump to continue/next label or return RuntimeControlFlowList for non-local
     * Format: NEXT labelIndex
     * labelIndex: index into stringPool for label name (or -1 for unlabeled)
     */
    public static final short NEXT = 219;

    /**
     * Loop redo: Jump to start of loop or return RuntimeControlFlowList for non-local
     * Format: REDO labelIndex
     * labelIndex: index into stringPool for label name (or -1 for unlabeled)
     */
    public static final short REDO = 220;

    /**
     * Transliterate operator: Apply tr/// or y/// pattern to string
     * Format: TR_TRANSLITERATE rd searchReg replaceReg modifiersReg targetReg context
     * rd: destination register for result (count of transliterated characters)
     * searchReg: register containing search pattern (RuntimeScalar)
     * replaceReg: register containing replacement pattern (RuntimeScalar)
     * modifiersReg: register containing modifiers string (RuntimeScalar)
     * targetReg: register containing target variable to modify (RuntimeScalar)
     * context: call context (SCALAR/LIST/VOID)
     */
    public static final short TR_TRANSLITERATE = 221;

    // =================================================================
    // SHIFT AND COMPOUND ASSIGNMENT OPERATORS (222-229) - CONTIGUOUS
    // =================================================================

    /**
     * Left shift: rd = rs1 << rs2
     */
    public static final short LEFT_SHIFT = 222;

    /**
     * Right shift: rd = rs1 >> rs2
     */
    public static final short RIGHT_SHIFT = 223;

    /**
     * String repetition assignment: target x= value
     */
    public static final short REPEAT_ASSIGN = 224;

    /**
     * Exponentiation assignment: target **= value
     */
    public static final short POW_ASSIGN = 225;

    /**
     * Left shift assignment: target <<= value
     */
    public static final short LEFT_SHIFT_ASSIGN = 226;

    /**
     * Right shift assignment: target >>= value
     */
    public static final short RIGHT_SHIFT_ASSIGN = 227;

    /**
     * Logical AND assignment: target &&= value
     */
    public static final short LOGICAL_AND_ASSIGN = 228;

    /**
     * Logical OR assignment: target ||= value
     */
    public static final short LOGICAL_OR_ASSIGN = 229;

    // =================================================================
    // MANUAL OPCODE ADDITIONS
    // Add new custom opcodes HERE (before LASTOP), not in the generated section below.
    // The GENERATED_OPCODES section is automatically regenerated and will overwrite any manual additions.
    // After adding an opcode here, increment LASTOP to match the highest opcode number.
    // =================================================================

    /**
     * Glob slot access: rd = glob.hashDerefGetNonStrict(key, "main")
     * Used for *X{HASH} style access to glob slots
     */
    public static final short GLOB_SLOT_GET = 230;

    /**
     * Store via symbolic reference: GlobalVariable.getGlobalVariable(nameReg.toString()).set(valueReg)
     * Format: STORE_SYMBOLIC_SCALAR nameReg valueReg
     */
    public static final short STORE_SYMBOLIC_SCALAR = 231;

    /**
     * Load via symbolic reference: rd = GlobalVariable.getGlobalVariable(nameReg.toString()).get()
     * Format: LOAD_SYMBOLIC_SCALAR rd nameReg
     */
    public static final short LOAD_SYMBOLIC_SCALAR = 232;

    /**
     * File test on cached handle '_': rd = FileTestOperator.fileTestLastHandle(operator)
     * Format: FILETEST_LASTHANDLE rd operator_string_idx
     */
    public static final short FILETEST_LASTHANDLE = 233;

    /**
     * sprintf($format, @args): rd = SprintfOperator.sprintf(formatReg, argsListReg)
     * Format: SPRINTF rd formatReg argsListReg
     */
    public static final short SPRINTF = 234;

    /**
     * sprintf($format, @args) under {@code use bytes}.
     * Format: SPRINTF_BYTES rd formatReg argsListReg
     */
    public static final short SPRINTF_BYTES = 545;

    /**
     * chop($x): rd = StringOperators.chopScalar(scalarReg) - modifies in place
     * Format: CHOP rd scalarReg
     */
    public static final short CHOP = 235;

    /**
     * Get replacement regex: rd = RuntimeRegex.getReplacementRegex(pattern, replacement, flags)
     * Format: GET_REPLACEMENT_REGEX rd pattern_reg replacement_reg flags_reg args_reg implicit_unicode_strings_u warning_state bytes_substitution
     */
    public static final short GET_REPLACEMENT_REGEX = 236;

    /**
     * substr with variable args: rd = Operator.substr(ctx, args...)
     * Format: SUBSTR_VAR rd argsListReg ctx
     */
    public static final short SUBSTR_VAR = 237;

    /**
     * tie($var, $classname, @args): rd = TieOperators.tie(ctx, argsListReg)
     * Format: TIE rd argsListReg context
     */
    public static final short TIE = 238;

    /**
     * untie($var): rd = TieOperators.untie(ctx, argsListReg)
     * Format: UNTIE rd argsListReg context
     */
    public static final short UNTIE = 239;

    /**
     * tied($var): rd = TieOperators.tied(ctx, argsListReg)
     * Format: TIED rd argsListReg context
     */
    public static final short TIED = 240;

    // =================================================================
    // BUILT-IN FUNCTION OPCODES (241-283)
    // Generated by dev/tools/generate_opcode_handlers.pl
    // DO NOT EDIT MANUALLY - regenerate using the tool

    // GENERATED_OPCODES_START

    // scalar binary operations (atan2, eq, ne, lt, le, gt, ge, cmp, etc.)
    public static final short ATAN2 = 241;
    public static final short BINARY_AND = 242;
    public static final short BINARY_OR = 243;
    public static final short BINARY_XOR = 244;
    public static final short EQ = 245;
    public static final short NE = 246;
    public static final short LT = 247;
    public static final short LE = 248;
    public static final short GT = 249;
    public static final short GE = 250;
    public static final short CMP = 251;
    public static final short X = 252;

    // scalar unary operations (chr, ord, abs, sin, cos, lc, uc, etc.)
    public static final short INT = 253;
    public static final short LOG = 254;
    public static final short SQRT = 255;
    public static final short COS = 256;
    public static final short SIN = 257;
    public static final short EXP = 258;
    public static final short ABS = 259;
    public static final short BINARY_NOT = 260;
    public static final short INTEGER_BITWISE_NOT = 261;
    public static final short ORD = 262;
    public static final short ORD_BYTES = 263;
    public static final short OCT = 264;
    public static final short HEX = 265;
    public static final short SRAND = 266;
    public static final short CHR = 267;
    public static final short CHR_BYTES = 268;
    public static final short LENGTH_BYTES = 269;
    public static final short QUOTEMETA = 270;
    public static final short FC = 271;
    public static final short LC = 272;
    public static final short LCFIRST = 273;
    public static final short UC = 274;
    public static final short UCFIRST = 275;
    public static final short SLEEP = 276;
    public static final short TELL = 277;
    public static final short RMDIR = 278;
    public static final short CLOSEDIR = 279;
    public static final short REWINDDIR = 280;
    public static final short TELLDIR = 281;
    public static final short CHDIR = 282;
    public static final short EXIT = 283;
    // GENERATED_OPCODES_END

    // Miscellaneous operators with context-sensitive signatures (284-301)
    // These use absolute numbers to avoid shifting generated opcodes
    public static final short CHMOD = 284;
    public static final short UNLINK = 285;
    public static final short UTIME = 286;
    public static final short RENAME = 287;
    public static final short LINK = 288;
    public static final short READLINK = 289;
    public static final short UMASK = 290;
    public static final short GETC = 291;
    public static final short FILENO = 292;
    public static final short QX = 293;  // backticks
    public static final short SYSTEM = 294;
    public static final short CALLER = 295;
    public static final short EACH = 296;
    public static final short PACK = 297;
    public static final short VEC = 298;
    public static final short LOCALTIME = 299;
    public static final short GMTIME = 300;
    public static final short CRYPT = 301;

    /**
     * Superinstruction: save dynamic level BEFORE makeLocal, then localize global scalar.
     * Atomically: levelReg = getLocalLevel(), rd = makeLocal(stringPool[nameIdx]).
     * The saved pre-push level is used by POP_LOCAL_LEVEL after the loop to fully restore $_.
     * Format: LOCAL_SCALAR_SAVE_LEVEL rd levelReg nameIdx
     */
    public static final short LOCAL_SCALAR_SAVE_LEVEL = 302;

    /**
     * Restore DynamicVariableManager to a previously saved local level.
     * Matches JVM compiler's DynamicVariableManager.popToLocalLevel(savedLevel) call.
     * Format: POP_LOCAL_LEVEL rs
     */
    public static final short POP_LOCAL_LEVEL = 303;

    /**
     * Save current DynamicVariableManager local level into register rd.
     * Used to bracket scoped package blocks so local pushes (PUSH_PACKAGE etc) are restored.
     * Format: GET_LOCAL_LEVEL rd
     */
    public static final short GET_LOCAL_LEVEL = 339;

    /**
     * Superinstruction: foreach loop step for a global loop variable (e.g. $_).
     * Combines: hasNext check, next() into varReg, aliasGlobalVariable(name, varReg), conditional exit.
     * If iterator has next: varReg = next(), aliasGlobalVariable(name, varReg), fall through.
     * If iterator exhausted: jump to exitTarget (absolute address).
     * Format: FOREACH_GLOBAL_NEXT_OR_EXIT varReg iterReg nameIdx exitTarget
     */
    public static final short FOREACH_GLOBAL_NEXT_OR_EXIT = 304;

    /** Restore the package scalar saved around an implicit foreach topic alias. */
    public static final short RESTORE_FOREACH_GLOBAL_SCALAR = 563;
    public static final short REJECT_READONLY_CAPTURE_ASSIGNMENT = 564;

    /** Reject localizing through an actual reference; symbolic names remain valid. */
    public static final short REJECT_LOCALIZE_REFERENCE = 565;

    /** Unicode-aware quotemeta selected under the lexical unicode_strings feature. */
    public static final short QUOTEMETA_UNICODE = 630;

    /**
     * Unpack binary data into a list of scalars.
     * Format: UNPACK rd argsReg ctx
     */
    public static final short UNPACK = 305;

    /**
     * Set current package at runtime (non-scoped: package Foo;).
     * Format: SET_PACKAGE nameIdx
     * Effect: Updates InterpreterState current frame's packageName to stringPool[nameIdx]
     */
    public static final short SET_PACKAGE = 306;

    // =================================================================
    // I/O OPERATORS (309-329) - truly new ones not already defined above
    // Note: OPEN=165, READLINE=166, TELL=LASTOP+37 already exist
    // =================================================================
    /**
     * close FILEHANDLE: Format: CLOSE rd argsReg ctx
     */
    public static final short CLOSE = 309;
    /**
     * binmode FILEHANDLE,LAYER: Format: BINMODE rd argsReg ctx
     */
    public static final short BINMODE = 311;
    /**
     * seek FILEHANDLE,POS,WHENCE: Format: SEEK rd argsReg ctx
     */
    public static final short SEEK = 312;
    /**
     * eof FILEHANDLE: Format: EOF_OP rd argsReg ctx
     */
    public static final short EOF_OP = 313;
    /**
     * sysread FILEHANDLE,SCALAR,LENGTH: Format: SYSREAD rd argsReg ctx
     */
    public static final short SYSREAD = 314;
    /**
     * syswrite FILEHANDLE,SCALAR: Format: SYSWRITE rd argsReg ctx
     */
    public static final short SYSWRITE = 315;
    /**
     * sysopen FILEHANDLE,FILENAME,MODE: Format: SYSOPEN rd argsReg ctx
     */
    public static final short SYSOPEN = 316;
    /**
     * socket SOCKET,DOMAIN,TYPE,PROTOCOL: Format: SOCKET rd argsReg ctx
     */
    public static final short SOCKET = 317;
    /**
     * bind SOCKET,NAME: Format: BIND rd argsReg ctx
     */
    public static final short BIND = 318;
    /**
     * connect SOCKET,NAME: Format: CONNECT rd argsReg ctx
     */
    public static final short CONNECT = 319;
    /**
     * listen SOCKET,QUEUESIZE: Format: LISTEN rd argsReg ctx
     */
    public static final short LISTEN = 320;
    /**
     * write FILEHANDLE: Format: WRITE rd argsReg ctx
     */
    public static final short WRITE = 321;
    /**
     * formline PICTURE,LIST: Format: FORMLINE rd argsReg ctx
     */
    public static final short FORMLINE = 322;
    /**
     * printf FILEHANDLE,FORMAT,LIST: Format: PRINTF rd argsReg ctx
     */
    public static final short PRINTF = 323;
    /**
     * accept NEWSOCKET,GENERICSOCKET: Format: ACCEPT rd argsReg ctx
     */
    public static final short ACCEPT = 324;
    /**
     * sysseek FILEHANDLE,POS,WHENCE: Format: SYSSEEK rd argsReg ctx
     */
    public static final short SYSSEEK = 325;
    /**
     * truncate FILEHANDLE,LENGTH: Format: TRUNCATE rd argsReg ctx
     */
    public static final short TRUNCATE = 326;
    /**
     * flock FILEHANDLE,OPERATION: Format: FLOCK rd argsReg ctx
     */
    public static final short FLOCK = 385;
    /**
     * read FILEHANDLE,SCALAR,LENGTH: Format: READ rd argsReg ctx
     */
    public static final short READ = 327;

    /**
     * opendir DIRHANDLE,EXPR: Format: OPENDIR rd argsReg ctx
     */
    public static final short OPENDIR = 328;
    /**
     * readdir DIRHANDLE: Format: READDIR rd argsReg ctx
     */
    public static final short READDIR = 329;
    /**
     * seekdir DIRHANDLE,POS: Format: SEEKDIR rd argsReg ctx
     */
    public static final short SEEKDIR = 330;

    /**
     * Enter scoped package block (package Foo { ...).
     * Format: PUSH_PACKAGE nameIdx
     * Effect: Saves current packageName, sets new one
     */
    public static final short PUSH_PACKAGE = 307;

    /**
     * Exit scoped package block (closing } of package Foo { ...).
     * Format: POP_PACKAGE
     * Effect: Restores previous packageName
     */
    public static final short POP_PACKAGE = 308;

    /**
     * Dereference a scalar as a glob: rd = rs.globDerefNonStrict(currentPackage)
     * Used for $ref->** postfix glob deref
     * Format: DEREF_GLOB rd rs nameIdx(currentPackage)
     */
    public static final short DEREF_GLOB = 331;

    /**
     * Load glob by runtime name (symbolic ref): rd = GlobalVariable.getGlobalIO(normalize(nameReg, pkg))
     * Used for *{"name"} = value typeglob assignment with dynamic name
     * Format: LOAD_GLOB_DYNAMIC rd nameReg pkgIdx
     */
    public static final short LOAD_GLOB_DYNAMIC = 332;

    /**
     * Scalar dereference (strict refs): rd = rs.scalarDeref()
     * Throws "Can't use string as a SCALAR ref while strict refs in use" for non-refs.
     * Matches JVM path: scalarDeref() — used when strict refs is enabled.
     * Format: DEREF_SCALAR_STRICT rd rs
     */
    public static final short DEREF_SCALAR_STRICT = 333;

    /**
     * Scalar dereference (no strict refs): rd = rs.scalarDerefNonStrict(pkg)
     * Allows symbolic references (string name -> global variable lookup).
     * Matches JVM path: scalarDerefNonStrict(pkg) — used when strict refs is disabled.
     * Format: DEREF_SCALAR_NONSTRICT rd rs pkgIdx
     */
    public static final short DEREF_SCALAR_NONSTRICT = 334;

    /**
     * Load v-string literal: rd = new RuntimeScalar(stringPool[index]) with type=VSTRING
     * Mirrors JVM EmitLiteral handling of isVString nodes.
     * Format: LOAD_VSTRING rd strIndex
     */
    public static final short LOAD_VSTRING = 335;

    /**
     * Convert list/array to its last element in scalar context: rd = list.scalar()
     * A list in scalar context returns its last element (Perl semantics).
     * Contrast with LIST_TO_COUNT which returns list size.
     * Format: LIST_TO_SCALAR rd rs
     */
    public static final short LIST_TO_SCALAR = 336;

    /**
     * Glob operator: rd = ScalarGlobOperator.evaluate(globId, patternReg, ctx)
     * Mirrors JVM EmitOperator.handleGlobBuiltin — uses a per-call-site globId for
     * scalar-context iteration state across calls.
     * Format: GLOB_OP rd globId patternReg ctx
     */
    public static final short GLOB_OP = 337;

    /**
     * Execute a file: rd = ModuleOperators.doFile(fileReg, ctx)
     * Implements Perl's do FILE operator.
     * Format: DO_FILE rd fileReg ctx
     */
    public static final short DO_FILE = 338;

    /**
     * Hash key/value slice: rd = hash.getKeyValueSlice(keys_list)
     * Perl: %hash{keys} returns alternating key/value pairs.
     * Format: HASH_KEYVALUE_SLICE rd hashReg keysListReg
     */
    public static final short HASH_KEYVALUE_SLICE = 342;

    /**
     * Set $#array = value: Format: SET_ARRAY_LAST_INDEX arrayReg valueReg
     */
    public static final short SET_ARRAY_LAST_INDEX = 345;

    /**
     * Logical xor: rd = left xor right. Format: XOR_LOGICAL rd rs1 rs2
     */
    public static final short XOR_LOGICAL = 346;

    /**
     * Defined-or assignment: rd //= rs. Format: DEFINED_OR_ASSIGN rd rs
     */
    public static final short DEFINED_OR_ASSIGN = 347;

    /**
     * stat _ (use cached stat buffer): rd = Stat.statLastHandle()
     * Format: STAT_LASTHANDLE rd ctx
     */
    public static final short STAT_LASTHANDLE = 348;

    /**
     * lstat _ (use cached stat buffer): rd = Stat.lstatLastHandle()
     * Format: LSTAT_LASTHANDLE rd ctx
     */
    public static final short LSTAT_LASTHANDLE = 349;

    /** Mark a RuntimeList as an index/key-value slice for lvalue foreach. */
    public static final short MARK_KEYVALUE_SLICE = 621;

    /**
     * Mutable scalar assignment: rd = new RuntimeScalar(); rd.set(rs)
     * Superinstruction combining LOAD_UNDEF + SET_SCALAR for lexical scalar assignment.
     * Format: MY_SCALAR rd rs
     */
    public static final short MY_SCALAR = 350;

    /**
     * Undefine a scalar variable in-place: rd.undefine(). Used by `undef $x`.
     */
    public static final short UNDEFINE_SCALAR = 351;

    /**
     * Push a labeled block entry for non-local last/next/redo handling.
     * Format: PUSH_LABELED_BLOCK label_string_idx exit_pc(int)
     */
    public static final short PUSH_LABELED_BLOCK = 352;

    /**
     * Pop a labeled block entry.
     * Format: POP_LABELED_BLOCK
     */
    public static final short POP_LABELED_BLOCK = 353;

    /**
     * Save regex state (Perl 5 dynamic scoping of $1, $&amp;, etc.) into register rd.
     * The register receives an integer index into the interpreter's regexStateStack.
     * Emitted at block entry for blocks containing regex operations.
     *
     * @see org.perlonjava.runtime.runtimetypes.RegexState
     * Format: SAVE_REGEX_STATE rd
     */
    public static final short SAVE_REGEX_STATE = 354;

    /**
     * Restore regex state from the level stored in register rs, undoing all
     * regex state changes made within the block.  Also truncates any orphaned
     * stack entries (from inner blocks skipped by last/next/redo/die).
     * Emitted at block exit.
     * Format: RESTORE_REGEX_STATE rs
     */
    public static final short RESTORE_REGEX_STATE = 355;

    public static final short DEREF_HASH_NONSTRICT = 356;
    public static final short DEREF_ARRAY_NONSTRICT = 357;

    /**
     * Perl time() builtin: rd = current epoch seconds.
     * Format: TIME_OP rd
     */
    public static final short TIME_OP = 358;

    public static final short INTEGER_LEFT_SHIFT = 359;
    public static final short INTEGER_RIGHT_SHIFT = 360;
    public static final short INTEGER_DIV = 361;
    public static final short INTEGER_MOD = 362;
    public static final short INTEGER_LEFT_SHIFT_ASSIGN = 363;
    public static final short INTEGER_RIGHT_SHIFT_ASSIGN = 364;
    public static final short INTEGER_DIV_ASSIGN = 365;
    public static final short INTEGER_MOD_ASSIGN = 366;
    public static final short RESET = 367;

    /**
     * Dereference a scalar as a glob (no strict refs): rd = rs.globDerefNonStrict(pkg)
     * Allows symbolic glob references (string names resolved to globs).
     * Format: DEREF_GLOB_NONSTRICT rd rs pkgIdx
     */
    public static final short DEREF_GLOB_NONSTRICT = 368;

    /**
     * Array exists: rd = array_reg.exists(index_reg)
     */
    public static final short ARRAY_EXISTS = 369;
    /**
     * Array delete: rd = array_reg.delete(index_reg)
     */
    public static final short ARRAY_DELETE = 370;
    /**
     * List assignment: rd = lhs_list_reg.setFromList(rhs_list_reg)
     * Format: SET_FROM_LIST rd lhsListReg rhsListReg
     */
    public static final short SET_FROM_LIST = 371;

    /**
     * Load a non-UTF-8 string constant into a register.
     * Creates a RuntimeScalar with BYTE_STRING type (Perl's default string encoding,
     * equivalent to Latin-1/ISO-8859-1). This is the most common opcode in typical
     * Perl programs — it loads hash keys, string literals, and identifiers.
     * Compare with LOAD_STRING which loads UTF-8 flagged strings (from `use utf8` scope).
     * Format: LOAD_BYTE_STRING rd strIndex
     */
    public static final short LOAD_BYTE_STRING = 372;
    /**
     * times: Format: TIMES rd argsReg ctx
     */
    public static final short TIMES = 373;

    /**
     * Quote regex with /o modifier support: rd = RuntimeRegex.getQuotedRegex(pattern_reg, flags_reg, callsite_id)
     * Format: QUOTE_REGEX_O rd pattern_reg flags_reg callsite_id implicit_unicode_strings_u warning_state warning_bits_index quote_construction named_character_metadata_index
     * quote_construction: 0 = match, 1 = scalar coercion, 2 = syntactic qr//.
     */
    public static final short QUOTE_REGEX_O = 374;

    /**
     * Code dereference (non-strict): rd = value.codeDerefNonStrict(package)
     * For &{$name} - looks up code reference from symbolic name using current package.
     * Format: CODE_DEREF_NONSTRICT rd value_reg package_string_idx
     */
    public static final short CODE_DEREF_NONSTRICT = 375;

    // =================================================================
    // DEBUGGER SUPPORT (376)
    // =================================================================

    /**
     * Debug hook: Called at statement boundaries when debugger is active.
     * Checks breakpoints, single-step mode, and may pause for user input.
     * Format: DEBUG file_string_idx line_number
     * Only emitted when DebugState.debugMode is true at compile time.
     */
    public static final short DEBUG = 376;

    // =================================================================
    // DEFER SUPPORT (377)
    // =================================================================

    /**
     * Create a DeferBlock from a code reference and push it onto the dynamic variable stack.
     * Format: PUSH_DEFER code_reg
     * Effect: DynamicVariableManager.pushLocalVariable(new DeferBlock(code_reg))
     */
    public static final short PUSH_DEFER = 377;

    /**
     * Create a TAILCALL marker for goto &sub and return it.
     * Format: GOTO_TAILCALL rd coderef_reg args_reg context evalScopeIdx
     * Effect: rd = new RuntimeControlFlowList(TAILCALL, coderef, args, context)
     * The caller's CALL/CALL_METHOD trampoline will execute the tail call.
     */
    public static final short GOTO_TAILCALL = 378;

    /**
     * Polymorphic bitwise NOT: checks if operand is string or number.
     * Format: BITWISE_NOT rd rs
     * Effect: rd = BitwiseOperators.bitwiseNot(rs)
     * For strings: character-by-character complement
     * For numbers: 32-bit unsigned complement
     */
    public static final short BITWISE_NOT = 379;

    /**
     * Send signal to process(es).
     * Format: KILL rd args_reg ctx
     * Effect: rd = KillOperator.kill(ctx, args...)
     */
    public static final short KILL = 380;

    /**
     * Get host information by name.
     * Format: GETHOSTBYNAME rd args_reg ctx
     * Effect: rd = ExtendedNativeUtils.gethostbyname(ctx, args...)
     */
    public static final short GETHOSTBYNAME = 389;

    // =================================================================
    // SUPEROPERATORS (381+) - Combined instruction sequences
    // =================================================================

    /**
     * Hash dereference + string key + fetch in one operation.
     * Pattern replaced: DEREF_HASH + LOAD_STRING + HASH_GET
     * Format: HASH_DEREF_FETCH rd hashref_reg key_string_index
     * Effect: rd = hashref_reg->hashDeref().get(stringPool[key_string_index])
     * Equivalent to: $hashref->{key}
     */
    public static final short HASH_DEREF_FETCH = 381;

    /**
     * Array dereference + integer index + fetch in one operation.
     * Pattern replaced: DEREF_ARRAY + LOAD_INT + ARRAY_GET
     * Format: ARRAY_DEREF_FETCH rd arrayref_reg index_immediate
     * Effect: rd = arrayref_reg->arrayDeref().get(index_immediate)
     * Equivalent to: $arrayref->[n]
     */
    public static final short ARRAY_DEREF_FETCH = 382;

    /**
     * Hash dereference + string key + fetch (non-strict refs version).
     * Pattern replaced: DEREF_HASH_NONSTRICT + LOAD_STRING + HASH_GET
     * Format: HASH_DEREF_FETCH_NONSTRICT rd hashref_reg key_string_index pkg_string_idx
     * Effect: rd = hashref_reg->hashDerefNonStrict(pkg).get(stringPool[key_string_index])
     * Equivalent to: $hashref->{key} without strict refs
     */
    public static final short HASH_DEREF_FETCH_NONSTRICT = 383;

    /**
     * Array dereference + integer index + fetch (non-strict refs version).
     * Pattern replaced: DEREF_ARRAY_NONSTRICT + LOAD_INT + ARRAY_GET
     * Format: ARRAY_DEREF_FETCH_NONSTRICT rd arrayref_reg index_immediate pkg_string_idx
     * Effect: rd = arrayref_reg->arrayDerefNonStrict(pkg).get(index_immediate)
     * Equivalent to: $arrayref->[n] without strict refs
     */
    public static final short ARRAY_DEREF_FETCH_NONSTRICT = 384;

    /**
     * Defined glob check (for `defined *$var`).
     * Perl allows this even under strict refs, without auto-vivifying.
     * Format: DEFINED_GLOB rd scalar_reg pkg_string_idx
     * Effect: rd = GlobalVariable.definedGlob(scalar_reg, pkg)
     */
    public static final short DEFINED_GLOB = 386;

    /**
     * Convert array/hash to scalar if wantarray indicates scalar context.
     * Format: SCALAR_IF_WANTARRAY rd rs wantarray_reg
     * Effect:
     *   - If wantarray_reg == SCALAR (1): rd = rs.scalar()
     *   - Otherwise: rd = rs (unchanged)
     * 
     * This mirrors the JVM backend's emitRuntimeContextConversion() exactly.
     * Used for `return @array` to ensure arrays return count in scalar context.
     */
    public static final short SCALAR_IF_WANTARRAY = 388;

    // =================================================================
    // SLICE DELETE OPERATIONS (390-392)
    // =================================================================

    /**
     * Array slice delete: rd = array.deleteSlice(indices_list)
     * Format: ARRAY_SLICE_DELETE rd array_reg indices_reg
     * Effect: rd = array_reg.deleteSlice(indices_reg)
     * Returns a RuntimeList with deleted values.
     */
    public static final short ARRAY_SLICE_DELETE = 390;

    /**
     * Hash key-value slice delete: rd = hash.deleteKeyValueSlice(keys_list)
     * Format: HASH_KV_SLICE_DELETE rd hash_reg keys_reg callContext
     * callContext is -1 when resolved from runtime context register r2.
     * Effect: rd = hash_reg.deleteKeyValueSlice(keys_reg)
     * Returns a RuntimeList with alternating keys and values.
     */
    public static final short HASH_KV_SLICE_DELETE = 391;

    /**
     * Array key-value slice delete: rd = array.deleteKeyValueSlice(indices_list)
     * Format: ARRAY_KV_SLICE_DELETE rd array_reg indices_reg
     * Effect: rd = array_reg.deleteKeyValueSlice(indices_reg)
     * Returns a RuntimeList with alternating indices and values.
     */
    public static final short ARRAY_KV_SLICE_DELETE = 392;

    /**
     * substr with variable args, no warning: rd = Operator.substrNoWarn(ctx, args...)
     * Format: SUBSTR_VAR_NO_WARN rd argsListReg ctx
     * Used when 'no warnings "substr"' is in effect at compile time.
     */
    public static final short SUBSTR_VAR_NO_WARN = 393;

    /**
     * String join without overload dispatch: rd = StringOperators.joinNoOverload(separator, list)
     * Format: JOIN_NO_OVERLOAD rd separatorReg listReg
     * Used when 'no overloading' is in effect at compile time.
     */
    public static final short JOIN_NO_OVERLOAD = 394;

    /**
     * String concatenation without overload dispatch: rd = StringOperators.stringConcatNoOverload(rs1, rs2)
     * Format: CONCAT_NO_OVERLOAD rd rs1 rs2
     * Used when 'no overloading' is in effect at compile time.
     */
    public static final short CONCAT_NO_OVERLOAD = 395;

    /**
     * Dynamic goto: evaluate register rs to get label name, look up PC in gotoLabelPcs map.
     * Format: GOTO_DYNAMIC rs evalScopeIdx
     * If label not found, throws "Can't find label" error.
     */
    public static final short GOTO_DYNAMIC = 396;

    /**
     * Conditional state variable initialization: if state var not yet initialized, set it and mark initialized.
     * Format: STATE_INIT_SCALAR rd value_reg name_idx persist_id
     * rd must already hold a reference to the persistent state scalar (from RETRIEVE_BEGIN_SCALAR).
     * Only assigns value_reg into rd if the state variable has not been initialized yet.
     */
    public static final short STATE_INIT_SCALAR = 397;

    /**
     * Conditional state array initialization.
     * Format: STATE_INIT_ARRAY rd value_reg name_idx persist_id
     */
    public static final short STATE_INIT_ARRAY = 398;

    /**
     * Conditional state hash initialization.
     * Format: STATE_INIT_HASH rd value_reg name_idx persist_id
     */
    public static final short STATE_INIT_HASH = 399;

    /** Retrieve a persistent state scalar without initializing it. Format: rd name_idx persist_id. */
    public static final short STATE_RETRIEVE_SCALAR = 572;

    /** Read a persistent state scalar's initialization flag. Format: rd name_idx persist_id. */
    public static final short STATE_IS_INITIALIZED = 573;

    /** Mark a persistent state scalar initialized. Format: name_idx persist_id. */
    public static final short STATE_MARK_INITIALIZED = 574;

    /** Retrieve a persistent state array without initializing it. Format: rd name_idx persist_id. */
    public static final short STATE_RETRIEVE_ARRAY = 579;

    /** Replace a persistent state-array binding for whole-array refaliasing.
     * Format: rd source_array_reg name_idx persist_id. */
    public static final short STATE_ALIAS_ARRAY = 580;

    /** Replace a persistent state-hash binding for whole-hash refaliasing.
     * Format: rd source_hash_reg name_idx persist_id. */
    public static final short STATE_ALIAS_HASH = 607;

    /** Retrieve a persistent state hash without initializing it. Format: rd name_idx persist_id. */
    public static final short STATE_RETRIEVE_HASH = 608;

    // Smartmatch operator (~~)
    // Format: SMARTMATCH rd rs1 rs2
    // Effect: rd = CompareOperators.smartmatch(rs1, rs2)
    public static final short SMARTMATCH = 400;

    // Format: INTEGER_SMARTMATCH rd rs1 rs2
    // Effect: rd = CompareOperators.smartmatchInteger(rs1, rs2)
    public static final short INTEGER_SMARTMATCH = 613;

    /**
     * Select a list range or scalar flip-flop using the active subroutine call
     * context. Format: RUNTIME_RANGE_OR_FLIP_FLOP rd flip_flop_id rs1 rs2
     * leftIsLineNumber rightIsLineNumber.
     */
    public static final short RUNTIME_RANGE_OR_FLIP_FLOP = 614;

    /**
     * Call subroutine sharing caller's @_: rd = RuntimeCode.apply(coderef_reg, args_reg, context)
     * Used for &func (no parens) which shares caller's @_ by alias.
     * Same format as CALL_SUB but uses the sharing apply() overload in slow path.
     */
    public static final short CALL_SUB_SHARE_ARGS = 401;

    /** Start collecting evaluated call arguments with temporary lifetimes. */
    public static final short NEW_CALL_ARGUMENTS = 637;

    /** Append one evaluated expression to a staged call-argument list. */
    public static final short ADD_CALL_ARGUMENT = 638;

    // Missing system operators needed for interpreter fallback of large files (e.g. taint.t)
    public static final short SYMLINK = 402;
    public static final short CHROOT = 403;
    public static final short MKDIR = 404;
    public static final short MSGCTL = 405;
    public static final short SHMCTL = 406;
    public static final short SEMCTL = 407;
    public static final short EXEC = 408;
    public static final short FCNTL = 409;
    public static final short IOCTL = 410;
    public static final short GETPWENT = 411;
    public static final short SETPWENT = 412;
    public static final short ENDPWENT = 413;

    /**
     * Dynamic loop control: last/next/redo with runtime-evaluated label expression.
     * Format: CREATE_LAST_DYNAMIC rd labelReg
     * Creates RuntimeControlFlowList with label from registers[labelReg].toString().
     */
    public static final short CREATE_LAST_DYNAMIC = 443;
    public static final short CREATE_NEXT_DYNAMIC = 444;
    public static final short CREATE_REDO_DYNAMIC = 445;

    // ExtendedNativeUtils operators (user/group info, network lookups, enumeration)
    public static final short GETLOGIN = 416;
    public static final short GETPWNAM = 417;
    public static final short GETPWUID = 418;
    public static final short GETGRNAM = 419;
    public static final short GETGRGID = 420;
    public static final short GETGRENT = 421;
    public static final short SETGRENT = 422;
    public static final short ENDGRENT = 423;
    public static final short GETHOSTBYADDR = 424;
    public static final short GETSERVBYNAME = 425;
    public static final short GETSERVBYPORT = 426;
    public static final short GETPROTOBYNAME = 427;
    public static final short GETPROTOBYNUMBER = 428;
    public static final short ENDHOSTENT = 429;
    public static final short ENDNETENT = 430;
    public static final short ENDPROTOENT = 431;
    public static final short ENDSERVENT = 432;
    public static final short GETHOSTENT = 433;
    public static final short GETNETBYADDR = 434;
    public static final short GETNETBYNAME = 435;
    public static final short GETNETENT = 436;
    public static final short GETPROTOENT = 437;
    public static final short GETSERVENT = 438;
    public static final short SETHOSTENT = 439;
    public static final short SETNETENT = 440;
    public static final short SETPROTOENT = 441;
    public static final short SETSERVENT = 442;

    // delete local operations
    /**
     * Hash delete local: rd = hash.deleteLocal(key)
     * Format: HASH_DELETE_LOCAL rd hash_reg key_reg
     */
    public static final short HASH_DELETE_LOCAL = 447;

    /**
     * Array delete local: rd = array.deleteLocal(index)
     * Format: ARRAY_DELETE_LOCAL rd array_reg index_reg
     */
    public static final short ARRAY_DELETE_LOCAL = 448;

    /**
     * Hash slice delete local: rd = hash.deleteLocalSlice(keys_list)
     * Format: HASH_SLICE_DELETE_LOCAL rd hash_reg keys_list_reg
     */
    public static final short HASH_SLICE_DELETE_LOCAL = 449;

    /**
     * Array slice delete local: rd = array.deleteLocalSlice(indices_list)
     * Format: ARRAY_SLICE_DELETE_LOCAL rd array_reg indices_list_reg
     */
    public static final short ARRAY_SLICE_DELETE_LOCAL = 450;

    // variable attribute dispatch
    /**
     * Dispatch MODIFY_*_ATTRIBUTES at runtime for my/state variable declarations.
     * Format: DISPATCH_VAR_ATTRS var_reg const_idx
     * const_idx points to Object[] in constant pool: [packageName, sigil, String[] attrs, fileName, lineNum]
     */
    public static final short DISPATCH_VAR_ATTRS = 451;

    /**
     * Vivify an lvalue proxy (hash/array element) so the entry exists in the parent container.
     * For plain scalars this is a no-op. Used by ||=/&&=//= to match Perl 5's lvalue semantics
     * where hash element access creates the entry before the condition check.
     * Format: VIVIFY_LVALUE reg
     */
    public static final short VIVIFY_LVALUE = 452;

    /**
     * List slice: rd = list.getSlice(indices)
     * Used for (list)[indices] syntax in the interpreter.
     * Format: LIST_SLICE rd list_reg indices_reg
     */
    public static final short LIST_SLICE = 453;

    /**
     * Check if a named code reference is defined via stash lookup.
     * Unlike DEFINED on a cached code ref, this does a fresh stash lookup
     * via definedGlobalCodeRefAsScalar, matching the JVM backend and Perl 5
     * behavior for eval("defined(&name)").
     * Format: DEFINED_CODE rd name_string_idx
     * Effect: rd = GlobalVariable.definedGlobalCodeRefAsScalar(name)
     */
    public static final short DEFINED_CODE = 454;

    /**
     * Fold case (bytes mode): rd = StringOperators.fcBytes(rs)
     */
    public static final short FC_BYTES = 455;

    /**
     * Lowercase (bytes mode): rd = StringOperators.lcBytes(rs)
     */
    public static final short LC_BYTES = 456;

    /**
     * Uppercase (bytes mode): rd = StringOperators.ucBytes(rs)
     */
    public static final short UC_BYTES = 457;

    /**
     * Lowercase first (bytes mode): rd = StringOperators.lcfirstBytes(rs)
     */
    public static final short LCFIRST_BYTES = 458;

    /**
     * Uppercase first (bytes mode): rd = StringOperators.ucfirstBytes(rs)
     */
    public static final short UCFIRST_BYTES = 459;

    /**
     * Convert string to UTF-8 byte representation: rd = StringOperators.toBytesString(rs)
     * Used when 'use bytes' is in effect before regex matching.
     * Format: TO_BYTES_STRING rd rs
     */
    public static final short TO_BYTES_STRING = 460;

    /**
     * Non-local return from map/grep block: wraps the return value
     * in a RuntimeControlFlowList(RETURN) so it propagates to the
     * enclosing subroutine.  Used only for explicit {@code return}
     * statements inside map/grep blocks.
     * Format: RETURN_NONLOCAL rd
     */
    public static final short RETURN_NONLOCAL = 461;

    /**
     * Flush deferred mortal decrements from the current function scope at
     * statement boundary. Equivalent to Perl 5's FREETMPS.
     * Format: MORTAL_FLUSH (no operands)
     */
    public static final short MORTAL_FLUSH = 462;

    /**
     * Scope-exit cleanup for a my-scalar register.
     * Calls RuntimeScalar.scopeExitCleanup() and nulls the register.
     * Format: SCOPE_EXIT_CLEANUP reg
     */
    public static final short SCOPE_EXIT_CLEANUP = 463;

    /**
     * Push a mark on the MortalList mark stack before scope-exit cleanup.
     * Analogous to Perl 5's SAVETMPS.
     * Format: MORTAL_PUSH_MARK (no operands)
     */
    public static final short MORTAL_PUSH_MARK = 464;

    /**
     * Pop the most recent mark and flush only entries added since it.
     * Analogous to Perl 5's scoped FREETMPS after LEAVE.
     * Format: MORTAL_POP_FLUSH (no operands)
     */
    public static final short MORTAL_POP_FLUSH = 465;

    /** Push an unconditional dynamic-scope mark before a fresh-result block. */
    public static final short MORTAL_PUSH_SCOPE_MARK = 643;

    /** Pop and flush the matching unconditional fresh-result block mark. */
    public static final short MORTAL_POP_SCOPE_FLUSH = 644;

    /**
     * Scope-exit cleanup for a my-hash register.
     * Walks hash values recursively for tracked blessed references
     * and defers refCount decrements via MortalList.
     * Format: SCOPE_EXIT_CLEANUP_HASH reg
     */
    public static final short SCOPE_EXIT_CLEANUP_HASH = 466;

    /**
     * Scope-exit cleanup for a my-array register.
     * Walks array elements recursively for tracked blessed references
     * and defers refCount decrements via MortalList.
     * Format: SCOPE_EXIT_CLEANUP_ARRAY reg
     */
    public static final short SCOPE_EXIT_CLEANUP_ARRAY = 467;

    /**
     * Numeric-only bitwise AND assign (use feature "bitwise"): rd &= rs (always numeric).
     * Format: BINARY_AND_ASSIGN rd rs
     */
    public static final short BINARY_AND_ASSIGN = 468;

    /**
     * Numeric-only bitwise OR assign (use feature "bitwise"): rd |= rs (always numeric).
     * Format: BINARY_OR_ASSIGN rd rs
     */
    public static final short BINARY_OR_ASSIGN = 469;

    /**
     * Numeric-only bitwise XOR assign (use feature "bitwise"): rd ^= rs (always numeric).
     * Format: BINARY_XOR_ASSIGN rd rs
     */
    public static final short BINARY_XOR_ASSIGN = 470;

    /**
     * pipe READHANDLE, WRITEHANDLE: Format: PIPE rd argsReg ctx
     */
    public static final short PIPE = 471;

    /**
     * socketpair SOCK1, SOCK2, DOMAIN, TYPE, PROTOCOL: Format: SOCKETPAIR rd argsReg ctx
     */
    public static final short SOCKETPAIR = 472;

    /**
     * Load the read-only scalarUndef singleton into a register. Used for the
     * `undef` placeholder in a list assignment like my (undef, $x) = ...,
     * where the LHS list-assign code path needs to distinguish a placeholder
     * (consumes one RHS value without binding) from a regular lvalue. Format:
     * LOAD_UNDEF_READONLY rd
     */
    public static final short LOAD_UNDEF_READONLY = 473;

    /**
     * Arithmetic operators without overload dispatch.
     * Used when {@code no overloading} is in effect at compile time.
     * Format: OPCODE rd rs1 rs2   (NEG_NO_OVERLOAD: rd rs)
     */
    public static final short ADD_NO_OVERLOAD = 474;
    public static final short SUB_NO_OVERLOAD = 475;
    public static final short MUL_NO_OVERLOAD = 476;
    public static final short DIV_NO_OVERLOAD = 477;
    public static final short MOD_NO_OVERLOAD = 478;
    public static final short POW_NO_OVERLOAD = 479;
    public static final short NEG_NO_OVERLOAD = 480;

    /**
     * Perl wait() builtin: rd = wait for any child process.
     * Format: WAIT_OP rd
     */
    public static final short WAIT_OP = 481;

    /**
     * Hash element access for local(): rd = hash_reg.getForLocal(key_reg)
     * Like HASH_GET but always returns a RuntimeHashProxyEntry (never a bare scalar).
     * This ensures local $hash{key} can survive hash reassignment (%hash = (...))
     * because the proxy re-resolves the key in the parent hash on restore.
     * Format: HASH_GET_FOR_LOCAL rd hashReg keyReg
     */
    public static final short HASH_GET_FOR_LOCAL = 482;

    /**
     * Hash dereference + string key + fetch for local() context.
     * Like HASH_DEREF_FETCH but calls hashDerefGetForLocal() to return a RuntimeHashProxyEntry.
     * Format: HASH_DEREF_FETCH_FOR_LOCAL rd hashref_reg key_string_index
     */
    public static final short HASH_DEREF_FETCH_FOR_LOCAL = 483;

    /**
     * Hash dereference + string key + fetch for local() context (non-strict refs).
     * Like HASH_DEREF_FETCH_NONSTRICT but calls hashDerefGetForLocalNonStrict().
     * Format: HASH_DEREF_FETCH_NONSTRICT_FOR_LOCAL rd hashref_reg key_string_index pkg_string_idx
     */
    public static final short HASH_DEREF_FETCH_NONSTRICT_FOR_LOCAL = 484;

    /**
     * Fold case under unicode_strings: rd = StringOperators.fcUnicode(rs)
     */
    public static final short FC_UNICODE = 485;

    /**
     * Lowercase under unicode_strings: rd = StringOperators.lcUnicode(rs)
     */
    public static final short LC_UNICODE = 486;

    /**
     * Lowercase first under unicode_strings: rd = StringOperators.lcfirstUnicode(rs)
     */
    public static final short LCFIRST_UNICODE = 487;

    /**
     * Uppercase under unicode_strings: rd = StringOperators.ucUnicode(rs)
     */
    public static final short UC_UNICODE = 488;

    /**
     * Uppercase first under unicode_strings: rd = StringOperators.ucfirstUnicode(rs)
     */
    public static final short UCFIRST_UNICODE = 489;

    /**
     * Register a newly-created lexical my-variable with MyVarCleanupStack.
     * Format: REGISTER_MY_VAR reg
     */
    public static final short REGISTER_MY_VAR = 490;

    /**
     * Assign to an existing lexical scalar.
     * Plain lexicals are replaced with a fresh RuntimeScalar, preserving the
     * current interpreter behavior for local/alias restoration. Magical and
     * shared lexicals are assigned in place so STORE/read-only checks and
     * shared storage identity are preserved.
     * Format: ASSIGN_LEXICAL_SCALAR rd rs
     */
    public static final short ASSIGN_LEXICAL_SCALAR = 491;

    /**
     * Release a consumed temporary scalar after its reference value has been
     * copied into the target scalar.
     * Format: RELEASE_CONSUMED_TEMP tempReg targetReg
     */
    public static final short RELEASE_CONSUMED_TEMP = 492;

    /**
     * Check if a dynamically named code reference is defined via stash lookup.
     * Format: DEFINED_CODE_DYNAMIC rd name_reg pkg_string_idx
     * Effect: rd = GlobalVariable.definedGlobalCodeRefAsScalar(name, package)
     */
    public static final short DEFINED_CODE_DYNAMIC = 493;

    /**
     * Explicit-return cleanup for a my-scalar register.
     * Releases the lexical owner count but keeps the register readable by RETURN.
     * Format: RETURN_SCOPE_CLEANUP reg returnReg
     */
    public static final short RETURN_SCOPE_CLEANUP = 494;

    /**
     * Explicit-return cleanup for a my-hash register.
     * Walks hash values for tracked references but keeps the register readable by RETURN.
     * Format: RETURN_SCOPE_CLEANUP_HASH reg returnReg
     */
    public static final short RETURN_SCOPE_CLEANUP_HASH = 495;

    /**
     * Explicit-return cleanup for a my-array register.
     * Walks array values for tracked references but keeps the register readable by RETURN.
     * Format: RETURN_SCOPE_CLEANUP_ARRAY reg returnReg
     */
    public static final short RETURN_SCOPE_CLEANUP_ARRAY = 496;

    /** Addition with lexical uninitialized-value warning checks. */
    public static final short ADD_SCALAR_WARN = 497;

    /**
     * Hash slice access for local(): rd = hash.getForLocalSlice(keys_list).
     * Returns key-aware proxy entries so assignment and scope restoration both
     * operate on the parent hash, including keys which did not exist before.
     * Format: HASH_SLICE_FOR_LOCAL rd hashReg keysListReg
     */
    public static final short HASH_SLICE_FOR_LOCAL = 498;

    /** Replace a freshly-created lexical cell with a Devel::LexAlias binding. */
    public static final short APPLY_LEXICAL_ALIAS = 499;

    /** 32-bit native-IV arithmetic under lexical {@code use integer}. */
    public static final short INTEGER_ADD = 500;
    public static final short INTEGER_SUBTRACT = 501;
    public static final short INTEGER_MULTIPLY = 502;
    public static final short INTEGER_NEGATE = 503;

    /** Signed 32-bit numeric bitwise operations under lexical {@code use integer}. */
    public static final short INTEGER_BITWISE_AND = 504;
    public static final short INTEGER_BITWISE_OR = 505;
    public static final short INTEGER_BITWISE_XOR = 506;

    /** In-place 32-bit native-IV arithmetic under lexical {@code use integer}. */
    public static final short INTEGER_ADD_ASSIGN = 507;
    public static final short INTEGER_SUBTRACT_ASSIGN = 508;
    public static final short INTEGER_MULTIPLY_ASSIGN = 509;

    /**
     * Await an Awaitable value. Completed values continue inline; pending
     * values suspend the current heap-owned interpreter frame.
     * Format: AWAIT rd futureReg context
     */
    public static final short AWAIT = 510;

    /** Register a cancellation-only closure. Format: PUSH_CANCEL codeReg argsReg. */
    public static final short PUSH_CANCEL = 511;

    /**
     * Apply lexical pragma state at a runtime statement boundary.
     * Format: APPLY_COMPILER_FLAGS warningBitsIdx hints hintHashId warningScopeId featureFlags
     */
    public static final short APPLY_COMPILER_FLAGS = 512;

    /** getsockname SOCKET: Format: GETSOCKNAME rd argsReg ctx. */
    public static final short GETSOCKNAME = 513;

    /** getpeername SOCKET: Format: GETPEERNAME rd argsReg ctx. */
    public static final short GETPEERNAME = 514;

    /** Restore lexical hints after leaving a nested block. Format: SET_CALL_SITE_HINTS hints. */
    public static final short SET_CALL_SITE_HINTS = 515;

    /** lock($shared): rd = TieOperators.lock(ctx, valueReg). */
    public static final short LOCK = 516;

    /** Refalias an lvalue proxy to a scalar reference. Format: ALIAS_LVALUE_REFERENCE targetReg refReg. */
    public static final short ALIAS_LVALUE_REFERENCE = 517;

    /** Copy a do-block scalar/list result so loose lvalues do not escape. Format: rd, rs. */
    public static final short COPY_DO_BLOCK_RESULT = 519;

    /**
     * Wrap a lexical closure as an executable regex callback.
     * Format: rd codeReg kindStringIdx packageStringIdx.
     */
    public static final short REGEX_CALLBACK = 520;

    /** Build an interpolated regex template while preserving callback objects. Format: rd partsReg. */
    public static final short REGEX_TEMPLATE = 521;

    /** Conditional jumps using raw Perl truth without overload dispatch. */
    public static final short GOTO_IF_FALSE_NO_OVERLOAD = 522;
    public static final short GOTO_IF_TRUE_NO_OVERLOAD = 523;

    /** Logical negation using raw Perl truth without overload dispatch. Format: rd rs. */
    public static final short NOT_NO_OVERLOAD = 524;

    /** Refresh an active foreach lexical alias. Format: reg nameStringIdx. */
    public static final short BIND_ACTIVE_LEXICAL = 525;

    /**
     * Quoted-string hash access with Perl's contextual undef warning.
     * Format: HASH_GET_STRING_INTERPOLATION rd hashReg keyReg hashNameStringIdx.
     */
    public static final short HASH_GET_STRING_INTERPOLATION = 526;

    /** Restore lexical %^H after leaving a nested block. Format: SET_CALL_SITE_HINT_HASH id. */
    public static final short SET_CALL_SITE_HINT_HASH = 527;

    /** Restore lexical warning bits after leaving a nested block. Format: SET_CALL_SITE_WARNING_BITS bitsIdx. */
    public static final short SET_CALL_SITE_WARNING_BITS = 528;

    /** Undefine the currently visible named CODE slot without creating one. Format: nameStringIdx. */
    public static final short UNDEFINE_GLOBAL_CODE = 529;

    /** Undefine a CODE reference in place. Format: codeRefReg. */
    public static final short UNDEFINE_CODE_REF = 560;

    /** Retain a chained method invocant while its outer call arguments are evaluated. Format: invocantReg. */
    public static final short HOLD_METHOD_INVOCANT = 530;

    /** Release the most recently retained chained method invocant. Format: no operands. */
    public static final short RELEASE_METHOD_INVOCANT = 531;

    /** Alias a package array slot to an array register. Format: nameStringIdx arrayReg. */
    public static final short ALIAS_GLOBAL_ARRAY = 550;

    /** Alias a package hash slot to a hash register. Format: nameStringIdx hashReg. */
    public static final short ALIAS_GLOBAL_HASH = 551;

    /** Native-IV pre-increment under lexical {@code use integer}. */
    public static final short INTEGER_PRE_AUTOINCREMENT = 556;

    /** Native-IV post-increment under lexical {@code use integer}. */
    public static final short INTEGER_POST_AUTOINCREMENT = 557;

    /** Native-IV pre-decrement under lexical {@code use integer}. */
    public static final short INTEGER_PRE_AUTODECREMENT = 558;

    /** Native-IV post-decrement under lexical {@code use integer}. */
    public static final short INTEGER_POST_AUTODECREMENT = 559;

    /** Array slice lvalue fetch for localized slice assignment. Format: ARRAY_SLICE_LVALUE rd arrayReg indicesReg. */
    public static final short ARRAY_SLICE_LVALUE = 561;
    /** Array element fetch that preserves tied-array lvalue semantics for local(). */
    public static final short ARRAY_GET_FOR_LOCAL = 562;

    /** Non-strict array dereference inside local() without vivifying an undefined intermediate slot. */
    public static final short ARRAY_GET_FOR_LOCAL_DEREFERENCE = 625;

    /** Explicit return compiled under lexical feature {@code module_true}. */
    public static final short MARK_MODULE_TRUE_RETURN = 626;

    /** Array fetch in a defined() probe without autovivifying an absent slot. */
    public static final short ARRAY_GET_FOR_DEFINED_PROBE = 627;

    /** Declared-reference foreach scalar dereference without autovivification. */
    public static final short FOREACH_DEREF_SCALAR = 566;
    /** Declared-reference foreach array dereference without autovivification. */
    public static final short FOREACH_DEREF_ARRAY = 569;
    /** Declared-reference foreach hash dereference without autovivification. */
    public static final short FOREACH_DEREF_HASH = 568;

    /** Synthetic class constructor blessing. Format: BLESS_CLASS_INSTANCE rd refReg packageReg. */
    public static final short BLESS_CLASS_INSTANCE = 570;

    /** Record a readline handle's source spelling for $. diagnostics. Format: nameStringIdx. */
    public static final short SET_LAST_READLINE_HANDLE_NAME = 571;

    /**
     * Resolve a statically named CODE reference at runtime, using the parse
     * time CV only when no defined slot remains visible.
     * Format: NAMED_CODE_REFERENCE rd nameStringIdx fallbackReg (-1 if absent).
     */
    public static final short NAMED_CODE_REFERENCE = 532;

    /**
     * Join used for double-quoted string and regex interpolation. Unlike an
     * explicit JOIN, this preserves executable regex-template parts.
     * Format: JOIN_INTERPOLATION rd separatorReg listReg.
     */
    public static final short JOIN_INTERPOLATION = 533;

    /**
     * Apply the `undef EXPR` operator to an already evaluated scalar lvalue.
     * A stash entry is a typeglob, so `undef $Pkg::{name}` empties the glob;
     * any other target is assigned undef.
     * Format: UNDEFINE_SCALAR_LVALUE targetReg.
     */
    public static final short UNDEFINE_SCALAR_LVALUE = 534;

    /** Resolve a direct named call with a call-site CV cache. Format: rd nameStringIdx cacheConstIdx classNameStringIdx (-1 if ordinary sub) labelStringIdx (-1 if absent). */
    public static final short DIRECT_NAMED_CODE_CALL = 535;

    /** Register a format declaration and lexical cells. Format: constantIdx captureCount (nameIdx reg)*. */
    public static final short REGISTER_FORMAT = 536;

    /**
     * Push a runtime target for a loop or bare block.  This is distinct from
     * PUSH_LABELED_BLOCK, which keeps named GOTO labels visible.  A returned
     * LAST/NEXT/REDO marker selects the innermost matching target.
     * Format: PUSH_CONTROL_BLOCK labelStringIdx lastPc nextPc redoPc.
     */
    public static final short PUSH_CONTROL_BLOCK = 537;

    /** Pop a runtime loop or bare-block target. Format: no operands. */
    public static final short POP_CONTROL_BLOCK = 538;

    /** Print and retain the tied/regular handle result. Format: rd contentReg filehandleReg. */
    public static final short PRINT_RESULT = 539;

    /** send SOCKET,MSG,FLAGS[,TO]. Format: rd argsReg ctx. */
    public static final short SEND = 540;

    /** recv SOCKET,SCALAR,LENGTH,FLAGS. Format: rd argsReg ctx. */
    public static final short RECV = 541;

    /** shutdown SOCKET,HOW. Format: rd argsReg ctx. */
    public static final short SHUTDOWN = 544;

    /** Array-element lvalue fetch. Format: ARRAY_GET_LVALUE rd arrayReg indexReg. */
    public static final short ARRAY_GET_LVALUE = 542;
    /** Alias a package scalar slot to a scalar. Format: ALIAS_GLOBAL_SCALAR nameIdx scalarReg. */
    public static final short ALIAS_GLOBAL_SCALAR = 546;

    /** Preallocate hash buckets for {@code keys %hash = CAPACITY}. Format: hashReg capacityReg. */
    public static final short HASH_PREALLOCATE = 543;

    /** Return the mutable {@code $#array} cell. Format: ARRAY_LAST_INDEX_LVALUE rd arrayReg. */
    public static final short ARRAY_LAST_INDEX_LVALUE = 518;

    /** Scalar or boolean {@code keys}. Format: rd hashReg booleanContext. */
    public static final short HASH_KEYS_SCALAR = 575;

    /** Scalar lvalue represented by {@code keys %hash}. Format: rd containerReg. */
    public static final short KEYS_LVALUE = 576;

    /**
     * Code dereference under strict refs: rd = value.codeDerefStrict().
     * Rejects a symbolic string instead of resolving it through the current
     * package's CODE slot. Format: CODE_DEREF_STRICT rd value_reg
     */
    public static final short CODE_DEREF_STRICT = 577;

    /** Defined symbolic scalar dereference without slot vivification. */
    public static final short DEFINED_SCALAR_DEREF = 578;

    /** Convert an array result to a list of its writable element cells. */
    public static final short ARRAY_LVALUE_LIST = 615;
    /** Validate a CODE reference for ref-alias assignment. Format: rd valueReg. */
    public static final short REFALIAS_CODE_REFERENCE = 616;
    /** Validate and unwrap a scalar reference used by ref aliasing. */
    public static final short REFALIAS_SCALAR_REFERENCE = 617;

    /** Create a NEXT marker retaining source spelling {@code continue}. Format: rd labelIdx. */
    public static final short CREATE_SWITCH_CONTINUE = 618;

    /** Create a LAST marker retaining source spelling {@code break}. Format: rd labelIdx. */
    public static final short CREATE_SWITCH_BREAK = 619;

    /** Select the scalar result of a typeglob assignment. Format: rd globReg valueReg. */
    public static final short GLOB_ASSIGNMENT_RESULT = 632;
    /** Dynamic symbolic subroutine existence probe: rd = exists(&{rname}) in package. */
    public static final short EXISTS_CODE_DYNAMIC = 633;

    /** Refalias an aggregate field slot to an array/hash reference. Format: targetReg refReg isHash. */
    public static final short ALIAS_AGGREGATE_LVALUE_REFERENCE = 635;

    /** Warned addition assigned directly into a simple lexical scalar cell. */
    public static final short ADD_ASSIGN_SCALAR_WARN = 636;

    /** Create a LAST marker retaining loop-topicalizer break diagnostics. Format: rd labelIdx. */
    public static final short CREATE_SWITCH_BREAK_LOOP_TOPICALIZER = 620;

    /** Load a named typeglob without making the detached IO-preserving copy. */
    public static final short LOAD_GLOB_CANONICAL = 609;

    /** Materialize an unread lexical scalar as Perl undef. Format: register. */
    public static final short MATERIALIZE_LEXICAL_SCALAR = 610;

    /** Initialize a scalar declaration, retaining an already ref-aliased cell. Format: register. */
    public static final short INITIALIZE_LEXICAL_SCALAR = 611;

    /** Index/value array slice: rd = array.getKeyValueSlice(indices). */
    public static final short ARRAY_KEYVALUE_SLICE = 622;

    /** Remove an active lexical binding when its declaring scope exits. Format: register nameStringIdx. */
    public static final short UNBIND_ACTIVE_LEXICAL = 612;

    /** Keep a reference-valued lexical foreach item alive while its slot aliases it. */
    public static final short FOREACH_ALIAS_RETAIN = 623;
    /** Release the active lexical foreach alias before replacing its slot or leaving the loop. */
    public static final short FOREACH_ALIAS_RELEASE = 624;
    /** Restore lexical feature flags at a block boundary. Format: SET_CALL_SITE_FEATURE_FLAGS flags. */
    public static final short SET_CALL_SITE_FEATURE_FLAGS = 634;

    /** Restore a loop regex baseline and retain a fresh baseline for its next iteration. Format: register. */
    public static final short RESTORE_LOOP_REGEX_STATE = 631;

    /** Preserve rvalue reference owners before a nested scope exits. Format: rd sourceReg context. */
    public static final short SNAPSHOT_SCOPE_RESULT = 639;

    /** Make an assignment RHS visible while its lvalue subroutine is evaluated. */
    public static final short PUSH_ASSIGNMENT_RHS = 648;
    /** Restore the prior assignment RHS after evaluating an lvalue subroutine. */
    public static final short POP_ASSIGNMENT_RHS = 649;
    /** Build an aliasing array slice passed as subroutine arguments. */
    public static final short ARRAY_SLICE_CALL_ARGUMENT = 650;

    /** Hash element fetch from an assignment target; checks store suppression. */
    public static final short HASH_DEREF_FETCH_FOR_STORE = 651;
    /** Non-strict hash element fetch from an assignment target. */
    public static final short HASH_DEREF_FETCH_FOR_STORE_NONSTRICT = 652;
    /** Array element fetch from an assignment target; checks store suppression. */
    public static final short ARRAY_DEREF_FETCH_FOR_STORE = 653;
    /** Non-strict array element fetch from an assignment target. */
    public static final short ARRAY_DEREF_FETCH_FOR_STORE_NONSTRICT = 654;
    /** Fetch a hash element as a foreach list alias, materializing a missing slot. */
    public static final short HASH_DEREF_FETCH_FOR_FOREACH = 655;
    /** Non-strict hash element fetch as a foreach list alias. */
    public static final short HASH_DEREF_FETCH_FOR_FOREACH_NONSTRICT = 656;
    /** Fetch a direct hash element as a foreach list alias, materializing a missing slot. */
    public static final short HASH_GET_FOR_FOREACH = 657;
    /** Strictly dereference a scalar as a hash for an explicit whole-hash dereference. */
    public static final short DEREF_HASH_STRICT_EXPLICIT = 658;
    /** Hash dereference used by a hashref slice; operand includes package and store context. */
    public static final short DEREF_HASH_FOR_SLICE = 661;
    public static final short HASH_DEREF_FETCH_FOR_STORE_INTERMEDIATE = 662;
    public static final short HASH_DEREF_FETCH_FOR_STORE_INTERMEDIATE_NONSTRICT = 663;
    /** Fetch a hash element while evaluating an exists chain. */
    public static final short HASH_GET_FOR_EXISTS = 659;
    /** Fetch a hash element while evaluating a delete chain. */
    public static final short HASH_GET_FOR_DELETE = 660;

    /** Dereference a compiler-owned scalar temporary and release it after lookup. Format: rd rs. */
    public static final short DEREF_SCALAR_STRICT_TEMP = 640;
    /** Non-strict scalar dereference that consumes its scalar input. Format: rd rs pkgIdx. */
    public static final short DEREF_SCALAR_NONSTRICT_TEMP = 641;

    /** Acquire the subroutine return owner before any lexical cleanup. Format: returnReg. */
    public static final short PREPARE_SCOPE_RETURN = 642;

    /** Flush mortals and advance the Perl statement-lifetime boundary. */
    public static final short MORTAL_STATEMENT_FLUSH = 645;
    /** Release the foreach source-value lease acquired with ITERATOR_CREATE. Format: iteratorReg. */
    public static final short FOREACH_SOURCE_RELEASE = 646;

    /** Return-value register alias that retains readonly literal identity. */
    public static final short ALIAS_PRESERVE_READONLY = 647;

    /** Resolve tied-scalar magic for a discarded expression result. Format: register. */
    public static final short FETCH_TIED_SCALAR_VOID = 664;
    /** all block LIST. Format: rd listReg closureReg ctx. */
    public static final short ALL = 665;
    /** any block LIST. Format: rd listReg closureReg ctx. */
    public static final short ANY = 666;

    /** Rethrow a captured Perl exception payload without invoking __DIE__ again. Format: payloadReg. */
    public static final short RETHROW_CAUGHT = 676;
    // Arithmetic with lexical uninitialized-value warning checks. The compiler
    // selects these only when the "uninitialized" category is enabled, so the
    // plain opcodes stay on the warning-free fast path.
    /** Subtraction with uninitialized-value warnings. Format: rd rs1 rs2. */
    public static final short SUB_SCALAR_WARN = 667;
    /** Multiplication with uninitialized-value warnings. Format: rd rs1 rs2. */
    public static final short MUL_SCALAR_WARN = 668;
    /** Division with uninitialized-value warnings. Format: rd rs1 rs2. */
    public static final short DIV_SCALAR_WARN = 669;
    /** Modulus with uninitialized-value warnings. Format: rd rs1 rs2. */
    public static final short MOD_SCALAR_WARN = 670;
    /** Exponentiation with uninitialized-value warnings. Format: rd rs1 rs2. */
    public static final short POW_SCALAR_WARN = 671;
    /** Negation with uninitialized-value warnings. Format: rd rs. */
    public static final short NEG_SCALAR_WARN = 672;
    /** use integer addition with uninitialized-value warnings. Format: rd rs1 rs2. */
    public static final short INTEGER_ADD_WARN = 673;
    /** use integer subtraction with uninitialized-value warnings. Format: rd rs1 rs2. */
    public static final short INTEGER_SUBTRACT_WARN = 674;
    /** use integer multiplication with uninitialized-value warnings. Format: rd rs1 rs2. */
    public static final short INTEGER_MULTIPLY_WARN = 675;

    /** Enter a tracked Scope::Upper scope after saving its local level. */
    public static final short PUSH_SCOPE_MARKER = 677;
    /** Localize a named glob before assigning its initializer. Format: rd nameIdx initializerReg. */
    public static final short LOCAL_GLOB_INITIALIZED = 678;
    /** Localize a glob lvalue before assigning its initializer. Format: rd globReg initializerReg. */
    public static final short LOCAL_GLOB_REF_INITIALIZED = 679;
    /** Bind freshly allocated aggregate storage to its declaration. Format: reg nameIdx. */
    public static final short BIND_FRESH_AGGREGATE_LEXICAL = 680;
    /** Scalar dereference in rvalue context (strict refs): rd = rs.scalarDerefRvalue(). Format: rd rs. */
    public static final short DEREF_SCALAR_STRICT_RVALUE = 681;

    private Opcodes() {
    } // Utility class - no instantiation
}
