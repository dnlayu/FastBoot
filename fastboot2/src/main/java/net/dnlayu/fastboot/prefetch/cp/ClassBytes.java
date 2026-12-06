// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import java.util.ArrayList;
import java.util.List;

/**
 * A full class-file reader for the M0-only tier-V verifier and rule N (design §6.2.4): constant pool, fields, methods
 * with their {@code Code} attribute, and the {@code NestHost}/{@code NestMembers}/{@code BootstrapMethods}
 * attributes. FastBoot's own code, so {@code prefetch/**} needs no ASM (R4 finding 4's rule 4). Any malformed input
 * throws {@link IllegalArgumentException}; callers turn that into a refusal.
 */
final class ClassBytes {
    static final int UTF8 = 1;
    static final int INTEGER = 3;
    static final int FLOAT = 4;
    static final int LONG = 5;
    static final int DOUBLE = 6;
    static final int CLASS = 7;
    static final int STRING = 8;
    static final int FIELDREF = 9;
    static final int METHODREF = 10;
    static final int IMETHODREF = 11;
    static final int NAME_AND_TYPE = 12;
    static final int METHOD_HANDLE = 15;
    static final int METHOD_TYPE = 16;
    static final int DYNAMIC = 17;
    static final int INVOKE_DYNAMIC = 18;
    static final int MODULE = 19;
    static final int PACKAGE = 20;

    static final int ACC_PUBLIC = 0x0001;
    static final int ACC_PRIVATE = 0x0002;
    static final int ACC_STATIC = 0x0008;
    static final int ACC_FINAL = 0x0010;
    static final int ACC_SYNCHRONIZED = 0x0020;
    static final int ACC_BRIDGE = 0x0040;
    static final int ACC_NATIVE = 0x0100;
    static final int ACC_INTERFACE = 0x0200;
    static final int ACC_ABSTRACT = 0x0400;

    final byte[] b;
    final int major;
    final int[] tag;
    final int[] off;
    final String[] utf;
    final int access;
    final String name;
    final String superName;
    final String[] interfaces;
    final List<Member> fields = new ArrayList<Member>();
    final List<Member> methods = new ArrayList<Member>();
    String nestHost;
    String[] nestMembers = new String[0];
    /** BootstrapMethods: for each entry, the constant-pool index of its method handle. */
    int[] bootstrapHandles = new int[0];

    /** A field or method. */
    static final class Member {
        int access;
        String name;
        String desc;
        int maxStack;
        int maxLocals;
        /** Offset of the bytecode in {@link #b}, its length; -1 without a Code attribute. */
        int codeStart = -1;
        int codeLength;
        int handlers;
    }

    ClassBytes(byte[] bytes) {
        b = bytes;
        try {
            if (u4(0) != 0xCAFEBABEL) {
                throw new IllegalArgumentException("not a class file");
            }
            major = u2(6);
            int n = u2(8);
            tag = new int[n];
            off = new int[n];
            utf = new String[n];
            int p = 10;
            for (int i = 1; i < n; i++) {
                int t = b[p] & 0xff;
                tag[i] = t;
                off[i] = p + 1;
                switch (t) {
                    case UTF8:
                        int len = u2(p + 1);
                        utf[i] = modifiedUtf8(p + 3, len);
                        p += 3 + len;
                        break;
                    case INTEGER: case FLOAT: case FIELDREF: case METHODREF: case IMETHODREF: case NAME_AND_TYPE:
                    case DYNAMIC: case INVOKE_DYNAMIC:
                        p += 5;
                        break;
                    case LONG: case DOUBLE:
                        p += 9;
                        i++;
                        break;
                    case CLASS: case STRING: case METHOD_TYPE: case MODULE: case PACKAGE:
                        p += 3;
                        break;
                    case METHOD_HANDLE:
                        p += 4;
                        break;
                    default:
                        throw new IllegalArgumentException("constant tag " + t);
                }
            }
            access = u2(p);
            name = className(u2(p + 2));
            int sup = u2(p + 4);
            superName = sup == 0 ? null : className(sup);
            int ni = u2(p + 6);
            interfaces = new String[ni];
            p += 8;
            for (int i = 0; i < ni; i++) {
                interfaces[i] = className(u2(p));
                p += 2;
            }
            p = members(p, fields, false);
            p = members(p, methods, true);
            int na = u2(p);
            p += 2;
            for (int i = 0; i < na; i++) {
                String an = utf[u2(p)];
                int alen = (int) u4(p + 2);
                int a = p + 6;
                if ("NestHost".equals(an)) {
                    nestHost = className(u2(a));
                } else if ("NestMembers".equals(an)) {
                    int k = u2(a);
                    nestMembers = new String[k];
                    for (int j = 0; j < k; j++) {
                        nestMembers[j] = className(u2(a + 2 + 2 * j));
                    }
                } else if ("BootstrapMethods".equals(an)) {
                    int k = u2(a);
                    bootstrapHandles = new int[k];
                    int q = a + 2;
                    for (int j = 0; j < k; j++) {
                        bootstrapHandles[j] = u2(q);
                        q += 4 + 2 * u2(q + 2);
                    }
                }
                p = a + alen;
            }
        } catch (ArrayIndexOutOfBoundsException | NullPointerException e) {
            throw new IllegalArgumentException("truncated or malformed class file");
        }
    }

