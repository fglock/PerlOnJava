package org.perlonjava.runtime.perlmodule;

import org.perlonjava.runtime.operators.PerlUtfString;
import org.perlonjava.runtime.operators.WarnDie;
import org.perlonjava.runtime.runtimetypes.GlobalVariable;
import org.perlonjava.runtime.runtimetypes.RuntimeArray;
import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;
import org.perlonjava.runtime.runtimetypes.ScalarUtils;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarFalse;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarTrue;
import static org.perlonjava.runtime.runtimetypes.RuntimeScalarCache.scalarUndef;

/**
 * Java provider for the CPAN UUID interface. The original interface is
 * Copyright (c) 2014-2026 by Rick Myers. See UUID-LICENSE.txt in the Perl library.
 */
public final class UUID extends PerlModuleBase {
    private static final String STATE = "UUID::__java_state";
    private static final int SIZE = 16;
    private static final long GREGORIAN_EPOCH = 122192928000000000L;
    private static final Pattern TEXT_FORMAT =
            Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Map<String, String> NAMESPACES = Map.of(
            "dns", "6ba7b810-9dad-11d1-80b4-00c04fd430c8",
            "url", "6ba7b811-9dad-11d1-80b4-00c04fd430c8",
            "oid", "6ba7b812-9dad-11d1-80b4-00c04fd430c8",
            "x500", "6ba7b814-9dad-11d1-80b4-00c04fd430c8");

    private UUID() {
        super("UUID", false);
    }

    public static void initialize() throws NoSuchMethodException {
        UUID provider = new UUID();
        provider.registerMethod("clear", "generate_v0", "$");
        provider.registerMethod("compare", "$$");
        provider.registerMethod("copy", "$$");
        provider.registerMethod("generate", "generate_v4", "$");
        provider.registerMethod("generate_random", "generate_v4", "$");
        provider.registerMethod("generate_time", "generate_v1", "$");
        provider.registerMethod("generate_v0", "$");
        provider.registerMethod("generate_v1", "$");
        provider.registerMethod("generate_v3", "$$$");
        provider.registerMethod("generate_v4", "$");
        provider.registerMethod("generate_v5", "$$$");
        provider.registerMethod("generate_v6", "$");
        provider.registerMethod("generate_v7", "$");
        provider.registerMethod("is_null", "$");
        provider.registerMethod("parse", "$$");
        provider.registerMethod("time", "$");
        provider.registerMethod("type", "version", "$");
        provider.registerMethod("unparse", "unparse_lower", "$$");
        provider.registerMethod("unparse_lower", "$$");
        provider.registerMethod("unparse_upper", "$$");
        provider.registerMethod("uuid", "uuid4", "");
        provider.registerMethod("uuid0", "");
        provider.registerMethod("uuid1", "");
        provider.registerMethod("uuid3", "$$");
        provider.registerMethod("uuid4", "");
        provider.registerMethod("uuid5", "$$");
        provider.registerMethod("uuid6", "");
        provider.registerMethod("uuid7", "");
        provider.registerMethod("variant", "$");
        provider.registerMethod("version", "$");
        provider.registerMethod("_defer", "@");
        provider.registerMethod("_persist", "@");
        provider.registerMethod("_hide_mac", "");
        provider.registerMethod("_hide_always", "");
        provider.registerMethod("_realnode", "");

        // The Perl stash keeps state local to an independent runtime. This synchronized
        // Java payload remains shared when that runtime creates an ithread.
        RuntimeScalar state = GlobalVariable.getGlobalVariable(STATE);
        if (!(state.value instanceof UUIDClock)) {
            state.set(new RuntimeScalar(new UUIDClock()));
        }
    }

    public static RuntimeList generate_v0(RuntimeArray args, int ctx) {
        return generateVersion(args, 0);
    }

    public static RuntimeList generate_v1(RuntimeArray args, int ctx) {
        return generateVersion(args, 1);
    }

