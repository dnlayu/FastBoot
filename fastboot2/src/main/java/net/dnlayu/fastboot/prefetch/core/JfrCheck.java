// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.util.Map;

/**
 * C16 (design §8 row 5): on JDK 25 an active JFR method-trace or method-timing filter runs Java code inside class
 * definition. Looks only when JFR is already initialised (never starts it), through reflection so a runtime
 * without the jdk.jfr module just passes.
 */
final class JfrCheck {
    private JfrCheck() {
    }

    static String methodFilterActive() {
        try {
            Class<?> fr = Class.forName("jdk.jfr.FlightRecorder", false, ClassLoader.getPlatformClassLoader());
            if (!((Boolean) fr.getMethod("isInitialized").invoke(null))) {
                return null;
            }
            Object recorder = fr.getMethod("getFlightRecorder").invoke(null);
            for (Object rec : (java.util.List<?>) fr.getMethod("getRecordings").invoke(recorder)) {
                Object state = rec.getClass().getMethod("getState").invoke(rec);
                if (!"RUNNING".equals(String.valueOf(state)) && !"DELAYED".equals(String.valueOf(state))) {
                    continue;
                }
                Map<?, ?> settings = (Map<?, ?>) rec.getClass().getMethod("getSettings").invoke(rec);
                for (Map.Entry<?, ?> e : settings.entrySet()) {
                    String key = String.valueOf(e.getKey());
                    String value = String.valueOf(e.getValue());
                    if ((key.startsWith("jdk.MethodTrace") || key.startsWith("jdk.MethodTiming"))
                            && key.endsWith("#filter") && !value.isBlank()) {
                        return key + "=" + value;
                    }
                }
            }
            return null;
        } catch (ClassNotFoundException e) {
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return "unreadable (" + e.getClass().getName() + ")";
        }
    }
}
