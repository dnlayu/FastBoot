// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.invoke.MethodHandles;

/**
 * The {@code --add-opens} helper route (design §6.1). NeoForge's launcher passes
 * {@code --add-opens java.base/java.lang.invoke=ALL-UNNAMED} on every CP line, and FML itself needs it
 * ({@code ModuleClassLoader}'s static initialiser reads {@code IMPL_LOOKUP} the same way and doesn't catch a
 * failure). FastBoot runs in a named module there, so it defines a tiny helper class into a fresh loader with a null
 * parent (its own unnamed module, which the option opens {@code java.lang.invoke} to) and asks it for the JDK's trusted
 * lookup. Fail-closed: when the package is not open to that module, the route refuses before defining anything.
 * Path ML uses the same route as the first rung of its ladder ({@code ml/RouteLadder}, design §7.2.1 rung 1).
 *
 * <p>The helper's bytes are assembled here (version 52, no branches, so no stack map), equivalent to:
 * <pre>
 *   public final class ImplLookupHelper {
 *       public static Object get() throws Exception {
 *           Field f = MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
 *           f.setAccessible(true);
 *           return f.get(null);
 *       }
 *   }
 * </pre>
 */
public final class Helper {
    static final String NAME = "net.dnlayu.fastboot.prefetch.priv.ImplLookupHelper";

    private Helper() {
    }

    /** A fresh loader with a null parent: its own unnamed module. */
    static final class Fresh extends ClassLoader {
        Fresh() {
            super(null);
        }

        Class<?> define(String n, byte[] b) {
            return defineClass(n, b, 0, b.length);
        }
    }

    /** The trusted lookup, or null when {@code java.lang.invoke} is not open to unnamed modules (refuse). */
    public static MethodHandles.Lookup trustedLookup() throws Exception {
        Fresh fresh = new Fresh();
        Module u = fresh.getUnnamedModule();
        if (!MethodHandles.Lookup.class.getModule().isOpen("java.lang.invoke", u)) {
            return null;
        }
        Class<?> h = fresh.define(NAME, bytes());
        Object l = h.getMethod("get").invoke(null);
        return l instanceof MethodHandles.Lookup ? (MethodHandles.Lookup) l : null;
    }

    static byte[] bytes() throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(512);
        DataOutputStream o = new DataOutputStream(bos);
        o.writeInt(0xCAFEBABE);
        o.writeShort(0);
        o.writeShort(52);
        o.writeShort(27); // constant pool count
        utf(o, NAME.replace('.', '/'));                  // 1
        cls(o, 1);                                        // 2
        utf(o, "java/lang/Object");                       // 3
        cls(o, 3);                                        // 4
        utf(o, "java/lang/invoke/MethodHandles$Lookup");  // 5
        cls(o, 5);                                        // 6
        utf(o, "IMPL_LOOKUP");                            // 7
        o.writeByte(8);                                   // 8 String #7
        o.writeShort(7);
        utf(o, "java/lang/Class");                        // 9
        cls(o, 9);                                        // 10
        utf(o, "getDeclaredField");                       // 11
        utf(o, "(Ljava/lang/String;)Ljava/lang/reflect/Field;"); // 12
        nat(o, 11, 12);                                   // 13
        ref(o, 10, 13);                                   // 14 Class.getDeclaredField
        utf(o, "java/lang/reflect/Field");                // 15
        cls(o, 15);                                       // 16
        utf(o, "setAccessible");                          // 17
        utf(o, "(Z)V");                                   // 18
        nat(o, 17, 18);                                   // 19
        ref(o, 16, 19);                                   // 20 Field.setAccessible
        utf(o, "get");                                    // 21
        utf(o, "(Ljava/lang/Object;)Ljava/lang/Object;"); // 22
        nat(o, 21, 22);                                   // 23
        ref(o, 16, 23);                                   // 24 Field.get
        utf(o, "()Ljava/lang/Object;");                   // 25
        utf(o, "Code");                                   // 26
        o.writeShort(0x0031);                             // public final super
        o.writeShort(2);
        o.writeShort(4);
        o.writeShort(0);                                  // interfaces
        o.writeShort(0);                                  // fields
        o.writeShort(1);                                  // methods
        o.writeShort(0x0009);                             // public static
        o.writeShort(21);                                 // "get"
        o.writeShort(25);
        o.writeShort(1);                                  // attributes: Code
        byte[] code = {
            0x12, 6,                    // ldc Lookup.class
            0x12, 8,                    // ldc "IMPL_LOOKUP"
            (byte) 0xb6, 0, 14,         // invokevirtual Class.getDeclaredField
            0x4b,                       // astore_0
            0x2a,                       // aload_0
            0x04,                       // iconst_1
            (byte) 0xb6, 0, 20,         // invokevirtual Field.setAccessible
            0x2a,                       // aload_0
            0x01,                       // aconst_null
            (byte) 0xb6, 0, 24,         // invokevirtual Field.get
            (byte) 0xb0                 // areturn
        };
        o.writeShort(26);
        o.writeInt(2 + 2 + 4 + code.length + 2 + 2);
        o.writeShort(2);                                  // max_stack
        o.writeShort(1);                                  // max_locals
        o.writeInt(code.length);
        o.write(code);
        o.writeShort(0);                                  // exception table
        o.writeShort(0);                                  // code attributes
        o.writeShort(0);                                  // class attributes
        o.flush();
        return bos.toByteArray();
    }

    private static void utf(DataOutputStream o, String s) throws IOException {
        o.writeByte(1);
        o.writeUTF(s);
    }

    private static void cls(DataOutputStream o, int nameIndex) throws IOException {
        o.writeByte(7);
        o.writeShort(nameIndex);
    }

    private static void nat(DataOutputStream o, int name, int desc) throws IOException {
        o.writeByte(12);
        o.writeShort(name);
        o.writeShort(desc);
    }

    private static void ref(DataOutputStream o, int cls, int nat) throws IOException {
        o.writeByte(10);
        o.writeShort(cls);
        o.writeShort(nat);
    }
}
