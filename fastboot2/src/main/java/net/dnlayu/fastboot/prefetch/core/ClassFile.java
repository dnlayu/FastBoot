// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

/**
 * FastBoot's own class-file reader for phase A (design §3.3, §3.4). Pure: it never loads or names a class. Reads the
 * version (Ad11, Ad12), this/super/interfaces (supertypes first), whether every byte of every CONSTANT_Utf8 is below
 * 0x80 (Ad11, R3 #9: a char-level test misses {@code C0 80} and overlong forms), the NestHost attribute (NH rule),
 * and the {@code @OnlyIn} facts Ad9' needs on ML (class-level annotation, a {@code DEDICATED_SERVER} constant, and
 * R4 finding 9: every member-level {@code @OnlyIn} carries exactly one element, {@code value}, a {@code Dist} enum).
 * A malformed class file sets {@link #ok} false; P then skips the class (the game's define would fail the same way).
 */
public final class ClassFile {
    static final String ONLY_IN = "Lnet/neoforged/api/distmarker/OnlyIn;";
    static final String ONLY_INS = "Lnet/neoforged/api/distmarker/OnlyIns;";
    static final String DIST = "Lnet/neoforged/api/distmarker/Dist;";

    public boolean ok;
    public int minor;
    public int major;
    public int access;
    /** Binary names with dots. */
    public String name;
    public String superName;
    public String[] interfaces = new String[0];
    public String nestHost;
    /** Every byte of every CONSTANT_Utf8 is below 0x80. */
    public boolean utf8Ascii = true;
    public boolean classOnlyIn;
    public boolean mentionsDedicatedServer;
    /** Some member-level @OnlyIn / @OnlyIns element is not exactly {value = Dist enum} (R4 finding 9). */
    public boolean memberOnlyInMalformed;
    public boolean mentionsOnlyIn;

    private byte[] b;
    private int[] off;

    private ClassFile() {
    }

    /** Parses the header, the constant pool and (with {@code attributes}) the class and member attributes. */
    public static ClassFile parse(byte[] b, boolean attributes) {
        ClassFile c = new ClassFile();
        c.b = b;
        try {
            if (b.length < 10 || u4(b, 0) != 0xCAFEBABE) {
                return c;
            }
            c.minor = u2(b, 4);
            c.major = u2(b, 6);
            int n = u2(b, 8);
            int[] off = new int[n];
            c.off = off;
            int p = 10;
            for (int i = 1; i < n; i++) {
                int t = b[p] & 0xff;
                off[i] = p;
                if (t == 1) {
                    int len = u2(b, p + 1);
                    int end = p + 3 + len;
                    if (end > b.length) {
                        return c;
                    }
                    for (int k = p + 3; k < end; k++) {
                        if (b[k] < 0) {
                            c.utf8Ascii = false;
                            break;
                        }
                    }
                    if (c.equalsAt(p, "DEDICATED_SERVER")) {
                        c.mentionsDedicatedServer = true;
                    } else if (c.equalsAt(p, ONLY_IN) || c.equalsAt(p, ONLY_INS)) {
                        c.mentionsOnlyIn = true;
                    }
                    p = end;
                } else if (t == 7 || t == 8 || t == 16 || t == 19 || t == 20) {
                    p += 3;
                } else if (t == 15) {
                    p += 4;
                } else if (t == 3 || t == 4 || t == 9 || t == 10 || t == 11 || t == 12 || t == 17 || t == 18) {
                    p += 5;
                } else if (t == 5 || t == 6) {
                    p += 9;
                    i++;
                } else {
                    return c;
                }
            }
            c.access = u2(b, p);
            c.name = c.className(u2(b, p + 2));
            int s = u2(b, p + 4);
            c.superName = s == 0 ? null : c.className(s);
            int ic = u2(b, p + 6);
            p += 8;
            c.interfaces = new String[ic];
            for (int i = 0; i < ic; i++) {
                c.interfaces[i] = c.className(u2(b, p));
                p += 2;
            }
            if (attributes) {
                for (int pass = 0; pass < 2; pass++) {
                    int count = u2(b, p);
                    p += 2;
                    for (int i = 0; i < count; i++) {
                        int ac = u2(b, p + 6);
                        p += 8;
                        for (int a = 0; a < ac; a++) {
                            int len = u4(b, p + 2);
                            String an = c.utf(u2(b, p));
                            if ("RuntimeVisibleAnnotations".equals(an) || "RuntimeInvisibleAnnotations".equals(an)) {
                                c.memberAnnotations(p + 6);
                            }
                            p += 6 + len;
                        }
                    }
                }
                int ac = u2(b, p);
                p += 2;
                for (int a = 0; a < ac; a++) {
                    int len = u4(b, p + 2);
                    String an = c.utf(u2(b, p));
                    if ("NestHost".equals(an)) {
                        c.nestHost = c.className(u2(b, p + 6));
                    } else if ("RuntimeVisibleAnnotations".equals(an) || "RuntimeInvisibleAnnotations".equals(an)) {
                        int na = u2(b, p + 6);
                        int q = p + 8;
                        for (int k = 0; k < na; k++) {
                            String d = c.utf(u2(b, q));
                            if (ONLY_IN.equals(d) || ONLY_INS.equals(d)) {
                                c.classOnlyIn = true;
                            }
                            q = c.skipAnnotation(q);
                        }
                    }
                    p += 6 + len;
                    if (p > b.length) {
                        return c;
                    }
                }
            }
            c.ok = c.name != null;
        } catch (RuntimeException e) {
            c.ok = false;
        } finally {
            c.b = null;
            c.off = null;
        }
        return c;
    }

