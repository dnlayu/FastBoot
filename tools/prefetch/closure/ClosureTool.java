// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * FastBoot prefetch: the static P-closure and the bytecode rules for prefetch/** (R4 finding 4, P2-PLAN §1 and §5).
 * JDK only; run as a single-file program.
 *
 * <pre>
 *   java ClosureTool.java generate &lt;jar|classes dir&gt; &lt;resources dir&gt;   write prefetch/closure-&lt;path&gt;.txt
 *   java ClosureTool.java check &lt;jar&gt;                                  the jar's lists equal the walk; all rules
 * </pre>
 *
 * The walk starts at P's entry points (core/PLoop and the path's adapter) and follows every FastBoot class named
 * anywhere in a constant pool (Class constants and descriptors in any Utf8), transitively. Rules, each a failure:
 * <ol>
 *   <li>the walk never leaves net/dnlayu/fastboot/prefetch/ and never reaches prefetch/probe/ or Prefetch;</li>
 *   <li>P-closure classes reference only java/** and FastBoot's prefetch classes (no jdk/, javax/, sun/: such a
 *       type resolved on P through Knot would run Knot's full pipeline, Mixin included);</li>
 *   <li>no class of prefetch/** has an invokedynamic, a dynamic constant, or a MethodHandle/MethodType constant
 *       (no lambdas, method references or indy string concatenation; compile with -XDstringConcat=inline);</li>
 *   <li>prefetch/** references no loader or Mixin internals: only java/**, net/dnlayu/fastboot/**, jdk/jfr/** (the
 *       recorder only) and org/slf4j/** (Prefetch only, the one class that logs);</li>
 *   <li>no Methodref named loadClass and no field reference to FastBoot.LOGGER in prefetch/** outside Prefetch.</li>
 *   <li>(P3b, G3) method level, from P's entry points: P-reachable code calls method handles only through
 *       {@code invokeExact} and calls no other java.lang.invoke API, no VarHandle and no core reflection (each can
 *       create a handle or spin a class on P);</li>
 *   <li>(P3b, G3) every {@code invokeExact} call site of a P-reachable method is also executed by its class's
 *       {@code prewarm} method, which U4 runs on M0 (see {@link #handles}).</li>
 * </ol>
 */
public final class ClosureTool {
    static final String PREFETCH = "net/dnlayu/fastboot/prefetch/";
    static final String FASTBOOT = "net/dnlayu/fastboot/";
    static final Map<String, String> ADAPTERS = new TreeMap<>(Map.of(
            "k", PREFETCH + "k/KnotPath", "cp", PREFETCH + "cp/CpPath", "ml", PREFETCH + "ml/MlPath"));
    static final String LOOP = PREFETCH + "core/PLoop";
    static final Pattern FB_NAME = Pattern.compile("net/dnlayu/fastboot/[A-Za-z0-9_/$]+");

    /** Parsed constant pool facts of one class. */
    static final class Cls {
        final String name;
        final Set<String> classRefs = new TreeSet<>();      // every internal name in Class constants or descriptors
        final List<String> methodRefNames = new ArrayList<>();
        final List<String> fieldRefs = new ArrayList<>();    // owner.name
        int indy;                                          // tags 15, 16, 17, 18
        String superName;
        final List<String> interfaces = new ArrayList<>();
        /** "name desc" -> bytecode (null when abstract or native). */
        final Map<String, byte[]> methods = new TreeMap<>();
        /** CP index -> {owner, name, desc} for Fieldref/Methodref/InterfaceMethodref constants. */
        final Map<Integer, String[]> refs = new TreeMap<>();

