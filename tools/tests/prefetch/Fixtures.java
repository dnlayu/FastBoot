// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package fbtest;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Test fixtures: minimal class files and jars, written byte by byte (no ASM needed). */
public final class Fixtures {
    private Fixtures() {
    }

    /** {@code public [abstract] class name extends superName implements interfaces { public static int <field>; ... }} */
    public static byte[] classBytes(String name, String superName, String[] interfaces, int major, String... fields) {
        try {
            List<Object[]> pool = new ArrayList<>();
            Map<String, Integer> utf = new LinkedHashMap<>();
            ByteArrayOutputStream cpBytes = new ByteArrayOutputStream();
            DataOutputStream cp = new DataOutputStream(cpBytes);
            int[] next = {1};
            java.util.function.Function<String, Integer> u = s -> utf.computeIfAbsent(s, k -> {
                try {
                    cp.writeByte(1);
                    cp.writeUTF(k);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
                return next[0]++;
            });
            java.util.function.Function<String, Integer> c = s -> {
                int nameIndex = u.apply(s.replace('.', '/'));
                try {
                    cp.writeByte(7);
                    cp.writeShort(nameIndex);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
                return next[0]++;
            };
            int thisClass = c.apply(name);
            int superClass = c.apply(superName);
            int[] ifaces = new int[interfaces.length];
            for (int i = 0; i < interfaces.length; i++) {
                ifaces[i] = c.apply(interfaces[i]);
            }
            int[][] fieldIdx = new int[fields.length][];
            for (int i = 0; i < fields.length; i++) {
                fieldIdx[i] = new int[] {u.apply(fields[i]), u.apply("I")};
            }
            pool.clear();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            DataOutputStream d = new DataOutputStream(out);
            d.writeInt(0xCAFEBABE);
            d.writeShort(0);
            d.writeShort(major);
            d.writeShort(next[0]);
            d.write(cpBytes.toByteArray());
            d.writeShort(0x0021);
            d.writeShort(thisClass);
            d.writeShort(superClass);
            d.writeShort(ifaces.length);
            for (int i : ifaces) {
                d.writeShort(i);
            }
            d.writeShort(fields.length);
            for (int[] f : fieldIdx) {
                d.writeShort(0x0009);
                d.writeShort(f[0]);
                d.writeShort(f[1]);
                d.writeShort(0);
            }
            d.writeShort(0); // methods
            d.writeShort(0); // attributes
            return out.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public static byte[] classBytes(String name, String superName, String... interfaces) {
        return classBytes(name, superName, interfaces, 65);
    }

    /** A jar from entry name -> bytes (insertion order); {@code manifest} (raw text) first when not null. */
    public static Path jar(Path file, String manifest, Map<String, byte[]> entries) throws IOException {
        Files.createDirectories(file.getParent());
        try (OutputStream os = Files.newOutputStream(file); ZipOutputStream z = new ZipOutputStream(os)) {
            if (manifest != null) {
                z.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
                z.write(manifest.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                z.closeEntry();
            }
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue());
                z.closeEntry();
            }
        }
        return file;
    }

    /**
     * P3b (G3): a bulk fixture, {@code packages} packages {@code prefix.p<i>} with {@code B} and {@code C extends B
     * implements IntSupplier} each, so P's loop invokes every handle well over 127 times (HotSpot's customisation
     * threshold) and defines a package per pair. Entry name -> bytes.
     */
    public static Map<String, byte[]> bulk(String prefix, int packages) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        for (int i = 0; i < packages; i++) {
            String p = prefix + ".p" + i;
            m.put(p.replace('.', '/') + "/B.class", classBytes(p + ".B", "java.lang.Object"));
            m.put(p.replace('.', '/') + "/C.class", classBytes(p + ".C", p + ".B", new String[] {"java.util.function.IntSupplier"}, 65));
        }
        return m;
    }

    /** The bulk fixture's list entries (each package's C, whose supertype B P defines first). */
    public static List<String> bulkNames(String prefix, int packages) {
        List<String> l = new ArrayList<>();
        for (int i = 0; i < packages; i++) {
            l.add(prefix + ".p" + i + ".C");
        }
        return l;
    }

    /** Every class of the bulk fixture. */
    public static List<String> bulkClasses(String prefix, int packages) {
        List<String> l = new ArrayList<>();
        for (int i = 0; i < packages; i++) {
            l.add(prefix + ".p" + i + ".B");
            l.add(prefix + ".p" + i + ".C");
        }
        return l;
    }

    public static Map<String, byte[]> classes(String... nameSuperPairs) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        for (int i = 0; i < nameSuperPairs.length; i += 2) {
            String n = nameSuperPairs[i];
            m.put(n.replace('.', '/') + ".class", classBytes(n, nameSuperPairs[i + 1]));
        }
        return m;
    }
}
