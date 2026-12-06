// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.ml;

import net.dnlayu.fastboot.prefetch.core.ClassFile;

import java.lang.invoke.MethodHandle;

/**
 * Ad9′ (design §7.4, R4 finding 9): on ML-a FML's {@code runtimedistcleaner} launch plugin is offered every non-empty
 * class (AFTER phase). On the client ({@code dist = "CLIENT"}) it returns {@code NO_REWRITE} without throwing for Y
 * when:
 * <ul>
 *   <li>Y has no class-level {@code @OnlyIn}/{@code @OnlyIns} annotation, visible or invisible (the cleaner always
 *       strips class-level ones, so such a class is rewritten: P1b's 196-197 mismatches);</li>
 *   <li>Y's constant pool has no {@code CONSTANT_Utf8 "DEDICATED_SERVER"}: {@code Dist} has two values, so every
 *       member-level {@code @OnlyIn} then says {@code CLIENT} and nothing is removed;</li>
 *   <li>every member-level {@code @OnlyIn} (and each {@code @OnlyIns} element) is exactly {@code {value = Dist enum}}
 *       (R4 finding 9: a malformed one makes the cleaner throw an NPE or a ClassCastException in stock);</li>
 *   <li>the game's own ASM parses Y without throwing: {@code new ClassReader(bytes).accept(new ClassNode(ASM9),
 *       EXPAND_FRAMES)}, exactly what ModLauncher's {@code ClassTransformer.transform} does before offering Y to the
 *       plugins (an ASM older than the class file, or bytes ASM rejects, fail the game's load; P leaves Y to it).</li>
 * </ul>
 * The ASM handles come from the loader ModLauncher's {@code ClassTransformer} resolves ASM through, and every class of
 * ASM's core and tree packages is initialised on M0 at U4, so the parse on P loads or initialises nothing.
 */
final class Ad9Prime {
    static final int ASM9 = 0x90000;
    static final int EXPAND_FRAMES = 8;

    private final MethodHandle newReader; // (byte[]) Object
    private final MethodHandle newNode;   // (int) Object
    private final MethodHandle accept;    // (Object, Object, int) void

    Ad9Prime(MethodHandle newReader, MethodHandle newNode, MethodHandle accept) {
        this.newReader = newReader;
        this.newNode = newNode;
        this.accept = accept;
    }

    /** The annotation rules on FastBoot's parse; {@code full} is the attribute-level parse when the cheap one saw OnlyIn. */
    static boolean annotationsPass(ClassFile cheap, ClassFile full) {
        if (cheap.mentionsDedicatedServer) {
            return false;
        }
        if (!cheap.mentionsOnlyIn) {
            return true;
        }
        return full != null && full.ok && !full.classOnlyIn && !full.memberOnlyInMalformed && !full.mentionsDedicatedServer;
    }

    /** U4 pre-warm (P3b, G3): the three ASM handles through {@link #asmParses}' call sites, on the probe's bytes. */
    void prewarm(byte[] bytes) throws Throwable {
        for (int i = 0; i < net.dnlayu.fastboot.prefetch.core.Adapter.PREWARM_ROUNDS; i++) {
            Object reader = (Object) newReader.invokeExact(bytes);
            Object node = (Object) newNode.invokeExact(ASM9);
            accept.invokeExact(reader, node, EXPAND_FRAMES);
        }
    }

    /** The game's ASM parse of Y: true when it completes. */
    boolean asmParses(byte[] bytes) {
        try {
            Object reader = (Object) newReader.invokeExact(bytes);
            Object node = (Object) newNode.invokeExact(ASM9);
            accept.invokeExact(reader, node, EXPAND_FRAMES);
            return true;
        } catch (VirtualMachineError e) {
            throw e;
        } catch (Throwable t) {
            return false;
        }
    }
}