        Cls(String name) {
            this.name = name;
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length >= 3 && args[0].equals("generate")) {
            Map<String, Cls> all = read(Path.of(args[1]));
            int fails = rules(all);
            for (Map.Entry<String, String> a : ADAPTERS.entrySet()) {
                if (!all.containsKey(a.getValue())) {
                    continue;
                }
                TreeSet<String> closure = new TreeSet<>();
                fails += walk(all, a.getValue(), closure);
                fails += handles(all, closure, a.getKey());
                Path out = Path.of(args[2], "prefetch", "closure-" + a.getKey() + ".txt");
                Files.createDirectories(out.getParent());
                Files.writeString(out, render(a.getKey(), closure));
                System.out.println("wrote " + out + " (" + closure.size() + " classes)");
            }
            System.exit(fails == 0 ? 0 : 1);
        } else if (args.length >= 2 && args[0].equals("check")) {
            Path jar = Path.of(args[1]);
            Map<String, Cls> all = read(jar);
            int fails = rules(all);
            int paths = 0;
            try (ZipFile z = new ZipFile(jar.toFile())) {
                for (Map.Entry<String, String> a : ADAPTERS.entrySet()) {
                    ZipEntry list = z.getEntry("prefetch/closure-" + a.getKey() + ".txt");
                    if (!all.containsKey(a.getValue())) {
                        if (list != null) {
                            System.out.println("FAIL: " + list.getName() + " shipped without its adapter");
                            fails++;
                        }
                        continue;
                    }
                    paths++;
                    TreeSet<String> closure = new TreeSet<>();
                    fails += walk(all, a.getValue(), closure);
                    fails += handles(all, closure, a.getKey());
                    String want = render(a.getKey(), closure);
                    String got = list == null ? null : new String(z.getInputStream(list).readAllBytes(), StandardCharsets.UTF_8);
                    if (!want.equals(got)) {
                        System.out.println("FAIL: prefetch/closure-" + a.getKey() + ".txt differs from the static walk"
                                + (got == null ? " (missing)" : "") + "; regenerate with: java ClosureTool.java generate");
                        diff(got, want);
                        fails++;
                    } else {
                        System.out.println("ok: closure-" + a.getKey() + ".txt = static walk (" + closure.size() + " classes)");
                    }
                }
            }
            if (paths == 0) {
                System.out.println("FAIL: no prefetch adapter in " + jar);
                fails++;
            }
            System.out.println(fails == 0 ? "closure and static checks passed" : fails + " failure(s)");
            System.exit(fails == 0 ? 0 : 1);
        } else {
            System.err.println("usage: ClosureTool generate <jar|dir> <resources dir> | check <jar>");
            System.exit(2);
        }
    }

    static String render(String key, Set<String> closure) {
        StringBuilder sb = new StringBuilder();
        sb.append("# FastBoot prefetch static P-closure, path ").append(key)
                .append(" (generated by tools/prefetch/closure/ClosureTool.java; CI checks it against the jar)\n");
        for (String c : closure) {
            sb.append(c.replace('/', '.')).append('\n');
        }
        return sb.toString();
    }

    static void diff(String got, String want) {
        Set<String> g = new TreeSet<>(got == null ? List.of() : List.of(got.split("\n")));
        Set<String> w = new TreeSet<>(List.of(want.split("\n")));
        for (String s : w) {
            if (!g.contains(s)) {
                System.out.println("    missing from the shipped list: " + s);
            }
        }
        for (String s : g) {
            if (!w.contains(s)) {
                System.out.println("    extra in the shipped list: " + s);
            }
        }
    }

    /** Transitive walk over FastBoot classes from PLoop and the adapter. Returns the number of rule failures. */
    static int walk(Map<String, Cls> all, String adapter, Set<String> out) {
        int fails = 0;
        ArrayList<String> todo = new ArrayList<>(List.of(LOOP, adapter));
        while (!todo.isEmpty()) {
            String c = todo.remove(todo.size() - 1);
            if (!out.add(c)) {
                continue;
            }
            if (!c.startsWith(PREFETCH) || c.startsWith(PREFETCH + "probe/") || c.equals(PREFETCH + "Prefetch")) {
                System.out.println("FAIL: the P-closure reaches " + c + " (rule 1)");
                fails++;
                continue;
            }
            Cls k = all.get(c);
            if (k == null) {
                System.out.println("FAIL: the P-closure names " + c + ", which is not in the jar");
                fails++;
                continue;
            }
            for (String r : k.classRefs) {
                if (r.startsWith(FASTBOOT)) {
                    todo.add(r);
                } else if (!r.startsWith("java/")) {
                    System.out.println("FAIL: P-closure class " + c + " references " + r + " (rule 2)");
                    fails++;
                }
            }
        }
        return fails;
    }

