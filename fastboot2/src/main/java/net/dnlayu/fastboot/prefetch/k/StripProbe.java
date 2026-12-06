// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.k;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * U6 on K (P3b, G3 item 4): synthetic class files that take every branch of Fabric Loader's environment stripping
 * when M0 runs {@code FabricTransformer.transform} on them. They are never defined; the output is discarded.
 * <ul>
 *   <li>{@link #STRIP}: {@code @Environment(CLIENT)} on the class (EnvironmentStrippingData's class-level lambda),
 *       {@code @EnvironmentInterface(value = SERVER, itf = Runnable)} and {@code @EnvironmentInterfaces({...})} (the
 *       interface visitor and the array visitors), a {@code SERVER} field and a {@code CLIENT} field (the field lambda),
 *       a {@code SERVER} method and a {@code CLIENT} method (the method lambda), and a constructor that writes the
 *       stripped field (ClassStripper's field-instruction visitor, {@code ClassStripper$1}); stripping then runs
 *       ASM's {@code ClassWriter} over it;</li>
 *   <li>{@link #SERVER_ONLY}: {@code @Environment(SERVER)} on the class (the "strip the entire class" exception).</li>
 * </ul>
 * The game-class branch (a Minecraft name) needs none: Knot transformed {@code Main} itself before Main.main HEAD.
 * {@code @Environment} has class retention, so the annotations are {@code RuntimeInvisibleAnnotations}, as javac
 * writes them. Written byte by byte; M0 only.
 */
final class StripProbe {
    static final String STRIP = "net.dnlayu.fastboot.prefetch.probe.StripWarmUp";
    static final String SERVER_ONLY = "net.dnlayu.fastboot.prefetch.probe.ServerOnlyWarmUp";

    static final String ENV = "Lnet/fabricmc/api/Environment;";
    static final String ENV_ITF = "Lnet/fabricmc/api/EnvironmentInterface;";
    static final String ENV_ITFS = "Lnet/fabricmc/api/EnvironmentInterfaces;";
    static final String ENV_TYPE = "Lnet/fabricmc/api/EnvType;";

    private StripProbe() {
    }

    /** The class file for one of the two names. */
    static byte[] bytes(String name) {
        try {
            return new Writer(name.replace('.', '/')).write(name.equals(STRIP) ? 0 : 1);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A minimal constant pool and class writer. */
    static final class Writer {
        final String self;
        final ByteArrayOutputStream cpBytes = new ByteArrayOutputStream();
        final DataOutputStream cp = new DataOutputStream(cpBytes);
        final Map<String, Integer> pool = new HashMap<String, Integer>();
        int next = 1;

        Writer(String self) {
            this.self = self;
        }

        int utf(String s) throws IOException {
            Integer i = pool.get("U" + s);
            if (i != null) {
                return i.intValue();
            }
            cp.writeByte(1);
            cp.writeUTF(s);
            pool.put("U" + s, Integer.valueOf(next));
            return next++;
        }

        int cls(String internal) throws IOException {
            Integer i = pool.get("C" + internal);
            if (i != null) {
                return i.intValue();
            }
            int n = utf(internal);
            cp.writeByte(7);
            cp.writeShort(n);
            pool.put("C" + internal, Integer.valueOf(next));
            return next++;
        }

        int nameAndType(String name, String desc) throws IOException {
            int n = utf(name);
            int d = utf(desc);
            cp.writeByte(12);
            cp.writeShort(n);
            cp.writeShort(d);
            return next++;
        }

        int ref(int tag, String owner, String name, String desc) throws IOException {
            int c = cls(owner);
            int nt = nameAndType(name, desc);
            cp.writeByte(tag);
            cp.writeShort(c);
            cp.writeShort(nt);
            return next++;
        }

        /** {@code @Environment(<env>)}. */
        byte[] env(String env) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(b);
            d.writeShort(utf(ENV));
            d.writeShort(1);
            d.writeShort(utf("value"));
            d.writeByte('e');
            d.writeShort(utf(ENV_TYPE));
            d.writeShort(utf(env));
            return b.toByteArray();
        }

        /** {@code @EnvironmentInterface(value = SERVER, itf = Runnable.class)}. */
        byte[] envItf() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(b);
            d.writeShort(utf(ENV_ITF));
            d.writeShort(2);
            d.writeShort(utf("value"));
            d.writeByte('e');
            d.writeShort(utf(ENV_TYPE));
            d.writeShort(utf("SERVER"));
            d.writeShort(utf("itf"));
            d.writeByte('c');
            d.writeShort(utf("Ljava/lang/Runnable;"));
            return b.toByteArray();
        }

        /** {@code @EnvironmentInterfaces({@EnvironmentInterface(...)})}. */
        byte[] envItfs() throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(b);
            d.writeShort(utf(ENV_ITFS));
            d.writeShort(1);
            d.writeShort(utf("value"));
            d.writeByte('[');
            d.writeShort(1);
            d.writeByte('@');
            d.write(envItf());
            return b.toByteArray();
        }

        /** A RuntimeInvisibleAnnotations attribute holding {@code annotations}. */
        void annotations(DataOutputStream d, byte[]... annotations) throws IOException {
            int len = 2;
            for (byte[] a : annotations) {
                len += a.length;
            }
            d.writeShort(utf("RuntimeInvisibleAnnotations"));
            d.writeInt(len);
            d.writeShort(annotations.length);
            for (byte[] a : annotations) {
                d.write(a);
            }
        }

        /** A method with an annotation (or none) and the given code. */
        void method(DataOutputStream d, String name, byte[] annotation, int maxStack, byte[] code) throws IOException {
            d.writeShort(0x0001);
            d.writeShort(utf(name));
            d.writeShort(utf("()V"));
            d.writeShort(annotation == null ? 1 : 2);
            d.writeShort(utf("Code"));
            d.writeInt(12 + code.length);
            d.writeShort(maxStack);
            d.writeShort(1);
            d.writeInt(code.length);
            d.write(code);
            d.writeShort(0);
            d.writeShort(0);
            if (annotation != null) {
                annotations(d, annotation);
            }
        }

        byte[] write(int kind) throws IOException {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(body);
            int thisClass = cls(self);
            int superClass = cls("java/lang/Object");
            int objectInit = ref(10, "java/lang/Object", "<init>", "()V");
            d.writeShort(0x0021);
            d.writeShort(thisClass);
            d.writeShort(superClass);
            if (kind == 0) {
                int fieldF = ref(9, self, "f", "I");
                d.writeShort(1);
                d.writeShort(cls("java/lang/Runnable"));
                d.writeShort(2); // fields f (SERVER) and g (CLIENT)
                for (String[] f : new String[][] {{"f", "SERVER"}, {"g", "CLIENT"}}) {
                    d.writeShort(0x0001);
                    d.writeShort(utf(f[0]));
                    d.writeShort(utf("I"));
                    d.writeShort(1);
                    annotations(d, env(f[1]));
                }
                d.writeShort(3); // <init> (writes f), run (SERVER), m (CLIENT)
                method(d, "<init>", null, 2, new byte[] {
                        0x2a, (byte) 0xb7, (byte) (objectInit >> 8), (byte) objectInit, // aload_0; invokespecial Object.<init>
                        0x2a, 0x04, (byte) 0xb5, (byte) (fieldF >> 8), (byte) fieldF,  // aload_0; iconst_1; putfield f
                        (byte) 0xb1});                                                  // return
                method(d, "run", env("SERVER"), 0, new byte[] {(byte) 0xb1});
                method(d, "m", env("CLIENT"), 0, new byte[] {(byte) 0xb1});
                d.writeShort(1);
                annotations(d, env("CLIENT"), envItf(), envItfs());
            } else {
                d.writeShort(0);
                d.writeShort(0);
                d.writeShort(1);
                method(d, "<init>", null, 1, new byte[] {
                        0x2a, (byte) 0xb7, (byte) (objectInit >> 8), (byte) objectInit, (byte) 0xb1});
                d.writeShort(1);
                annotations(d, env("SERVER"));
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream o = new DataOutputStream(out);
            o.writeInt(0xCAFEBABE);
            o.writeShort(0);
            o.writeShort(52);
            o.writeShort(next);
            o.write(cpBytes.toByteArray());
            o.write(body.toByteArray());
            return out.toByteArray();
        }
    }
}
