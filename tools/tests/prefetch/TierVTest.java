// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import net.dnlayu.fastboot.prefetch.core.Refusal;

import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The product's strict tier-V verifier and rule N (design §6.2.4, P2-PLAN §5 "verifier") over the v3.1 corpus, R3's
 * counterexamples R1-R8 (incl. the crafted bridge R4 and private R5), v3.2's R9-R14 and positives, the ML cases, the
 * real Connector generator, and the two real processors that must refuse (CustomSkinLoader 15.1, I18nUpdateMod 3.8.0,
 * exactly one line each). Every tier-V verdict is also evaluated through the SPI call on a probe list.
 *
 * <pre>java -cp &lt;product classes&gt;:&lt;cases&gt;:&lt;FML, ASM, Guava, ModLauncher&gt; ...TierVTest &lt;connector jar&gt;
 * &lt;CustomSkinLoader jar&gt; &lt;I18nUpdateMod jar&gt;</pre>
 */
public final class TierVTest {
    static int pass;
    static int fail;

    static void check(boolean ok, String what) {
        if (ok) {
            pass++;
            System.out.println("PASS: " + what);
        } else {
            fail++;
            System.out.println("FAIL: " + what);
        }
    }

    /** Test access: private lookups on the (unnamed-module) case classes. */
    static final TierV.Access ACCESS = new TierV.Access() {
        @Override
        public MethodHandles.Lookup lookup(Class<?> c) throws ReflectiveOperationException {
            return MethodHandles.privateLookupIn(c, MethodHandles.lookup());
        }
    };

    static final Map<String, String> EXPECT = new LinkedHashMap<>();

    static void put(String prefix, String s) {
        for (String kv : s.split(" ")) {
            String[] x = kv.split("=");
            EXPECT.put(prefix + x[0], x[1]);
        }
    }

    static {
        put("vcases.Cases$", "V1PrefixSetOf=V V2CtorCollected=REFUSE V3LazyMemo=REFUSE V4GateReflect=REFUSE A1MutatedLater=REFUSE"
                + " A1bMutatedLater=REFUSE A2Escapes=REFUSE A3Getter=REFUSE A4Hook=REFUSE A5NonFinal=REFUSE A6Nestmate=REFUSE"
                + " A7Lambda=REFUSE A8Sync=REFUSE A9SharedStatic=REFUSE A10CustomCollector=REFUSE A11Concat=V A12False=V A13True=V"
                + " A14Guava=REFUSE A15Wrapper=REFUSE A16Array=REFUSE A17Throws=REFUSE A18Child=V A19Reflective=REFUSE"
                + " A20Comparator=REFUSE A21MapObjects=REFUSE S1Simple=S S2SimpleMethod=S");
        put("vcases.MlCases$", "M1Prefix=V M2All=V M3Stateful=REFUSE M4Reason=V");
        put("r3.R3Cases$", "R1StreamProxy=REFUSE R2VarHandle=REFUSE R2bLookupLeak=REFUSE R6Shadow=S R7Name=S");
        put("r3.R3MlCases$", "R8Sub=REFUSE");
        put("v32cases.V32Cases$", "R9CharSeqThis=REFUSE R9bSetContainsThis=REFUSE R10Spin=REFUSE R10bIterNoNext=REFUSE"
                + " R11LdcClass=REFUSE R12ConcatThis=REFUSE R14NestReflect=REFUSE");
        put("v32cases.V32Good$", "V5MapGet=V V6Empty=V V7Switch=V N2NameNew=V N4NameGetClass=V N5NameNonFinal=V");
    }

    /** Rule N: REFUSE where name() is not one of the two constant shapes (v3.1/R3 corpus: built from getClass()). */
    static String nameExpect(String k, String sel) {
        if (sel.equals("S") && !k.endsWith("R7Name")) {
            return "ok";
        }
        if (k.startsWith("vcases.Cases$") || k.startsWith("r3.R3Cases$") || k.startsWith("r3gen.")) {
            return "REFUSE";
        }
        if (k.endsWith("N4NameGetClass") || k.endsWith("N5NameNonFinal") || k.endsWith("R7Name")) {
            return "REFUSE";
        }
        return "ok";
    }

    static final String[] PROBE = {"net.minecraft.client.main.Main", "net.minecraft.client.gui.Font", "a.B", "c.D",
            "com.chocohead.gen.mixin.Gen1", "com.example.gen.X", "a.Hooked", "net.minecraft.world.level.block.Block"};

