package net.dnlayu.fbprobe;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** FNV-1a 64-bit over UTF-8; maps hash as sorted "key=value\n" lines (callers pass TreeMaps). */
final class Fnv {
    private long h = 0xcbf29ce484222325L;

    static Fnv of(String s) {
        return new Fnv().add(s);
    }

    static Fnv ofMap(Map<String, String> sorted) {
        Fnv f = new Fnv();
        for (Map.Entry<String, String> e : sorted.entrySet()) {
            f.add(e.getKey()).add("=").add(e.getValue()).add("\n");
        }
        return f;
    }

    Fnv add(String s) {
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= b & 0xff;
            h *= 0x100000001b3L;
        }
        return this;
    }

    String hex8() {
        return String.format("%016x", h);
    }
}