    /** Direct supertypes, superclass first. */
    public String[] supertypes() {
        int extra = superName == null ? 0 : 1;
        String[] all = new String[interfaces.length + extra];
        if (extra == 1) {
            all[0] = superName;
        }
        System.arraycopy(interfaces, 0, all, extra, interfaces.length);
        return all;
    }

    /** Ad11: a class the define path may hand to {@code Character} (major < 49 with a non-ASCII byte) fails. */
    public boolean passesAd11() {
        return major >= 49 || utf8Ascii;
    }

    /** Ad12 + R4 finding 8: defines on this JDK (not newer; a preview file only for the newest with preview on). */
    public boolean passesAd12(int latestMajor, boolean preview) {
        if (major > latestMajor) {
            return false;
        }
        return minor != 0xFFFF || preview && major == latestMajor;
    }

    /** RuntimeVisibleAnnotations of a field or method: each @OnlyIn must be {value = enum Dist}; @OnlyIns elements too. */
    private void memberAnnotations(int p) {
        int na = u2(b, p);
        int q = p + 2;
        for (int k = 0; k < na; k++) {
            String d = utf(u2(b, q));
            if (ONLY_IN.equals(d)) {
                if (!onlyInWellFormed(q)) {
                    memberOnlyInMalformed = true;
                }
            } else if (ONLY_INS.equals(d)) {
                // @OnlyIns({@OnlyIn(...), ...}): exactly one pair "value" = array of annotations, each well formed
                int pairs = u2(b, q + 2);
                int e = q + 4;
                if (pairs != 1 || !"value".equals(utf(u2(b, e))) || (b[e + 2] & 0xff) != '[') {
                    memberOnlyInMalformed = true;
                } else {
                    int count = u2(b, e + 3);
                    int r = e + 5;
                    for (int i = 0; i < count; i++) {
                        if ((b[r] & 0xff) != '@' || !ONLY_IN.equals(utf(u2(b, r + 1))) || !onlyInWellFormed(r + 1)) {
                            memberOnlyInMalformed = true;
                        }
                        r = skipElement(r);
                    }
                }
            }
            q = skipAnnotation(q);
        }
    }

    /** The annotation at q has exactly one element-value pair: value = enum constant of Dist. */
    private boolean onlyInWellFormed(int q) {
        if (u2(b, q + 2) != 1) {
            return false;
        }
        int e = q + 4;
        return "value".equals(utf(u2(b, e))) && (b[e + 2] & 0xff) == 'e' && DIST.equals(utf(u2(b, e + 3)));
    }

    private int skipAnnotation(int p) {
        int pairs = u2(b, p + 2);
        p += 4;
        for (int i = 0; i < pairs; i++) {
            p = skipElement(p + 2);
        }
        return p;
    }

    private int skipElement(int p) {
        int tag = b[p] & 0xff;
        p++;
        if (tag == 'e') {
            return p + 4;
        }
        if (tag == '@') {
            return skipAnnotation(p);
        }
        if (tag == '[') {
            int n = u2(b, p);
            p += 2;
            for (int i = 0; i < n; i++) {
                p = skipElement(p);
            }
            return p;
        }
        return p + 2;
    }

    private boolean equalsAt(int p, String s) {
        int len = u2(b, p + 1);
        if (len != s.length()) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            if (b[p + 3 + i] != (byte) s.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    /** Modified UTF-8 (JVMS 4.4.7) of constant {@code i}. */
    private String utf(int i) {
        int p = off[i];
        if ((b[p] & 0xff) != 1) {
            throw new IllegalArgumentException("not a Utf8 constant");
        }
        int len = u2(b, p + 1);
        char[] out = new char[len];
        int n = 0;
        int k = p + 3;
        int end = k + len;
        while (k < end) {
            int x = b[k++] & 0xff;
            if (x < 0x80) {
                out[n++] = (char) x;
            } else if ((x & 0xe0) == 0xc0) {
                out[n++] = (char) (((x & 0x1f) << 6) | (b[k++] & 0x3f));
            } else {
                out[n++] = (char) (((x & 0x0f) << 12) | ((b[k] & 0x3f) << 6) | (b[k + 1] & 0x3f));
                k += 2;
            }
        }
        return new String(out, 0, n);
    }

    private String className(int i) {
        int p = off[i];
        if ((b[p] & 0xff) != 7) {
            throw new IllegalArgumentException("not a Class constant");
        }
        return utf(u2(b, p + 1)).replace('/', '.');
    }

    static int u2(byte[] b, int p) {
        return ((b[p] & 0xff) << 8) | (b[p + 1] & 0xff);
    }

    static int u4(byte[] b, int p) {
        return ((b[p] & 0xff) << 24) | ((b[p + 1] & 0xff) << 16) | ((b[p + 2] & 0xff) << 8) | (b[p + 3] & 0xff);
    }
}
