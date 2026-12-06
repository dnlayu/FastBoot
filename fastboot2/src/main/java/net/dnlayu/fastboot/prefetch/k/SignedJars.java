// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.k;

import java.io.InputStream;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.ZipFile;

/**
 * Signed-jar policy for Fabric path K.
 * <ul>
 *   <li>Fabric 1.21.x: every entry of a jar with signature files is left to the game (Ad7-K). Nothing is opened
 *       with verification and nothing is warmed. On 1.21.x the game jar is the remapped, unsigned one, so this is
 *       the whole rule there.</li>
 *   <li>Fabric 26.x: the same, except Mojang's client jar (the game provider's game jar, signed with
 *       {@code MOJANGCS.SF}). P reads it only through a JDK-verified handle that M0 warms at U8, after P started,
 *       and publishes through a volatile write; until then P defers that jar's entries.</li>
 * </ul>
 */
final class SignedJars {
    static final String MOJANG_SIGNATURE = "META-INF/MOJANGCS.SF";

    /** Knot index of Mojang's signed client jar, or -1 (1.21.x: the game jar is not signed). */
    final int mojangIndex;
    final Path mojangPath;
    private volatile JarFile verified;
    private volatile boolean failed;

    SignedJars(int mojangIndex, Path mojangPath) {
        this.mojangIndex = mojangIndex;
        this.mojangPath = mojangPath;
    }

    /** M0 (U6): the game jar is Mojang's signed jar when it carries MOJANGCS.SF. */
    static boolean isMojangSigned(Path gameJar) {
        try (JarFile jf = new JarFile(gameJar.toFile(), false, ZipFile.OPEN_READ, Runtime.version())) {
            return jf.getJarEntry(MOJANG_SIGNATURE) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * M0 at U8 (C17): open with verification and fully read one class entry ({@code initializeVerifier} processes
     * every signature block here, on M0), then publish. A failure excludes the jar for this launch.
     */
    void warm(String preferredEntry) {
        if (mojangIndex < 0) {
            return;
        }
        JarFile jf = null;
        try {
            jf = new JarFile(mojangPath.toFile(), true, ZipFile.OPEN_READ, Runtime.version());
            JarEntry e = preferredEntry == null ? null : jf.getJarEntry(preferredEntry);
            if (e == null) {
                e = firstClass(jf);
            }
            if (e != null) {
                try (InputStream in = jf.getInputStream(e)) {
                    in.readAllBytes();
                }
            }
            verified = jf;
        } catch (Exception | LinkageError e) {
            failed = true;
            if (jf != null) {
                try {
                    jf.close();
                } catch (Exception ignored) {
                    // the jar is excluded either way
                }
            }
        }
    }

    /** P: Mojang's entries wait for this. */
    boolean published() {
        return verified != null || failed;
    }

    boolean excluded() {
        return failed;
    }

    /** P: the verified handle (non-null once {@link #published()} and not failed). */
    JarFile handle() {
        return verified;
    }

    static JarEntry firstClass(JarFile j) {
        Enumeration<JarEntry> es = j.entries();
        while (es.hasMoreElements()) {
            JarEntry e = es.nextElement();
            if (e.getName().endsWith(".class") && !e.getName().startsWith("META-INF/")) {
                return e;
            }
        }
        return null;
    }

    void close() {
        JarFile jf = verified;
        if (jf != null) {
            try {
                jf.close();
            } catch (Exception ignored) {
                // nothing to do
            }
        }
    }
}