    private int members(int p, List<Member> out, boolean code) {
        int n = u2(p);
        p += 2;
        for (int i = 0; i < n; i++) {
            Member m = new Member();
            m.access = u2(p);
            m.name = utf[u2(p + 2)];
            m.desc = utf[u2(p + 4)];
            int na = u2(p + 6);
            p += 8;
            for (int j = 0; j < na; j++) {
                int alen = (int) u4(p + 2);
                if (code && "Code".equals(utf[u2(p)])) {
                    m.maxStack = u2(p + 6);
                    m.maxLocals = u2(p + 8);
                    m.codeLength = (int) u4(p + 10);
                    m.codeStart = p + 14;
                    m.handlers = u2(m.codeStart + m.codeLength);
                }
                p += 6 + alen;
            }
            out.add(m);
        }
        return p;
    }

    Member method(String n, String d) {
        for (Member m : methods) {
            if (m.name.equals(n) && m.desc.equals(d)) {
                return m;
            }
        }
        return null;
    }

    Member field(String n, String d) {
        for (Member m : fields) {
            if (m.name.equals(n) && m.desc.equals(d)) {
                return m;
            }
        }
        return null;
    }

    int u1(int p) {
        return b[p] & 0xff;
    }

    int u2(int p) {
        return ((b[p] & 0xff) << 8) | (b[p + 1] & 0xff);
    }

    int s2(int p) {
        return (short) u2(p);
    }

    long u4(int p) {
        return ((long) u2(p) << 16) | u2(p + 2);
    }

    int s4(int p) {
        return (int) u4(p);
    }

    String className(int cp) {
        if (tag[cp] != CLASS) {
            throw new IllegalArgumentException("not a class constant: " + cp);
        }
        return utf[u2(off[cp])];
    }

    /** For a Fieldref/Methodref/InterfaceMethodref: {owner, name, descriptor}. */
    String[] ref(int cp) {
        int t = tag[cp];
        if (t != FIELDREF && t != METHODREF && t != IMETHODREF) {
            throw new IllegalArgumentException("not a member reference: " + cp);
        }
        int nat = u2(off[cp] + 2);
        return new String[] {className(u2(off[cp])), utf[u2(off[nat])], utf[u2(off[nat] + 2)]};
    }

    /** For an InvokeDynamic/Dynamic: the bootstrap method's owner class (internal name), or null. */
    String bootstrapOwner(int cp) {
        int bsm = u2(off[cp]);
        if (bsm >= bootstrapHandles.length) {
            return null;
        }
        int mh = bootstrapHandles[bsm];
        if (tag[mh] != METHOD_HANDLE) {
            return null;
        }
        return ref(u2(off[mh] + 1))[0];
    }

    /** For an InvokeDynamic: the call site descriptor. */
    String indyDescriptor(int cp) {
        int nat = u2(off[cp] + 2);
        return utf[u2(off[nat] + 2)];
    }

    String string(int cp) {
        return utf[u2(off[cp])];
    }

    private String modifiedUtf8(int p, int len) {
        char[] out = new char[len];
        int n = 0;
        int end = p + len;
        while (p < end) {
            int c = b[p] & 0xff;
            if (c < 0x80) {
                out[n++] = (char) c;
                p++;
            } else if ((c & 0xe0) == 0xc0) {
                out[n++] = (char) (((c & 0x1f) << 6) | (b[p + 1] & 0x3f));
                p += 2;
            } else {
                out[n++] = (char) (((c & 0x0f) << 12) | ((b[p + 1] & 0x3f) << 6) | (b[p + 2] & 0x3f));
                p += 3;
            }
        }
        return new String(out, 0, n);
    }
}
