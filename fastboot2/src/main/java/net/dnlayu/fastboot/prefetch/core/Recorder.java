// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedClassLoader;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * Record launches (v2 §8, P2-PLAN §2): the first launch after a fingerprint change, every
 * {@code prefetch_record_every}th launch, and the launch after a replay that found most of the list gone. No prefetch
 * runs on a record launch. An in-process JFR recording of {@code jdk.ClassDefine} with stack traces runs from
 * {@code Main} HEAD to the startup reload done; then a daemon thread keeps the names that pass every filter:
 * defined by the game loader, the loader's own define frame on the stack (A8), not hidden, not a Mixin/MixinExtras
 * synthetic name (Ad4), not FastBoot's own or a known harness agent's, not {@code java.*}. M0 and the writer thread
 * only; never on P (not on the static P-closure).
 */
public final class Recorder {
    static final String EVENT = "jdk.ClassDefine";
    static final String[] EXCLUDED_PREFIXES = {"net.dnlayu.fastboot.", "net.dnlayu.fbprobe.", "net.dnlayu.fbval.",
            "net.dnlayu.benchagent.", "fboracle.", "java."};

    private final Adapter adapter;
    private final Path dir;
    private final Fingerprint modSet;
    private final String fastbootVersion;
    private final long mainHeadNanos;
    private Recording recording;
    /** Set by the writer thread: null while running, else the outcome for DEBUG. */
    public volatile String result;
    public volatile int written = -1;

    public Recorder(Adapter adapter, Path dir, Fingerprint modSet, String fastbootVersion, long mainHeadNanos) {
        this.adapter = adapter;
        this.dir = dir;
        this.modSet = modSet;
        this.fastbootVersion = fastbootVersion;
        this.mainHeadNanos = mainHeadNanos;
    }

    /** M0 at U0: start the recording. Null, or a refusal (no JFR in this runtime, or it failed to start). */
    public Refusal start() {
        try {
            Recording r = new Recording();
            r.setName("FastBoot prefetch record");
            r.enable(EVENT).withStackTrace();
            r.setToDisk(true);
            r.start();
            recording = r;
            return null;
        } catch (RuntimeException | LinkageError e) {
            return Refusal.of(Refusal.Kind.RECORDER, e.getClass().getSimpleName(), "recorder: " + e);
        }
    }

    /** Render thread at the startup reload done: stop at this instant; filter and write on a daemon thread. */
    public void finish(long reloadDoneNanos) {
        Thread t = new Thread(new Writer(this, Instant.now(), (reloadDoneNanos - mainHeadNanos) / 1_000_000L),
                "FastBoot prefetch recorder");
        t.setDaemon(true);
        t.start();
    }

    static final class Writer implements Runnable {
        final Recorder r;
        final Instant until;
        final long reloadDoneMillis;

        Writer(Recorder r, Instant until, long reloadDoneMillis) {
            this.r = r;
            this.until = until;
            this.reloadDoneMillis = reloadDoneMillis;
        }

        @Override
        public void run() {
            try {
                r.written = r.write(until, reloadDoneMillis);
                r.result = "wrote " + r.written + " classes";
            } catch (Throwable t) {
                r.result = "failed: " + t;
            }
        }
    }

    static final class ByStart implements Comparator<RecordedEvent> {
        @Override
        public int compare(RecordedEvent a, RecordedEvent b) {
            return a.getStartTime().compareTo(b.getStartTime());
        }
    }

    int write(Instant until, long reloadDoneMillis) throws Exception {
        Recording rec = recording;
        rec.stop();
        Path tmp = Files.createTempFile("fastboot-prefetch-", ".jfr");
        List<RecordedEvent> events;
        try {
            rec.dump(tmp);
            rec.close();
            events = RecordingFile.readAllEvents(tmp);
        } finally {
            Files.deleteIfExists(tmp);
        }
        events.sort(new ByStart());
        String loaderName = adapter.gameLoaderClassName();
        LinkedHashSet<String> names = new LinkedHashSet<String>();
        List<String> frames = new ArrayList<String>();
        for (RecordedEvent e : events) {
            if (!EVENT.equals(e.getEventType().getName()) || e.getStartTime().isAfter(until)) {
                continue;
            }
            RecordedClass c = e.getClass("definedClass");
            RecordedClassLoader l = e.getValue("definingClassLoader");
            if (c == null || l == null || l.getType() == null || !loaderName.equals(l.getType().getName())) {
                continue;
            }
            String n = c.getName();
            if (!keep(n)) {
                continue;
            }
            frames.clear();
            RecordedStackTrace st = e.getStackTrace();
            if (st != null) {
                for (RecordedFrame f : st.getFrames()) {
                    if (f.getMethod() != null && f.getMethod().getType() != null) {
                        frames.add(f.getMethod().getType().getName() + "." + f.getMethod().getName());
                    }
                }
            }
            if (adapter.isOwnDefine(frames)) {
                names.add(n);
            }
        }
        // P3b: the jar content ids M0 did not compute (new or resized jars), off the critical path; the list is filed
        // under the complete fingerprint, which is what the next launch computes from the cache
        modSet.completeIds();
        modSet.saveCache(dir);
        String fingerprint = modSet.value();
        ListStore s = new ListStore();
        s.fingerprint = fingerprint;
        s.fastbootVersion = fastbootVersion;
        s.feature = Runtime.version().feature();
        s.pathKind = adapter.kind();
        s.reloadDoneMillis = reloadDoneMillis;
        int n = names.size();
        s.names = names.toArray(new String[0]);
        s.loaderKinds = new byte[n];
        s.jarIndex = new short[n];
        s.flags = new byte[n];
        for (int i = 0; i < n; i++) {
            s.jarIndex[i] = (short) Math.max(-1, Math.min(Short.MAX_VALUE, adapter.recordedJarIndex(s.names[i])));
            s.flags[i] = (byte) (adapter.recordedSigned(s.names[i]) ? 1 : 0);
        }
        s.write(dir);
        ListStore.prune(dir, fingerprint);
        ListStore.State st = new ListStore.State();
        st.fingerprint = fingerprint;
        ListStore.writeState(dir, st);
        return n;
    }

    /** The name filters of v2 §8 (hidden, Ad4 synthetic, FastBoot and harness classes, java.*). */
    public static boolean keep(String n) {
        if (n.indexOf('/') >= 0 || n.indexOf('+') >= 0 || MixinReplica.isSynthetic(n)) {
            return false;
        }
        for (String p : EXCLUDED_PREFIXES) {
            if (n.startsWith(p)) {
                return false;
            }
        }
        return true;
    }
}
