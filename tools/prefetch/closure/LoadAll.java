// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * P2-PLAN §8: every prefetch class of a release jar loads, and its declared fields, methods and constructors resolve,
 * with only the JDK, ASM and Mixin on the class path, so the one NeoForge 1.21.x jar is loadable on both FML
 * generations and no node carries a compile-time loader type in a signature. (Method bodies are covered by
 * ClosureTool's rule 4, as R4 recommends.) Usage: java LoadAll.java &lt;fastboot jar&gt; &lt;asm and mixin jars&gt;...
 */
public final class LoadAll {
    public static void main(String[] args) throws Exception {
        List<URL> urls = new ArrayList<>();
        for (String a : args) {
            urls.add(Path.of(a).toUri().toURL());
        }
        int ok = 0;
        List<String> bad = new ArrayList<>();
        try (URLClassLoader l = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
             ZipFile z = new ZipFile(args[0])) {
            for (Enumeration<? extends ZipEntry> es = z.entries(); es.hasMoreElements(); ) {
                String n = es.nextElement().getName();
                if (!n.startsWith("net/dnlayu/fastboot/prefetch/") || !n.endsWith(".class")) {
                    continue;
                }
                String name = n.substring(0, n.length() - 6).replace('/', '.');
                try {
                    Class<?> c = Class.forName(name, false, l);
                    c.getDeclaredFields();
                    c.getDeclaredMethods();
                    c.getDeclaredConstructors();
                    if (!Modifier.isPublic(c.getModifiers()) && c.getDeclaringClass() == null && name.endsWith("Path")) {
                        bad.add(name + ": adapters must be public (created by name)");
                    }
                    ok++;
                } catch (Throwable t) {
                    bad.add(name + ": " + t);
                }
            }
        }
        for (String b : bad) {
            System.out.println("FAIL: " + b);
        }
        System.out.println(bad.isEmpty() ? "load-all: " + ok + " prefetch classes load with only JDK + ASM + Mixin" : "load-all failed");
        System.exit(bad.isEmpty() && ok > 0 ? 0 : 1);
    }
}