    /** Rules 3-5 over every class of prefetch/**. */
    static int rules(Map<String, Cls> all) {
        int fails = 0;
        int n = 0;
        for (Cls k : all.values()) {
            if (!k.name.startsWith(PREFETCH)) {
                continue;
            }
            n++;
            if (k.indy > 0) {
                System.out.println("FAIL: " + k.name + " has " + k.indy + " invokedynamic/dynamic/method-handle constants (rule 3)");
                fails++;
            }
            boolean recorder = k.name.startsWith(PREFETCH + "core/Recorder");
            boolean logs = k.name.equals(PREFETCH + "Prefetch") || k.name.startsWith(PREFETCH + "Prefetch$");
            for (String r : k.classRefs) {
                boolean ok = r.startsWith("java/") || r.startsWith(FASTBOOT)
                        || recorder && r.startsWith("jdk/jfr/") || logs && r.startsWith("org/slf4j/");
                if (!ok) {
                    System.out.println("FAIL: " + k.name + " references " + r + " (rule 4)");
                    fails++;
                }
            }
            for (String m : k.methodRefNames) {
                if (m.equals("loadClass")) {
                    System.out.println("FAIL: " + k.name + " calls a loadClass method (rule 5)");
                    fails++;
                }
            }
            for (String f : k.fieldRefs) {
                if (f.equals("net/dnlayu/fastboot/FastBoot.LOGGER") && !logs) {
                    System.out.println("FAIL: " + k.name + " reads FastBoot.LOGGER (rule 5)");
                    fails++;
                }
            }
        }
        if (n == 0) {
            System.out.println("FAIL: no prefetch classes found");
            fails++;
        } else {
            System.out.println((fails == 0 ? "ok" : "FAIL") + ": rules 3-5 over " + n + " prefetch classes");
        }
        return fails;
    }

    static Map<String, Cls> read(Path src) throws IOException {
        Map<String, Cls> all = new TreeMap<>();
        if (Files.isDirectory(src)) {
            try (var s = Files.walk(src)) {
                for (Path p : (Iterable<Path>) s::iterator) {
                    if (p.toString().endsWith(".class")) {
                        Cls c = parse(Files.readAllBytes(p));
                        all.put(c.name, c);
                    }
                }
            }
        } else {
            try (ZipFile z = new ZipFile(src.toFile())) {
                Enumeration<? extends ZipEntry> es = z.entries();
                while (es.hasMoreElements()) {
                    ZipEntry e = es.nextElement();
                    if (e.getName().endsWith(".class") && e.getName().startsWith(FASTBOOT)) {
                        try (InputStream in = z.getInputStream(e)) {
                            Cls c = parse(in.readAllBytes());
                            all.put(c.name, c);
                        }
                    }
                }
            }
        }
        return all;
    }

    static int u2(byte[] b, int p) {
        return ((b[p] & 0xff) << 8) | (b[p + 1] & 0xff);
    }

