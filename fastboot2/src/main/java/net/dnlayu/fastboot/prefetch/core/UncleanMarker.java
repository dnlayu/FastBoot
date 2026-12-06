// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * v1 B8, the unclean-start fallback (not deadlock protection, which is by construction): {@code prefetch.running} is
 * written when P starts and deleted when the startup load finishes. Two launches in a row that left it behind with
 * the same fingerprint (a crash or a kill before the load finished) turn prefetch off for that fingerprint until the
 * mod set changes, or until the player deletes the file.
 */
public final class UncleanMarker {
    public static final String FILE = "prefetch.running";
    public static final int LIMIT = 2;

    private UncleanMarker() {
    }

    /** How many launches in a row with this fingerprint left the marker behind (0 if none or another fingerprint). */
    public static int streak(Path dir, String fingerprint) {
        Path f = dir.resolve(FILE);
        try {
            if (!Files.isRegularFile(f)) {
                return 0;
            }
            List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
            if (lines.size() < 2 || !lines.get(0).trim().equals(fingerprint)) {
                return 0;
            }
            return Integer.parseInt(lines.get(1).trim());
        } catch (IOException | RuntimeException e) {
            return 0;
        }
    }

    /** M0, right before P starts: this launch is the {@code streak}-th unclean one unless it finishes. */
    public static void write(Path dir, String fingerprint, int streak) {
        try {
            Files.createDirectories(dir);
            Files.write(dir.resolve(FILE), (fingerprint + "\n" + streak + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException e) {
            // without the marker the fallback is off for this launch; prefetch itself is unaffected
        }
    }

    /** The startup load finished. */
    public static void clear(Path dir) {
        try {
            Files.deleteIfExists(dir.resolve(FILE));
        } catch (IOException | RuntimeException e) {
            // next launch counts one unclean start; harmless
        }
    }
}
