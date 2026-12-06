// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

/** JVM instruction lengths and branch targets (JVMS §6.5), for the tier-V verifier's scans. */
final class Insn {
    private Insn() {
    }

    private static int u1(byte[] b, int p) {
        return b[p] & 0xff;
    }

    private static int s2(byte[] b, int p) {
        return (short) (((b[p] & 0xff) << 8) | (b[p + 1] & 0xff));
    }

    private static int s4(byte[] b, int p) {
        return ((b[p] & 0xff) << 24) | ((b[p + 1] & 0xff) << 16) | ((b[p + 2] & 0xff) << 8) | (b[p + 3] & 0xff);
    }

    /** Length of the instruction at {@code pc} (relative to {@code base}). */
    static int length(byte[] b, int base, int pc) {
        int op = u1(b, base + pc);
        if (op <= 0x0f || op >= 0x1a && op <= 0x35 || op >= 0x3b && op <= 0x83 || op >= 0x85 && op <= 0x98
                || op >= 0xac && op <= 0xb1 || op == 0xbe || op == 0xbf || op == 0xc2 || op == 0xc3) {
            return 1;
        }
        if (op == 0x10 || op == 0x12 || op >= 0x15 && op <= 0x19 || op >= 0x36 && op <= 0x3a || op == 0xa9
                || op == 0xbc) {
            return 2;
        }
        if (op == 0x11 || op == 0x13 || op == 0x14 || op == 0x84 || op >= 0x99 && op <= 0xa8 || op >= 0xb2 && op <= 0xb8
                || op == 0xbb || op == 0xbd || op == 0xc0 || op == 0xc1 || op == 0xc6 || op == 0xc7) {
            return 3;
        }
        if (op == 0xc5) {
            return 4;
        }
        if (op == 0xb9 || op == 0xba || op == 0xc8 || op == 0xc9) {
            return 5;
        }
        if (op == 0xc4) {
            return u1(b, base + pc + 1) == 0x84 ? 6 : 4;
        }
        if (op == 0xaa || op == 0xab) {
            int q = (pc + 4) & ~3;
            if (op == 0xaa) {
                int lo = s4(b, base + q + 4);
                int hi = s4(b, base + q + 8);
                if (hi < lo) {
                    throw new IllegalArgumentException("tableswitch high < low");
                }
                return q + 12 + (int) ((long) hi - lo + 1) * 4 - pc;
            }
            int n = s4(b, base + q + 4);
            if (n < 0) {
                throw new IllegalArgumentException("lookupswitch npairs < 0");
            }
            return q + 8 + n * 8 - pc;
        }
        throw new IllegalArgumentException("invalid opcode 0x" + Integer.toHexString(op));
    }

    /** Branch targets of the instruction at {@code pc} (relative), empty when it doesn't branch. */
    static int[] targets(byte[] b, int base, int pc) {
        int op = u1(b, base + pc);
        if (op >= 0x99 && op <= 0xa8 || op == 0xc6 || op == 0xc7) {
            return new int[] {pc + s2(b, base + pc + 1)};
        }
        if (op == 0xc8 || op == 0xc9) {
            return new int[] {pc + s4(b, base + pc + 1)};
        }
        if (op == 0xaa) {
            int q = (pc + 4) & ~3;
            int lo = s4(b, base + q + 4);
            int hi = s4(b, base + q + 8);
            int n = hi - lo + 1;
            int[] t = new int[n + 1];
            t[0] = pc + s4(b, base + q);
            for (int k = 0; k < n; k++) {
                t[k + 1] = pc + s4(b, base + q + 12 + k * 4);
            }
            return t;
        }
        if (op == 0xab) {
            int q = (pc + 4) & ~3;
            int n = s4(b, base + q + 4);
            int[] t = new int[n + 1];
            t[0] = pc + s4(b, base + q);
            for (int k = 0; k < n; k++) {
                t[k + 1] = pc + s4(b, base + q + 12 + k * 8);
            }
            return t;
        }
        return new int[0];
    }
}
