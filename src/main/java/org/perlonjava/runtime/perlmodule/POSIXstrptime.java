package org.perlonjava.runtime.perlmodule;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

/** Java XS provider for the CPAN POSIX::strptime 0.13 wrapper. */
public class POSIXstrptime extends PerlModuleBase {

    public static final String XS_VERSION = "0.13";
    private static final int TM_SIZE = 56;
    private static final int UNSET = -1901;
    private static final long[] TM_FIELD_OFFSETS = {0, 4, 8, 12, 16, 20, 24, 28, 32};
    private static volatile MethodHandle strptimeHandle;

    public POSIXstrptime() {
        super("POSIX::strptime", false);
    }

    public static void initialize() {
        POSIXstrptime module = new POSIXstrptime();
        try {
            module.registerMethod("strptime", null);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Missing POSIX::strptime method", e);
        }
    }

    /** Return the nine struct tm fields produced by libc strptime(). */
    public static RuntimeList strptime(RuntimeArray args, int ctx) {
        if (!isSupportedPlatform()) {
            return WarnDie.die(
                    new RuntimeScalar("POSIX::strptime is not supported on this platform"),
                    new RuntimeScalar("\n")).getList();
        }

        if (args.size() != 2) {
            return WarnDie.die(
                    new RuntimeScalar("Usage: POSIX::strptime::strptime(input, format)"),
                    new RuntimeScalar("")).getList();
        }

        String input = args.get(0).toString();
        String format = args.get(1).toString();
        try (Arena arena = Arena.ofConfined()) {
            if (System.getProperty("os.name", "").toLowerCase().contains("mac")) {
                // BSD libc strptime converts %z into local time; glibc only records
                // tm_gmtoff. Consume the zone here so the fields are zone independent.
                String[] stripped = stripZoneOffsets(arena, input, format);
                input = stripped[0];
                format = stripped[1];
            }
            MemorySegment tm = arena.allocate(TM_SIZE, 8);
            for (int i = 0; i < TM_FIELD_OFFSETS.length; i++) {
                tm.set(ValueLayout.JAVA_INT, TM_FIELD_OFFSETS[i], i == 6 || i == 7 ? 0 : UNSET);
            }
            MethodHandle handle = strptimeHandle();
            MemorySegment unparsed = (MemorySegment) handle.invokeExact(
                    arena.allocateFrom(input), arena.allocateFrom(format), tm);

            RuntimeArray result = new RuntimeArray();
            for (long offset : TM_FIELD_OFFSETS) {
                int value = tm.get(ValueLayout.JAVA_INT, offset);
                RuntimeArray.push(result, value == UNSET ? new RuntimeScalar() : new RuntimeScalar(value));
            }
            return result.getList();
        } catch (Throwable e) {
            return WarnDie.die(
                    new RuntimeScalar("POSIX::strptime failed: " + e.getMessage()),
                    new RuntimeScalar("\n")).getList();
        }
    }

    private static final java.util.regex.Pattern ZONE =
            java.util.regex.Pattern.compile("^\\s*(?:[+-]\\d{2}(?::?\\d{2})?|Z)");

    /** Remove each %z directive from the format and its matching text from the input. */
    private static String[] stripZoneOffsets(Arena arena, String input, String format) throws Throwable {
        while (true) {
            int idx = -1;
            for (int i = 0; i + 1 < format.length(); i++) {
                if (format.charAt(i) != '%') continue;
                if (format.charAt(i + 1) == 'z') { idx = i; break; }
                i++;
            }
            if (idx < 0) return new String[] {input, format};
            MemorySegment tm = arena.allocate(TM_SIZE, 8);
            MemorySegment in = arena.allocateFrom(input);
            MemorySegment end = (MemorySegment) strptimeHandle().invokeExact(
                    in, arena.allocateFrom(format.substring(0, idx)), tm);
            if (end.equals(MemorySegment.NULL)) return new String[] {input, format};
            int consumedBytes = (int) (end.address() - in.address());
            byte[] bytes = input.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            int consumed = new String(bytes, 0, consumedBytes, java.nio.charset.StandardCharsets.UTF_8).length();
            java.util.regex.Matcher m = ZONE.matcher(input.substring(consumed));
            if (!m.find()) return new String[] {input, format};
            input = input.substring(0, consumed) + input.substring(consumed + m.end());
            format = format.substring(0, idx) + format.substring(idx + 2);
        }
    }

    private static boolean isSupportedPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase();
        String archWidth = System.getProperty("sun.arch.data.model", "64");
        return (os.contains("linux") || os.contains("mac")) && "64".equals(archWidth);
    }

    private static MethodHandle strptimeHandle() {
        MethodHandle handle = strptimeHandle;
        if (handle != null) return handle;
        synchronized (POSIXstrptime.class) {
            handle = strptimeHandle;
            if (handle == null) {
                Linker linker = Linker.nativeLinker();
                SymbolLookup lookup = linker.defaultLookup();
                handle = linker.downcallHandle(
                        lookup.find("strptime").orElseThrow(),
                        FunctionDescriptor.of(ValueLayout.ADDRESS,
                                ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
                strptimeHandle = handle;
            }
        }
        return handle;
    }
}
