package org.example3.scancheckyou.client;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

public final class ClientActivityLogger {
    private static final int NEARBY_SCAN_INTERVAL_TICKS = 20;
    private static final int NEARBY_SAVE_INTERVAL_TICKS = 20 * 30;
    private static final double NEARBY_RADIUS = 64.0D;
    private static final double SUSPECT_RADIUS = 96.0D;
    private static final long SUSPECT_WINDOW_MILLIS = 10 * 60 * 1000L;
    private static final int MAX_NEARBY_REPORT_LINES = 12;
    private static final Path CONFIG_DIR = ScanCheckYouPaths.configDir();
    private static final Path AFK_CONFIG_FILE = CONFIG_DIR.resolve("afk_watch.txt");
    private static final Path NEARBY_FILE = CONFIG_DIR.resolve("nearby_players.txt");
    private static final Path CONTAINER_FILE = CONFIG_DIR.resolve("container_snapshots.txt");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private static final Map<UUID, NearbyObservation> nearbyPlayers = new LinkedHashMap<>();
    private static final Map<String, Map<String, Integer>> containerSnapshots = new HashMap<>();
    private static final List<Component> lastContainerReport = new ArrayList<>();
    private static boolean afkLoggingEnabled;
    private static boolean dirtyNearby;
    private static boolean dirtyContainers;
    private static int ticks;
    private static int activeContainerId = -1;
    private static String activeContainerKey;
    private static Map<String, Integer> activeContainerSnapshot = Map.of();

    private ClientActivityLogger() {
    }

    public static void initialize() {
        loadAfkConfig();
        loadNearbyPlayers();
        loadContainerSnapshots();
        ClientTickEvents.END_CLIENT_TICK.register(ClientActivityLogger::tick);
    }

    public static boolean isAfkLoggingEnabled() {
        return afkLoggingEnabled;
    }

    public static void setAfkLoggingEnabled(boolean enabled) {
        afkLoggingEnabled = enabled;
        saveAfkConfig();
    }

    public static List<Component> describeNearbyPlayers() {
        List<Component> lines = new ArrayList<>();
        lines.add(Component.literal("AFK nearby log: " + (afkLoggingEnabled ? "on" : "off")));

        if (nearbyPlayers.isEmpty()) {
            lines.add(Component.literal("No players recorded nearby yet."));
            return lines;
        }

        nearbyPlayers.values().stream()
                .sorted(Comparator.comparingLong((NearbyObservation observation) -> observation.lastSeenAtMillis).reversed())
                .limit(MAX_NEARBY_REPORT_LINES)
                .forEach(observation -> lines.add(Component.literal(
                        observation.name
                                + " last seen " + formatTime(observation.lastSeenAtMillis)
                                + " at " + formatPos(observation.lastX, observation.lastY, observation.lastZ)
                                + ", min distance " + Math.round(observation.minDistance)
                )));

        return lines;
    }

    public static String describeSuspectsNear(BlockPos pos) {
        long cutoff = System.currentTimeMillis() - SUSPECT_WINDOW_MILLIS;

        return nearbyPlayers.values().stream()
                .filter(observation -> observation.lastSeenAtMillis >= cutoff)
                .filter(observation -> distanceSquared(observation.lastX, observation.lastY, observation.lastZ, pos) <= SUSPECT_RADIUS * SUSPECT_RADIUS)
                .sorted(Comparator.comparingLong((NearbyObservation observation) -> observation.lastSeenAtMillis).reversed())
                .limit(5)
                .map(observation -> observation.name + " (" + Math.round(Math.sqrt(distanceSquared(observation.lastX, observation.lastY, observation.lastZ, pos))) + "m)")
                .collect(Collectors.joining(", "));
    }

    public static List<Component> describeLastContainerReport() {
        if (lastContainerReport.isEmpty()) {
            return List.of(Component.literal("No container changes reported this session."));
        }

        return List.copyOf(lastContainerReport);
    }

    private static void tick(Minecraft client) {
        ticks++;

        if (client.level == null || client.player == null) {
            closeActiveContainer();
            activeContainerId = -1;
            activeContainerKey = null;
            activeContainerSnapshot = Map.of();
            return;
        }

        if (afkLoggingEnabled && ticks % NEARBY_SCAN_INTERVAL_TICKS == 0) {
            scanNearbyPlayers(client);
        }

        trackContainer(client);

        if (dirtyNearby && ticks % NEARBY_SAVE_INTERVAL_TICKS == 0) {
            saveNearbyPlayers();
        }

        if (dirtyContainers && ticks % NEARBY_SAVE_INTERVAL_TICKS == 0) {
            saveContainerSnapshots();
        }
    }

