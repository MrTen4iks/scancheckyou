package org.example3.scancheckyou.client;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.block.Block;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

public final class ScanCheckYouHighlighterConfig {
    private static final Path CONFIG_FILE = ScanCheckYouPaths.configDir().resolve("highlighter_targets.txt");
    private static final Set<Identifier> BLOCKED_BLOCK_TARGET_IDS = Set.of(
            Identifier.parse("minecraft:ancient_debris"),
            Identifier.parse("minecraft:coal_ore"),
            Identifier.parse("minecraft:copper_ore"),
            Identifier.parse("minecraft:deepslate_coal_ore"),
            Identifier.parse("minecraft:deepslate_copper_ore"),
            Identifier.parse("minecraft:deepslate_diamond_ore"),
            Identifier.parse("minecraft:deepslate_emerald_ore"),
            Identifier.parse("minecraft:deepslate_gold_ore"),
            Identifier.parse("minecraft:deepslate_iron_ore"),
            Identifier.parse("minecraft:deepslate_lapis_ore"),
            Identifier.parse("minecraft:deepslate_redstone_ore"),
            Identifier.parse("minecraft:diamond_ore"),
            Identifier.parse("minecraft:emerald_ore"),
            Identifier.parse("minecraft:gold_ore"),
            Identifier.parse("minecraft:iron_ore"),
            Identifier.parse("minecraft:lapis_ore"),
            Identifier.parse("minecraft:nether_gold_ore"),
            Identifier.parse("minecraft:nether_quartz_ore"),
            Identifier.parse("minecraft:redstone_ore")
    );
    private static final Set<Identifier> trackedBlockIds = new LinkedHashSet<>();
    private static final Set<Identifier> trackedEntityIds = new LinkedHashSet<>();
    private static boolean enabled = true;

    private ScanCheckYouHighlighterConfig() {
    }

    public static void load() {
        trackedBlockIds.clear();
        trackedEntityIds.clear();
        addDefaultTargets();

        if (!Files.isRegularFile(CONFIG_FILE)) {
            save();
            return;
        }

        try (BufferedReader reader = Files.newBufferedReader(CONFIG_FILE, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }

                int equalsIndex = line.indexOf('=');
                if (equalsIndex < 1) {
                    continue;
                }

                String key = line.substring(0, equalsIndex);
                String value = line.substring(equalsIndex + 1);
                Identifier id = Identifier.tryParse(value);

                if ("enabled".equals(key)) {
                    enabled = Boolean.parseBoolean(value);
                } else if ("block".equals(key) && id != null && !isBlockedBlockTarget(id)) {
                    trackedBlockIds.add(id);
                } else if ("entity".equals(key) && id != null) {
                    trackedEntityIds.add(id);
                }
            }
        } catch (IOException ignored) {
        }
    }

    public static boolean isEnabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
        save();
    }

    public static AddTargetResult addTarget(String rawId) {
        Identifier id = Identifier.tryParse(rawId);
        if (id == null) {
            return AddTargetResult.invalid(rawId);
        }

        boolean blockExists = BuiltInRegistries.BLOCK.containsKey(id);
        boolean entityExists = BuiltInRegistries.ENTITY_TYPE.containsKey(id);
        boolean blockedBlock = blockExists && isBlockedBlockTarget(id);
        boolean blockAdded = blockExists && !blockedBlock && trackedBlockIds.add(id);
        boolean entityAdded = entityExists && trackedEntityIds.add(id);

        if (blockAdded || entityAdded) {
            save();
        }

        return new AddTargetResult(id, blockExists, entityExists, blockAdded, entityAdded, blockedBlock, false);
    }

    public static RemoveTargetResult removeTarget(String rawId) {
        Identifier id = Identifier.tryParse(rawId);
        if (id == null) {
            return RemoveTargetResult.invalidResult();
        }

        boolean removedBlock = trackedBlockIds.remove(id);
        boolean removedEntity = trackedEntityIds.remove(id);

        if (removedBlock || removedEntity) {
            save();
        }

        return new RemoveTargetResult(id, removedBlock, removedEntity, false);
    }

    public static boolean isTrackedBlock(Block block) {
        Identifier id = BuiltInRegistries.BLOCK.getKey(block);
        return id != null && !isBlockedBlockTarget(id) && trackedBlockIds.contains(id);
    }

    public static boolean isTrackedEntity(EntityType<?> entityType) {
        Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(entityType);
        return id != null && trackedEntityIds.contains(id);
    }

    public static Set<Identifier> trackedBlockIds() {
        return Set.copyOf(trackedBlockIds);
    }

    public static Set<Identifier> trackedEntityIds() {
        return Set.copyOf(trackedEntityIds);
    }

    public static boolean isBlockedBlockTarget(Identifier id) {
        return BLOCKED_BLOCK_TARGET_IDS.contains(id);
    }

    private static void addDefaultTargets() {
        addBlock("minecraft:tnt");
        addBlock("minecraft:sculk");
        addBlock("minecraft:sculk_vein");
        addBlock("minecraft:sculk_sensor");
        addBlock("minecraft:calibrated_sculk_sensor");
        addBlock("minecraft:sculk_catalyst");
        addBlock("minecraft:sculk_shrieker");
        addEntity("minecraft:tnt");
        addEntity("minecraft:tnt_minecart");
    }

    private static void addBlock(String id) {
        trackedBlockIds.add(Identifier.parse(id));
    }

    private static void addEntity(String id) {
        trackedEntityIds.add(Identifier.parse(id));
    }

    private static void save() {
        try {
            Files.createDirectories(CONFIG_FILE.getParent());

            try (BufferedWriter writer = Files.newBufferedWriter(CONFIG_FILE, StandardCharsets.UTF_8)) {
                writer.write("# /scancheckyou on|off toggles all client-side highlights");
                writer.newLine();
                writer.write("enabled=" + enabled);
                writer.newLine();

                for (Identifier id : trackedBlockIds) {
                    writer.write("block=" + id);
                    writer.newLine();
                }

                for (Identifier id : trackedEntityIds) {
                    writer.write("entity=" + id);
                    writer.newLine();
                }
            }
        } catch (IOException ignored) {
        }
    }

    public record AddTargetResult(
            Identifier id,
            boolean blockExists,
            boolean entityExists,
            boolean blockAdded,
            boolean entityAdded,
            boolean blockedBlock,
            boolean invalid
    ) {
        static AddTargetResult invalid(String rawId) {
            return new AddTargetResult(Identifier.tryParse("minecraft:air"), false, false, false, false, false, true);
        }

        boolean exists() {
            return blockExists || entityExists;
        }

        boolean added() {
            return blockAdded || entityAdded;
        }
    }

    public record RemoveTargetResult(
            Identifier id,
            boolean removedBlock,
            boolean removedEntity,
            boolean invalid
    ) {
        static RemoveTargetResult invalidResult() {
            return new RemoveTargetResult(Identifier.parse("minecraft:air"), false, false, true);
        }

        boolean removed() {
            return removedBlock || removedEntity;
        }
    }
}
