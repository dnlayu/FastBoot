// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

/**
 * The recorded list (P2-PLAN §2, v2 §8): {@code <gameDir>/fastboot/prefetch-<fingerprint>.list}, DEFLATE-compressed:
 * <pre>
 *   int    magic 'FBPL', int format
 *   UTF    fingerprint, UTF FastBoot version, int JDK feature, UTF path kind
 *   long   reload-done time of the record launch, ms after Main HEAD (-1 unknown): scales the time cap
 *   int    entry count, then per entry: UTF binary name, byte loader kind (0 = the game loader),
 *          short K jar index (-1 unknown), byte flags (bit 0: from a signed jar)
 * </pre>
 * Written atomically (temporary file, then move). Also the small per-mod-set state file ({@code prefetch.state}):
 * launches since the record and whether the last replay found most of the list gone (the re-record rules).
 */
public final class ListStore {
    static final int MAGIC = 0x4642504C;
    static final int FORMAT = 1;
    public static final String STATE_FILE = "prefetch.state";

    public String fingerprint;
    public String fastbootVersion;
    public int feature;
    public String pathKind;
    public long reloadDoneMillis = -1;
    public String[] names = new String[0];
    public byte[] loaderKinds = new byte[0];
    public short[] jarIndex = new short[0];
    public byte[] flags = new byte[0];

    public static Path listFile(Path dir, String fingerprint) {
        return dir.resolve("prefetch-" + fingerprint + ".list");
    }

    /** The list for this fingerprint, or null when absent, unreadable or for another mod set/JDK/path. */
    public static ListStore read(Path dir, String fingerprint, String pathKind) {
        Path f = listFile(dir, fingerprint);
        if (!Files.isRegularFile(f)) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new InflaterInputStream(Files.newInputStream(f))))) {
            if (in.readInt() != MAGIC || in.readInt() != FORMAT) {
                return null;
            }
            ListStore s = new ListStore();
            s.fingerprint = in.readUTF();
            s.fastbootVersion = in.readUTF();
            s.feature = in.readInt();
            s.pathKind = in.readUTF();
            s.reloadDoneMillis = in.readLong();
            if (!fingerprint.equals(s.fingerprint) || !pathKind.equals(s.pathKind)
                    || s.feature != Runtime.version().feature()) {
                return null;
            }
            int n = in.readInt();
            if (n < 0 || n > 2_000_000) {
                return null;
            }
            s.names = new String[n];
            s.loaderKinds = new byte[n];
            s.jarIndex = new short[n];
            s.flags = new byte[n];
            for (int i = 0; i < n; i++) {
                s.names[i] = in.readUTF();
                s.loaderKinds[i] = in.readByte();
                s.jarIndex[i] = in.readShort();
                s.flags[i] = in.readByte();
            }
            return s;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    public void write(Path dir) throws IOException {
        Files.createDirectories(dir);
        Path target = listFile(dir, fingerprint);
        Path tmp = Files.createTempFile(dir, "prefetch-", ".tmp");
        try {
            try (OutputStream raw = Files.newOutputStream(tmp);
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new DeflaterOutputStream(raw)))) {
                out.writeInt(MAGIC);
                out.writeInt(FORMAT);
                out.writeUTF(fingerprint);
                out.writeUTF(fastbootVersion);
                out.writeInt(feature);
                out.writeUTF(pathKind);
                out.writeLong(reloadDoneMillis);
                out.writeInt(names.length);
                for (int i = 0; i < names.length; i++) {
                    out.writeUTF(names[i]);
                    out.writeByte(loaderKinds[i]);
                    out.writeShort(jarIndex[i]);
                    out.writeByte(flags[i]);
                }
            }
            moveAtomically(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    static void moveAtomically(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ------------------------------------------------------------------ per-mod-set state

    /** Launches since the record and the stale flag, for the fingerprint in the state file. */
    public static final class State {
        public String fingerprint = "";
        public int launchesSinceRecord;
        public boolean staleLastReplay;

        /** The re-record rules (v2 §8): every Nth launch (0 = never by count) and after a mostly-stale replay. */
        public boolean recordDue(String fp, int recordEvery) {
            if (!fp.equals(fingerprint)) {
                return false; // a fresh list for this fingerprint was just written or none exists
            }
            return staleLastReplay || recordEvery > 0 && launchesSinceRecord + 1 >= recordEvery;
        }
    }

    public static State readState(Path dir) {
        State s = new State();
        Path f = dir.resolve(STATE_FILE);
        if (!Files.isRegularFile(f)) {
            return s;
        }
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
            p.load(r);
            s.fingerprint = p.getProperty("fingerprint", "");
            s.launchesSinceRecord = Integer.parseInt(p.getProperty("launches_since_record", "0").trim());
            s.staleLastReplay = Boolean.parseBoolean(p.getProperty("stale_last_replay", "false").trim());
        } catch (IOException | RuntimeException e) {
            return new State();
        }
        return s;
    }

    public static void writeState(Path dir, State s) throws IOException {
        Files.createDirectories(dir);
        Properties p = new Properties();
        p.setProperty("fingerprint", s.fingerprint);
        p.setProperty("launches_since_record", Integer.toString(s.launchesSinceRecord));
        p.setProperty("stale_last_replay", Boolean.toString(s.staleLastReplay));
        Path tmp = Files.createTempFile(dir, "prefetch-state-", ".tmp");
        try {
            try (Writer w = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                p.store(w, "FastBoot prefetch state (written by FastBoot; safe to delete)");
            }
            moveAtomically(tmp, dir.resolve(STATE_FILE));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Lists of other fingerprints are dead weight after a mod change: keep at most the newest few. */
    public static void prune(Path dir, String keepFingerprint) {
        try (java.nio.file.DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "prefetch-*.list")) {
            for (Path p : ds) {
                if (!p.getFileName().toString().equals("prefetch-" + keepFingerprint + ".list")) {
                    Files.deleteIfExists(p);
                }
            }
        } catch (IOException | RuntimeException e) {
            // housekeeping only
        }
    }

}
