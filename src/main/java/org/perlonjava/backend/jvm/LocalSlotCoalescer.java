package org.perlonjava.backend.jvm;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * Renumbers the JVM local slots of an emitted method so that slots whose live
 * ranges never overlap share one number.
 *
 * <p>The emitters allocate a fresh slot for every loop, spill and temporary and
 * never reuse it, so large methods carry hundreds of locals. ASM's frame
 * computation costs roughly (basic blocks x locals x fix-point passes), which
 * grows quadratically with method size and exceeds ASM's operation limit on
 * large main programs. Reusing slots by liveness removes that cost without
 * changing behavior: two slots share a number only when neither is live at a
 * point where the other is written, so every read still sees the value, and the
 * type, of its own store. Handler edges are modeled conservatively: every
 * instruction in a protected range may transfer to its handler.
 *
 * <p>Only reference slots (ALOAD/ASTORE) and int slots (ILOAD/ISTORE/IINC) are
 * renumbered, and each only shares with its own kind. Slots below
 * {@code firstMovable}, wide slots, float slots and slots used with mixed kinds
 * keep their number.
 */
final class LocalSlotCoalescer {
    /** Methods with fewer distinct movable slots than this are left alone. */
    static final int MIN_MOVABLE_SLOTS = 40;

    private static final int KIND_NONE = 0;
    private static final int KIND_REF = 1;
    private static final int KIND_INT = 2;
    private static final int KIND_FIXED = 3;

    private LocalSlotCoalescer() {
    }

