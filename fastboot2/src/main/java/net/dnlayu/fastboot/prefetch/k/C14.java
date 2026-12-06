// This file is part of FastBoot.
//
// Licensed under the PolyForm Shield License 1.0.0
// (https://polyformproject.org/licenses/shield/1.0.0).

package net.dnlayu.fastboot.prefetch.k;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.StringTokenizer;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;

/**
 * C14 (design §5.3 with R4 finding 2): replays the JDK's {@code jdk.internal.loader.URLClassPath} decision for every
 * Knot jar, in search order, and refuses whenever the JDK would serve a class from somewhere other than where P
 * reads it, or drop the jar.
 *
 * <ol>
 *   <li><b>Raw marker (R4 fix 2).</b> Like {@code JarFile.checkForSpecialAttributes}, search the raw bytes of the
 *       manifest entry for {@code CLASS-PATH: } (ASCII letters case-insensitive). Absent: the JDK never reads
 *       {@code Class-Path}, ALLOW without parsing. Present: parse the <em>full</em> manifest with the JDK's own
 *       {@link Manifest}; a parse error refuses (the JDK drops the jar: R4 fixtures S1, S4).</li>
 *   <li><b>Mojang's signed jar on 26.x</b> keeps the main-section shortcut (its 5 MB manifest is never re-parsed): any
 *       parse failure there already breaks Knot's reads of every Minecraft class in stock. The cut follows the JDK's
 *       newline grammar ({@code FastInputStream.readLine}: CRLF | LF | CR).</li>
 *   <li><b>Tokens</b>: {@code StringTokenizer}; {@code new URL(base, token)}; a token with ':' whose result isn't
 *       {@code file:} is ignored (tryResolveFile). D1: a {@link MalformedURLException} refuses (the JDK drops the
 *       whole jar). A directory URL refuses (FileLoader). A target that {@code FileURLMapper} maps to an existing
 *       file or directory refuses.</li>
 *   <li><b>Properties</b>: {@code jdk.net.URLClassPath.disableClassPathURLCheck} set refuses (policy); D2: with
 *       {@code -Dsun.misc.URLClassPath.disableJarChecking=false} every jar must start with a LOC header.</li>
 * </ol>
 * M0 only. Returns null (ALLOW) or the refusing jar's file name plus the reason, for DEBUG.
 */
public final class C14 {
    static final String MANIFEST = "META-INF/MANIFEST.MF";
    /** JarFile.CLASSPATH_CHARS. */
    static final byte[] MARKER = "CLASS-PATH: ".getBytes(StandardCharsets.US_ASCII);
    /** Main-section shortcut: past this many bytes without an empty line, read the whole manifest. */
    static final int MAIN_SECTION_LIMIT = 64 * 1024;

    /** One refusal: the jar and why. */
    public static final class Verdict {
        public final Path jar;
        public final String reason;

        Verdict(Path jar, String reason) {
            this.jar = jar;
            this.reason = reason;
        }
    }

    private C14() {
    }

    /**
     * @param jars       Knot's jars in search order
     * @param mojangJar  the identified Mojang client jar on 26.x (main-section shortcut), or null
     */
    public static Verdict check(List<Path> jars, Path mojangJar) {
        if (System.getProperty("jdk.net.URLClassPath.disableClassPathURLCheck") != null) {
            return new Verdict(null, "jdk.net.URLClassPath.disableClassPathURLCheck is set");
        }
        boolean locCheck = "false".equals(System.getProperty("sun.misc.URLClassPath.disableJarChecking"));
        for (Path p : jars) {
            if (locCheck && !startsWithLoc(p)) {
                return new Verdict(p, "no leading LOC header and the JDK's jar check is on (D2)");
            }
            String classPath;
            try {
                classPath = classPathAttribute(p, p.equals(mojangJar));
            } catch (IOException | RuntimeException e) {
                return new Verdict(p, "manifest unreadable, the JDK would drop the jar: " + e);
            }
            if (classPath == null) {
                continue;
            }
            String why = checkTokens(p, classPath);
            if (why != null) {
                return new Verdict(p, why);
            }
        }
        return null;
    }

    /** The main {@code Class-Path} value exactly as the JDK's URLClassPath would read it, or null if it never reads one. */
    static String classPathAttribute(Path jar, boolean mainSectionOnly) throws IOException {
        try (JarFile jf = new JarFile(jar.toFile(), false)) {
            JarEntry entry = manifestEntry(jf);
            if (entry == null) {
                return null;
            }
            if (mainSectionOnly) {
                byte[] head;
                try (InputStream in = jf.getInputStream(entry)) {
                    head = mainSection(in);
                }
                return new Manifest(new ByteArrayInputStream(head)).getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
            }
            byte[] raw;
            try (InputStream in = jf.getInputStream(entry)) {
                raw = in.readAllBytes();
            }
            if (!hasMarker(raw)) {
                return null;
            }
            // The JDK parses the whole manifest now; any error drops the jar (R4 S1/S4).
            return new Manifest(new ByteArrayInputStream(raw)).getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
        }
    }

    /** JarFile.getManEntry: the exact name first, else the first META-INF entry equal to it ignoring case. */
    static JarEntry manifestEntry(JarFile jf) {
        JarEntry e = jf.getJarEntry(MANIFEST);
        if (e != null) {
            return e;
        }
        Enumeration<JarEntry> all = jf.entries();
        while (all.hasMoreElements()) {
            JarEntry x = all.nextElement();
            if (x.getName().toUpperCase(Locale.ENGLISH).equals(MANIFEST)) {
                return x;
            }
        }
        return null;
    }

