// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The strict tier-V verifier and rule N (design §6.2.4; R3 findings 1.2, 2, 3; R4 finding 10), run on M0 only. A
 * processor (CP) or extra launch plugin (ML, P2c) is tier V iff:
 * <ol>
 *   <li><b>Selection</b> exactly as JVMS 5.4.6 picks the method for the SPI call site, from the runtime class: CP
 *       {@code handlesClass(SelectionContext)Z}; ML {@code handlesClass(Type,Z,String)EnumSet}, and when that is
 *       ModLauncher's own default, its delegate {@code handlesClass(Type,Z)EnumSet}. Private methods are skipped,
 *       bridges included; a static one refuses. A mod interface default refuses; so does loader code (tier B/S).</li>
 *   <li><b>Body</b> (typed abstract interpretation over the bytes read from the declaring class's own loader): no
 *       handlers, not synchronized/native/abstract; reads only the context, the class name, int/String constants and
 *       final fields declared by D whose runtime value is a String, an int-like constant, null, or a JDK immutable
 *       collection of Strings; calls only the listed pure JDK/ASM/FML-record methods with receivers AND arguments of
 *       the right kind; string concatenation only over Strings/ints; no allocation, write, array, monitor, throw,
 *       class/handle/dynamic constant, instanceof or wide arithmetic.</li>
 *   <li><b>Loops</b> only as for-each over such a collection's iterator (R10).</li>
 *   <li><b>Nest scan</b> of D's nest: no Lookup, reflective writes, Unsafe, VarHandle writes, handle/dynamic constants,
 *       foreign bootstraps, and no write to a read field outside D's own constructor/static initialiser.</li>
 * </ol>
 * Rule N ({@link #ruleN}): the JVMS-selected {@code name()} is {@code getstatic D.f; areturn} (f static final, a
 * {@code ProcessorName}, never written outside D's {@code <clinit>}: R4 finding 10) or
 * {@code new ProcessorName; dup; ldc; ldc; invokespecial <init>(String,String); areturn}.
 *
 * <p>FastBoot's own class-file reader ({@link ClassBytes}): no ASM in {@code prefetch/**}. Field values are read
 * through the path's lookup. Any internal problem is a refusal, never an error.
 */
public final class TierV {
    static final int CP = 0;
    public static final int ML = 1;

    static final String CTX = "net/neoforged/neoforgespi/transformation/ClassProcessor$SelectionContext";
    static final String PNAME = "net/neoforged/neoforgespi/transformation/ProcessorName";
    static final String TYPE = "org/objectweb/asm/Type";
    static final String PHASE = "cpw/mods/modlauncher/serviceapi/ILaunchPluginService$Phase";
    static final String ML_SPI = "cpw/mods/modlauncher/serviceapi/ILaunchPluginService";
    static final String CP_DESC = "(L" + CTX + ";)Z";
    static final String ML_DESC2 = "(L" + TYPE + ";Z)Ljava/util/EnumSet;";
    static final String ML_DESC3 = "(L" + TYPE + ";ZLjava/lang/String;)Ljava/util/EnumSet;";
    static final String NAME_DESC = "()L" + PNAME + ";";

    // abstract value kinds
    static final byte TOP = 0;
    static final byte THIS = 1;
    static final byte CTXK = 2;
    static final byte TYPEK = 3;
    static final byte STR = 4;
    static final byte INT = 5;
    static final byte NULL = 6;
    static final byte IMM = 7;
    static final byte ITER = 8;
    static final byte ELEM = 9;
    static final byte PHASEK = 10;
    static final byte PHASECLASS = 11;
    static final byte ENUMSET = 12;
    /** In a call spec: the argument may be anything (never dereferenced by the callee). */
    static final byte ANY = 13;
    /** In a call spec: a static method (no receiver). */
    static final byte NONE = 14;
    static final String[] KIND_NAMES = {"top", "this", "context", "type", "string", "int", "null", "immutable collection",
            "iterator", "element", "phase", "phase class", "enum set", "any", "none"};

    /** Resolves field values (the path's trusted or private lookup). */
    public interface Access {
        MethodHandles.Lookup lookup(Class<?> c) throws ReflectiveOperationException;
    }

    /** A refusal inside the verifier. */
    static final class Reject extends Exception {
        private static final long serialVersionUID = 1L;

        Reject(String message) {
            super(message, null, false, false);
        }
    }

    /** One value the verdict depends on: re-read on P (R-row) to see that it was not replaced. */
    public static final class Row {
        final MethodHandle getter;   // ()Object for a static field, (Object)Object for an instance field
        final Object receiver;
        final Object value;
        final boolean primitive;

        Row(MethodHandle getter, Object receiver, Object value, boolean primitive) {
            this.getter = getter;
            this.receiver = receiver;
            this.value = value;
            this.primitive = primitive;
        }

        public boolean changed() throws Throwable {
            Object now = receiver == null ? (Object) getter.invokeExact() : (Object) getter.invokeExact(receiver);
            return primitive ? !value.equals(now) : now != value;
        }

        /** U4 pre-warm (P3b, G3): the getter, through {@link #changed}'s call sites, on M0 (a read). */
        public void prewarm() throws Throwable {
            for (int i = 0; i < net.dnlayu.fastboot.prefetch.core.Adapter.PREWARM_ROUNDS; i++) {
                Object now = receiver == null ? (Object) getter.invokeExact() : (Object) getter.invokeExact(receiver);
            }
        }
    }

    /** The verdict for one processor. */
    public static final class Result {
        public String refusal;
        public String method;
        public final List<Row> rows = new ArrayList<Row>();
    }

    /** method key -> {receiver kind or NONE, result kind, argument kinds...}. */
    static final Map<String, byte[]> CALLS = new HashMap<String, byte[]>();

    private static void call(String owner, String nameDesc, byte recv, byte res, byte... args) {
        byte[] spec = new byte[args.length + 2];
        spec[0] = recv;
        spec[1] = res;
        System.arraycopy(args, 0, spec, 2, args.length);
        CALLS.put(owner + "." + nameDesc, spec);
    }

    static {
        call(CTX, "type()L" + TYPE + ";", CTXK, TYPEK);
        call(CTX, "empty()Z", CTXK, INT);
        call(TYPE, "getClassName()Ljava/lang/String;", TYPEK, STR);
        call(TYPE, "getInternalName()Ljava/lang/String;", TYPEK, STR);
        call(TYPE, "getDescriptor()Ljava/lang/String;", TYPEK, STR);
        call(TYPE, "getSort()I", TYPEK, INT);
        String s = "java/lang/String";
        call(s, "equals(Ljava/lang/Object;)Z", STR, INT, ANY); // String.equals never calls its argument
        call(s, "equalsIgnoreCase(Ljava/lang/String;)Z", STR, INT, STR);
        call(s, "startsWith(Ljava/lang/String;)Z", STR, INT, STR);
        call(s, "startsWith(Ljava/lang/String;I)Z", STR, INT, STR, INT);
        call(s, "endsWith(Ljava/lang/String;)Z", STR, INT, STR);
        call(s, "contains(Ljava/lang/CharSequence;)Z", STR, INT, STR); // a CharSequence must be a String (R9)
        call(s, "indexOf(I)I", STR, INT, INT);
        call(s, "indexOf(II)I", STR, INT, INT, INT);
        call(s, "indexOf(Ljava/lang/String;)I", STR, INT, STR);
        call(s, "indexOf(Ljava/lang/String;I)I", STR, INT, STR, INT);
        call(s, "lastIndexOf(I)I", STR, INT, INT);
        call(s, "lastIndexOf(Ljava/lang/String;)I", STR, INT, STR);
        call(s, "length()I", STR, INT);
        call(s, "isEmpty()Z", STR, INT);
        call(s, "charAt(I)C", STR, INT, INT);
        call(s, "substring(I)Ljava/lang/String;", STR, STR, INT);
        call(s, "substring(II)Ljava/lang/String;", STR, STR, INT, INT);
        call(s, "replace(CC)Ljava/lang/String;", STR, STR, INT, INT);
        call(s, "hashCode()I", STR, INT);
        call(s, "regionMatches(ILjava/lang/String;II)Z", STR, INT, INT, STR, INT, INT);
        call(s, "regionMatches(ZILjava/lang/String;II)Z", STR, INT, INT, INT, STR, INT, INT);
        String[] colls = {"java/util/Set", "java/util/Collection", "java/util/List"};
        for (String o : colls) {
            call(o, "contains(Ljava/lang/Object;)Z", IMM, INT, STR); // lookups hash/equal the ARGUMENT (R9b)
            call(o, "isEmpty()Z", IMM, INT);
            call(o, "size()I", IMM, INT);
            call(o, "iterator()Ljava/util/Iterator;", IMM, ITER);
        }
        call("java/lang/Iterable", "iterator()Ljava/util/Iterator;", IMM, ITER);
        call("java/util/Map", "containsKey(Ljava/lang/Object;)Z", IMM, INT, STR);
        call("java/util/Map", "get(Ljava/lang/Object;)Ljava/lang/Object;", IMM, ELEM, STR);
        call("java/util/Map", "isEmpty()Z", IMM, INT);
        call("java/util/Map", "size()I", IMM, INT);
        call("java/util/Iterator", "hasNext()Z", ITER, INT);
        call("java/util/Iterator", "next()Ljava/lang/Object;", ITER, ELEM);
        call("java/util/Objects", "equals(Ljava/lang/Object;Ljava/lang/Object;)Z", NONE, INT, STR, ANY);
    }

    static final Set<String> ML_CALLS = new HashSet<String>();

    static {
        call("java/util/EnumSet", "noneOf(Ljava/lang/Class;)Ljava/util/EnumSet;", NONE, ENUMSET, PHASECLASS);
        call("java/util/EnumSet", "of(Ljava/lang/Enum;)Ljava/util/EnumSet;", NONE, ENUMSET, PHASEK);
        call("java/util/EnumSet", "of(Ljava/lang/Enum;Ljava/lang/Enum;)Ljava/util/EnumSet;", NONE, ENUMSET, PHASEK, PHASEK);
        ML_CALLS.add("java/util/EnumSet.noneOf(Ljava/lang/Class;)Ljava/util/EnumSet;");
        ML_CALLS.add("java/util/EnumSet.of(Ljava/lang/Enum;)Ljava/util/EnumSet;");
        ML_CALLS.add("java/util/EnumSet.of(Ljava/lang/Enum;Ljava/lang/Enum;)Ljava/util/EnumSet;");
    }

    static final String[] BSM_OK = {"java/lang/invoke/LambdaMetafactory", "java/lang/invoke/StringConcatFactory",
            "java/lang/runtime/ObjectMethods", "java/lang/runtime/SwitchBootstraps"};

    private TierV() {
    }

    // ------------------------------------------------------------------ class bytes

    /** The bytes of a loaded class, from its own loader or module (never through a transforming path). */
    static ClassBytes read(Class<?> c) throws Reject {
        return readNamed(c, c.getName().replace('.', '/'));
    }

    /** The bytes of class {@code internal}, found next to {@code anchor} (same loader/module). */
    static ClassBytes readNamed(Class<?> anchor, String internal) throws Reject {
        InputStream in = anchor.getResourceAsStream("/" + internal + ".class");
        if (in == null) {
            throw new Reject("no class bytes for " + internal);
        }
        try {
            try {
                ClassBytes cb = new ClassBytes(in.readAllBytes());
                if (!internal.equals(cb.name)) {
                    throw new Reject("class bytes of " + internal + " name " + cb.name);
                }
                return cb;
            } finally {
                in.close();
            }
        } catch (IOException | IllegalArgumentException e) {
            throw new Reject("unreadable class bytes for " + internal + ": " + e.getMessage());
        }
    }

    static boolean loaderOwned(String internal) {
        return internal.startsWith("net/neoforged/") || internal.startsWith("cpw/mods/");
    }

    /** JVMS 5.4.6 over the superclass chain: the selected declaration, or null when no class declares one. */
    static Object[] selectInClasses(Class<?> rc, String name, String desc) throws Reject {
        for (Class<?> k = rc; k != null && k != Object.class; k = k.getSuperclass()) {
            ClassBytes cb = read(k);
            ClassBytes.Member m = cb.method(name, desc);
            if (m == null) {
                continue;
            }
            if ((m.access & ClassBytes.ACC_STATIC) != 0) {
                throw new Reject("static " + name + " in " + cb.name);
            }
            if ((m.access & ClassBytes.ACC_PRIVATE) != 0) {
                continue; // JVMS 5.4.6: never selected (R5)
            }
            return new Object[] {k, cb, m};
        }
        return null;
    }

    /** The maximally-specific superinterface declarations of name+desc (any kind), by declaring interface. */
    static List<Class<?>> interfaceDeclarers(Class<?> rc, String name, String desc) throws Reject {
        List<Class<?>> all = new ArrayList<Class<?>>();
        Set<Class<?>> seen = new HashSet<Class<?>>();
        List<Class<?>> queue = new ArrayList<Class<?>>();
        for (Class<?> k = rc; k != null; k = k.getSuperclass()) {
            for (Class<?> i : k.getInterfaces()) {
                queue.add(i);
            }
        }
        for (int q = 0; q < queue.size(); q++) {
            Class<?> i = queue.get(q);
            if (!seen.add(i)) {
                continue;
            }
            for (Class<?> j : i.getInterfaces()) {
                queue.add(j);
            }
            if (i.getName().startsWith("java.")) {
                continue;
            }
            ClassBytes.Member m = read(i).method(name, desc);
            if (m != null && (m.access & (ClassBytes.ACC_PRIVATE | ClassBytes.ACC_STATIC)) == 0) {
                all.add(i);
            }
        }
        List<Class<?>> max = new ArrayList<Class<?>>();
        for (Class<?> a : all) {
            boolean dominated = false;
            for (Class<?> b : all) {
                if (a != b && a.isAssignableFrom(b)) {
                    dominated = true;
                }
            }
            if (!dominated) {
                max.add(a);
            }
        }
        return max;
    }

    // ------------------------------------------------------------------ tier V

    public static Result verify(Object p, int world, Access access) {
        Result r = new Result();
        try {
            Class<?> rc = p.getClass();
            Object[] sel;
            if (world == CP) {
                sel = selectInClasses(rc, "handlesClass", CP_DESC);
            } else {
                sel = selectInClasses(rc, "handlesClass", ML_DESC3);
                if (sel == null) {
                    List<Class<?>> d = interfaceDeclarers(rc, "handlesClass", ML_DESC3);
                    if (d.size() != 1 || !d.get(0).getName().replace('.', '/').equals(ML_SPI)) {
                        throw new Reject("3-argument handlesClass is not ModLauncher's own default");
                    }
                    sel = selectInClasses(rc, "handlesClass", ML_DESC2);
                }
            }
            if (sel == null) {
                throw new Reject("no class declares handlesClass (an interface default is never tier V)");
            }
            Class<?> d = (Class<?>) sel[0];
            ClassBytes cb = (ClassBytes) sel[1];
            ClassBytes.Member m = (ClassBytes.Member) sel[2];
            if (loaderOwned(cb.name)) {
                throw new Reject("selected handlesClass is loader code (" + cb.name + "): tier B/S, not V");
            }
            if ((m.access & (ClassBytes.ACC_ABSTRACT | ClassBytes.ACC_NATIVE | ClassBytes.ACC_SYNCHRONIZED)) != 0
                    || m.codeStart < 0) {
                throw new Reject("abstract, native or synchronized handlesClass");
            }
            if (m.handlers != 0) {
                throw new Reject("exception handler in handlesClass");
            }
            Interp in = new Interp(cb, d, p, world, access, m);
            in.run(r);
            in.loops();
            nestScan(d, cb, in.fieldsRead, true);
            r.method = cb.name + "." + m.name + m.desc + ((m.access & ClassBytes.ACC_BRIDGE) != 0 ? " [bridge]" : "");
        } catch (Reject e) {
            r.refusal = e.getMessage();
            r.rows.clear();
        } catch (RuntimeException | LinkageError e) {
            r.refusal = "verifier error " + e;
            r.rows.clear();
        }
        return r;
    }

    /** The typed abstract interpreter over one method (design §6.2.4 step 3). */
    static final class Interp {
        final ClassBytes cb;
        final Class<?> d;
        final Object p;
        final int world;
        final Access access;
        final ClassBytes.Member m;
        final byte[] code;
        final int base;
        final int len;
        final int nl;
        final int ns;
        final byte[][] in;
        final Set<String> fieldsRead = new HashSet<String>();
        final Map<String, Row> rowByField = new HashMap<String, Row>();

        Interp(ClassBytes cb, Class<?> d, Object p, int world, Access access, ClassBytes.Member m) {
            this.cb = cb;
            this.d = d;
            this.p = p;
            this.world = world;
            this.access = access;
            this.m = m;
            this.code = cb.b;
            this.base = m.codeStart;
            this.len = m.codeLength;
            this.nl = m.maxLocals;
            this.ns = m.maxStack;
            this.in = new byte[len][];
        }

        byte[] initial() throws Reject {
            byte[] f = new byte[nl + ns + 1];
            int l = 0;
            f[l++] = THIS;
            String desc = m.desc;
            int i = 1;
            while (desc.charAt(i) != ')') {
                char c = desc.charAt(i);
                if (c == 'L') {
                    int e = desc.indexOf(';', i);
                    String t = desc.substring(i + 1, e);
                    if (t.equals(CTX)) {
                        f[l++] = CTXK;
                    } else if (t.equals(TYPE)) {
                        f[l++] = TYPEK;
                    } else if (t.equals("java/lang/String")) {
                        f[l++] = STR; // ML 'reason'
                    } else {
                        throw new Reject("unexpected parameter " + t);
                    }
                    i = e + 1;
                } else if (c == 'Z' || c == 'I') {
                    f[l++] = INT;
                    i++;
                } else {
                    throw new Reject("unexpected parameter " + c);
                }
                if (l > nl) {
                    throw new Reject("max_locals too small");
                }
            }
            return f;
        }

        void run(Result r) throws Reject {
            int[] work = new int[len + 1];
            int wn = 0;
            in[0] = initial();
            work[wn++] = 0;
            boolean[] queued = new boolean[len];
            queued[0] = true;
            List<Integer> succ = new ArrayList<Integer>();
            while (wn > 0) {
                int pc = work[--wn];
                queued[pc] = false;
                byte[] f = in[pc].clone();
                succ.clear();
                step(pc, f, succ, r);
                for (Integer s : succ) {
                    int t = s.intValue();
                    if (t < 0 || t >= len) {
                        throw new Reject("branch outside the method");
                    }
                    if (merge(t, f) && !queued[t]) {
                        queued[t] = true;
                        work[wn++] = t;
                    }
                }
            }
        }

        boolean merge(int t, byte[] f) throws Reject {
            byte[] old = in[t];
            if (old == null) {
                in[t] = f.clone();
                return true;
            }
            if (old[nl + ns] != f[nl + ns]) {
                throw new Reject("stack depth differs at a join");
            }
            boolean changed = false;
            for (int i = 0; i < nl + f[nl + ns]; i++) {
                int at = i < nl ? i : nl + (i - nl);
                byte a = old[at];
                byte b = f[at];
                byte c = a == b ? a : (a == NULL && b == STR || a == STR && b == NULL) ? STR : TOP;
                if (c != a) {
                    old[at] = c;
                    changed = true;
                }
            }
            return changed;
        }

        // stack helpers on a frame
        void push(byte[] f, byte k) throws Reject {
            int sp = f[nl + ns];
            if (sp >= ns) {
                throw new Reject("stack overflow");
            }
            f[nl + sp] = k;
            f[nl + ns] = (byte) (sp + 1);
        }

        byte pop(byte[] f) throws Reject {
            int sp = f[nl + ns];
            if (sp <= 0) {
                throw new Reject("stack underflow");
            }
            f[nl + ns] = (byte) (sp - 1);
            return f[nl + sp - 1];
        }

        static void req(byte got, byte want) throws Reject {
            if (got != want) {
                throw new Reject("expected " + KIND_NAMES[want] + ", got " + KIND_NAMES[got]);
            }
        }

        byte local(byte[] f, int i) throws Reject {
            if (i >= nl) {
                throw new Reject("local out of range");
            }
            return f[i];
        }

        void store(byte[] f, int i, byte k) throws Reject {
            if (i >= nl) {
                throw new Reject("local out of range");
            }
            f[i] = k;
        }

        int u1(int pc) {
            return code[base + pc] & 0xff;
        }

        int u2(int pc) {
            return ((code[base + pc] & 0xff) << 8) | (code[base + pc + 1] & 0xff);
        }

        int s2(int pc) {
            return (short) u2(pc);
        }

        int s4(int pc) {
            return (u2(pc) << 16) | u2(pc + 2);
        }

        void step(int pc, byte[] f, List<Integer> succ, Result r) throws Reject {
            int op = u1(pc);
            int next = pc + Insn.length(code, base, pc);
            byte a;
            byte b;
            switch (op) {
                case 0x00: // nop
                    break;
                case 0x01:
                    push(f, NULL);
                    break;
                case 0x02: case 0x03: case 0x04: case 0x05: case 0x06: case 0x07: case 0x08: case 0x10: case 0x11:
                    push(f, INT);
                    break;
                case 0x12: case 0x13: // ldc, ldc_w
                    ldc(op == 0x12 ? u1(pc + 1) : u2(pc + 1), f);
                    break;
                case 0x15: // iload
                    req(local(f, u1(pc + 1)), INT);
                    push(f, INT);
                    break;
                case 0x19: // aload
                    a = local(f, u1(pc + 1));
                    if (a == INT) {
                        throw new Reject("aload of an int");
                    }
                    push(f, a);
                    break;
                case 0x1a: case 0x1b: case 0x1c: case 0x1d:
                    req(local(f, op - 0x1a), INT);
                    push(f, INT);
                    break;
                case 0x2a: case 0x2b: case 0x2c: case 0x2d:
                    a = local(f, op - 0x2a);
                    if (a == INT) {
                        throw new Reject("aload of an int");
                    }
                    push(f, a);
                    break;
                case 0x36: // istore
                    req(pop(f), INT);
                    store(f, u1(pc + 1), INT);
                    break;
                case 0x3a: // astore
                    a = pop(f);
                    if (a == INT) {
                        throw new Reject("astore of an int");
                    }
                    store(f, u1(pc + 1), a);
                    break;
                case 0x3b: case 0x3c: case 0x3d: case 0x3e:
                    req(pop(f), INT);
                    store(f, op - 0x3b, INT);
                    break;
                case 0x4b: case 0x4c: case 0x4d: case 0x4e:
                    a = pop(f);
                    if (a == INT) {
                        throw new Reject("astore of an int");
                    }
                    store(f, op - 0x4b, a);
                    break;
                case 0x57: // pop
                    pop(f);
                    break;
                case 0x58: // pop2 (category-1 values only: nothing here produces long/double)
                    pop(f);
                    pop(f);
                    break;
                case 0x59: // dup
                    a = pop(f);
                    push(f, a);
                    push(f, a);
                    break;
                case 0x5a: { // dup_x1
                    a = pop(f);
                    b = pop(f);
                    push(f, a);
                    push(f, b);
                    push(f, a);
                    break;
                }
                case 0x5b: { // dup_x2
                    a = pop(f);
                    b = pop(f);
                    byte c = pop(f);
                    push(f, a);
                    push(f, c);
                    push(f, b);
                    push(f, a);
                    break;
                }
                case 0x5c: { // dup2
                    a = pop(f);
                    b = pop(f);
                    push(f, b);
                    push(f, a);
                    push(f, b);
                    push(f, a);
                    break;
                }
                case 0x5f: // swap
                    a = pop(f);
                    b = pop(f);
                    push(f, a);
                    push(f, b);
                    break;
                case 0x60: case 0x64: case 0x68: case 0x78: case 0x7a: case 0x7c: case 0x7e: case 0x80: case 0x82:
                    // iadd isub imul ishl ishr iushr iand ior ixor (no division: idiv/irem can throw)
                    req(pop(f), INT);
                    req(pop(f), INT);
                    push(f, INT);
                    break;
                case 0x74: case 0x91: case 0x92: case 0x93: // ineg i2b i2c i2s
                    req(pop(f), INT);
                    push(f, INT);
                    break;
                case 0x84: // iinc
                    req(local(f, u1(pc + 1)), INT);
                    break;
                case 0x99: case 0x9a: case 0x9b: case 0x9c: case 0x9d: case 0x9e: // ifeq..ifle
                    req(pop(f), INT);
                    succ.add(Integer.valueOf(pc + s2(pc + 1)));
                    break;
                case 0x9f: case 0xa0: case 0xa1: case 0xa2: case 0xa3: case 0xa4: // if_icmpXX
                    req(pop(f), INT);
                    req(pop(f), INT);
                    succ.add(Integer.valueOf(pc + s2(pc + 1)));
                    break;
                case 0xa5: case 0xa6: // if_acmpeq/ne: reference comparison, no call
                    refOperand(pop(f));
                    refOperand(pop(f));
                    succ.add(Integer.valueOf(pc + s2(pc + 1)));
                    break;
                case 0xc6: case 0xc7: // ifnull/ifnonnull
                    refOperand(pop(f));
                    succ.add(Integer.valueOf(pc + s2(pc + 1)));
                    break;
                case 0xa7: // goto
                    succ.add(Integer.valueOf(pc + s2(pc + 1)));
                    return;
                case 0xc8: // goto_w
                    succ.add(Integer.valueOf(pc + s4(pc + 1)));
                    return;
                case 0xaa: case 0xab: { // tableswitch / lookupswitch
                    req(pop(f), INT);
                    int q = (pc + 4) & ~3;
                    succ.add(Integer.valueOf(pc + s4(q)));
                    if (op == 0xaa) {
                        int lo = s4(q + 4);
                        int hi = s4(q + 8);
                        for (long k = lo; k <= hi; k++) {
                            succ.add(Integer.valueOf(pc + s4(q + 12 + (int) (k - lo) * 4)));
                        }
                    } else {
                        int n = s4(q + 4);
                        for (int k = 0; k < n; k++) {
                            succ.add(Integer.valueOf(pc + s4(q + 12 + k * 8)));
                        }
                    }
                    return;
                }
                case 0xac: // ireturn
                    if (world == ML) {
                        throw new Reject("ireturn in an ML handlesClass");
                    }
                    req(pop(f), INT);
                    return;
                case 0xb0: // areturn
                    if (world != ML) {
                        throw new Reject("areturn in a CP handlesClass");
                    }
                    req(pop(f), ENUMSET);
                    return;
                case 0xb2: // getstatic
                    push(f, field(u2(pc + 1), (byte) -1, r));
                    break;
                case 0xb4: // getfield
                    a = pop(f);
                    push(f, field(u2(pc + 1), a, r));
                    break;
                case 0xb6: case 0xb8: case 0xb9: // invokevirtual, invokestatic, invokeinterface
                    invoke(op, u2(pc + 1), f);
                    break;
                case 0xba: // invokedynamic
                    indy(u2(pc + 1), f);
                    break;
                case 0xc0: { // checkcast
                    String t = cb.className(u2(pc + 1));
                    a = pop(f);
                    if (!t.equals("java/lang/String") || !(a == ELEM || a == STR || a == NULL)) {
                        throw new Reject("checkcast " + t + " on " + KIND_NAMES[a]);
                    }
                    push(f, STR);
                    break;
                }
                default:
                    throw new Reject("instruction 0x" + Integer.toHexString(op) + " is not allowed");
            }
            succ.add(Integer.valueOf(next));
        }

        static void refOperand(byte k) throws Reject {
            if (k == INT) {
                throw new Reject("reference comparison on an int");
            }
        }

        void ldc(int cp, byte[] f) throws Reject {
            int t = cb.tag[cp];
            if (t == ClassBytes.STRING) {
                push(f, STR);
            } else if (t == ClassBytes.INTEGER) {
                push(f, INT);
            } else if (t == ClassBytes.CLASS && world == ML && cb.className(cp).equals(PHASE)) {
                push(f, PHASECLASS);
            } else {
                throw new Reject(t == ClassBytes.CLASS ? "class literal " + cb.className(cp) : "ldc of constant tag " + t);
            }
        }

        byte field(int cp, byte recv, Result r) throws Reject {
            String[] ref = cb.ref(cp);
            boolean st = recv == -1;
            if (world == ML && st && ref[0].equals(PHASE)) {
                return PHASEK;
            }
            if (!ref[0].equals(cb.name)) {
                throw new Reject("reads a field of another class: " + ref[0] + "." + ref[1]);
            }
            ClassBytes.Member fm = cb.field(ref[1], ref[2]);
            if (fm == null || (fm.access & ClassBytes.ACC_FINAL) == 0) {
                throw new Reject("reads a non-final or inherited field: " + ref[1]);
            }
            if (st != ((fm.access & ClassBytes.ACC_STATIC) != 0)) {
                throw new Reject("static/instance mismatch on " + ref[1]);
            }
            if (!st && recv != THIS) {
                throw new Reject("instance field of another object: " + ref[1]);
            }
            fieldsRead.add(ref[1] + ":" + ref[2]);
            String desc = ref[2];
            char c0 = desc.charAt(0);
            if (c0 == 'J' || c0 == 'F' || c0 == 'D' || c0 == '[') {
                throw new Reject("field " + ref[1] + " of type " + desc);
            }
            String key = ref[1] + ":" + desc;
            Row row = rowByField.get(key);
            if (row == null) {
                row = readField(ref[1], desc, st);
                rowByField.put(key, row);
                r.rows.add(row);
            }
            if (row.primitive) {
                if (desc.equals("I") || desc.equals("Z") || desc.equals("C") || desc.equals("B") || desc.equals("S")) {
                    return INT;
                }
                throw new Reject("field " + ref[1] + " of type " + desc);
            }
            Object v = row.value;
            if (v == null) {
                return NULL;
            }
            if (v instanceof String) {
                return STR;
            }
            String why = immutable(v);
            if (why != null) {
                throw new Reject("field " + ref[1] + ": " + why);
            }
            return IMM;
        }

        Row readField(String name, String desc, boolean st) throws Reject {
            try {
                Field fld = null;
                for (Field x : d.getDeclaredFields()) {
                    if (x.getName().equals(name) && descriptor(x.getType()).equals(desc)) {
                        fld = x;
                    }
                }
                if (fld == null || Modifier.isStatic(fld.getModifiers()) != st) {
                    throw new Reject("field " + name + " not found by reflection");
                }
                MethodHandle g = access.lookup(d).unreflectGetter(fld);
                boolean prim = fld.getType().isPrimitive();
                if (st) {
                    g = g.asType(MethodType.methodType(Object.class));
                    return new Row(g, null, (Object) g.invokeExact(), prim);
                }
                g = g.asType(MethodType.methodType(Object.class, Object.class));
                return new Row(g, p, (Object) g.invokeExact(p), prim);
            } catch (Reject e) {
                throw e;
            } catch (Throwable t) {
                throw new Reject("cannot read field " + name + ": " + t);
            }
        }

        void invoke(int op, int cp, byte[] f) throws Reject {
            String[] ref = cb.ref(cp);
            String key = ref[0] + "." + ref[1] + ref[2];
            byte[] spec = CALLS.get(key);
            if (spec == null || world != ML && ML_CALLS.contains(key)) {
                throw new Reject("call " + key);
            }
            boolean isStatic = op == 0xb8;
            if (isStatic != (spec[0] == NONE)) {
                throw new Reject("static/instance mismatch for " + key);
            }
            int nargs = spec.length - 2;
            for (int j = nargs - 1; j >= 0; j--) {
                byte want = spec[2 + j];
                byte got = pop(f);
                if (want == ANY) {
                    continue;
                }
                if (want == STR && (got == STR || got == NULL)) {
                    continue;
                }
                req(got, want);
            }
            if (!isStatic) {
                req(pop(f), spec[0]);
            }
            push(f, spec[1]);
        }

        void indy(int cp, byte[] f) throws Reject {
            if (cb.tag[cp] != ClassBytes.INVOKE_DYNAMIC) {
                throw new Reject("invokedynamic on a non-indy constant");
            }
            String owner = cb.bootstrapOwner(cp);
            if (!"java/lang/invoke/StringConcatFactory".equals(owner)) {
                throw new Reject("invokedynamic " + owner);
            }
            String desc = cb.indyDescriptor(cp);
            if (!desc.endsWith(")Ljava/lang/String;")) {
                throw new Reject("string concatenation descriptor " + desc);
            }
            int n = 0;
            for (int i = 1; desc.charAt(i) != ')'; ) {
                char c = desc.charAt(i);
                if (c == 'L') {
                    int e = desc.indexOf(';', i);
                    if (!desc.substring(i, e + 1).equals("Ljava/lang/String;")) {
                        throw new Reject("string concatenation over " + desc.substring(i, e + 1) + " (toString)");
                    }
                    i = e + 1;
                } else if (c == 'I' || c == 'Z' || c == 'C' || c == 'B' || c == 'S') {
                    i++;
                } else {
                    throw new Reject("string concatenation over " + c);
                }
                n++;
            }
            for (int j = 0; j < n; j++) {
                byte got = pop(f);
                if (got != STR && got != INT && got != NULL) {
                    throw new Reject("string concatenation over a " + KIND_NAMES[got] + " (toString)");
                }
            }
            push(f, STR);
        }

        /** R10: every back edge targets "aload it; Iterator.hasNext; ifeq; aload it; Iterator.next" over an iterator. */
        void loops() throws Reject {
            List<int[]> regions = new ArrayList<int[]>();
            int[] stores = new int[nl];
            int[] storeAt = new int[nl];
            List<int[]> jumps = new ArrayList<int[]>(); // {from, to}
            for (int pc = 0; pc < len; pc += Insn.length(code, base, pc)) {
                int op = u1(pc);
                if (op == 0x3a || op >= 0x4b && op <= 0x4e) {
                    int v = op == 0x3a ? u1(pc + 1) : op - 0x4b;
                    stores[v]++;
                    storeAt[v] = pc;
                }
                int[] ts = Insn.targets(code, base, pc);
                for (int t : ts) {
                    jumps.add(new int[] {pc, t});
                }
            }
            for (int[] j : jumps) {
                int from = j[0];
                int t = j[1];
                if (t > from) {
                    continue;
                }
                // back edge from -> t
                int a1 = t;
                int h = a1 + Insn.length(code, base, a1);
                int f1 = h + Insn.length(code, base, h);
                int a2 = f1 + Insn.length(code, base, f1);
                int nx = a2 + Insn.length(code, base, a2);
                int va = aloadVar(a1);
                if (va < 0 || aloadVar(a2) != va || !isIteratorCall(h, "hasNext()Z") || u1(f1) != 0x99
                        || !isIteratorCall(nx, "next()Ljava/lang/Object;") || in[a1] == null || in[a1][va] != ITER) {
                    throw new Reject("loop that is not a for-each over an immutable collection");
                }
                for (int[] k : jumps) {
                    if (k[1] > a1 && k[1] <= nx) {
                        throw new Reject("jump into a loop header");
                    }
                }
                regions.add(new int[] {t, from, va});
            }
            for (int[] reg : regions) {
                int v = reg[2];
                if (stores[v] != 1) {
                    throw new Reject("iterator local stored more than once");
                }
                for (int[] o : regions) {
                    if (storeAt[v] >= o[0] && storeAt[v] <= o[1]) {
                        throw new Reject("iterator created inside a loop (nested loops)");
                    }
                }
            }
        }

        int aloadVar(int pc) {
            if (pc >= len) {
                return -1;
            }
            int op = u1(pc);
            if (op == 0x19) {
                return u1(pc + 1);
            }
            return op >= 0x2a && op <= 0x2d ? op - 0x2a : -1;
        }

        boolean isIteratorCall(int pc, String nameDesc) {
            if (pc >= len || u1(pc) != 0xb9) {
                return false;
            }
            String[] ref = cb.ref(u2(pc + 1));
            return ref[0].equals("java/util/Iterator") && (ref[1] + ref[2]).equals(nameDesc);
        }
    }

    /** Null if {@code v} is a deeply immutable JDK collection of Strings (design §6.2.4 step 3). */
    static String immutable(Object v) {
        Class<?> c = v.getClass();
        String cn = c.getName();
        boolean ok = cn.startsWith("java.util.ImmutableCollections$") || cn.startsWith("java.util.Collections$Empty")
                || cn.startsWith("java.util.Collections$Singleton");
        if (!ok || c.getClassLoader() != null) {
            return "value is not a JDK immutable collection: " + cn;
        }
        if (v instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!(e.getKey() instanceof String) || !(e.getValue() instanceof String)) {
                    return "map entry is not String to String";
                }
            }
            return null;
        }
        if (!(v instanceof Collection)) {
            return "value is not a collection: " + cn;
        }
        for (Object o : (Collection<?>) v) {
            if (!(o instanceof String)) {
                return "element is not a String: " + (o == null ? "null" : o.getClass().getName());
            }
        }
        return null;
    }

    static String descriptor(Class<?> t) {
        if (t.isPrimitive()) {
            if (t == int.class) {
                return "I";
            } else if (t == boolean.class) {
                return "Z";
            } else if (t == char.class) {
                return "C";
            } else if (t == byte.class) {
                return "B";
            } else if (t == short.class) {
                return "S";
            } else if (t == long.class) {
                return "J";
            } else if (t == float.class) {
                return "F";
            } else if (t == double.class) {
                return "D";
            }
            return "V";
        }
        if (t.isArray()) {
            return t.getName().replace('.', '/');
        }
        return "L" + t.getName().replace('.', '/') + ";";
    }

    // ------------------------------------------------------------------ nest scan (step 5)

    /**
     * D's whole nest: no lookups, reflective writes, Unsafe, VarHandle writes, handle/dynamic constants, foreign
     * bootstraps (when {@code full}); and no write to a field in {@code protectedFields} ("name:desc") outside D's
     * own {@code <init>}/{@code <clinit>}, whatever the owner named in the instruction. The read fields are final, so
     * the JVM lets only D itself write them: nestmates are scanned for the forbidden calls, D for the writes.
     */
    static void nestScan(Class<?> d, ClassBytes dn, Set<String> protectedFields, boolean full) throws Reject {
        String host = dn.nestHost != null ? dn.nestHost : dn.name;
        ClassBytes hn = host.equals(dn.name) ? dn : readNamed(d, host);
        List<ClassBytes> nest = new ArrayList<ClassBytes>();
        nest.add(hn);
        for (String mbr : hn.nestMembers) {
            nest.add(mbr.equals(dn.name) ? dn : readNamed(d, mbr));
        }
        if (!nest.contains(dn)) {
            nest.add(dn);
        }
        for (ClassBytes cn : nest) {
            for (ClassBytes.Member mm : cn.methods) {
                if (mm.codeStart < 0) {
                    continue;
                }
                boolean dInit = cn == dn && (mm.name.equals("<init>") || mm.name.equals("<clinit>"));
                for (int pc = 0; pc < mm.codeLength; pc += Insn.length(cn.b, mm.codeStart, pc)) {
                    int op = cn.b[mm.codeStart + pc] & 0xff;
                    int arg = op >= 0xb2 && op <= 0xba || op == 0x13 || op == 0x14
                            ? cn.u2(mm.codeStart + pc + 1) : op == 0x12 ? cn.u1(mm.codeStart + pc + 1) : 0;
                    String where = cn.name + "." + mm.name;
                    if (op >= 0xb6 && op <= 0xb9) {
                        String[] ref = cn.ref(arg);
                        if (full && forbiddenCall(ref[0], ref[1])) {
                            throw new Reject("nest " + where + " uses " + ref[0] + "." + ref[1]);
                        }
                    } else if (op == 0xba) {
                        String owner = cn.bootstrapOwner(arg);
                        if (full && !contains(BSM_OK, owner)) {
                            throw new Reject("nest " + where + " indy bootstrap " + owner);
                        }
                    } else if (op == 0x12 || op == 0x13 || op == 0x14) {
                        int t = cn.tag[arg];
                        if (full && (t == ClassBytes.METHOD_HANDLE || t == ClassBytes.DYNAMIC)) {
                            throw new Reject("nest " + where + " loads a method handle or dynamic constant");
                        }
                    } else if ((op == 0xb3 || op == 0xb5) && cn == dn && !dInit) {
                        // a final field can only be written by its declaring class D (JVMS putfield/putstatic), so
                        // only D's own methods can write a read field; any owner name, since it may resolve to D's
                        String[] ref = cn.ref(arg);
                        if (protectedFields.contains(ref[1] + ":" + ref[2])) {
                            throw new Reject("nest " + where + " writes " + ref[1]);
                        }
                    }
                }
            }
        }
    }

    static boolean forbiddenCall(String o, String n) {
        return o.equals("java/lang/invoke/MethodHandles") && (n.equals("lookup") || n.equals("privateLookupIn"))
                || o.equals("java/lang/invoke/MethodHandles$Lookup")
                || o.equals("java/lang/invoke/VarHandle") && !(n.equals("get") || n.equals("getVolatile")
                        || n.equals("getAcquire") || n.equals("getOpaque"))
                || o.startsWith("java/lang/reflect/") && (n.startsWith("set") || n.equals("trySetAccessible"))
                || o.equals("java/lang/reflect/AccessibleObject")
                || o.equals("sun/misc/Unsafe") || o.equals("jdk/internal/misc/Unsafe");
    }

    static boolean contains(String[] a, String s) {
        for (String x : a) {
            if (x.equals(s)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ rule N (step 6)

    /**
     * Rule N: null when the JVMS-selected {@code name()} of {@code p} is one of the two constant shapes, else the
     * reason. {@code pnameClass} is the running FML's {@code ProcessorName}.
     */
    static String ruleN(Object p, Class<?> pnameClass, Access access) {
        try {
            Object[] sel = selectInClasses(p.getClass(), "name", NAME_DESC);
            if (sel == null) {
                throw new Reject("no class declares name()");
            }
            Class<?> d = (Class<?>) sel[0];
            ClassBytes cb = (ClassBytes) sel[1];
            ClassBytes.Member m = (ClassBytes.Member) sel[2];
            if (m.codeStart < 0 || m.handlers != 0
                    || (m.access & (ClassBytes.ACC_SYNCHRONIZED | ClassBytes.ACC_NATIVE)) != 0) {
                throw new Reject("name(): abstract, native, synchronized or with a handler");
            }
            List<int[]> ins = new ArrayList<int[]>(); // {pc, opcode}
            for (int pc = 0; pc < m.codeLength; pc += Insn.length(cb.b, m.codeStart, pc)) {
                ins.add(new int[] {pc, cb.u1(m.codeStart + pc)});
                if (ins.size() > 6) {
                    break;
                }
            }
            int at = m.codeStart;
            if (ins.size() == 2 && ins.get(0)[1] == 0xb2 && ins.get(1)[1] == 0xb0) {
                String[] ref = cb.ref(cb.u2(at + ins.get(0)[0] + 1));
                if (!ref[0].equals(cb.name) || !ref[2].equals("L" + PNAME + ";")) {
                    throw new Reject("name(): reads " + ref[0] + "." + ref[1]);
                }
                ClassBytes.Member fm = cb.field(ref[1], ref[2]);
                int sf = ClassBytes.ACC_STATIC | ClassBytes.ACC_FINAL;
                if (fm == null || (fm.access & sf) != sf) {
                    throw new Reject("name(): field not static final");
                }
                Object v = null;
                for (Field x : d.getDeclaredFields()) {
                    if (x.getName().equals(ref[1]) && x.getType() == pnameClass && Modifier.isStatic(x.getModifiers())) {
                        v = (Object) access.lookup(d).unreflectGetter(x).asType(MethodType.methodType(Object.class))
                                .invokeExact();
                    }
                }
                if (v == null || v.getClass() != pnameClass) {
                    throw new Reject("name(): value is not a ProcessorName");
                }
                // R4 finding 10: for class files older than 53, a final static can be written outside <clinit>
                Set<String> f = new HashSet<String>();
                f.add(ref[1] + ":" + ref[2]);
                nestScan(d, cb, f, false);
                return null;
            }
            if (ins.size() == 6 && ins.get(0)[1] == 0xbb && ins.get(1)[1] == 0x59 && isStringLdc(cb, at, ins.get(2))
                    && isStringLdc(cb, at, ins.get(3)) && ins.get(4)[1] == 0xb7 && ins.get(5)[1] == 0xb0) {
                String t = cb.className(cb.u2(at + ins.get(0)[0] + 1));
                String[] c = cb.ref(cb.u2(at + ins.get(4)[0] + 1));
                if (t.equals(PNAME) && c[0].equals(PNAME) && c[1].equals("<init>")
                        && c[2].equals("(Ljava/lang/String;Ljava/lang/String;)V")) {
                    return null;
                }
            }
            throw new Reject("name() is not a constant ProcessorName (" + cb.name + ")");
        } catch (Reject e) {
            return e.getMessage();
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return "verifier error " + t;
        }
    }

    static boolean isStringLdc(ClassBytes cb, int base, int[] insn) {
        int op = insn[1];
        if (op != 0x12 && op != 0x13) {
            return false;
        }
        int cp = op == 0x12 ? cb.u1(base + insn[0] + 1) : cb.u2(base + insn[0] + 1);
        return cb.tag[cp] == ClassBytes.STRING;
    }
}