    private static void scanNearbyPlayers(Minecraft client) {
        for (Player player : client.level.players()) {
            if (player == client.player) {
                continue;
            }

            double distanceSquared = distanceSquared(client.player.getX(), client.player.getY(), client.player.getZ(), player.blockPosition());
            if (distanceSquared > NEARBY_RADIUS * NEARBY_RADIUS) {
                continue;
            }

            UUID uuid = player.getUUID();
            NearbyObservation observation = nearbyPlayers.get(uuid);
            long now = System.currentTimeMillis();
            double distance = Math.sqrt(distanceSquared);

            if (observation == null) {
                observation = new NearbyObservation(uuid, player.getScoreboardName(), now);
                nearbyPlayers.put(uuid, observation);
            }

            observation.name = player.getScoreboardName();
            observation.lastSeenAtMillis = now;
            observation.lastX = player.getX();
            observation.lastY = player.getY();
            observation.lastZ = player.getZ();
            observation.minDistance = Math.min(observation.minDistance, distance);
            dirtyNearby = true;
        }
    }

    private static void trackContainer(Minecraft client) {
        if (!(client.screen instanceof AbstractContainerScreen<?> screen) || !(screen.getMenu() instanceof ChestMenu chestMenu)) {
            closeActiveContainer();
            return;
        }

        String containerKey = getLookedAtContainerKey(client, screen);
        if (containerKey == null) {
            return;
        }

        if (activeContainerId != chestMenu.containerId || !containerKey.equals(activeContainerKey)) {
            openContainer(client, chestMenu, containerKey);
        }

        activeContainerSnapshot = snapshotContainer(chestMenu.getContainer());
    }

    private static void openContainer(Minecraft client, ChestMenu chestMenu, String containerKey) {
        closeActiveContainer();

        Map<String, Integer> currentSnapshot = snapshotContainer(chestMenu.getContainer());
        Map<String, Integer> previousSnapshot = containerSnapshots.get(containerKey);

        activeContainerId = chestMenu.containerId;
        activeContainerKey = containerKey;
        activeContainerSnapshot = currentSnapshot;

        if (previousSnapshot != null && !previousSnapshot.equals(currentSnapshot)) {
            reportContainerDifference(client, containerKey, previousSnapshot, currentSnapshot);
        }
    }

    private static void closeActiveContainer() {
        if (activeContainerKey == null) {
            return;
        }

        containerSnapshots.put(activeContainerKey, Map.copyOf(activeContainerSnapshot));
        dirtyContainers = true;
        saveContainerSnapshots();
        activeContainerId = -1;
        activeContainerKey = null;
        activeContainerSnapshot = Map.of();
    }

    private static Map<String, Integer> snapshotContainer(Container container) {
        Map<String, Integer> items = new LinkedHashMap<>();

        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            ItemStack stack = container.getItem(slot);
            if (stack.isEmpty()) {
                continue;
            }

            Identifier itemId = BuiltInRegistries.ITEM.getKey(stack.getItem());
            if (itemId != null) {
                items.merge(itemId.toString(), stack.getCount(), Integer::sum);
            }
        }

