package net.dnlayu.fbprobe;

import java.util.Map;
import java.util.TreeMap;

/** What only the loader knows: its name and the loaded mods (id -> version). */
public interface LoaderInfo {
    LoaderInfo UNKNOWN = new LoaderInfo() {
        @Override
        public String name() {
            return "unknown";
        }

        @Override
        public Map<String, String> mods() {
            return new TreeMap<>();
        }
    };

    String name();

    Map<String, String> mods();
}