    public static void main(String[] a) throws Throwable {
        ClassLoader cl = TierVTest.class.getClassLoader();
        Class<?> sc = Class.forName("net.neoforged.neoforgespi.transformation.SimpleClassProcessor", false, cl);
        Class<?> sm = Class.forName("net.neoforged.neoforgespi.transformation.SimpleMethodProcessor", false, cl);
        Class<?> sf = Class.forName("net.neoforged.neoforgespi.transformation.SimpleFieldProcessor", false, cl);
        Class<?> pname = Class.forName("net.neoforged.neoforgespi.transformation.ProcessorName", false, cl);
        Map<String, Object> inst = new LinkedHashMap<>();
        for (String k : EXPECT.keySet()) {
            Constructor<?> ctor = Class.forName(k).getDeclaredConstructor();
            ctor.setAccessible(true);
            inst.put(k, ctor.newInstance());
        }
        Gen g = new Gen(cl);
        g.put("r3gen/R4Child", Crafted.child("r3gen/R4Child", "r3/R3Cases$R4Parent", true));
        g.put("r3gen/R5Child", Crafted.child("r3gen/R5Child", "r3/R3Cases$R5Parent", false));
        inst.put("r3gen.R4Child", g.loadClass("r3gen.R4Child").getConstructor().newInstance());
        inst.put("r3gen.R5Child", g.loadClass("r3gen.R5Child").getConstructor().newInstance());
        EXPECT.put("r3gen.R4Child", "REFUSE");
        EXPECT.put("r3gen.R5Child", "REFUSE");
        for (Map.Entry<String, Object> e : inst.entrySet()) {
            String k = e.getKey();
            Object p = e.getValue();
            boolean ml = k.contains("Ml");
            String sel;
            String reason;
            if (!ml && (sc.isInstance(p) || sm.isInstance(p) || sf.isInstance(p))) {
                sel = "S"; // the tier-S reader is exercised by the CP smoke against FML's real memo fields
                reason = "tier S family";
            } else {
                TierV.Result v = TierV.verify(p, ml ? TierV.ML : TierV.CP, ACCESS);
                sel = v.refusal == null ? "V" : "REFUSE";
                reason = v.refusal == null ? v.method + ", " + v.rows.size() + " value rows" : v.refusal;
                if (v.refusal == null && !ml) {
                    int n = 0;
                    for (String y : PROBE) {
                        if (Eval.cp(p, y)) {
                            n++;
                        }
                    }
                    reason += ", selects " + n + "/" + PROBE.length;
                    for (TierV.Row r : v.rows) {
                        check(!r.changed(), k + ": value rows unchanged right after the verdict");
                    }
                }
            }
            check(sel.equals(EXPECT.get(k)), k + " selection " + sel + " (expect " + EXPECT.get(k) + "): " + reason);
            if (!ml) {
                String n = TierV.ruleN(p, pname, ACCESS);
                String got = n == null ? "ok" : "REFUSE";
                check(got.equals(nameExpect(k, EXPECT.get(k))), k + " rule N " + got + (n == null ? "" : " (" + n + ")"));
            }
        }
        // R14: an immutable static final set (V-shaped body), refused because a nestmate could write it reflectively
        // (covered above); R4 finding 10: a pre-Java-9 class whose getstatic name() field is written outside <clinit>
        Gen g2 = new Gen(cl);
        g2.put("r4gen/OldName", Crafted.oldNameWriter("r4gen/OldName"));
        Object old = g2.loadClass("r4gen.OldName").getConstructor().newInstance();
        String n10 = TierV.ruleN(old, pname, ACCESS);
        check(n10 != null && n10.contains("writes"), "R4 finding 10: major 52 name() field written outside <clinit> -> " + n10);
        g2.put("r4gen/OldNameOk", Crafted.oldNameOk("r4gen/OldNameOk"));
        Object oldOk = g2.loadClass("r4gen.OldNameOk").getConstructor().newInstance();
        check(TierV.ruleN(oldOk, pname, ACCESS) == null, "R4 finding 10: major 52 name() field written only in <clinit> -> ok");

        // Real processors
        if (a.length >= 1 && !a[0].equals("-")) { // Connector 3.0.0-beta.7 for 26.1.2 is Java 25 bytecode
            Object conn = realInstance(Path.of(a[0]), "org.sinytra.connector.service.coremod.FabricASMClassGenerator", cl);
            TierV.Result v = TierV.verify(conn, TierV.CP, ACCESS);
            check(v.refusal == null, "Connector FabricASMClassGenerator (real) is tier V: " + (v.refusal == null ? v.method : v.refusal));
            check(TierV.ruleN(conn, pname, ACCESS) == null, "Connector FabricASMClassGenerator rule N ok");
            int n = 0;
            for (String y : PROBE) {
                if (Eval.cp(conn, y)) {
                    n++;
                }
            }
            check(n == 1, "Connector generator selects 1 of the probe names (its generated prefix), got " + n);
        }
        if (a.length >= 3) {
            refusesInOneLine(Path.of(a[1]), "customskinloader.bootstrap.neoforge.v2.TransformerBootstrap", cl);
            refusesInOneLine(Path.of(a[2]), "i18nupdatemod.neoforgeloader.NeoForgePackProcessor", cl);
        }
        System.out.println("tier V: " + pass + " checks passed, " + fail + " failed");
        System.exit(fail == 0 ? 0 : 1);
    }

