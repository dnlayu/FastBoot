package net.dnlayu.fbprobe;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;

/** Minimal JSON writer (maps, collections, strings, numbers, booleans); one section per line. */
final class Json {
    private Json() {
    }

    static void write(Path path, Object value) throws IOException {
        try (BufferedWriter w = Files.newBufferedWriter(path, StandardCharsets.UTF_8)) {
            value(w, value, 0);
            w.write('\n');
        }
    }

    private static void value(BufferedWriter w, Object v, int depth) throws IOException {
        if (v == null) {
            w.write("null");
        } else if (v instanceof Map<?, ?> m) {
            w.write('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) {
                    w.write(',');
                }
                first = false;
                if (depth < 2) {
                    w.write('\n');
                }
                string(w, String.valueOf(e.getKey()));
                w.write(':');
                value(w, e.getValue(), depth + 1);
            }
            w.write('}');
        } else if (v instanceof Collection<?> c) {
            w.write('[');
            boolean first = true;
            for (Object o : c) {
                if (!first) {
                    w.write(',');
                }
                first = false;
                value(w, o, depth + 1);
            }
            w.write(']');
        } else if (v instanceof Number || v instanceof Boolean) {
            w.write(String.valueOf(v));
        } else {
            string(w, String.valueOf(v));
        }
    }

    private static void string(BufferedWriter w, String s) throws IOException {
        w.write('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> w.write("\\\"");
                case '\\' -> w.write("\\\\");
                case '\n' -> w.write("\\n");
                case '\r' -> w.write("\\r");
                case '\t' -> w.write("\\t");
                default -> {
                    if (c < 0x20) {
                        w.write(String.format("\\u%04x", (int) c));
                    } else {
                        w.write(c);
                    }
                }
            }
        }
        w.write('"');
    }
}