    static void coalesce(MethodNode method, int firstMovable) {
        InsnList list = method.instructions;
        AbstractInsnNode[] insns = list.toArray();
        int n = insns.length;
        if (n == 0) {
            return;
        }

        int maxSlot = firstMovable;
        for (AbstractInsnNode insn : insns) {
            if (insn instanceof VarInsnNode v) {
                if (v.getOpcode() == Opcodes.RET) {
                    return;
                }
                maxSlot = Math.max(maxSlot, v.var + 2);
            } else if (insn instanceof IincInsnNode iinc) {
                maxSlot = Math.max(maxSlot, iinc.var + 1);
            } else if (insn.getOpcode() == Opcodes.JSR) {
                return;
            }
        }

        // Slots that are never renumbered: wide, float and unknown uses.
        boolean[] hardFixed = new boolean[maxSlot + 1];
        for (AbstractInsnNode insn : insns) {
            if (insn instanceof VarInsnNode v) {
                switch (v.getOpcode()) {
                    case Opcodes.ALOAD, Opcodes.ASTORE, Opcodes.ILOAD, Opcodes.ISTORE -> { }
                    case Opcodes.LLOAD, Opcodes.LSTORE, Opcodes.DLOAD, Opcodes.DSTORE -> {
                        hardFixed[v.var] = true;
                        hardFixed[v.var + 1] = true;
                    }
                    default -> hardFixed[v.var] = true;
                }
            }
        }

        // Virtual slot index for every movable slot, in order of first use.
        int[] virtualOf = new int[maxSlot + 1];
        java.util.Arrays.fill(virtualOf, -1);
        List<Integer> slotOfVirtual = new ArrayList<>();
        BitSet reserved = new BitSet();
        for (int s = 0; s < firstMovable; s++) {
            reserved.set(s);
        }
        for (AbstractInsnNode insn : insns) {
            int slot = slotOf(insn);
            if (slot < 0) {
                continue;
            }
            if (slot < firstMovable || hardFixed[slot]) {
                reserved.set(slot);
                if (insn instanceof VarInsnNode v && isWide(v.getOpcode())) {
                    reserved.set(slot + 1);
                }
            } else if (virtualOf[slot] < 0) {
                virtualOf[slot] = slotOfVirtual.size();
                slotOfVirtual.add(slot);
            }
        }
        int vCount = slotOfVirtual.size();
        if (vCount < MIN_MOVABLE_SLOTS) {
            return;
        }

        // Per-instruction use and def of a virtual slot (-1 if none).
        int[] useV = new int[n];
        int[] defV = new int[n];
        for (int i = 0; i < n; i++) {
            useV[i] = -1;
            defV[i] = -1;
            AbstractInsnNode insn = insns[i];
            int slot = slotOf(insn);
            if (slot < 0 || virtualOf[slot] < 0) {
                continue;
            }
            int v = virtualOf[slot];
            if (insn instanceof IincInsnNode) {
                useV[i] = v;
                defV[i] = v;
            } else if (isStore(insn.getOpcode())) {
                defV[i] = v;
            } else {
                useV[i] = v;
            }
        }

        // Control-flow graph.
        int[][] succ = new int[n][];
        for (int i = 0; i < n; i++) {
            AbstractInsnNode insn = insns[i];
            int op = insn.getOpcode();
            if (insn instanceof JumpInsnNode j) {
                int target = list.indexOf(j.label);
                succ[i] = op == Opcodes.GOTO ? placed(target) : fallAnd(i, n, target);
            } else if (insn instanceof TableSwitchInsnNode ts) {
                succ[i] = switchTargets(list, ts.dflt, ts.labels);
            } else if (insn instanceof LookupSwitchInsnNode ls) {
                succ[i] = switchTargets(list, ls.dflt, ls.labels);
            } else if ((op >= Opcodes.IRETURN && op <= Opcodes.RETURN) || op == Opcodes.ATHROW) {
                succ[i] = new int[0];
            } else {
                succ[i] = i + 1 < n ? new int[]{i + 1} : new int[0];
            }
        }
        List<int[]> ranges = new ArrayList<>();
        for (TryCatchBlockNode tcb : method.tryCatchBlocks) {
            int[] range = {list.indexOf(tcb.start), list.indexOf(tcb.end), list.indexOf(tcb.handler)};
            if (range[0] >= 0 && range[1] >= 0 && range[2] >= 0) {
                ranges.add(range);
            }
        }

        // Backward liveness to a fixed point.
        BitSet[] liveIn = new BitSet[n];
        for (int i = 0; i < n; i++) {
            liveIn[i] = new BitSet(vCount);
        }
        boolean changed = true;
        BitSet out = new BitSet(vCount);
        while (changed) {
            changed = false;
            for (int i = n - 1; i >= 0; i--) {
                computeOut(i, succ, liveIn, ranges, out);
                BitSet in = (BitSet) out.clone();
                if (defV[i] >= 0) {
                    in.clear(defV[i]);
                }
                if (useV[i] >= 0) {
                    in.set(useV[i]);
                }
                if (!in.equals(liveIn[i])) {
                    liveIn[i] = in;
                    changed = true;
                }
            }
        }

        // Interference: a write interferes with everything live after it.
        BitSet[] adj = new BitSet[vCount];
        for (int v = 0; v < vCount; v++) {
            adj[v] = new BitSet(vCount);
        }
        BitSet[] liveOut = new BitSet[n];
        for (int i = 0; i < n; i++) {
            computeOut(i, succ, liveIn, ranges, out);
            liveOut[i] = (BitSet) out.clone();
            int d = defV[i];
            if (d >= 0) {
                for (int w = out.nextSetBit(0); w >= 0; w = out.nextSetBit(w + 1)) {
                    if (w != d) {
                        adj[d].set(w);
                        adj[w].set(d);
                    }
                }
            }
        }
        for (int a = liveIn[0].nextSetBit(0); a >= 0; a = liveIn[0].nextSetBit(a + 1)) {
            for (int b = liveIn[0].nextSetBit(a + 1); b >= 0; b = liveIn[0].nextSetBit(b + 1)) {
                adj[a].set(b);
                adj[b].set(a);
            }
        }

        // Dead `aconst_null; astore` pairs: the pre-initialization of a slot
        // that is rewritten before any read.
        List<AbstractInsnNode> dead = new ArrayList<>();
        for (int i = 0; i + 1 < n; i++) {
            if (insns[i].getOpcode() == Opcodes.ACONST_NULL && defV[i + 1] >= 0
                    && insns[i + 1].getOpcode() == Opcodes.ASTORE
                    && !liveOut[i + 1].get(defV[i + 1])) {
                dead.add(insns[i]);
                dead.add(insns[i + 1]);
            }
        }

        // Kind of each virtual slot from the instructions that survive. The
        // pre-initialization of an int slot as null is dead and does not count.
        java.util.Set<AbstractInsnNode> deadSet = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        deadSet.addAll(dead);
        int[] kindV = new int[vCount];
        for (int i = 0; i < n; i++) {
            int v = Math.max(useV[i], defV[i]);
            if (v < 0 || deadSet.contains(insns[i])) {
                continue;
            }
            int op = insns[i].getOpcode();
            int k = (op == Opcodes.ALOAD || op == Opcodes.ASTORE) ? KIND_REF : KIND_INT;
            kindV[v] = kindV[v] == KIND_NONE || kindV[v] == k ? k : KIND_FIXED;
        }
        for (int v = 0; v < vCount; v++) {
            if (kindV[v] == KIND_NONE) {
                kindV[v] = KIND_REF;
            }
        }

        // Greedy first-fit assignment of virtual slots to physical slots.
        List<BitSet> members = new ArrayList<>();
        List<Integer> physKind = new ArrayList<>();
        List<Integer> physNumber = new ArrayList<>();
        int[] physOf = new int[vCount];
        int nextNumber = firstMovable;
        for (int v = 0; v < vCount; v++) {
            int k = kindV[v];
            int chosen = -1;
            for (int p = 0; p < members.size(); p++) {
                if (k != KIND_FIXED && physKind.get(p) == k && !adj[v].intersects(members.get(p))) {
                    chosen = p;
                    break;
                }
            }
            if (chosen < 0) {
                while (reserved.get(nextNumber)) {
                    nextNumber++;
                }
                chosen = members.size();
                members.add(new BitSet(vCount));
                physKind.add(k);
                physNumber.add(nextNumber++);
            }
            members.get(chosen).set(v);
            physOf[v] = chosen;
        }

        // Rewrite.
        for (int i = 0; i < n; i++) {
            int v = Math.max(useV[i], defV[i]);
            if (v < 0) {
                continue;
            }
            int number = physNumber.get(physOf[v]);
            if (insns[i] instanceof VarInsnNode var) {
                var.var = number;
            } else if (insns[i] instanceof IincInsnNode iinc) {
                iinc.var = number;
            }
        }
        for (AbstractInsnNode node : dead) {
            list.remove(node);
        }
    }