    public static RuntimeList generate_v3(RuntimeArray args, int ctx) {
        return generateVersion(args, 3);
    }

    public static RuntimeList generate_v4(RuntimeArray args, int ctx) {
        return generateVersion(args, 4);
    }

    public static RuntimeList generate_v5(RuntimeArray args, int ctx) {
        return generateVersion(args, 5);
    }

    public static RuntimeList generate_v6(RuntimeArray args, int ctx) {
        return generateVersion(args, 6);
    }

    public static RuntimeList generate_v7(RuntimeArray args, int ctx) {
        return generateVersion(args, 7);
    }

    public static RuntimeList uuid0(RuntimeArray args, int ctx) {
        return textVersion(args, 0);
    }

    public static RuntimeList uuid1(RuntimeArray args, int ctx) {
        return textVersion(args, 1);
    }

    public static RuntimeList uuid3(RuntimeArray args, int ctx) {
        return textVersion(args, 3);
    }

    public static RuntimeList uuid4(RuntimeArray args, int ctx) {
        return textVersion(args, 4);
    }

    public static RuntimeList uuid5(RuntimeArray args, int ctx) {
        return textVersion(args, 5);
    }

    public static RuntimeList uuid6(RuntimeArray args, int ctx) {
        return textVersion(args, 6);
    }

    public static RuntimeList uuid7(RuntimeArray args, int ctx) {
        return textVersion(args, 7);
    }

    public static RuntimeList parse(RuntimeArray args, int ctx) {
        requireArgs(args, 2, "parse(string, out)");
        RuntimeScalar input = args.get(0);
        byte[] binary = input.isString() ? parseText(beforeNul(input.toString())) : null;
        if (binary == null) {
            return new RuntimeScalar(-1).getList();
        }
        args.get(1).set(new RuntimeScalar(binary));
        return new RuntimeScalar(0).getList();
    }

    public static RuntimeList unparse_lower(RuntimeArray args, int ctx) {
        return unparse(args, false);
    }

    public static RuntimeList unparse_upper(RuntimeArray args, int ctx) {
        return unparse(args, true);
    }

    public static RuntimeList copy(RuntimeArray args, int ctx) {
        requireArgs(args, 2, "copy(out, in)");
        byte[] binary = wireBytes(args.get(1));
        args.get(0).set(new RuntimeScalar(binary == null ? new byte[SIZE] : binary));
        return new RuntimeList();
    }

    public static RuntimeList compare(RuntimeArray args, int ctx) {
        requireArgs(args, 2, "compare(in1, in2)");
        RuntimeScalar left = args.get(0);
        RuntimeScalar right = args.get(1);
        byte[] a = wireBytes(left);
        byte[] b = wireBytes(right);
        int order;
        if (a != null && b != null) {
            order = compareWire(a, b);
        } else if (!left.defined().getBoolean() || !right.defined().getBoolean()) {
            order = Boolean.compare(left.defined().getBoolean(), right.defined().getBoolean());
        } else {
            order = Integer.signum(PerlUtfString.comparePerlLogical(left.toString(), right.toString()));
        }
        return new RuntimeScalar(order).getList();
    }

    public static RuntimeList is_null(RuntimeArray args, int ctx) {
        requireArgs(args, 1, "is_null(in)");
        byte[] bytes = wireBytes(args.get(0));
        return new RuntimeScalar(bytes != null && Arrays.equals(bytes, new byte[SIZE]) ? 1 : 0).getList();
    }

    public static RuntimeList version(RuntimeArray args, int ctx) {
        requireArgs(args, 1, "version(in)");
        byte[] bytes = wireBytes(args.get(0));
        return new RuntimeScalar(bytes == null ? -1 : versionOf(bytes)).getList();
    }

    public static RuntimeList variant(RuntimeArray args, int ctx) {
        requireArgs(args, 1, "variant(in)");
        byte[] bytes = wireBytes(args.get(0));
        return new RuntimeScalar(bytes == null ? 0 : variantOf(bytes)).getList();
    }

