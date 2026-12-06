// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.k;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The product's C14 (design §5.3, R4 finding 2) against the JDK's real URLClassLoader, as Knot uses it: search order
 * [a.jar, c.jar, extras]; c.jar holds the expected sample/Y.class, a.jar its own sample/A.class. A case is SOUND when
 * C14 refuses, or the JDK serves Y from c.jar and A from a.jar (P reads exactly there). Every case also has the
 * expected verdict from the design's table and R4's fixtures. Modes (separate JVMs, the JDK reads its properties once):
 * "main" (all fixtures), "d2" (-Dsun.misc.URLClassPath.disableJarChecking=false).
 */
public final class C14Test {
    static int passed;

    static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("C14 FAILED: " + what);
        }
        passed++;
        System.out.println("PASS: " + what);
    }

    static Path jar(Path f, byte[] prefix, String manifest, Map<String, String> entries) throws Exception {
        Files.createDirectories(f.getParent());
        try (OutputStream os = Files.newOutputStream(f)) {
            if (prefix != null) {
                os.write(prefix);
            }
            try (ZipOutputStream z = new ZipOutputStream(os)) {
                if (manifest != null) {
                    z.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
                    z.write(manifest.getBytes(StandardCharsets.UTF_8));
                    z.closeEntry();
                }
                for (Map.Entry<String, String> e : entries.entrySet()) {
                    z.putNextEntry(new ZipEntry(e.getKey()));
                    z.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                    z.closeEntry();
                }
            }
        }
        return f;
    }

    static String served(List<Path> urls, String res) throws Exception {
        URL[] u = new URL[urls.size()];
        for (int i = 0; i < u.length; i++) {
            u[i] = urls.get(i).toUri().toURL();
        }
        try (URLClassLoader l = new URLClassLoader(u, null)) {
            URL r;
            try {
                r = l.findResource(res);
            } catch (RuntimeException e) {
                return "throws " + e.getClass().getSimpleName(); // JDK 21: a malformed %-escape in Class-Path
            }
            if (r == null) {
                return "none";
            }
            try (InputStream in = r.openStream()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
    }

    static String mf(String classPath) {
        return "Manifest-Version: 1.0\r\n" + (classPath == null ? "" : "Class-Path: " + classPath + "\r\n") + "\r\n";
    }

    public static void main(String[] args) throws Exception {
        Path d = Files.createTempDirectory("fb-c14").toAbsolutePath();
        String mode = args.length > 0 ? args[0] : "main";
        Map<String, String> y = Map.of("sample/Y.class", "shadow");
        jar(d.resolve("other dir/b.jar"), null, null, y);
        jar(d.resolve("my b.jar"), null, null, y);
        jar(d.resolve("up.jar"), null, null, y);
        jar(d.resolve("dd.jar"), null, null, y);
        jar(d.resolve("exists.jar"), null, null, y);
        Files.createDirectories(d.resolve("cls/sample"));
        Files.writeString(d.resolve("cls/sample/Y.class"), "shadow");
        Files.createDirectories(d.resolve("sub"));
        Path c = jar(d.resolve("c.jar"), null, null, Map.of("sample/Y.class", "c"));
        String abs = d.resolve("other dir/b.jar").toUri().toString();
        // {name, a.jar manifest (raw), extras, in sub/?, expected verdict}
        List<Object[]> cases = new ArrayList<>();
        if (mode.equals("main")) {
            cases.add(new Object[] {"R3 absolute file: URL", mf(abs), List.of(), false, "REFUSE"});
            cases.add(new Object[] {"R3 percent-encoded name", mf("my%20b.jar"), List.of(), false, "REFUSE"});
            cases.add(new Object[] {"R3 directory entry", mf("cls/"), List.of(), false, "REFUSE"});
            cases.add(new Object[] {"AppleSkin dangling entry", mf("jankson-1.2.3.jar"), List.of(), false, "ALLOW"});
            cases.add(new Object[] {"D1 malformed token", mf("x:y.jar"), List.of(), false, "REFUSE"});
            cases.add(new Object[] {"http entry (ignored)", mf("http://example.invalid/x.jar"), List.of(), false, "ALLOW"});
            cases.add(new Object[] {"file: URL with a remote host", mf("file://otherhost/b.jar"), List.of(), false, "ALLOW"});
            cases.add(new Object[] {"../ to an existing jar", mf("../up.jar"), List.of(), true, "REFUSE"});
            cases.add(new Object[] {"reorders a later jar", mf("dd.jar"), List.of("dd.jar"), false, "REFUSE"});
            cases.add(new Object[] {"two entries, one existing", mf("nope.jar my%20b.jar"), List.of(), false, "REFUSE"});
            cases.add(new Object[] {"bad percent escape", mf("q%zz.jar"), List.of(), false, "REFUSE"});
            cases.add(new Object[] {"no manifest at all", null, List.of(), false, "ALLOW"});
            cases.add(new Object[] {"no Class-Path", mf(null), List.of(), false, "ALLOW"});
            // R4 finding 2: the raw marker, then the FULL manifest
            cases.add(new Object[] {"R4 control: Class-Path, valid sections",
                    "Manifest-Version: 1.0\r\nClass-Path: nope.jar\r\n\r\nName: sample/A.class\r\nX-Foo: 1\r\n\r\n", List.of(), false, "ALLOW"});
            cases.add(new Object[] {"R4 S1: Class-Path + a later section without Name",
                    "Manifest-Version: 1.0\r\nClass-Path: nope.jar\r\n\r\nX-Foo: 1\r\n\r\n", List.of(), false, "REFUSE"});
            cases.add(new Object[] {"R4 S2: Class-Path + last line without EOL",
                    "Manifest-Version: 1.0\r\nClass-Path: nope.jar\r\n\r\nName: sample/A.class\r\nX-Foo: 1", List.of(), false, "ALLOW"});
            cases.add(new Object[] {"R4 S3: no Class-Path + an invalid later section",
                    "Manifest-Version: 1.0\r\n\r\nX-Foo: 1\r\n\r\n", List.of(), false, "ALLOW"});
            cases.add(new Object[] {"R4 S4: class-path text only inside a later value + an invalid section",
                    "Manifest-Version: 1.0\r\n\r\nName: sample/A.class\r\nX-Note: class-path: q\r\n\r\nBad line\r\n", List.of(), false, "REFUSE"});
            cases.add(new Object[] {"lower-case class-path: header to an existing jar",
                    "Manifest-Version: 1.0\r\nclass-path: exists.jar\r\n\r\n", List.of(), false, "REFUSE"});
            cases.add(new Object[] {"CR-only line ends, Class-Path to an existing jar",
                    "Manifest-Version: 1.0\rX-A: 1\rClass-Path: exists.jar\r\r", List.of(), false, "REFUSE"});
            cases.add(new Object[] {"CR/LF mix, Class-Path after a lone CR",
                    "Manifest-Version: 1.0\r\nX-A: 1\rClass-Path: exists.jar\n\r\nName: x\r\n\r\n", List.of(), false, "REFUSE"});
        } else {
            cases.add(new Object[] {"D2 a.jar with a script prefix, the JDK's jar check on", "PREFIX", List.of(), false, "REFUSE"});
            cases.add(new Object[] {"D2 control: a normal jar, the jar check on", mf(null), List.of(), false, "ALLOW"});
        }
        System.out.println("# C14 (" + mode + "), JDK " + Runtime.version() + ", disableJarChecking="
                + System.getProperty("sun.misc.URLClassPath.disableJarChecking"));
        int k = 0;
        for (Object[] cs : cases) {
            String name = (String) cs[0];
            Path dir = (Boolean) cs[3] ? d.resolve("sub") : d;
            Path a = dir.resolve("a" + (k++) + ".jar");
            boolean prefix = "PREFIX".equals(cs[1]);
            jar(a, prefix ? "#!/bin/sh\nexit 0\n".getBytes() : null, prefix ? mf(null) : (String) cs[1],
                    Map.of("sample/A.class", "a"));
            List<Path> urls = new ArrayList<>(List.of(a, c));
            for (Object x : (List<?>) cs[2]) {
                urls.add(d.resolve((String) x));
            }
            boolean jdkAsP = served(urls, "sample/Y.class").equals("c") && served(urls, "sample/A.class").equals("a");
            C14.Verdict v = C14.check(urls, null);
            String verdict = v == null ? "ALLOW" : "REFUSE";
            check(verdict.equals("REFUSE") || jdkAsP, name + ": sound (JDK " + (jdkAsP ? "as P" : "DIFFERS") + ", C14 " + verdict
                    + (v == null ? "" : ": " + v.reason) + ")");
            check(verdict.equals(cs[4]), name + ": expected " + cs[4]);
        }
        if (mode.equals("main")) {
            policyAndUnits(d, c);
        }
        System.out.println("c14 (" + mode + "): " + passed + " checks passed");
    }

    static void policyAndUnits(Path d, Path c) throws Exception {
        Path a = jar(d.resolve("pol.jar"), null, mf("jankson-1.2.3.jar"), Map.of("sample/A.class", "a"));
        System.setProperty("jdk.net.URLClassPath.disableClassPathURLCheck", "true");
        check(C14.check(List.of(a, c), null) != null, "policy: disableClassPathURLCheck set refuses");
        System.clearProperty("jdk.net.URLClassPath.disableClassPathURLCheck");
        // the main-section cut (Mojang's jar on 26.x) follows the JDK's newline grammar: CRLF | LF | CR
        String[] manifests = {
                "Manifest-Version: 1.0\r\nX-A: 1\r\nClass-Path: exists.jar\r\n\r\nName: a\r\nX: 1\r\n\r\n",
                "Manifest-Version: 1.0\nX-A: 1\nClass-Path: exists.jar\n\nName: a\nX: 1\n\n",
                "Manifest-Version: 1.0\rX-A: 1\rClass-Path: exists.jar\r\rName: a\rX: 1\r\r",
                "Manifest-Version: 1.0\r\nX-A: 1\rClass-Path: exists.jar\n\r\nName: a\r\n\r\n",
                "Manifest-Version: 1.0\r\nX-Long: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\r\n bbb\r\nClass-Path: exists.jar\r\n\r\nName: z\r\n\r\n"};
        int i = 0;
        for (String m : manifests) {
            byte[] raw = m.getBytes(StandardCharsets.UTF_8);
            byte[] head = C14.mainSection(new ByteArrayInputStream(raw));
            String cut = new Manifest(new ByteArrayInputStream(head)).getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
            String full = new Manifest(new ByteArrayInputStream(raw)).getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
            check("exists.jar".equals(cut) && cut.equals(full) && head.length < raw.length,
                    "main-section cut " + (i++) + ": the main attributes equal the full parse's, the cut stops at the first empty line");
            Path mj = jar(d.resolve("mojang" + i + ".jar"), null, m, Map.of("sample/M.class", "m"));
            C14.Verdict v = C14.check(List.of(mj, c), mj);
            check(v != null && v.reason.contains("exists.jar"), "Mojang shortcut " + i + ": an existing Class-Path target still refuses");
        }
        // a naive scanner that counts CR and LF of one CRLF as two line ends would cut after the first line
        byte[] crlf = "Manifest-Version: 1.0\r\nClass-Path: exists.jar\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        check(C14.mainSection(new ByteArrayInputStream(crlf)).length == crlf.length, "CRLF is one line end (no early cut)");
        check(C14.hasMarker("xx\r\nclass-PATH: a".getBytes(StandardCharsets.US_ASCII))
                        && !C14.hasMarker("Class-Path:a".getBytes(StandardCharsets.US_ASCII))
                        && !C14.hasMarker("Class_Path: a".getBytes(StandardCharsets.US_ASCII)),
                "raw marker: ASCII case-insensitive CLASS-PATH: with the space, exactly");
        // ParseUtil.decode strictness and the two FileURLMapper variants
        check(C14.decode("a%20b%C3%A9+c").equals("a b\u00e9+c"), "decode: %XX runs as UTF-8, '+' untouched");
        boolean threw = false;
        try {
            C14.decode("x%C3");
        } catch (IllegalArgumentException e) {
            threw = true;
        }
        check(threw, "decode: malformed UTF-8 throws (C14 refuses)");
        check(C14.fileUrlMapperPath(new URL("file:/home/u/a%20b.jar"), false).equals("/home/u/a b.jar")
                        && C14.fileUrlMapperPath(new URL("file://otherhost/b.jar"), false) == null
                        && C14.fileUrlMapperPath(new URL("file://localhost/x.jar"), false).equals("/x.jar"),
                "FileURLMapper (Unix): decoded path; a remote host maps to nothing; localhost is local");
        check(C14.fileUrlMapperPath(new URL("file://srv/share/x%20y.jar"), true).equals("\\\\srv\\share\\x y.jar")
                        && C14.fileUrlMapperPath(new URL("file:/C:/a%20b/x.jar"), true).equals("\\C:\\a b\\x.jar"),
                "FileURLMapper (Windows replica, verified on Windows in P5): UNC for a host, else the decoded path");
    }
}
