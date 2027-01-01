package org.perlonjava.runtime.operators;

import org.perlonjava.runtime.runtimetypes.RuntimeList;
import org.perlonjava.runtime.runtimetypes.RuntimeScalar;

import java.nio.charset.StandardCharsets;

import static org.perlonjava.frontend.parser.StringParser.assertNoWideCharacters;

/**
 * Implements Perl's {@code crypt} operator using standard Unix DES crypt(3).
 */
public class Crypt {

    private static final String SALT_CHARS = "./0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";

    private static final int[] PC1 = {
        57, 49, 41, 33, 25, 17,  9,
         1, 58, 50, 42, 34, 26, 18,
        10,  2, 59, 51, 43, 35, 27,
        19, 11,  3, 60, 52, 44, 36,
        63, 55, 47, 39, 31, 23, 15,
         7, 62, 54, 46, 38, 30, 22,
        14,  6, 61, 53, 45, 37, 29,
        21, 13,  5, 28, 20, 12,  4
    };

    private static final int[] PC2 = {
        14, 17, 11, 24,  1,  5,
         3, 28, 15,  6, 21, 10,
        23, 19, 12,  4, 26,  8,
        16,  7, 27, 20, 13,  2,
        41, 52, 31, 37, 47, 55,
        30, 40, 51, 45, 33, 48,
        44, 49, 39, 56, 34, 53,
        46, 42, 50, 36, 29, 32
    };

    private static final int[] ROTATIONS = {
        1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1
    };

    private static final int[] E_TABLE = {
        32,  1,  2,  3,  4,  5,
         4,  5,  6,  7,  8,  9,
         8,  9, 10, 11, 12, 13,
        12, 13, 14, 15, 16, 17,
        16, 17, 18, 19, 20, 21,
        20, 21, 22, 23, 24, 25,
        24, 25, 26, 27, 28, 29,
        28, 29, 30, 31, 32,  1
    };

    private static final int[] P_TABLE = {
        16,  7, 20, 21, 29, 12, 28, 17,
         1, 15, 23, 26,  5, 18, 31, 10,
         2,  8, 24, 14, 32, 27,  3,  9,
        19, 13, 30,  6, 22, 11,  4, 25
    };

    private static final int[] FP_TABLE = {
        40,  8, 48, 16, 56, 24, 64, 32,
        39,  7, 47, 15, 55, 23, 63, 31,
        38,  6, 46, 14, 54, 22, 62, 30,
        37,  5, 45, 13, 53, 21, 61, 29,
        36,  4, 44, 12, 52, 20, 60, 28,
        35,  3, 43, 11, 51, 19, 59, 27,
        34,  2, 42, 10, 50, 18, 58, 26,
        33,  1, 41,  9, 49, 17, 57, 25
    };

