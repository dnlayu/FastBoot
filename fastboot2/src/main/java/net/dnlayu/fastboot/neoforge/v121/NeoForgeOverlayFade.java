// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.neoforge.v121;

import net.dnlayu.fastboot.FastBoot;
import net.dnlayu.fastboot.Reflection;

import java.lang.reflect.Field;

/**
 * NeoForge 1.21.x only: {@code NeoForgeLoadingOverlay}'s own {@code fadeOutStart}, which 21.1-21.8
 * have and 21.10/21.11 do not (they use vanilla's). Resolved once; null means "no own field".
 */
public final class NeoForgeOverlayFade {
    private static volatile boolean resolved;
    private static Field field;

    private NeoForgeOverlayFade() {
    }

    /** True when the overlay class declares its own {@code long fadeOutStart} and it could be opened. */
    public static boolean hasOwnFade(Class<?> overlayClass) {
        if (!resolved) {
            synchronized (NeoForgeOverlayFade.class) {
                if (!resolved) {
                    field = Reflection.declaredField(overlayClass, "fadeOutStart", long.class);
                    resolved = true;
                    FastBoot.LOGGER.debug("FastBoot: {} {} its own fadeOutStart.", overlayClass.getName(),
                            field != null ? "has" : "does not have (vanilla tick completes it)");
                }
            }
        }
        return field != null;
    }

    public static long get(Object overlay) {
        try {
            return field.getLong(overlay);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void set(Object overlay, long value) {
        try {
            field.setLong(overlay, value);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** For the self-check line. */
    public static String describe() {
        return !resolved ? "not used yet" : field != null ? "own fadeOutStart" : "vanilla fadeOutStart";
    }
}