    public static RuntimeList time(RuntimeArray args, int ctx) {
        requireArgs(args, 1, "time(in)");
        byte[] bytes = wireBytes(args.get(0));
        if (bytes == null) {
            return new RuntimeScalar(0).getList();
        }
        ByteBuffer wire = ByteBuffer.wrap(bytes);
        long high = Integer.toUnsignedLong(wire.getInt(0));
        long mid = Short.toUnsignedLong(wire.getShort(4));
        long low = Short.toUnsignedLong(wire.getShort(6)) & 0x0fff;
        double seconds = switch (versionOf(bytes)) {
            case 1 -> gregorianSeconds((low << 48) | (mid << 32) | high);
            case 6 -> gregorianSeconds((high << 28) | (mid << 12) | low);
            case 7 -> ((high << 16) | mid) / 1000.0;
            default -> 0;
        };
        return new RuntimeScalar(seconds).getList();
    }

    public static RuntimeList _defer(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            return new RuntimeScalar(clock().deferSeconds()).getList();
        }
        if (args.size() > 1) {
            return error("Too many arguments for _defer()");
        }
        RuntimeScalar value = args.get(0);
        if (!ScalarUtils.looksLikeNumber(value)) {
            return error("Non-numeric :defer argument");
        }
        clock().setDeferSeconds(value.getDouble());
        return scalarTrue.getList();
    }

    public static RuntimeList _persist(RuntimeArray args, int ctx) {
        if (args.isEmpty()) {
            String path = clock().persistencePath();
            return path == null ? scalarUndef.getList() : new RuntimeScalar(path).getList();
        }
        if (args.size() > 1) {
            return error("Usage: _persist([path/to/file])");
        }
        RuntimeScalar argument = args.get(0);
        if (argument.getBoolean() && scalarBytes(argument).length > UUIDClock.MAX_PERSIST_PATH) {
            return error("Persist path too long. (max " + UUIDClock.MAX_PERSIST_PATH + ")");
        }
        clock().setPersistencePath(argument.getBoolean() ? argument.toString() : null);
        return scalarTrue.getList();
    }

    public static RuntimeList _hide_mac(RuntimeArray args, int ctx) {
        requireArgs(args, 0, "_hide_mac()");
        clock().useRandomNode(false);
        return new RuntimeList();
    }

    public static RuntimeList _hide_always(RuntimeArray args, int ctx) {
        requireArgs(args, 0, "_hide_always()");
        clock().useRandomNode(true);
        return new RuntimeList();
    }

    public static RuntimeList _realnode(RuntimeArray args, int ctx) {
        requireArgs(args, 0, "_realnode()");
        byte[] node = clock().realNode();
        if (node == null) {
            return scalarFalse.getList();
        }
        byte[] binary = new byte[SIZE];
        System.arraycopy(node, 0, binary, 10, node.length);
        return new RuntimeScalar(format(binary)).getList();
    }

    private static UUIDClock clock() {
        return (UUIDClock) GlobalVariable.getGlobalVariable(STATE).value;
    }

    private static RuntimeList generateVersion(RuntimeArray args, int version) {
        int count = version == 3 || version == 5 ? 3 : 1;
        requireArgs(args, count, "generate_v" + version + (count == 3 ? "(out, namespace, name)" : "(out)"));
        byte[] bytes = count == 3 ? nameUUID(version, args.get(1), args.get(2)) : generate(version);
        args.get(0).set(new RuntimeScalar(bytes));
        return new RuntimeList();
    }

    private static RuntimeList textVersion(RuntimeArray args, int version) {
        int count = version == 3 || version == 5 ? 2 : 0;
        requireArgs(args, count, "uuid" + version + (count == 2 ? "(namespace, name)" : "()"));
        byte[] bytes = count == 2 ? nameUUID(version, args.get(0), args.get(1)) : generate(version);
        return new RuntimeScalar(format(bytes)).getList();
    }

    private static byte[] generate(int version) {
        if (version == 0) {
            return new byte[SIZE];
        }
        if (version == 4) {
            return toBytes(java.util.UUID.randomUUID());
        }

        UUIDClock clock = clock();
        UUIDClock.Stamp stamp = clock.nextStamp(version != 7);
        ByteBuffer bytes = ByteBuffer.allocate(SIZE);
        if (version == 7) {
            long millis = stamp.ticks() / 10000;
            bytes.putLong((millis << 16) | 0x7000 | (clock.randomLong() & 0x0fff));
            bytes.putLong(0x8000000000000000L | (clock.randomLong() & 0x3fffffffffffffffL));
            return bytes.array();
        }

        long gregorian = stamp.ticks() + GREGORIAN_EPOCH;
        if (version == 1) {
            bytes.putInt((int) gregorian);
            bytes.putShort((short) (gregorian >>> 32));
            bytes.putShort((short) ((gregorian >>> 48) | 0x1000));
        } else {
            bytes.putInt((int) (gregorian >>> 28));
            bytes.putShort((short) (gregorian >>> 12));
            bytes.putShort((short) ((gregorian & 0x0fff) | 0x6000));
        }
        bytes.putShort((short) (stamp.sequence() | 0x8000));
        bytes.put(stamp.node());
        return bytes.array();
    }

    private static byte[] nameUUID(int version, RuntimeScalar namespace, RuntimeScalar name) {
        byte[] ns = scalarBytes(namespace);
        if (ns.length != SIZE) {
            String text = namespace.toString();
            byte[] parsed = parseText(text);
            String label = text.toLowerCase(Locale.ROOT);
            ns = parsed != null ? parsed : parseText(NAMESPACES.getOrDefault(label, NAMESPACES.get("url")));
        }

        byte[] text = scalarBytes(name);
        int length = 0;
        while (length < text.length && text[length] != 0) {
            length++;
        }
        if (version == 3) {
            byte[] input = Arrays.copyOf(ns, SIZE + length);
            System.arraycopy(text, 0, input, SIZE, length);
            return toBytes(java.util.UUID.nameUUIDFromBytes(input));
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(ns);
            digest.update(text, 0, length);
            byte[] hash = Arrays.copyOf(digest.digest(), SIZE);
            hash[6] = (byte) ((hash[6] & 0x0f) | 0x50);
            hash[8] = (byte) ((hash[8] & 0x3f) | 0x80);
            return hash;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RuntimeList unparse(RuntimeArray args, boolean uppercase) {
        requireArgs(args, 2, "unparse(in, out)");
        RuntimeScalar input = args.get(0);
        if (input.isString()) {
            byte[] bytes = scalarBytes(input);
            if (bytes.length < SIZE) {
                // Format a full UUID from the supplied bytes with a zero-filled tail.
                bytes = Arrays.copyOf(bytes, SIZE);
            }
            String text = format(bytes);
            args.get(1).set(new RuntimeScalar(uppercase ? text.toUpperCase(Locale.ROOT) : text));
        }
        return new RuntimeList();
    }

    private static byte[] parseText(String text) {
        return TEXT_FORMAT.matcher(text).matches() ? toBytes(java.util.UUID.fromString(text)) : null;
    }

    private static String format(byte[] bytes) {
        ByteBuffer binary = ByteBuffer.wrap(bytes);
        return new java.util.UUID(binary.getLong(), binary.getLong()).toString();
    }

    private static byte[] toBytes(java.util.UUID uuid) {
        return ByteBuffer.allocate(SIZE).putLong(uuid.getMostSignificantBits())
                .putLong(uuid.getLeastSignificantBits()).array();
    }

    private static byte[] wireBytes(RuntimeScalar scalar) {
        if (!scalar.isString()) {
            return null;
        }
        byte[] bytes = scalarBytes(scalar);
        return bytes.length == SIZE ? bytes : null;
    }

    private static byte[] scalarBytes(RuntimeScalar scalar) {
        if (!scalar.defined().getBoolean()) {
            return new byte[0];
        }
        return scalar.toString().getBytes(Utf8.isUtf8(scalar)
                ? StandardCharsets.UTF_8 : StandardCharsets.ISO_8859_1);
    }

    private static String beforeNul(String value) {
        int nul = value.indexOf('\0');
        return nul < 0 ? value : value.substring(0, nul);
    }

    private static int versionOf(byte[] bytes) {
        int version = (bytes[6] & 0xff) >>> 4;
        return version <= 8 ? version : 0;
    }

    private static int variantOf(byte[] bytes) {
        int bits = bytes[8] & 0xe0;
        if (bits < 0x80) {
            return 0;
        }
        if (bits < 0xc0) {
            return 1;
        }
        return bits == 0xc0 ? 2 : 3;
    }

    private static double gregorianSeconds(long ticks) {
        long unix = ticks - GREGORIAN_EPOCH;
        double unsigned = unix >= 0 ? unix : (unix & Long.MAX_VALUE) + 0x1.0p63;
        return unsigned / 10000000;
    }

    private static int compareWire(byte[] left, byte[] right) {
        int order = Integer.compare(variantOf(left), variantOf(right));
        if (order != 0) {
            return order;
        }
        int version = versionOf(left);
        order = Integer.compare(version, versionOf(right));
        if (order != 0) {
            return order;
        }
        if (version == 1 || version == 6) {
            return Integer.signum(Arrays.compareUnsigned(left, right));
        }

        // libuuid unpacks the wire fields into a native-order union before comparing
        // the v3/v4/v5/v7 and fallback fields.
        ByteBuffer a = nativeFields(left);
        ByteBuffer b = nativeFields(right);
        return switch (version) {
            case 3, 5 -> firstDifference(compareInt(a, b, 0), compareShort(a, b, 4),
                    compareShort(a, b, 6), compareInt(a, b, 8), compareInt(a, b, 12));
            case 4 -> firstDifference(compareInt(a, b, 0), compareInt(a, b, 4),
                    compareInt(a, b, 8), compareInt(a, b, 12));
            case 7 -> firstDifference(compareInt(a, b, 0), compareShort(a, b, 4),
                    compareShort(a, b, 6), Long.compareUnsigned(a.getLong(8), b.getLong(8)));
            default -> firstDifference(Long.compareUnsigned(a.getLong(0), b.getLong(0)),
                    Long.compareUnsigned(a.getLong(8), b.getLong(8)));
        };
    }

    private static ByteBuffer nativeFields(byte[] bytes) {
        ByteBuffer wire = ByteBuffer.wrap(bytes);
        return ByteBuffer.allocate(SIZE).order(ByteOrder.nativeOrder()).putInt(wire.getInt())
                .putShort(wire.getShort()).putShort(wire.getShort()).putShort(wire.getShort())
                .put(bytes, 10, 6);
    }

    private static int compareInt(ByteBuffer a, ByteBuffer b, int offset) {
        return Integer.compareUnsigned(a.getInt(offset), b.getInt(offset));
    }

    private static int compareShort(ByteBuffer a, ByteBuffer b, int offset) {
        return Integer.compare(Short.toUnsignedInt(a.getShort(offset)), Short.toUnsignedInt(b.getShort(offset)));
    }

    private static int firstDifference(int... comparisons) {
        for (int result : comparisons) {
            if (result != 0) {
                return result;
            }
        }
        return 0;
    }

    private static void requireArgs(RuntimeArray args, int count, String usage) {
        if (args.size() != count) {
            error("Usage: UUID::" + usage);
        }
    }

    private static RuntimeList error(String message) {
        return WarnDie.die(new RuntimeScalar(message), scalarUndef).getList();
    }
}