    private static final int[][] S_BOXES = {
        {
            14,  4, 13,  1,  2, 15, 11,  8,  3, 10,  6, 12,  5,  9,  0,  7,
             0, 15,  7,  4, 14,  2, 13,  1, 10,  6, 12, 11,  9,  5,  3,  8,
             4,  1, 14,  8, 13,  6,  2, 11, 15, 12,  9,  7,  3, 10,  5,  0,
            15, 12,  8,  2,  4,  9,  1,  7,  5, 11,  3, 14, 10,  0,  6, 13
        },
        {
            15,  1,  8, 14,  6, 11,  3,  4,  9,  7,  2, 13, 12,  0,  5, 10,
             3, 13,  4,  7, 15,  2,  8, 14, 12,  0,  1, 10,  6,  9, 11,  5,
             0, 14,  7, 11, 10,  4, 13,  1,  5,  8, 12,  6,  9,  3,  2, 15,
            13,  8, 10,  1,  3, 15,  4,  2, 11,  6,  7, 12,  0,  5, 14,  9
        },
        {
            10,  0,  9, 14,  6,  3, 15,  5,  1, 13, 12,  7, 11,  4,  2,  8,
            13,  7,  0,  9,  3,  4,  6, 10,  2,  8,  5, 14, 12, 11, 15,  1,
            13,  6,  4,  9,  8, 15,  3,  0, 11,  1,  2, 12,  5, 10, 14,  7,
             1, 10, 13,  0,  6,  9,  8,  7,  4, 15, 14,  3, 11,  5,  2, 12
        },
        {
             7, 13, 14,  3,  0,  6,  9, 10,  1,  2,  8,  5, 11, 12,  4, 15,
            13,  8, 11,  5,  6, 15,  0,  3,  4,  7,  2, 12,  1, 10, 14,  9,
            10,  6,  9,  0, 12, 11,  7, 13, 15,  1,  3, 14,  5,  2,  8,  4,
             3, 15,  0,  6, 10,  1, 13,  8,  9,  4,  5, 11, 12,  7,  2, 14
        },
        {
             2, 12,  4,  1,  7, 10, 11,  6,  8,  5,  3, 15, 13,  0, 14,  9,
            14, 11,  2, 12,  4,  7, 13,  1,  5,  0, 15, 10,  3,  9,  8,  6,
             4,  2,  1, 11, 10, 13,  7,  8, 15,  9, 12,  5,  6,  3,  0, 14,
            11,  8, 12,  7,  1, 14,  2, 13,  6, 15,  0,  9, 10,  4,  5,  3
        },
        {
            12,  1, 10, 15,  9,  2,  6,  8,  0, 13,  3,  4, 14,  7,  5, 11,
            10, 15,  4,  2,  7, 12,  9,  5,  6,  1, 13, 14,  0, 11,  3,  8,
             9, 14, 15,  5,  2,  8, 12,  3,  7,  0,  4, 10,  1, 13, 11,  6,
             4,  3,  2, 12,  9,  5, 15, 10, 11, 14,  1,  7,  6,  0,  8, 13
        },
        {
             4, 11,  2, 14, 15,  0,  8, 13,  3, 12,  9,  7,  5, 10,  6,  1,
            13,  0, 11,  7,  4,  9,  1, 10, 14,  3,  5, 12,  2, 15,  8,  6,
             1,  4, 11, 13, 12,  3,  7, 14, 10, 15,  6,  8,  0,  5,  9,  2,
             6, 11, 13,  8,  1,  4, 10,  7,  9,  5,  0, 15, 14,  2,  3, 12
        },
        {
            13,  2,  8,  4,  6, 15, 11,  1, 10,  9,  3, 14,  5,  0, 12,  7,
             1, 15, 13,  8, 10,  3,  7,  4, 12,  5,  6, 11,  0, 14,  9,  2,
             7, 11,  4,  1,  9, 12, 14,  2,  0,  6, 10, 13, 15,  3,  5,  8,
             2,  1, 14,  7,  4, 10,  8, 13, 15, 12,  9,  0,  3,  5,  6, 11
        }
    };

    /**
     * Hashes a plaintext string using a salt and returns the hashed result.
     *
     * @param args A RuntimeList containing the plaintext string and the salt.
     * @return A RuntimeScalar representing the hashed string.
     */
    public static RuntimeScalar crypt(RuntimeList args) {
        if (args.elements.size() < 2) {
            throw new RuntimeException("crypt: not enough arguments");
        }

        RuntimeScalar plaintextScalar = (RuntimeScalar) args.elements.get(0);
        RuntimeScalar saltScalar = (RuntimeScalar) args.elements.get(1);

        String plaintext = plaintextScalar.toString();
        String salt = saltScalar.toString();

        assertNoWideCharacters(plaintext, "crypt");
        assertNoWideCharacters(salt, "crypt");

        if (salt.isEmpty()) {
            salt = "..";
        } else if (salt.length() == 1) {
            salt = salt + ".";
        } else {
            salt = salt.substring(0, 2);
        }

        String hashed = desCrypt(plaintext, salt);
        RuntimeScalar result = new RuntimeScalar(hashed.getBytes(StandardCharsets.ISO_8859_1));
        return result.propagateTaint(plaintextScalar, saltScalar);
    }

    private static int saltCharTo6Bit(char c) {
        if (c > 'z') {
            return 0;
        }
        if (c >= 'a') {
            return c - 'a' + 38;
        }
        if (c >= 'A') {
            return c - 'A' + 12;
        }
        if (c >= '.') {
            return c - '.';
        }
        return 0;
    }

