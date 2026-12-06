// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P's counters (design §3.6). Written by P with atomics only; read on the render thread for the self-check clause and
 * on the writer thread for the re-record rule.
 */
public final class Stats {
    // Skip reasons (admission and phase A). Index into SKIP_NAMES.
    public static final int SKIP_SYNTHETIC = 1;
    public static final int SKIP_MIXIN = 2;
    public static final int SKIP_NEST_HOST = 3;
    public static final int SKIP_NOT_IN_LOADER = 4;
    public static final int SKIP_MULTI_RELEASE = 5;
    public static final int SKIP_TRANSFORM = 6;
    public static final int SKIP_SIGNED = 7;
    public static final int SKIP_EVENT = 8;
    public static final int SKIP_ONLY_IN = 9;
    public static final int SKIP_AD11 = 10;
    public static final int SKIP_AD12 = 11;
    public static final int SKIP_NO_BYTES = 12;
    public static final int SKIP_UNPARSABLE = 13;
    public static final int SKIP_INVALID = 14;
    public static final int SKIP_DEPTH = 15;
    public static final int SKIP_JAVA = 16;
    public static final int SKIP_OTHER = 17;
    static final String[] SKIP_NAMES = {"", "synthetic", "mixin", "nest-host", "not-in-loader", "multi-release",
            "transform", "signed", "jfr-event", "only-in", "ad11", "ad12", "no-bytes", "unparsable", "invalid", "depth",
            "java", "other"};

    public final AtomicIntegerArray skips = new AtomicIntegerArray(SKIP_NAMES.length);
    public final AtomicLong defined = new AtomicLong();
    /** U4 (dry run only): the time {@link Adapter#prewarm} took on M0. */
    public volatile long prewarmNanos;
    public final AtomicLong alreadyLoaded = new AtomicLong();
    public final AtomicLong deferrals = new AtomicLong();
    public final AtomicLong released = new AtomicLong();
    public final AtomicLong initiated = new AtomicLong();
    public final AtomicLong superFirst = new AtomicLong();
    public final AtomicLong errors = new AtomicLong();
    public final AtomicLong admitted = new AtomicLong();
    /** First error, for DEBUG only (class name of the throwable and the entry). */
    public volatile String firstError;
    /** M0 set-up time per step, microseconds (U0..U8), written on M0 before P starts. */
    public final long[] setUpMicros = new long[9];

    public void skip(int reason) {
        skips.incrementAndGet(reason);
    }

    public int skipped() {
        int n = 0;
        for (int i = 1; i < skips.length(); i++) {
            n += skips.get(i);
        }
        return n;
    }

    /** "12 skipped (mixin 5, ad11 1, ...)" for DEBUG. */
    public String skipDetail() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i < skips.length(); i++) {
            int v = skips.get(i);
            if (v > 0) {
                sb.append(sb.length() == 0 ? "" : ", ").append(SKIP_NAMES[i]).append(' ').append(v);
            }
        }
        return sb.toString();
    }

    public long setUpTotalMicros() {
        long t = 0;
        for (long v : setUpMicros) {
            t += v;
        }
        return t;
    }
}