    static Cls parse(byte[] b) {
        int n = u2(b, 8);
        int[] off = new int[n];
        int[] tag = new int[n];
        String[] utf = new String[n];
        int p = 10;
        for (int i = 1; i < n; i++) {
            int t = b[p] & 0xff;
            tag[i] = t;
            off[i] = p;
            switch (t) {
                case 1 -> {
                    int len = u2(b, p + 1);
                    utf[i] = new String(b, p + 3, len, StandardCharsets.UTF_8);
                    p += 3 + len;
                }
                case 7, 8, 16, 19, 20 -> p += 3;
                case 15 -> p += 4;
                case 3, 4, 9, 10, 11, 12, 17, 18 -> p += 5;
                case 5, 6 -> {
                    p += 9;
                    i++;
                }
                default -> throw new IllegalStateException("bad constant tag " + t);
            }
        }
        String self = utf[u2(b, off[u2(b, p + 2)] + 1)];
        Cls c = new Cls(self);
        for (int i = 1; i < n; i++) {
            switch (tag[i]) {
                case 7 -> {
                    String name = utf[u2(b, off[i] + 1)];
                    addRefs(c, name.startsWith("[") ? name : "L" + name + ";");
                }
                case 12 -> addRefs(c, utf[u2(b, off[i] + 3)]);
                case 16 -> {
                    addRefs(c, utf[u2(b, off[i] + 1)]);
                    c.indy++;
                }
                case 15, 17, 18 -> c.indy++;
                case 9, 10, 11 -> {
                    String owner = utf[u2(b, off[u2(b, off[i] + 1)] + 1)];
                    int nt = u2(b, off[i] + 3);
                    String name = utf[u2(b, off[nt] + 1)];
                    c.refs.put(i, new String[] {owner, name, utf[u2(b, off[nt] + 3)]});
                    if (tag[i] == 9) {
                        c.fieldRefs.add(owner + "." + name);
                    } else {
                        c.methodRefNames.add(name);
                    }
                }
                default -> {
                }
            }
        }
        // descriptors of the class's own fields and methods and Signature attributes (the walk and rule 2 see
        // their types too); Utf8 entries used as String constants are text, not types
        boolean[] stringText = new boolean[n];
        for (int i = 1; i < n; i++) {
            if (tag[i] == 8) {
                stringText[u2(b, off[i] + 1)] = true;
            }
        }
        for (int i = 1; i < n; i++) {
            if (tag[i] == 1 && !stringText[i]
                    && (utf[i].startsWith("(") || utf[i].startsWith("L") && utf[i].endsWith(";") || utf[i].startsWith("["))) {
                addRefs(c, utf[i]);
            }
        }
        c.classRefs.remove(self);
        // the rest of the class file: super, interfaces, methods with their code (rules 6 and 7)
        int q = p + 4;
        int sup = u2(b, q);
        c.superName = sup == 0 ? null : utf[u2(b, off[sup] + 1)];
        q += 2;
        int ni = u2(b, q);
        q += 2;
        for (int i = 0; i < ni; i++, q += 2) {
            c.interfaces.add(utf[u2(b, off[u2(b, q)] + 1)]);
        }
        int nf = u2(b, q);
        q += 2;
        for (int i = 0; i < nf; i++) {
            q = skipAttributes(b, q + 6, u2(b, q + 6));
        }
        int nm = u2(b, q);
        q += 2;
        for (int i = 0; i < nm; i++) {
            String key = utf[u2(b, q + 2)] + " " + utf[u2(b, q + 4)];
            int na = u2(b, q + 6);
            q += 8;
            byte[] code = null;
            for (int k = 0; k < na; k++) {
                int len = (int) u4(b, q + 2);
                if ("Code".equals(utf[u2(b, q)])) {
                    int cl = (int) u4(b, q + 10);
                    code = java.util.Arrays.copyOfRange(b, q + 14, q + 14 + cl);
                }
                q += 6 + len;
            }
            c.methods.put(key, code);
        }
        return c;
    }

    static long u4(byte[] b, int p) {
        return ((long) u2(b, p) << 16) | u2(b, p + 2);
    }

    /** {@code p} points at a member's attributes_count; returns the offset after its attributes. */
    static int skipAttributes(byte[] b, int p, int count) {
        p += 2;
        for (int k = 0; k < count; k++) {
            p += 6 + (int) u4(b, p + 2);
        }
        return p;
    }

    /** The CP indices of every invoke instruction in {@code code} (opcode << 16 | index), in order. */
    static List<Integer> invokes(byte[] code) {
        List<Integer> out = new ArrayList<>();
        int pc = 0;
        while (pc < code.length) {
            int op = code[pc] & 0xff;
            int len;
            if (op == 0xaa || op == 0xab) {
                int a = (pc + 4) & ~3;
                if (op == 0xaa) {
                    int lo = (int) u4(code, a + 4), hi = (int) u4(code, a + 8);
                    len = a - pc + 12 + 4 * (hi - lo + 1);
                } else {
                    len = a - pc + 8 + 8 * (int) u4(code, a + 4);
                }
            } else if (op == 0xc4) {
                len = (code[pc + 1] & 0xff) == 0x84 ? 6 : 4;
            } else {
                len = OPLEN[op];
                if (len == 0) {
                    throw new IllegalStateException("bad opcode " + op);
                }
            }
            if (op >= 0xb6 && op <= 0xba) {
                out.add(op << 16 | u2(code, pc + 1));
            }
            pc += len;
        }
        return out;
    }

