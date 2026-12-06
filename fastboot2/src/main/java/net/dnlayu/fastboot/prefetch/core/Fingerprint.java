// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * v1 B1: the list belongs to one mod set. Fingerprint = SHA-256 of FastBoot's version, the path, the Java feature,
 * vendor and runtime version, and every jar the game loader reads in loader order: its file name, its size and its
 * <b>content id</b>. A different fingerprint means no replay and a record launch.
 *
 * <p>The content id replaces the file's modification time, so a mod that
 * rewrites a jar with the same contents at every start (CustomSkinLoader's {@code CustomSkinLoader-Common.jar}) no
 * longer forces a record launch every time. Content id = SHA-256 over the jar's entry table: for every entry, in the
 * jar's own order, its name, the CRC-32 of its contents and its size (the zip central directory; no entry data is
 * read, and entry timestamps are not part of it). It is cached in {@code <gameDir>/fastboot/prefetch-jars.txt} by
 * path, size and modification time, and computed only when those changed:
 * <ul>
 *   <li>same size and time as cached: the cached id (no jar is opened; the cost of the old fingerprint);</li>
 *   <li>same size, another time (a jar rewritten in place): computed now on M0 (one entry table, ~0.1-1 ms);</li>
 *   <li>new jar or another size: not computed on M0. The id is "unknown", the fingerprint can match no list, so this
 *       is a record launch anyway; the recorder's writer thread computes the ids after the startup load (off the
 *       critical path) and writes the list under the complete fingerprint, so the next launch replays.</li>
 * </ul>
 * The fingerprint is a freshness rule, not a safety one: P checks every class it defines at run time (admission, the
 * live jar's bytes through the loader's own reader), so a stale list costs gain, never correctness. Nothing in the
 * safety design reads a jar's modification time except {@link BuildIds}' verified-build cache (reviewed in
 * docs/evidence/prefetch-p3b/NOTES.md). M0 and FastBoot's writer threads only; never on P.
 */
public final class Fingerprint {
    public static final String CACHE_FILE = "prefetch-jars.txt";
    static final String VERSION = "fastboot-prefetch-2\n";

    private final String head;
    private final Path[] jars;
    private final long[] size;
    private final long[] mtime;
    /** Content ids; null = unknown (computed by {@link #completeIds} on a writer thread). */
    private final String[] id;
    private volatile boolean dirty;
    /** M0: ids computed now (rewritten jars). */
    public int computedOnM0;

    private Fingerprint(String head, List<Path> jars) {
        this.head = head;
        int n = jars.size();
        this.jars = jars.toArray(new Path[0]);
        this.size = new long[n];
        this.mtime = new long[n];
        this.id = new String[n];
    }

    /** M0: stats every jar, takes cached ids, computes the ids of jars rewritten in place. {@code dir} may be null. */
    public static Fingerprint take(String fastbootVersion, String pathKind, List<Path> jars, Path dir) {
        String head = ascii(fastbootVersion) + "\n" + pathKind + "\n" + Runtime.version().feature() + " "
                + ascii(System.getProperty("java.vendor", "")) + " " + ascii(System.getProperty("java.runtime.version", ""))
                + "\n";
        Fingerprint f = new Fingerprint(head, jars);
        Map<String, String[]> cache = readCache(dir);
        for (int i = 0; i < f.jars.length; i++) {
            Path p = f.jars[i];
            f.size[i] = -1;
            f.mtime[i] = -1;
            try {
                BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
                f.size[i] = a.size();
                f.mtime[i] = a.lastModifiedTime().toMillis();
            } catch (IOException | RuntimeException e) {
                continue; // a missing jar contributes its name only (and no id)
            }
            String[] c = cache.get(key(p));
            if (c == null || Long.parseLong(c[1]) != f.size[i]) {
                f.dirty = true;
                continue;
            }
            if (Long.parseLong(c[2]) == f.mtime[i]) {
                f.id[i] = c[0];
                continue;
            }
            f.id[i] = contentId(p);
            f.computedOnM0++;
            f.dirty = true;
        }
        return f;
    }

    /** The 32-hex-digit fingerprint of what is known now. */
    public String value() {
        Sha256 h = new Sha256();
        h.updateAscii(VERSION).updateAscii(head);
        for (int i = 0; i < jars.length; i++) {
            Path name = jars[i].getFileName();
            h.updateAscii(ascii(name == null ? jars[i].toString() : name.toString())).updateAscii(" ")
                    .updateAscii(Long.toString(size[i]));
            // an unknown id makes the jar's time part of the input instead: a fingerprint no complete one can equal
            h.updateAscii(id[i] != null ? " c " + id[i] : " u " + mtime[i]).updateAscii("\n");
        }
        byte[] d = h.digest();
        byte[] half = new byte[16];
        System.arraycopy(d, 0, half, 0, 16);
        return Sha256.hex(half);
    }

