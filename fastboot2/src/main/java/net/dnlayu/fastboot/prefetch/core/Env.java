// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.core;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.ClassFileFormatVersion;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * The JVM-wide refusal checks (design §4: C1 VM and flags, C7 agents, C9, C11, C13, C16, C22) and the facts phase A
 * needs (JDK feature, Ad12's newest class-file version, preview). Read once on M0 (U0-U2); immutable afterwards.
 */
public final class Env {
    /** C1: the VMs the define-path audit (design §8) covers. */
    static final String[] VM_NAMES = {"OpenJDK 64-Bit Server VM", "Java HotSpot(TM) 64-Bit Server VM"};
    /**
     * C1: vendor-fork flags that change class definition or monitors (Dragonwell coroutines, DCEVM/JBR enhanced
     * redefinition), plus JBR's bundled HotswapAgent (R4 suspicion S1: it loads an agent from inside the VM).
     */
    static final String[] FORK_FLAGS = {"-XX:+UseWisp2", "-XX:+EnableCoroutine", "-XX:+AllowEnhancedClassRedefinition",
            "-XX:HotswapAgent"};
    /** C7: options that load an agent or debugger at launch. */
    static final String[] AGENT_PREFIXES = {"-javaagent:", "-agentlib:", "-agentpath:", "-Xrun", "-Xdebug"};

    public final int feature;
    /** Ad12: the newest class-file major version this JDK defines. */
    public final int latestMajor;
    /** Ad12 / R4 finding 8: --enable-preview is on (then preview class files of {@link #latestMajor} define). */
    public final boolean preview;
    public final String vmName;
    public final List<String> inputArguments;
    public final int cpus;

    private Env(int feature, int latestMajor, boolean preview, String vmName, List<String> args, int cpus) {
        this.feature = feature;
        this.latestMajor = latestMajor;
        this.preview = preview;
        this.vmName = vmName;
        this.inputArguments = args;
        this.cpus = cpus;
    }

    /** Reads the facts. A missing java.management module leaves the argument list null (C7 then refuses). */
    public static Env read() {
        List<String> args;
        try {
            args = Collections.unmodifiableList(new ArrayList<String>(
                    java.lang.management.ManagementFactory.getRuntimeMXBean().getInputArguments()));
        } catch (RuntimeException | LinkageError e) {
            args = null;
        }
        boolean preview = false;
        if (args != null) {
            for (String a : args) {
                if (a.equals("--enable-preview")) {
                    preview = true;
                }
            }
        }
        return new Env(Runtime.version().feature(), ClassFileFormatVersion.latest().major(), preview,
                System.getProperty("java.vm.name", ""), args, Runtime.getRuntime().availableProcessors());
    }

    /** P threads by C11 and the prefetch_threads key: -1 = auto (0 below 4 CPUs, 1 for 4-7, 2 from 8). */
    public int threads(int configured) {
        if (configured >= 0) {
            return Math.min(configured, 2);
        }
        return cpus < 4 ? 0 : cpus < 8 ? 1 : 2;
    }

    /** C1 (VM, fork flags, feature), C7, C9, C13, C16, C22. Null when every check passes. */
    @SuppressWarnings("removal")
    public Refusal check(int minFeature, int maxFeature) {
        boolean knownVm = false;
        for (String n : VM_NAMES) {
            knownVm |= n.equals(vmName);
        }
        if (!knownVm) {
            return Refusal.of(Refusal.Kind.JAVA_RUNTIME, vmName);
        }
        if (feature < minFeature || feature > maxFeature) {
            return Refusal.of(Refusal.Kind.JAVA_VERSION, Integer.toString(feature));
        }
        if (inputArguments == null) {
            return Refusal.of(Refusal.Kind.DIAGNOSTIC, "java.management unavailable",
                    "C7: the JVM's input arguments can't be read (no java.management module)");
        }
        for (String a : inputArguments) {
            for (String f : FORK_FLAGS) {
                if (a.startsWith(f)) {
                    return Refusal.of(Refusal.Kind.JAVA_OPTION, f);
                }
            }
            for (String p : AGENT_PREFIXES) {
                if (a.startsWith(p)) {
                    return Refusal.of(Refusal.Kind.AGENT, "", "C7: " + a);
                }
            }
            String lower = a.toLowerCase(Locale.ROOT);
            if (lower.startsWith("-xx:startflightrecording") && (lower.contains("method-trac")
                    || lower.contains("method-tim") || lower.contains("jdk.methodtrace") || lower.contains("jdk.methodtiming"))) {
                return Refusal.of(Refusal.Kind.DIAGNOSTIC, "JFR method tracing", "C16: " + a);
            }
        }
        String toolOptions = System.getenv("JAVA_TOOL_OPTIONS");
        if (toolOptions != null) {
            for (String p : AGENT_PREFIXES) {
                if (toolOptions.contains(p)) {
                    return Refusal.of(Refusal.Kind.AGENT, "", "C7: JAVA_TOOL_OPTIONS " + toolOptions);
                }
            }
        }
        String launcherAgent = launcherAgentClass();
        if (launcherAgent != null) {
            return Refusal.of(Refusal.Kind.AGENT, "", "C7: Launcher-Agent-Class " + launcherAgent);
        }
        if (!listenerStartsWithVm(System.getProperty("os.name")) && attachListenerRunning()) {
            return Refusal.of(Refusal.Kind.AGENT, "", "C7: an Attach Listener thread is running at startup");
        }
        if (System.getSecurityManager() != null) {
            return Refusal.of(Refusal.Kind.DIAGNOSTIC, "security manager", "C9");
        }
        if (System.getProperty("java.nio.file.spi.DefaultFileSystemProvider") != null) {
            return Refusal.of(Refusal.Kind.DIAGNOSTIC, "java.nio.file.spi.DefaultFileSystemProvider", "C13");
        }
        if (System.getProperty("java.security.debug") != null) {
            return Refusal.of(Refusal.Kind.DIAGNOSTIC, "java.security.debug", "C22");
        }
        String jfr = JfrCheck.methodFilterActive();
        if (jfr != null) {
            return Refusal.of(Refusal.Kind.DIAGNOSTIC, "JFR method tracing", "C16: " + jfr);
        }
        return null;
    }

    /** C7: an executable-jar launch whose manifest names a Launcher-Agent-Class. */
    static String launcherAgentClass() {
        String command = System.getProperty("sun.java.command", "");
        int space = command.indexOf(' ');
        String first = space < 0 ? command : command.substring(0, space);
        if (!first.toLowerCase(Locale.ROOT).endsWith(".jar")) {
            return null;
        }
        try (JarFile jar = new JarFile(first, false)) {
            Manifest m = jar.getManifest();
            return m == null ? null : m.getMainAttributes().getValue("Launcher-Agent-Class");
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * C7 (P5): where HotSpot starts its Attach Listener thread together with the VM, the thread says nothing about an
     * agent. That is Windows ({@code AttachListener::init_at_startup()} is true there); on Linux and macOS the thread
     * starts only on the first attach request or with {@code -XX:+StartAttachListener}. Seen on the P5 Windows bench:
     * a plain {@code java} of Temurin 21.0.13 / 25.0.5 and Microsoft 21.0.13.1 lists "Attach Listener" in main(), so
     * this check refused prefetch on every Windows launch. On Windows an attach before M0 is therefore as unobservable
     * as one after it (the README's "late agents" residual); agents on the command line, in JAVA_TOOL_OPTIONS and
     * Launcher-Agent-Class are still refused there.
     */
    static boolean listenerStartsWithVm(String osName) {
        return osName != null && osName.regionMatches(true, 0, "Windows", 0, 7);
    }

    static boolean attachListenerRunning() {
        Thread[] all = new Thread[Thread.activeCount() + 16];
        ThreadGroup root = Thread.currentThread().getThreadGroup();
        while (root.getParent() != null) {
            root = root.getParent();
        }
        int n = root.enumerate(all, true);
        for (int i = 0; i < n; i++) {
            if ("Attach Listener".equals(all[i].getName())) {
                return true;
            }
        }
        return false;
    }

    /** Reads a resource of FastBoot's own jar fully, or null. M0 only. */
    public static byte[] ownResource(String name) {
        try (InputStream in = Env.class.getClassLoader().getResourceAsStream(name)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException e) {
            return null;
        }
    }
}
