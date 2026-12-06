// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.lang.instrument.Instrumentation;

/**
 * P2-PLAN §5 "v3checks", ported to the product: {@link Env#check} (C1, C7, C9, C13, C16, C22) in a JVM started the way
 * a player's launcher would start it. tools/tests/run.sh starts one JVM per case (a -javaagent, JAVA_TOOL_OPTIONS,
 * JDK_JAVA_OPTIONS, -agentlib:jdwp, -Xrunjdwp, java -jar with a Launcher-Agent-Class, -XX:+StartAttachListener,
 * java.security.debug, a security manager on Java 21, JFR method tracing on Java 25) and passes the expected outcome.
 * The design prototype was tools/prefetch-model/v3/V3Checks.java ("setup" mode); the signed-jar, provider and
 * Class-Path modes are covered by KSmoke (jarsigner-signed jars, the "SUN"-provider rule) and C14Test.
 *
 * <pre>java ... EnvChecks &lt;expected: ok | KIND[:detail substring]&gt; &lt;label&gt; [inproc-setup]</pre>
 *
 * inproc-setup: {@code jfr-trace} starts a JFR recording with a jdk.MethodTrace filter first (Java 25),
 * {@code fs-provider} sets java.nio.file.spi.DefaultFileSystemProvider (a real provider would have to replace the
 * whole default file system; the check only reads the property). {@code os-rule} first checks C7's operating-system
 * rule (P5: HotSpot on Windows starts the Attach Listener with the VM, so only there its thread is no agent signal);
 * run.sh also starts JVMs with -Dos.name=Windows... to show the rule is wired in and agents are still refused there.
 */
public final class EnvChecks {
    /** Launcher-Agent-Class / -javaagent target: does nothing. */
    public static void agentmain(String args, Instrumentation inst) {
    }

    public static void premain(String args, Instrumentation inst) {
    }

    public static void main(String[] a) throws Exception {
        String expected = a[0];
        String label = a[1];
        String setup = a.length > 2 ? a[2] : "";
        Object keep = null;
        if (setup.equals("jfr-trace")) {
            Class<?> rc = Class.forName("jdk.jfr.Recording");
            Object rec = rc.getConstructor().newInstance();
            rc.getMethod("setSettings", java.util.Map.class).invoke(rec,
                    java.util.Map.of("jdk.MethodTrace#enabled", "true", "jdk.MethodTrace#filter", "net.minecraft.client.Minecraft"));
            rc.getMethod("start").invoke(rec);
            keep = rec;
        } else if (setup.equals("fs-provider")) {
            System.setProperty("java.nio.file.spi.DefaultFileSystemProvider", "example.Provider");
        } else if (setup.equals("os-rule")) {
            String[] windows = {"Windows 10", "Windows 11", "Windows Server 2025", "windows 11", "WINDOWS"};
            String[] others = {"Linux", "Mac OS X", "FreeBSD", "SunOS", "AIX", "", "Win", "Darwin"};
            for (String n : windows) {
                if (!Env.listenerStartsWithVm(n)) {
                    System.out.println("FAIL: env " + label + ": " + n + " should start the Attach Listener with the VM");
                    System.exit(1);
                }
            }
            for (String n : others) {
                if (Env.listenerStartsWithVm(n)) {
                    System.out.println("FAIL: env " + label + ": " + n + " should not count as Windows");
                    System.exit(1);
                }
            }
            if (Env.listenerStartsWithVm(null)) {
                System.out.println("FAIL: env " + label + ": a missing os.name should not count as Windows");
                System.exit(1);
            }
        }
        Refusal r = Env.read().check(21, 25);
        String got = r == null ? "ok" : r.kind.name();
        String want = expected;
        String detail = null;
        int colon = expected.indexOf(':');
        if (colon > 0) {
            want = expected.substring(0, colon);
            detail = expected.substring(colon + 1);
        }
        boolean pass = got.equals(want) && (detail == null || r != null && r.detail.contains(detail));
        String line = r == null ? "" : " -> \"" + r.line() + "\" (" + r.detail + ")";
        if (!pass) {
            System.out.println("FAIL: env " + label + ": expected " + expected + ", got " + got + line);
            System.exit(1);
        }
        // compatibility first: a refusal is one plain sentence, never a stack trace or technical prefix
        if (r != null && (r.line().contains("Exception") || r.line().contains("\n") || !r.line().startsWith("FastBoot: "))) {
            System.out.println("FAIL: env " + label + ": the line is not one plain sentence: " + r.line());
            System.exit(1);
        }
        System.out.println("PASS: env " + label + ": " + got + line);
        if (keep != null) {
            keep.getClass().getMethod("close").invoke(keep);
        }
    }
}