        return items;
    }

    private static void reportContainerDifference(Minecraft client, String containerKey, Map<String, Integer> previous, Map<String, Integer> current) {
        lastContainerReport.clear();
        lastContainerReport.add(Component.literal("Container changed: " + readableContainerKey(containerKey)));

        String removed = describeItemDelta(previous, current);
        String added = describeItemDelta(current, previous);
        if (!removed.isEmpty()) {
            lastContainerReport.add(Component.literal("Removed: " + removed));
        }
        if (!added.isEmpty()) {
            lastContainerReport.add(Component.literal("Added: " + added));
        }

        BlockPos pos = parseContainerPos(containerKey);
        if (pos != null) {
            String suspects = describeSuspectsNear(pos);
            if (!suspects.isEmpty()) {
                lastContainerReport.add(Component.literal("Players seen nearby recently: " + suspects));
            }
        }

        lastContainerReport.add(Component.literal("Client-side: exact thief is unavailable without server logs."));
        for (Component line : lastContainerReport) {
            client.player.sendSystemMessage(line);
        }
    }

    private static String describeItemDelta(Map<String, Integer> from, Map<String, Integer> to) {
        List<String> parts = new ArrayList<>();

        for (Map.Entry<String, Integer> entry : from.entrySet()) {
            int delta = entry.getValue() - to.getOrDefault(entry.getKey(), 0);
            if (delta > 0) {
                parts.add(delta + "x " + entry.getKey());
            }
        }

        return String.join(", ", parts);
    }

    private static String getLookedAtContainerKey(Minecraft client, AbstractContainerScreen<?> screen) {
        BlockPos pos = null;
        if (client.hitResult instanceof BlockHitResult blockHitResult && client.hitResult.getType() == HitResult.Type.BLOCK) {
            BlockPos hitPos = blockHitResult.getBlockPos();
            if (client.player.blockPosition().distSqr(hitPos) <= 64.0D && isTrackedContainerBlock(client.level.getBlockState(hitPos).getBlock())) {
                pos = hitPos;
            }
        }

        if (pos == null) {
            return null;
        }

        return WorldChangeHighlighter.currentWorldKey(client) + "|" + pos.getX() + "," + pos.getY() + "," + pos.getZ() + "|" + screen.getTitle().getString();
    }

    private static boolean isTrackedContainerBlock(Block block) {
        return block == Blocks.CHEST
                || block == Blocks.TRAPPED_CHEST
                || block == Blocks.BARREL
                || block == Blocks.COPPER_CHEST
                || block == Blocks.EXPOSED_COPPER_CHEST
                || block == Blocks.WEATHERED_COPPER_CHEST
                || block == Blocks.OXIDIZED_COPPER_CHEST
                || block == Blocks.WAXED_COPPER_CHEST
                || block == Blocks.WAXED_EXPOSED_COPPER_CHEST
                || block == Blocks.WAXED_WEATHERED_COPPER_CHEST
                || block == Blocks.WAXED_OXIDIZED_COPPER_CHEST
                || block == Blocks.SHULKER_BOX
                || block == Blocks.WHITE_SHULKER_BOX
                || block == Blocks.ORANGE_SHULKER_BOX
                || block == Blocks.MAGENTA_SHULKER_BOX
                || block == Blocks.LIGHT_BLUE_SHULKER_BOX
                || block == Blocks.YELLOW_SHULKER_BOX
                || block == Blocks.LIME_SHULKER_BOX
                || block == Blocks.PINK_SHULKER_BOX
                || block == Blocks.GRAY_SHULKER_BOX
                || block == Blocks.LIGHT_GRAY_SHULKER_BOX
                || block == Blocks.CYAN_SHULKER_BOX
                || block == Blocks.PURPLE_SHULKER_BOX
                || block == Blocks.BLUE_SHULKER_BOX
                || block == Blocks.BROWN_SHULKER_BOX
                || block == Blocks.GREEN_SHULKER_BOX
                || block == Blocks.RED_SHULKER_BOX
                || block == Blocks.BLACK_SHULKER_BOX;
    }

    private static String readableContainerKey(String key) {
        String[] parts = key.split("\\|");
        return parts.length >= 2 ? parts[1] : key;
    }

    private static BlockPos parseContainerPos(String key) {
        String[] parts = key.split("\\|");
        if (parts.length < 2) {
            return null;
        }

        String[] coords = parts[1].split(",");
        if (coords.length != 3) {
            return null;
        }

        try {
            return new BlockPos(Integer.parseInt(coords[0]), Integer.parseInt(coords[1]), Integer.parseInt(coords[2]));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static double distanceSquared(double x, double y, double z, BlockPos pos) {
        double dx = x - pos.getX();
        double dy = y - pos.getY();
        double dz = z - pos.getZ();
        return dx * dx + dy * dy + dz * dz;
    }

    private static String formatPos(double x, double y, double z) {
        return Math.round(x) + " " + Math.round(y) + " " + Math.round(z);
    }

    private static String formatTime(long millis) {
        return TIME_FORMATTER.format(Instant.ofEpochMilli(millis));
    }

    private static void loadAfkConfig() {
        if (!Files.isRegularFile(AFK_CONFIG_FILE)) {
            saveAfkConfig();
            return;
        }

        try (BufferedReader reader = Files.newBufferedReader(AFK_CONFIG_FILE, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("enabled=")) {
                    afkLoggingEnabled = Boolean.parseBoolean(line.substring("enabled=".length()));
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void saveAfkConfig() {
        try {
            Files.createDirectories(CONFIG_DIR);
            try (BufferedWriter writer = Files.newBufferedWriter(AFK_CONFIG_FILE, StandardCharsets.UTF_8)) {
                writer.write("enabled=" + afkLoggingEnabled);
                writer.newLine();
            }
        } catch (IOException ignored) {
        }
    }

    private static void loadNearbyPlayers() {
        if (!Files.isRegularFile(NEARBY_FILE)) {
            return;
        }

        try (BufferedReader reader = Files.newBufferedReader(NEARBY_FILE, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split("\t");
                if (parts.length != 8) {
                    continue;
                }

                UUID uuid = UUID.fromString(parts[0]);
                NearbyObservation observation = new NearbyObservation(uuid, decode(parts[1]), Long.parseLong(parts[2]));
                observation.lastSeenAtMillis = Long.parseLong(parts[3]);
                observation.lastX = Double.parseDouble(parts[4]);
                observation.lastY = Double.parseDouble(parts[5]);
                observation.lastZ = Double.parseDouble(parts[6]);
                observation.minDistance = Double.parseDouble(parts[7]);
                nearbyPlayers.put(uuid, observation);
            }
        } catch (IOException | IllegalArgumentException ignored) {
            nearbyPlayers.clear();
        }
    }

    private static void saveNearbyPlayers() {
        try {
            Files.createDirectories(CONFIG_DIR);
            try (BufferedWriter writer = Files.newBufferedWriter(NEARBY_FILE, StandardCharsets.UTF_8)) {
                for (NearbyObservation observation : nearbyPlayers.values()) {
                    writer.write(observation.uuid + "\t"
                            + encode(observation.name) + "\t"
                            + observation.firstSeenAtMillis + "\t"
                            + observation.lastSeenAtMillis + "\t"
                            + observation.lastX + "\t"
                            + observation.lastY + "\t"
                            + observation.lastZ + "\t"
                            + observation.minDistance);
                    writer.newLine();
                }
            }
            dirtyNearby = false;
        } catch (IOException ignored) {
        }
    }

    private static void loadContainerSnapshots() {
        if (!Files.isRegularFile(CONTAINER_FILE)) {
            return;
        }

        try (BufferedReader reader = Files.newBufferedReader(CONTAINER_FILE, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                String[] parts = line.split("\t", 2);
                if (parts.length != 2) {
                    continue;
                }

                containerSnapshots.put(decode(parts[0]), parseSnapshot(parts[1]));
            }
        } catch (IOException | IllegalArgumentException ignored) {
            containerSnapshots.clear();
        }
    }

    private static void saveContainerSnapshots() {
        try {
            Files.createDirectories(CONFIG_DIR);
            try (BufferedWriter writer = Files.newBufferedWriter(CONTAINER_FILE, StandardCharsets.UTF_8)) {
                for (Map.Entry<String, Map<String, Integer>> entry : containerSnapshots.entrySet()) {
                    writer.write(encode(entry.getKey()) + "\t" + serializeSnapshot(entry.getValue()));
                    writer.newLine();
                }
            }
            dirtyContainers = false;
        } catch (IOException ignored) {
        }
    }

    private static String serializeSnapshot(Map<String, Integer> snapshot) {
        return snapshot.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + entry.getValue())
                .collect(Collectors.joining(","));
    }

    private static Map<String, Integer> parseSnapshot(String raw) {
        Map<String, Integer> snapshot = new LinkedHashMap<>();
        if (raw.isEmpty()) {
            return snapshot;
        }

        for (String part : raw.split(",")) {
            String[] item = part.split("=", 2);
            if (item.length == 2) {
                snapshot.put(item[0], Integer.parseInt(item[1]));
            }
        }

        return snapshot;
    }

    private static String encode(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String value) {
        return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }

    private static final class NearbyObservation {
        private final UUID uuid;
        private String name;
        private final long firstSeenAtMillis;
        private long lastSeenAtMillis;
        private double lastX;
        private double lastY;
        private double lastZ;
        private double minDistance = Double.MAX_VALUE;

        private NearbyObservation(UUID uuid, String name, long firstSeenAtMillis) {
            this.uuid = uuid;
            this.name = name;
            this.firstSeenAtMillis = firstSeenAtMillis;
            this.lastSeenAtMillis = firstSeenAtMillis;
        }
    }
}
