// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * M0 helpers for resolving loader internals by name with exact types (U3, C15). A missing member or a type that
 * differs is a {@link ShapeException}, which set-up turns into a refusal, never an error.
 */
public final class Handles {
    private Handles() {
    }

    /** The shape of a loader internal differs from the audited one. */
    public static final class ShapeException extends Exception {
        private static final long serialVersionUID = 1L;

        public ShapeException(String message) {
            super(message);
        }
    }

    /** The declared field {@code name} of {@code c} or a superclass. */
    public static Field field(Class<?> c, String name) throws NoSuchFieldException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Field f : k.getDeclaredFields()) {
                if (f.getName().equals(name)) {
                    return f;
                }
            }
        }
        throw new NoSuchFieldException(c.getName() + "." + name);
    }

    /** A getter for an instance field whose declared type is exactly {@code type}. */
    public static MethodHandle getter(MethodHandles.Lookup lookup, Class<?> owner, String name, Class<?> type)
            throws ReflectiveOperationException, ShapeException {
        Field f = field(owner, name);
        if (f.getType() != type || Modifier.isStatic(f.getModifiers())) {
            throw new ShapeException(owner.getName() + "." + name + " is " + f.getType().getName());
        }
        return lookup.unreflectGetter(f);
    }

    /** A virtual method handle with exactly this type. */
    public static MethodHandle virtual(MethodHandles.Lookup lookup, Class<?> owner, String name, MethodType type)
            throws ReflectiveOperationException {
        return lookup.findVirtual(owner, name, type);
    }

    public static MethodHandle statik(MethodHandles.Lookup lookup, Class<?> owner, String name, MethodType type)
            throws ReflectiveOperationException {
        return lookup.findStatic(owner, name, type);
    }

    /** A class by name from {@code loader}, without initialising it. */
    public static Class<?> type(String name, ClassLoader loader) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }
}