    static final int[] OPLEN = new int[256];

    static {
        java.util.Arrays.fill(OPLEN, 0x00, 0x10, 1);
        OPLEN[0x10] = 2;
        OPLEN[0x11] = 3;
        OPLEN[0x12] = 2;
        OPLEN[0x13] = 3;
        OPLEN[0x14] = 3;
        java.util.Arrays.fill(OPLEN, 0x15, 0x1a, 2);
        java.util.Arrays.fill(OPLEN, 0x1a, 0x36, 1);
        java.util.Arrays.fill(OPLEN, 0x36, 0x3b, 2);
        java.util.Arrays.fill(OPLEN, 0x3b, 0x84, 1);
        OPLEN[0x84] = 3;
        java.util.Arrays.fill(OPLEN, 0x85, 0x99, 1);
        java.util.Arrays.fill(OPLEN, 0x99, 0xa9, 3);
        OPLEN[0xa9] = 2;
        java.util.Arrays.fill(OPLEN, 0xac, 0xb2, 1);
        java.util.Arrays.fill(OPLEN, 0xb2, 0xb9, 3);
        OPLEN[0xb9] = 5;
        OPLEN[0xba] = 5;
        OPLEN[0xbb] = 3;
        OPLEN[0xbc] = 2;
        OPLEN[0xbd] = 3;
        OPLEN[0xbe] = 1;
        OPLEN[0xbf] = 1;
        OPLEN[0xc0] = 3;
        OPLEN[0xc1] = 3;
        OPLEN[0xc2] = 1;
        OPLEN[0xc3] = 1;
        OPLEN[0xc5] = 4;
        OPLEN[0xc6] = 3;
        OPLEN[0xc7] = 3;
        OPLEN[0xc8] = 5;
        OPLEN[0xc9] = 5;
    }

    /** JDK APIs P-reachable code must not call (rule 6): each can create a method handle or spin a class on P. */
    static String forbiddenOnP(String owner, String name) {
        if (owner.equals("java/lang/invoke/MethodHandle")) {
            return name.equals("invokeExact") ? null : "MethodHandle." + name + " (only invokeExact: no asType or adaptation on P)";
        }
        if (owner.startsWith("java/lang/invoke/")) {
            return owner.substring(owner.lastIndexOf('/') + 1) + "." + name + " (java.lang.invoke API)";
        }
        if (owner.startsWith("java/lang/reflect/")) {
            return owner.substring(owner.lastIndexOf('/') + 1) + "." + name + " (core reflection runs on method handles)";
        }
        if (owner.equals("java/lang/Class") && (name.startsWith("getMethod") || name.startsWith("getDeclared")
                || name.startsWith("getField") || name.startsWith("getConstructor") || name.equals("newInstance"))) {
            return "Class." + name + " (core reflection)";
        }
        return null;
    }