    /** A real processor class from a mod jar, instantiated WITHOUT its constructor (some need a running FML). */
    static Object realInstance(Path jar, String name, ClassLoader parent) throws Exception {
        URLClassLoader l = new URLClassLoader(new URL[] {jar.toUri().toURL()}, parent);
        Class<?> c = Class.forName(name, false, l);
        try {
            Constructor<?> ctor = c.getDeclaredConstructor();
            ctor.setAccessible(true);
            return ctor.newInstance();
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            java.lang.reflect.Field u = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe");
            u.setAccessible(true);
            Object unsafe = u.get(null);
            return unsafe.getClass().getMethod("allocateInstance", Class.class).invoke(unsafe, c);
        }
    }

    /** Unaudited processors are refused, and the player sees exactly one log line naming the jar. */
    static void refusesInOneLine(Path jar, String name, ClassLoader parent) throws Exception {
        Object p = realInstance(jar, name, parent);
        TierV.Result v = TierV.verify(p, TierV.CP, ACCESS);
        check(v.refusal != null, name + " refused by tier V: " + v.refusal);
        // what Tiers.setUp returns for it: one Refusal, logged once by Prefetch as its line()
        Refusal r = Refusal.of(Refusal.Kind.CLASS_TRANSFORMER, Tiers.jarName(p.getClass()), "C6 tier V: " + v.refusal);
        String line = r.line();
        check(line.indexOf('\n') < 0 && line.indexOf('\r') < 0 && line.contains(jar.getFileName().toString()),
                name + " -> exactly one line: " + line);
    }

    /** M0's evaluation through the SPI call (as Tiers does). */
    static final class Eval {
        static boolean cp(Object p, String y) throws Exception {
            Class<?> ctx = Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessor$SelectionContext");
            Class<?> type = Class.forName("org.objectweb.asm.Type");
            Object t = type.getMethod("getObjectType", String.class).invoke(null, y.replace('.', '/'));
            Object c = ctx.getConstructor(type, boolean.class).newInstance(t, false);
            Class<?> spi = Class.forName("net.neoforged.neoforgespi.transformation.ClassProcessor");
            return (Boolean) spi.getMethod("handlesClass", ctx).invoke(p, c);
        }
    }

    /** A class loader that serves crafted bytes (and their resources, for the verifier). */
    static final class Gen extends ClassLoader {
        final Map<String, byte[]> b = new LinkedHashMap<>();

        Gen(ClassLoader p) {
            super(p);
        }

        void put(String internal, byte[] bytes) {
            b.put(internal, bytes);
        }

        @Override
        protected Class<?> findClass(String n) throws ClassNotFoundException {
            byte[] x = b.get(n.replace('.', '/'));
            if (x == null) {
                throw new ClassNotFoundException(n);
            }
            return defineClass(n, x, 0, x.length);
        }

        @Override
        public java.io.InputStream getResourceAsStream(String r) {
            byte[] x = r.endsWith(".class") ? b.get(r.substring(0, r.length() - 6)) : null;
            return x != null ? new java.io.ByteArrayInputStream(x) : super.getResourceAsStream(r);
        }
    }

    /** Crafted classes (ASM): R3's R4 bridge and R5 private children, R4 finding 10's pre-Java-9 name() writers. */
    static final class Crafted {
        static final String SPI = "net/neoforged/neoforgespi/transformation/ClassProcessor";
        static final String CTX = "(Lnet/neoforged/neoforgespi/transformation/ClassProcessor$SelectionContext;)Z";
        static final String PN = "net/neoforged/neoforgespi/transformation/ProcessorName";