    /** JarFile.match over CLASSPATH_CHARS: bytes 'a'..'z' compare upper-cased, everything else exactly. */
    static boolean hasMarker(byte[] b) {
        int last = b.length - MARKER.length;
        for (int i = 0; i <= last; i++) {
            int j = 0;
            while (j < MARKER.length) {
                int c = b[i + j];
                if (c >= 'a' && c <= 'z') {
                    c -= 32;
                }
                if (c != MARKER[j]) {
                    break;
                }
                j++;
            }
            if (j == MARKER.length) {
                return true;
            }
        }
        return false;
    }

    /**
     * The manifest bytes up to and including the first empty line, with the JDK's line grammar (a line ends at LF,
     * at CR LF, or at a CR not followed by LF). Without an empty line in the first 64 KB: the whole manifest.
     */
    static byte[] mainSection(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(1024);
        int lineLength = 0;
        boolean pendingCr = false;
        int c;
        while ((c = in.read()) >= 0) {
            if (pendingCr) {
                pendingCr = false;
                if (c == '\n') {
                    out.write(c);
                    if (lineLength == 0) {
                        return out.toByteArray();
                    }
                    lineLength = 0;
                    continue;
                }
                // CR alone ended the previous line
                if (lineLength == 0) {
                    return out.toByteArray();
                }
                lineLength = 0;
            }
            out.write(c);
            if (c == '\r') {
                pendingCr = true;
            } else if (c == '\n') {
                if (lineLength == 0) {
                    return out.toByteArray();
                }
                lineLength = 0;
            } else {
                lineLength++;
            }
            if (out.size() > MAIN_SECTION_LIMIT) {
                out.write(in.readAllBytes());
                return out.toByteArray();
            }
        }
        return out.toByteArray();
    }

    @SuppressWarnings("deprecation")
    static String checkTokens(Path jar, String classPath) {
        URL base;
        try {
            base = jar.toUri().toURL();
        } catch (MalformedURLException e) {
            return "the jar's own URL is malformed";
        }
        StringTokenizer st = new StringTokenizer(classPath);
        while (st.hasMoreTokens()) {
            String token = st.nextToken();
            URL url;
            try {
                url = new URL(base, token);
            } catch (MalformedURLException e) {
                return "Class-Path token '" + token + "' is malformed: the JDK drops the whole jar (D1)";
            }
            if (token.indexOf(':') >= 0 && !"file".equalsIgnoreCase(url.getProtocol())) {
                continue;
            }
            String file = url.getFile();
            if (file != null && file.endsWith("/")) {
                return "Class-Path token '" + token + "' is a directory URL";
            }
            String path;
            try {
                path = fileUrlMapperPath(url, File.separatorChar == '\\');
            } catch (RuntimeException e) {
                return "Class-Path token '" + token + "' can't be mapped to a file: " + e.getMessage();
            }
            if (path != null && new File(path).exists()) {
                return "Class-Path token '" + token + "' resolves to existing " + path;
            }
        }
        return null;
    }

    /** jdk.internal.loader.FileURLMapper.getPath(): Unix and Windows variants. */
    static String fileUrlMapperPath(URL url, boolean windows) {
        String host = url.getHost();
        boolean local = host == null || host.isEmpty() || "localhost".equalsIgnoreCase(host);
        if (windows) {
            if (!local) {
                return "\\\\" + (host + decode(url.getFile())).replace('/', '\\');
            }
            return decode(url.getFile().replace('/', '\\'));
        }
        return local ? decode(url.getFile()) : null;
    }

    /**
     * sun.net.www.ParseUtil.decode: runs of %XX are decoded as strict UTF-8, '+' is untouched. A truncated escape,
     * a bad hex digit or malformed UTF-8 throws {@link IllegalArgumentException} (the JDK throws too; C14 refuses).
     */
    static String decode(String s) {
        if (s.indexOf('%') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        ByteArrayOutputStream run = new ByteArrayOutputStream();
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c != '%') {
                sb.append(c);
                i++;
                continue;
            }
            run.reset();
            while (i < s.length() && s.charAt(i) == '%') {
                if (i + 2 >= s.length()) {
                    throw new IllegalArgumentException("truncated escape");
                }
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw new IllegalArgumentException("bad escape");
                }
                run.write((hi << 4) | lo);
                i += 3;
            }
            try {
                sb.append(StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(run.toByteArray())));
            } catch (java.nio.charset.CharacterCodingException e) {
                throw new IllegalArgumentException("malformed UTF-8 escape", e);
            }
        }
        return sb.toString();
    }

    static boolean startsWithLoc(Path p) {
        try (InputStream in = Files.newInputStream(p)) {
            byte[] h = in.readNBytes(4);
            return h.length == 4 && h[0] == 'P' && h[1] == 'K' && h[2] == 3 && h[3] == 4;
        } catch (IOException e) {
            return false;
        }
    }

    /** Signature files at the top of META-INF (what makes the JDK verify a jar). */
    public static boolean isSignatureFile(String entryName) {
        String n = entryName.toUpperCase(Locale.ROOT);
        return n.startsWith("META-INF/") && n.indexOf('/', 9) < 0
                && (n.endsWith(".SF") || n.endsWith(".RSA") || n.endsWith(".DSA") || n.endsWith(".EC"));
    }

    /** Used by tests: the entry of a jar as a ZipEntry name check. */
    static boolean isManifest(ZipEntry e) {
        return e.getName().equals(MANIFEST);
    }
}
