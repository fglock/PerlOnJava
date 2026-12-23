package org.perlonjava.runtime.runtimetypes;

import java.util.AbstractCollection;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.Objects;

/** Active argument frames, materialized only when their array is observed. */
public final class ArgumentFrameStack extends AbstractCollection<RuntimeArray> {
    private final ArrayDeque<Object> frames = new ArrayDeque<>();

    public void push(RuntimeArray arguments) {
        frames.push(Objects.requireNonNull(arguments));
        arguments.activeArgumentFrames++;
    }

    void pushStaged(RuntimeCode.CallArguments arguments) {
        frames.push(Objects.requireNonNull(arguments));
        arguments.enteredArgumentStack();
    }

    private static Object removed(Object frame) {
        if (frame instanceof RuntimeArray array) {
            array.activeArgumentFrames--;
        } else {
            ((RuntimeCode.CallArguments) frame).leftArgumentStack();
        }
        return frame;
    }

    public RuntimeArray peek() {
        Object frame = frames.peek();
        return frame == null ? null : materialize(frame);
    }

    Object peekFrame() {
        return frames.peek();
    }

    RuntimeArray getAt(int depth) {
        if (depth < 0) return null;
        int index = 0;
        for (Object frame : frames) {
            if (index++ == depth) return materialize(frame);
        }
        return null;
    }

    public RuntimeArray pop() {
        return materialize(removed(frames.pop()));
    }

    RuntimeArray popIfMaterialized() {
        Object frame = removed(frames.pop());
        return frame instanceof RuntimeArray array ? array
                : ((RuntimeCode.CallArguments) frame).materializedArgumentsIfPresent();
    }

    private static RuntimeArray materialize(Object frame) {
        return frame instanceof RuntimeArray array ? array
                : ((RuntimeCode.CallArguments) frame).toRuntimeArray();
    }

    Iterator<Object> rawFrames() {
        return frames.iterator();
    }

    static boolean ownsMaterializedArray(Object frame, RuntimeArray array) {
        return frame == array || frame instanceof RuntimeCode.CallArguments staged
                && staged.materializedArgumentsIfPresent() == array;
    }

    @Override
    public boolean contains(Object value) {
        if (!(value instanceof RuntimeArray array)) return false;
        // An unshared array is confined to this thread, so a zero entry count
        // proves absence without walking every active frame.
        if (!array.threadShared && array.activeArgumentFrames == 0) return false;
        for (Object frame : frames) {
            if (ownsMaterializedArray(frame, array)) return true;
        }
        return false;
    }

    @Override
    public int size() {
        return frames.size();
    }

    @Override
    public Iterator<RuntimeArray> iterator() {
        Iterator<Object> iterator = frames.iterator();
        return new Iterator<>() {
            private Object last;
            public boolean hasNext() { return iterator.hasNext(); }
            public RuntimeArray next() {
                last = iterator.next();
                return materialize(last);
            }
            public void remove() {
                iterator.remove();
                removed(last);
            }
        };
    }
}