        static byte[] child(String name, String parent, boolean bridge) {
            org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
            cw.visit(org.objectweb.asm.Opcodes.V17, org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_SUPER,
                    name, null, parent, null);
            ctor(cw, parent);
            int access = bridge ? org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_BRIDGE
                    | org.objectweb.asm.Opcodes.ACC_SYNTHETIC : org.objectweb.asm.Opcodes.ACC_PRIVATE;
            org.objectweb.asm.MethodVisitor mv = cw.visitMethod(access, "handlesClass", CTX, null, null);
            mv.visitCode();
            if (bridge) {
                mv.visitFieldInsn(org.objectweb.asm.Opcodes.GETSTATIC, "r3/R3Cases", "FLAG", "Z");
            } else {
                mv.visitInsn(org.objectweb.asm.Opcodes.ICONST_0);
            }
            mv.visitInsn(org.objectweb.asm.Opcodes.IRETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            cw.visitEnd();
            return cw.toByteArray();
        }

        static void ctor(org.objectweb.asm.ClassWriter cw, String parent) {
            org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
            mv.visitCode();
            mv.visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, 0);
            mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, parent, "<init>", "()V", false);
            mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }

        /** Version 52: name() is getstatic N; areturn, but a public static method rewrites the static final N. */
        static byte[] oldNameWriter(String name) {
            return oldName(name, true);
        }

        static byte[] oldNameOk(String name) {
            return oldName(name, false);
        }

        static byte[] oldName(String name, boolean writer) {
            int o = org.objectweb.asm.Opcodes.ACC_PUBLIC;
            org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
            cw.visit(org.objectweb.asm.Opcodes.V1_8, o | org.objectweb.asm.Opcodes.ACC_SUPER, name, null, "java/lang/Object",
                    new String[] {SPI});
            cw.visitField(org.objectweb.asm.Opcodes.ACC_STATIC | org.objectweb.asm.Opcodes.ACC_FINAL, "N", "L" + PN + ";", null,
                    null).visitEnd();
            ctor(cw, "java/lang/Object");
            org.objectweb.asm.MethodVisitor mv = cw.visitMethod(org.objectweb.asm.Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
            mv.visitCode();
            pn(mv, "r4", "old");
            mv.visitFieldInsn(org.objectweb.asm.Opcodes.PUTSTATIC, name, "N", "L" + PN + ";");
            mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            mv = cw.visitMethod(o, "name", "()L" + PN + ";", null, null);
            mv.visitCode();
            mv.visitFieldInsn(org.objectweb.asm.Opcodes.GETSTATIC, name, "N", "L" + PN + ";");
            mv.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            mv = cw.visitMethod(o, "handlesClass", CTX, null, null);
            mv.visitCode();
            mv.visitInsn(org.objectweb.asm.Opcodes.ICONST_0);
            mv.visitInsn(org.objectweb.asm.Opcodes.IRETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            mv = cw.visitMethod(o, "processClass",
                    "(Lnet/neoforged/neoforgespi/transformation/ClassProcessor$TransformationContext;)"
                            + "Lnet/neoforged/neoforgespi/transformation/ClassProcessor$ComputeFlags;", null, null);
            mv.visitCode();
            mv.visitInsn(org.objectweb.asm.Opcodes.ACONST_NULL);
            mv.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            if (writer) {
                mv = cw.visitMethod(o | org.objectweb.asm.Opcodes.ACC_STATIC, "rename", "()V", null, null);
                mv.visitCode();
                pn(mv, "r4", "renamed");
                mv.visitFieldInsn(org.objectweb.asm.Opcodes.PUTSTATIC, name, "N", "L" + PN + ";");
                mv.visitInsn(org.objectweb.asm.Opcodes.RETURN);
                mv.visitMaxs(0, 0);
                mv.visitEnd();
            }
            cw.visitEnd();
            return cw.toByteArray();
        }

        static void pn(org.objectweb.asm.MethodVisitor mv, String ns, String path) {
            mv.visitTypeInsn(org.objectweb.asm.Opcodes.NEW, PN);
            mv.visitInsn(org.objectweb.asm.Opcodes.DUP);
            mv.visitLdcInsn(ns);
            mv.visitLdcInsn(path);
            mv.visitMethodInsn(org.objectweb.asm.Opcodes.INVOKESPECIAL, PN, "<init>", "(Ljava/lang/String;Ljava/lang/String;)V", false);
        }
    }
}