    /**
     * Rules 6 and 7 for one path, at method level. Entry points: PLoop.run and every method of a P-closure class
     * that implements a JDK functional interface (JDK or loader code calls those back on P: SJH's package step,
     * ConcurrentHashMap.compute). Calls to FastBoot classes are followed (virtual calls to every override in the
     * closure). Rule 6: no reachable method calls a forbidden JDK API. Rule 7: every MethodHandle.invokeExact call
     * site of a reachable method (class C, constant-pool entry) is also executed by a method of C named
     * {@code prewarm}, which U4 runs on M0: HotSpot links an invokehandle site per (class, constant-pool entry), so
     * this links every P call site on M0, whichever branches the dry run took. Prints the P call sites.
     */
    static int handles(Map<String, Cls> all, Set<String> closure, String key) {
        int fails = 0;
        ArrayList<String> todo = new ArrayList<>();
        Set<String> seen = new TreeSet<>();
        todo.add(LOOP + ".run ()V");
        for (String c : closure) {
            Cls k = all.get(c);
            if (k == null) {
                continue;
            }
            for (String i : k.interfaces) {
                if (i.startsWith("java/util/function/") || i.equals("java/lang/Runnable") || i.equals("java/util/Comparator")) {
                    for (String m : k.methods.keySet()) {
                        if (!m.startsWith("<")) {
                            todo.add(c + "." + m);
                        }
                    }
                }
            }
        }
        TreeMap<String, TreeSet<Integer>> sites = new TreeMap<>();
        while (!todo.isEmpty()) {
            String m = todo.remove(todo.size() - 1);
            if (!seen.add(m)) {
                continue;
            }
            int dot = m.indexOf('.');
            Cls k = all.get(m.substring(0, dot));
            byte[] code = k == null ? null : k.methods.get(m.substring(dot + 1));
            if (code == null) {
                continue;
            }
            for (int ins : invokes(code)) {
                int op = ins >>> 16;
                String[] r = k.refs.get(ins & 0xffff);
                if (r == null) {
                    continue; // invokedynamic (rule 3 already fails it)
                }
                String bad = forbiddenOnP(r[0], r[1]);
                if (bad != null) {
                    System.out.println("FAIL: path " + key + ": " + m + " (reachable on P) calls " + bad + " (rule 6)");
                    fails++;
                    continue;
                }
                if (r[0].equals("java/lang/invoke/MethodHandle")) {
                    sites.computeIfAbsent(k.name, x -> new TreeSet<>()).add(ins & 0xffff);
                    continue;
                }
                if (!r[0].startsWith(PREFETCH)) {
                    continue;
                }
                String target = r[1] + " " + r[2];
                for (String c = r[0]; c != null && c.startsWith(PREFETCH); ) {
                    Cls o = all.get(c);
                    if (o == null) {
                        break;
                    }
                    if (o.methods.containsKey(target)) {
                        todo.add(c + "." + target);
                        break;
                    }
                    c = o.superName;
                }
                if (op == 0xb6 || op == 0xb9) {
                    for (String c : closure) {
                        Cls o = all.get(c);
                        if (o != null && o.methods.containsKey(target) && subtype(all, c, r[0])) {
                            todo.add(c + "." + target);
                        }
                    }
                }
            }
        }
        int n = 0;
        for (Map.Entry<String, TreeSet<Integer>> e : sites.entrySet()) {
            Cls k = all.get(e.getKey());
            TreeSet<Integer> warmed = new TreeSet<>();
            for (Map.Entry<String, byte[]> me : k.methods.entrySet()) {
                if (me.getKey().startsWith("prewarm ") && me.getValue() != null) {
                    for (int ins : invokes(me.getValue())) {
                        warmed.add(ins & 0xffff);
                    }
                }
            }
            for (int cp : e.getValue()) {
                n++;
                if (!warmed.contains(cp)) {
                    System.out.println("FAIL: path " + key + ": " + k.name + " calls MethodHandle.invokeExact" + k.refs.get(cp)[2]
                            + " on P, but no method named prewarm in that class does (rule 7)");
                    fails++;
                }
            }
        }
        System.out.println((fails == 0 ? "ok" : "FAIL") + ": rules 6-7, path " + key + ": " + seen.size()
                + " P-reachable methods, " + n + " invokeExact call sites in " + sites.size() + " classes, all pre-warmed by"
                + " the class's own prewarm");
        return fails;
    }

    static boolean subtype(Map<String, Cls> all, String c, String of) {
        for (String x = c; x != null; ) {
            if (x.equals(of)) {
                return true;
            }
            Cls k = all.get(x);
            if (k == null) {
                return false;
            }
            for (String i : k.interfaces) {
                if (subtype(all, i, of)) {
                    return true;
                }
            }
            x = k.superName;
        }
        return false;
    }

    static final Pattern DESC = Pattern.compile("L([^;<>]+)[;<]");

    static void addRefs(Cls c, String descriptor) {
        Matcher m = DESC.matcher(descriptor);
        while (m.find()) {
            c.classRefs.add(m.group(1));
        }
    }
}