    /** True when every jar has a content id. */
    public boolean complete() {
        for (String s : id) {
            if (s == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * Writer thread, after the startup load: computes the ids M0 left unknown, only for jars whose size and time are
     * still the ones M0 saw (a jar changed since then keeps no id: the list then never matches, and the next launch
     * records again). True when the fingerprint is complete afterwards.
     */
    public boolean completeIds() {
        boolean all = true;
        for (int i = 0; i < jars.length; i++) {
            if (id[i] != null) {
                continue;
            }
            try {
                BasicFileAttributes a = Files.readAttributes(jars[i], BasicFileAttributes.class);
                if (a.size() == size[i] && a.lastModifiedTime().toMillis() == mtime[i] && size[i] >= 0) {
                    String s = contentId(jars[i]);
                    BasicFileAttributes b = Files.readAttributes(jars[i], BasicFileAttributes.class);
                    if (s != null && b.size() == size[i] && b.lastModifiedTime().toMillis() == mtime[i]) {
                        id[i] = s;
                        dirty = true;
                    }
                }
            } catch (IOException | RuntimeException e) {
                // stays unknown
            }
            all &= id[i] != null;
        }
        return all;
    }

    /** Writer threads: when an id was computed this launch, rewrites the cache with this launch's jars only. */
    public void saveCache(Path dir) {
        if (!dirty || dir == null) {
            return;
        }
        StringBuilder sb = new StringBuilder("# FastBoot prefetch: jar content ids (written by FastBoot; safe to delete)\n");
        for (int i = 0; i < jars.length; i++) {
            if (id[i] != null) {
                sb.append(id[i]).append('\t').append(size[i]).append('\t').append(mtime[i]).append('\t').append(key(jars[i]))
                        .append('\n');
            }
        }
        try {
            Files.createDirectories(dir);
            Path tmp = Files.createTempFile(dir, "prefetch-jars-", ".tmp");
            try {
                Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8));
                ListStore.moveAtomically(tmp, dir.resolve(CACHE_FILE));
                dirty = false;
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException | RuntimeException e) {
            // no cache: the next launch treats these jars as new (one more record launch)
        }
    }

    /**
     * SHA-256 over the jar's entry table (name, CRC-32 and size of every entry, in the jar's order), as 64 hex
     * digits; null when the file is not a readable zip.
     */
    public static String contentId(Path jar) {
        Sha256 h = new Sha256();
        byte[] rec = new byte[13];
        try (ZipFile z = new ZipFile(jar.toFile())) {
            Enumeration<? extends ZipEntry> es = z.entries();
            while (es.hasMoreElements()) {
                ZipEntry e = es.nextElement();
                long crc = e.getCrc();
                long sz = e.getSize();
                rec[0] = 0; // ends the name
                for (int k = 0; k < 4; k++) {
                    rec[1 + k] = (byte) (crc >>> (8 * k));
                }
                for (int k = 0; k < 8; k++) {
                    rec[5 + k] = (byte) (sz >>> (8 * k));
                }
                h.update(e.getName().getBytes(StandardCharsets.UTF_8)).update(rec);
            }
            return Sha256.hex(h.digest());
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    static String key(Path p) {
        return p.toAbsolutePath().normalize().toString();
    }

    /** path -> {id, size, mtime}; empty when absent or unreadable. */
    static Map<String, String[]> readCache(Path dir) {
        Map<String, String[]> m = new HashMap<String, String[]>();
        if (dir == null) {
            return m;
        }
        Path f = dir.resolve(CACHE_FILE);
        if (!Files.isRegularFile(f)) {
            return m;
        }
        try {
            for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                if (line.startsWith("#")) {
                    continue;
                }
                String[] parts = line.split("\t", 4);
                if (parts.length == 4 && parts[0].length() == 64) {
                    Long.parseLong(parts[1]);
                    Long.parseLong(parts[2]);
                    m.put(parts[3], new String[] {parts[0], parts[1], parts[2]});
                }
            }
        } catch (IOException | RuntimeException e) {
            m.clear();
        }
        return m;
    }

    /** Non-ASCII characters as \\uXXXX, so the digest input is plain bytes. */
    static String ascii(String s) {
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x80) {
                if (sb != null) {
                    sb.append(c);
                }
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(s.length() + 16).append(s, 0, i);
            }
            sb.append("\\u").append(Integer.toHexString(0x10000 | c).substring(1));
        }
        return sb == null ? s : sb.toString();
    }
}