    private static long[] generateSubkeys(String plaintext) {
        long key64 = 0L;
        int len = Math.min(plaintext.length(), 8);
        for (int i = 0; i < len; i++) {
            long b = (plaintext.charAt(i) & 0x7F) << 1;
            key64 |= b << (56 - 8 * i);
        }

        long pc1Out = 0L;
        for (int i = 0; i < 56; i++) {
            long bit = (key64 >>> (64 - PC1[i])) & 1L;
            pc1Out |= bit << (55 - i);
        }

        int c = (int) ((pc1Out >>> 28) & 0x0FFFFFFFL);
        int d = (int) (pc1Out & 0x0FFFFFFFL);

        long[] subkeys = new long[16];
        for (int round = 0; round < 16; round++) {
            int rot = ROTATIONS[round];
            c = ((c << rot) | (c >>> (28 - rot))) & 0x0FFFFFFF;
            d = ((d << rot) | (d >>> (28 - rot))) & 0x0FFFFFFF;
            long cd = ((long) c << 28) | (d & 0x0FFFFFFFL);

            long subkey = 0L;
            for (int i = 0; i < 48; i++) {
                long bit = (cd >>> (56 - PC2[i])) & 1L;
                subkey |= bit << (47 - i);
            }
            subkeys[round] = subkey;
        }
        return subkeys;
    }

    private static int feistel(int r, long subkey, int saltBits) {
        long expanded = 0L;
        for (int i = 0; i < 48; i++) {
            long bit = (r >>> (32 - E_TABLE[i])) & 1L;
            expanded |= bit << (47 - i);
        }

        // Apply 12-bit salt by swapping bits i and i+24 when salt bit i is set.
        for (int i = 0; i < 12; i++) {
            if (((saltBits >>> i) & 1) != 0) {
                int hiPos = 47 - i;
                int loPos = 23 - i;
                long hiBit = (expanded >>> hiPos) & 1L;
                long loBit = (expanded >>> loPos) & 1L;
                if (hiBit != loBit) {
                    expanded ^= (1L << hiPos) | (1L << loPos);
                }
            }
        }

        expanded ^= subkey;

        int sOut = 0;
        for (int box = 0; box < 8; box++) {
            int sixBits = (int) ((expanded >>> (42 - 6 * box)) & 0x3FL);
            int row = ((sixBits & 0x20) >>> 4) | (sixBits & 0x01);
            int col = (sixBits >>> 1) & 0x0F;
            int val = S_BOXES[box][row * 16 + col];
            sOut = (sOut << 4) | val;
        }

        int pOut = 0;
        for (int i = 0; i < 32; i++) {
            int bit = (sOut >>> (32 - P_TABLE[i])) & 1;
            pOut |= bit << (31 - i);
        }
        return pOut;
    }

    private static String desCrypt(String plaintext, String salt) {
        long[] subkeys = generateSubkeys(plaintext);
        int saltBits = saltCharTo6Bit(salt.charAt(0)) | (saltCharTo6Bit(salt.charAt(1)) << 6);

        int l = 0;
        int r = 0;

        for (int iter = 0; iter < 25; iter++) {
            for (int round = 0; round < 16; round++) {
                int nextR = l ^ feistel(r, subkeys[round], saltBits);
                l = r;
                r = nextR;
            }
            int tmp = l;
            l = r;
            r = tmp;
        }

        long preFp = ((long) l << 32) | (r & 0xFFFFFFFFL);
        long out = 0L;
        for (int i = 0; i < 64; i++) {
            long bit = (preFp >>> (64 - FP_TABLE[i])) & 1L;
            out |= bit << (63 - i);
        }

        StringBuilder sb = new StringBuilder(13);
        sb.append(salt.charAt(0)).append(salt.charAt(1));
        for (int i = 0; i < 11; i++) {
            int idx = i < 10
                    ? (int) ((out >>> (58 - 6 * i)) & 0x3FL)
                    : (int) ((out << 2) & 0x3CL);
            sb.append(SALT_CHARS.charAt(idx));
        }
        return sb.toString();
    }
}
