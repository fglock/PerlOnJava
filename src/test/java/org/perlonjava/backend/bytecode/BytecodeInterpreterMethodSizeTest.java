package org.perlonjava.backend.bytecode;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HotSpot does not compile methods whose bytecode exceeds 8000 bytes
 * (-XX:+DontCompileHugeMethods, the default). The interpreter dispatch loop
 * must stay below that limit so C2 optimizes it without a global JVM flag.
 */
@Tag("unit")
public class BytecodeInterpreterMethodSizeTest {

    private static final int HUGE_METHOD_LIMIT = 8000;

    @Test
    void interpreterMethodsFitHotSpotCompilationLimit() throws IOException {
        Map<String, Integer> sizes = codeLengths(BytecodeInterpreter.class);
        assertFalse(sizes.isEmpty(), "no methods read from BytecodeInterpreter.class");
        assertTrue(sizes.keySet().stream().anyMatch(name -> name.startsWith("execute(")),
                "dispatch method not found");
        StringBuilder oversized = new StringBuilder();
        for (Map.Entry<String, Integer> entry : sizes.entrySet()) {
            if (entry.getValue() >= HUGE_METHOD_LIMIT) {
                oversized.append("\n  ").append(entry.getKey()).append(": ")
                        .append(entry.getValue()).append(" bytes");
            }
        }
        assertTrue(oversized.isEmpty(),
                "methods at or above the HotSpot huge-method limit:" + oversized);
    }

    /** Reads the Code attribute length of every method in a class file. */
    private static Map<String, Integer> codeLengths(Class<?> type) throws IOException {
        String resource = type.getName().replace('.', '/') + ".class";
        Map<String, Integer> result = new LinkedHashMap<>();
        try (InputStream raw = type.getClassLoader().getResourceAsStream(resource)) {
            assertNotNull(raw, "class file not found: " + resource);
            DataInputStream in = new DataInputStream(raw);
            in.readInt();                      // magic
            in.readUnsignedShort();            // minor
            in.readUnsignedShort();            // major
            int poolCount = in.readUnsignedShort();
            String[] utf8 = new String[poolCount];
            for (int i = 1; i < poolCount; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[i] = in.readUTF();
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> in.readInt();
                    case 5, 6 -> { in.readLong(); i++; }
                    case 7, 8, 16, 19, 20 -> in.readUnsignedShort();
                    case 15 -> { in.readUnsignedByte(); in.readUnsignedShort(); }
                    default -> throw new IOException("unknown constant pool tag " + tag);
                }
            }
            in.readUnsignedShort();            // access flags
            in.readUnsignedShort();            // this class
            in.readUnsignedShort();            // super class
            int interfaces = in.readUnsignedShort();
            for (int i = 0; i < interfaces; i++) in.readUnsignedShort();
            int fields = in.readUnsignedShort();
            for (int i = 0; i < fields; i++) {
                in.readUnsignedShort();
                in.readUnsignedShort();
                in.readUnsignedShort();
                skipAttributes(in);
            }
            int methods = in.readUnsignedShort();
            for (int i = 0; i < methods; i++) {
                in.readUnsignedShort();        // access flags
                String name = utf8[in.readUnsignedShort()];
                String descriptor = utf8[in.readUnsignedShort()];
                int attributes = in.readUnsignedShort();
                for (int a = 0; a < attributes; a++) {
                    String attributeName = utf8[in.readUnsignedShort()];
                    int length = in.readInt();
                    if ("Code".equals(attributeName)) {
                        in.readUnsignedShort(); // max stack
                        in.readUnsignedShort(); // max locals
                        int codeLength = in.readInt();
                        result.put(name + descriptor, codeLength);
                        in.skipNBytes(length - 8L);
                    } else {
                        in.skipNBytes(length);
                    }
                }
            }
        }
        return result;
    }

    private static void skipAttributes(DataInputStream in) throws IOException {
        int attributes = in.readUnsignedShort();
        for (int i = 0; i < attributes; i++) {
            in.readUnsignedShort();
            in.skipNBytes(in.readInt());
        }
    }
}