    private static void computeOut(int i, int[][] succ, BitSet[] liveIn, List<int[]> ranges, BitSet out) {
        out.clear();
        for (int s : succ[i]) {
            out.or(liveIn[s]);
        }
        for (int[] r : ranges) {
            if (i >= r[0] && i < r[1]) {
                out.or(liveIn[r[2]]);
            }
        }
    }

    /** A jump to a label that was never placed in the method is unreachable code. */
    private static int[] placed(int target) {
        return target >= 0 ? new int[]{target} : new int[0];
    }

    private static int[] fallAnd(int i, int n, int target) {
        int[] next = i + 1 < n ? new int[]{i + 1} : new int[0];
        if (target < 0) {
            return next;
        }
        int[] both = java.util.Arrays.copyOf(next, next.length + 1);
        both[next.length] = target;
        return both;
    }

    private static int[] switchTargets(InsnList list, LabelNode dflt, List<LabelNode> labels) {
        int[] result = new int[labels.size() + 1];
        int count = 0;
        int target = list.indexOf(dflt);
        if (target >= 0) {
            result[count++] = target;
        }
        for (LabelNode label : labels) {
            target = list.indexOf(label);
            if (target >= 0) {
                result[count++] = target;
            }
        }
        return java.util.Arrays.copyOf(result, count);
    }

    private static int slotOf(AbstractInsnNode insn) {
        if (insn instanceof VarInsnNode v) {
            return v.var;
        }
        if (insn instanceof IincInsnNode iinc) {
            return iinc.var;
        }
        return -1;
    }

    private static boolean isStore(int op) {
        return op >= Opcodes.ISTORE && op <= Opcodes.ASTORE;
    }

    private static boolean isWide(int op) {
        return op == Opcodes.LLOAD || op == Opcodes.LSTORE || op == Opcodes.DLOAD || op == Opcodes.DSTORE;
    }
}
