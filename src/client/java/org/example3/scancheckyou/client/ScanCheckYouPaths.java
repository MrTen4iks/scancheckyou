package org.example3.scancheckyou.client;

import net.fabricmc.loader.api.FabricLoader;

import java.nio.file.Path;

final class ScanCheckYouPaths {
    private static final Path CONFIG_DIR = FabricLoader.getInstance().getConfigDir().resolve("scancheckyou");

    private ScanCheckYouPaths() {
    }

    static Path configDir() {
        return CONFIG_DIR;
    }
}
