// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Field lookups that fail closed: every failure (missing field, module not open,
 * security manager, linkage error) returns null instead of throwing, and the caller
 * then leaves the game's behaviour unchanged.
 */
public final class Reflection {
    private Reflection() {
    }

    /** {@code owner}'s own (not inherited) field {@code name} of type {@code type}, opened; or null. */
    public static Field declaredField(Class<?> owner, String name, Class<?> type) {
        try {
            Field field = owner.getDeclaredField(name);
            if (field.getType() != type || Modifier.isStatic(field.getModifiers())) {
                return null;
            }
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;
        }
    }

    /**
     * The one non-static field of {@code owner} or a superclass whose declared type has the
     * binary name {@code typeName}, opened; null when there is not exactly one or it cannot be
     * opened. Matching by type name keeps the caller free of compile-time references.
     */
    public static Field fieldOfType(Class<?> owner, String typeName) {
        try {
            List<Field> matches = new ArrayList<>();
            for (Class<?> c = owner; c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field field : c.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers()) && field.getType().getName().equals(typeName)) {
                        matches.add(field);
                    }
                }
            }
            if (matches.size() != 1) {
                return null;
            }
            Field field = matches.get(0);
            field.setAccessible(true);
            return field;
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }
}
