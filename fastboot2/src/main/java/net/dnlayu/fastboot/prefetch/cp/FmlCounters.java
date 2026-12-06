// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.cp;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/**
 * FML's class-transform statistics, replicated for every class P defines (design §6.2.8; R3 finding 1; R4 finding 6).
 * For a plain class load the game's path runs, once per class and under L(Y), before its define:
 * {@code ClassTransformStatistics.incrementLoadedClasses()} ({@code ClassTransformer.transform}) and, in
 * {@code ClassProcessorSet.transformersFor}, for every {@code sortedProcessors} entry whose {@code name()} is not
 * {@code COMPUTING_FRAMES}, {@code incrementAskedForTransform}, i.e. {@code POTENTIAL_BY_PROCESSOR.compute(name(),
 * (k, v) -> v == null ? 1 : v + 1)} (FML 10.0.32-12.0.12, identical). An admitted class is selected by no processor,
 * so {@code TRANSFORMED_CLASS_COUNT} and {@code TRANSFORMS_BY_PROCESSOR} stay untouched.
 *
 * <p>P does exactly the same increments, once each, right AFTER a successful define and still under L(Y): a failed
 * define counts nothing, so a class the game loads later is never counted twice; a class P defined is never loaded by
 * the game's path again (it finds it loaded). The names are FML's own {@code ProcessorName} keys, taken at U6 from
 * {@code ClassProcessorSet.processors} in {@code sortedProcessors} order (rule N makes {@code name()} return an equal
 * value for every non-built-in processor), so no processor's {@code name()} runs on P.
 *
 * <p>Locks: {@code AtomicInteger.incrementAndGet} none; {@code ConcurrentHashMap.compute} holds a bin lock while running
 * {@link Plus1#apply} (FastBoot's own, {@code Integer.valueOf} only): a leaf (§6.5 row B5).
 */
final class FmlCounters {
    final AtomicInteger loaded;
    final ConcurrentHashMap<Object, Integer> potential;
    final Object[] names;
    final AtomicInteger replicated = new AtomicInteger();

    /** FastBoot's own remapping function: no lambda (R4 finding 4), initialised on M0 at U4. */
    static final class Plus1 implements BiFunction<Object, Integer, Integer> {
        static final Plus1 INSTANCE = new Plus1();

        @Override
        public Integer apply(Object k, Integer v) {
            return v == null ? Integer.valueOf(1) : Integer.valueOf(v.intValue() + 1);
        }
    }

    FmlCounters(AtomicInteger loaded, ConcurrentHashMap<Object, Integer> potential, Object[] names) {
        this.loaded = loaded;
        this.potential = potential;
        this.names = names;
    }

    /** Phase B, after P's define of one class, under L(Y). */
    void count() {
        loaded.incrementAndGet();
        for (Object n : names) {
            potential.compute(n, Plus1.INSTANCE);
        }
        replicated.incrementAndGet();
    }
}
