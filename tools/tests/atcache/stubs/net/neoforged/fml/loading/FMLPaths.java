// Test stand-in for FMLPaths.CONFIGDIR (FastBootConfig's config directory on NeoForge) and GAMEDIR (its game
// directory, where prefetch keeps its list).
package net.neoforged.fml.loading;

import java.nio.file.Path;

public enum FMLPaths {
    CONFIGDIR,
    GAMEDIR;

    public Path get() {
        return this == GAMEDIR ? Path.of(System.getProperty("test.gamedir", "build/test-game"))
                : Path.of(System.getProperty("test.configdir", "build/test-config"));
    }
}
