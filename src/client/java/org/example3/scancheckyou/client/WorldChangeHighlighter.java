package org.example3.scancheckyou.client;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

public final class WorldChangeHighlighter {
    private static final int SCAN_RADIUS_XZ = 9;
    private static final int SCAN_RADIUS_Y = 4;
    private static final int RELOADED_CHUNK_SCAN_RADIUS_Y = 16;
    private static final int RELOADED_CHUNK_SCANS_PER_TICK = 1;
    private static final int SCAN_INTERVAL_TICKS = 10;
    private static final int SAVE_INTERVAL_TICKS = 20 * 30;
    private static final int MAX_REMEMBERED_BLOCKS = 250_000;
    private static final int MAX_RENDERED_MARKS = 768;
    private static final int MAX_RENDER_DISTANCE_SQUARED = 96 * 96;
    private static final int RED_STROKE = 0xFFFF2020;
    private static final int RED_FILL = 0x55FF0000;
    private static final GizmoStyle CHANGED_BLOCK_STYLE = GizmoStyle.strokeAndFill(RED_STROKE, 4.0F, RED_FILL);
    private static final Path STORAGE_DIR = ScanCheckYouPaths.configDir().resolve("world_change_memory");
    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private static final Map<Long, Integer> rememberedBlocks = new LinkedHashMap<>();
    private static final Map<Long, ChangeRecord> changeDetails = new LinkedHashMap<>();
    private static final Set<Long> changedBlocks = new LinkedHashSet<>();
    private static final Queue<Long> pendingReloadedChunkScans = new ArrayDeque<>();
    private static String activeWorldKey;
    private static boolean dirty;
    private static int ticks;

    private WorldChangeHighlighter() {
    }

    public static void initialize() {
        ClientTickEvents.END_CLIENT_TICK.register(WorldChangeHighlighter::tick);
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> pendingReloadedChunkScans.add(chunk.getPos().pack()));
        LevelRenderEvents.BEFORE_GIZMOS.register(context -> renderChangedBlocks());
    }

    public static int clearAllCaches() {
        int deletedFiles = 0;
        rememberedBlocks.clear();
        changeDetails.clear();
        changedBlocks.clear();
        pendingReloadedChunkScans.clear();
        dirty = false;

        if (Files.isDirectory(STORAGE_DIR)) {
            try (DirectoryStream<Path> files = Files.newDirectoryStream(STORAGE_DIR)) {
                for (Path file : files) {
                    if (Files.isRegularFile(file)) {
                        Files.deleteIfExists(file);
                        deletedFiles++;
                    }
                }
            } catch (IOException ignored) {
            }
        }

        return deletedFiles;
    }

    public static List<Component> describeLookedAtChange(Minecraft client) {
        if (!(client.hitResult instanceof BlockHitResult blockHitResult) || client.hitResult.getType() != HitResult.Type.BLOCK) {
            return List.of(Component.literal("Look at a block first."));
        }

        BlockPos pos = blockHitResult.getBlockPos();
        long packedPos = pos.asLong();
        Integer rememberedStateId = rememberedBlocks.get(packedPos);
        ChangeRecord record = changeDetails.get(packedPos);
        List<Component> lines = new ArrayList<>();

        if (record == null) {
            if (rememberedStateId == null) {
                lines.add(Component.literal("No cache for block " + formatPos(pos) + " yet."));
            } else {
                lines.add(Component.literal("No change detected at " + formatPos(pos) + "."));
                lines.add(Component.literal("Remembered as: " + stateName(rememberedStateId)));
            }
            return lines;
        }

        lines.add(Component.literal("Change info for " + formatPos(pos) + ":"));
        lines.add(Component.literal("Original: " + stateName(record.originalStateId)));
        lines.add(Component.literal("Current: " + stateName(record.currentStateId)));
        lines.add(Component.literal("First detected: " + formatTime(record.firstDetectedAtMillis)));
        lines.add(Component.literal("Last detected: " + formatTime(record.lastDetectedAtMillis)));

        if (record.brokenDetectedAtMillis > 0) {
            lines.add(Component.literal("Broken/replaced detected: " + formatTime(record.brokenDetectedAtMillis)));
        }

        if (record.placedDetectedAtMillis > 0) {
            lines.add(Component.literal("Placed/replaced detected: " + formatTime(record.placedDetectedAtMillis)));
        }

        String suspects = ClientActivityLogger.describeSuspectsNear(pos);
        if (!suspects.isEmpty()) {
            lines.add(Component.literal("Players seen nearby recently: " + suspects));
        }

        lines.add(Component.literal("Client-side time only; exact server time is unavailable if the chunk was unloaded."));
        return lines;
    }

    public static String currentWorldKey(Minecraft client) {
        if (activeWorldKey != null) {
            return activeWorldKey;
        }

        if (client.level == null) {
            return "unknown";
        }

        return createWorldKey(client);
    }

    private static void tick(Minecraft client) {
        ticks++;

        if (client.level == null || client.player == null) {
            unloadActiveWorld();
            return;
        }

        String worldKey = createWorldKey(client);
        if (!worldKey.equals(activeWorldKey)) {
            switchWorld(worldKey);
        }

        if (!ScanCheckYouHighlighterConfig.isEnabled()) {
            if (dirty && ticks % SAVE_INTERVAL_TICKS == 0) {
                saveActiveWorld();
            }
            return;
        }

        scanPendingReloadedChunks(client.level, client.player.blockPosition());

        if (ticks % SCAN_INTERVAL_TICKS == 0) {
            scanAroundPlayer(client.level, client.player.blockPosition());
        }

        if (dirty && ticks % SAVE_INTERVAL_TICKS == 0) {
            saveActiveWorld();
        }
    }

    private static void scanPendingReloadedChunks(ClientLevel level, BlockPos center) {
        for (int scanned = 0; scanned < RELOADED_CHUNK_SCANS_PER_TICK; scanned++) {
            Long packedChunkPos = pendingReloadedChunkScans.poll();
            if (packedChunkPos == null) {
                return;
            }

            ChunkPos chunkPos = ChunkPos.unpack(packedChunkPos);
            scanChunkSlice(level, chunkPos, center);
        }
    }

    private static void scanChunkSlice(ClientLevel level, ChunkPos chunkPos, BlockPos center) {
        int minY = center.getY() - RELOADED_CHUNK_SCAN_RADIUS_Y;
        int maxY = center.getY() + RELOADED_CHUNK_SCAN_RADIUS_Y;

        for (int x = chunkPos.getMinBlockX(); x <= chunkPos.getMaxBlockX(); x++) {
            for (int z = chunkPos.getMinBlockZ(); z <= chunkPos.getMaxBlockZ(); z++) {
                for (int y = minY; y <= maxY; y++) {
                    BlockPos pos = new BlockPos(x, y, z);
                    if (level.isOutsideBuildHeight(pos) || !level.isLoaded(pos)) {
                        continue;
                    }

                    compareOrRemember(level, pos);
                }
            }
        }
    }

    private static void scanAroundPlayer(ClientLevel level, BlockPos center) {
        int minX = center.getX() - SCAN_RADIUS_XZ;
        int maxX = center.getX() + SCAN_RADIUS_XZ;
        int minY = center.getY() - SCAN_RADIUS_Y;
        int maxY = center.getY() + SCAN_RADIUS_Y;
        int minZ = center.getZ() - SCAN_RADIUS_XZ;
        int maxZ = center.getZ() + SCAN_RADIUS_XZ;

        for (BlockPos pos : BlockPos.betweenClosed(minX, minY, minZ, maxX, maxY, maxZ)) {
            if (!level.isLoaded(pos)) {
                continue;
            }

            compareOrRemember(level, pos);
        }
    }

    private static void compareOrRemember(ClientLevel level, BlockPos pos) {
        long packedPos = pos.asLong();
        BlockState currentState = level.getBlockState(pos);
        int currentStateId = Block.getId(currentState);
        Integer rememberedStateId = rememberedBlocks.get(packedPos);

        if (rememberedStateId == null) {
            rememberBlock(packedPos, currentStateId);
            return;
        }

        if (rememberedStateId == currentStateId) {
            if (changedBlocks.remove(packedPos)) {
                changeDetails.remove(packedPos);
                dirty = true;
            }
        } else if (changedBlocks.add(packedPos)) {
            recordChange(packedPos, rememberedStateId, currentStateId);
            dirty = true;
        } else {
            ChangeRecord record = changeDetails.get(packedPos);
            if (record == null || record.currentStateId != currentStateId) {
                recordChange(packedPos, rememberedStateId, currentStateId);
            }
        }
    }

    private static void recordChange(long packedPos, int originalStateId, int currentStateId) {
        long now = System.currentTimeMillis();
        ChangeRecord record = changeDetails.get(packedPos);
        int previousStateId = record == null ? originalStateId : record.currentStateId;

        if (record == null) {
            record = new ChangeRecord(originalStateId, currentStateId, now);
            changeDetails.put(packedPos, record);
        } else {
            record.currentStateId = currentStateId;
            record.lastDetectedAtMillis = now;
        }

        boolean originalAir = isAir(originalStateId);
        boolean previousAir = isAir(previousStateId);
        boolean currentAir = isAir(currentStateId);

        if (!originalAir && currentStateId != originalStateId) {
            record.markBroken(now);
        }

        if (originalAir && !currentAir) {
            record.markPlaced(now);
        }

        if (!previousAir && currentAir) {
            record.markBroken(now);
        }

        if (previousAir && !currentAir) {
            record.markPlaced(now);
        }

        if (!originalAir && !currentAir && currentStateId != originalStateId) {
            record.markBroken(now);
            record.markPlaced(now);
        }

        if (record.currentStateId != currentStateId) {
            record.currentStateId = currentStateId;
        }

        if (record.lastDetectedAtMillis != now) {
            record.lastDetectedAtMillis = now;
        }

        dirty = true;
    }

    private static boolean isAir(int stateId) {
        return Block.stateById(stateId).isAir();
    }

    private static String stateName(int stateId) {
        BlockState state = Block.stateById(stateId);
        Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        if (id == null) {
            return "unknown_state_" + stateId;
        }

        return id.toString();
    }

    private static String formatTime(long millis) {
        return millis <= 0 ? "unknown" : TIME_FORMATTER.format(Instant.ofEpochMilli(millis));
    }

    private static String formatPos(BlockPos pos) {
        return pos.getX() + " " + pos.getY() + " " + pos.getZ();
    }

    private static final class ChangeRecord {
        private final int originalStateId;
        private int currentStateId;
        private final long firstDetectedAtMillis;
        private long lastDetectedAtMillis;
        private long brokenDetectedAtMillis;
        private long placedDetectedAtMillis;

        private ChangeRecord(int originalStateId, int currentStateId, long detectedAtMillis) {
            this.originalStateId = originalStateId;
            this.currentStateId = currentStateId;
            this.firstDetectedAtMillis = detectedAtMillis;
            this.lastDetectedAtMillis = detectedAtMillis;
        }

        private ChangeRecord(
                int originalStateId,
                int currentStateId,
                long firstDetectedAtMillis,
                long lastDetectedAtMillis,
                long brokenDetectedAtMillis,
                long placedDetectedAtMillis
        ) {
            this.originalStateId = originalStateId;
            this.currentStateId = currentStateId;
            this.firstDetectedAtMillis = firstDetectedAtMillis;
            this.lastDetectedAtMillis = lastDetectedAtMillis;
            this.brokenDetectedAtMillis = brokenDetectedAtMillis;
            this.placedDetectedAtMillis = placedDetectedAtMillis;
        }

        private void markBroken(long millis) {
            if (brokenDetectedAtMillis == 0) {
                brokenDetectedAtMillis = millis;
            }
        }

        private void markPlaced(long millis) {
            if (placedDetectedAtMillis == 0) {
                placedDetectedAtMillis = millis;
            }
        }
    }

    private static String serializeChangeRecord(long packedPos, ChangeRecord record) {
        return packedPos + " "
                + record.originalStateId + " "
                + record.currentStateId + " "
                + record.firstDetectedAtMillis + " "
                + record.lastDetectedAtMillis + " "
                + record.brokenDetectedAtMillis + " "
                + record.placedDetectedAtMillis;
    }

    private static ChangeRecord parseChangeRecord(String line) {
        String[] parts = line.split(" ");
        if (parts.length != 7) {
            return null;
        }

        long packedPos = Long.parseLong(parts[0]);
        ChangeRecord record = new ChangeRecord(
                Integer.parseInt(parts[1]),
                Integer.parseInt(parts[2]),
                Long.parseLong(parts[3]),
                Long.parseLong(parts[4]),
                Long.parseLong(parts[5]),
                Long.parseLong(parts[6])
        );
        changeDetails.put(packedPos, record);
        changedBlocks.add(packedPos);
        return record;
    }

    private static Path activeWorldChangesFile() {
        String encodedKey = Base64.getUrlEncoder().withoutPadding().encodeToString(activeWorldKey.getBytes(StandardCharsets.UTF_8));
        return STORAGE_DIR.resolve(encodedKey + ".changes.txt");
    }

    private static void rememberBlock(long packedPos, int stateId) {
        rememberedBlocks.put(packedPos, stateId);
        dirty = true;

        while (rememberedBlocks.size() > MAX_REMEMBERED_BLOCKS) {
            Iterator<Long> iterator = rememberedBlocks.keySet().iterator();
            if (!iterator.hasNext()) {
                return;
            }

            Long oldestPos = iterator.next();
            iterator.remove();
            changedBlocks.remove(oldestPos);
            changeDetails.remove(oldestPos);
        }
    }

    private static void renderChangedBlocks() {
        Minecraft client = Minecraft.getInstance();
        if (!ScanCheckYouHighlighterConfig.isEnabled() || client.level == null || client.player == null || changedBlocks.isEmpty()) {
            return;
        }

        BlockPos playerPos = client.player.blockPosition();
        int rendered = 0;

        for (Long packedPos : changedBlocks) {
            BlockPos pos = BlockPos.of(packedPos);
            if (!isCloseEnough(playerPos, pos) || !client.level.isLoaded(pos)) {
                continue;
            }

            Gizmos.cuboid(pos, 0.03F, CHANGED_BLOCK_STYLE).setAlwaysOnTop();
            rendered++;

            if (rendered >= MAX_RENDERED_MARKS) {
                return;
            }
        }
    }

    private static boolean isCloseEnough(BlockPos playerPos, BlockPos changedPos) {
        long dx = (long) playerPos.getX() - changedPos.getX();
        long dy = (long) playerPos.getY() - changedPos.getY();
        long dz = (long) playerPos.getZ() - changedPos.getZ();
        return dx * dx + dy * dy + dz * dz <= MAX_RENDER_DISTANCE_SQUARED;
    }

    private static void switchWorld(String worldKey) {
        saveActiveWorld();
        activeWorldKey = worldKey;
        rememberedBlocks.clear();
        changeDetails.clear();
        changedBlocks.clear();
        pendingReloadedChunkScans.clear();
        dirty = false;
        loadActiveWorld();
    }

    private static void unloadActiveWorld() {
        if (activeWorldKey == null) {
            return;
        }

        saveActiveWorld();
        activeWorldKey = null;
        rememberedBlocks.clear();
        changeDetails.clear();
        changedBlocks.clear();
        pendingReloadedChunkScans.clear();
        dirty = false;
    }

    private static String createWorldKey(Minecraft client) {
        String placeKey = "unknown";
        ServerData serverData = client.getCurrentServer();
        if (serverData != null) {
            placeKey = "server:" + serverData.ip;
        } else {
            IntegratedServer server = client.getSingleplayerServer();
            if (server != null) {
                placeKey = "singleplayer:" + server.getWorldData().getLevelName();
            }
        }

        String dimensionKey = client.level.dimension().identifier().toString();
        return placeKey + "|" + dimensionKey;
    }

    private static Path activeWorldFile() {
        String encodedKey = Base64.getUrlEncoder().withoutPadding().encodeToString(activeWorldKey.getBytes(StandardCharsets.UTF_8));
        return STORAGE_DIR.resolve(encodedKey + ".txt");
    }

    private static void loadActiveWorld() {
        if (activeWorldKey == null) {
            return;
        }

        Path file = activeWorldFile();
        if (!Files.isRegularFile(file)) {
            return;
        }

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }

                String[] parts = line.split(" ", 2);
                if (parts.length != 2) {
                    continue;
                }

                rememberedBlocks.put(Long.parseLong(parts[0]), Integer.parseInt(parts[1]));
            }
        } catch (IOException | NumberFormatException ignored) {
            rememberedBlocks.clear();
            changeDetails.clear();
            changedBlocks.clear();
        }

        loadActiveWorldChanges();
    }

    private static void loadActiveWorldChanges() {
        if (activeWorldKey == null) {
            return;
        }

        Path file = activeWorldChangesFile();
        if (!Files.isRegularFile(file)) {
            return;
        }

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }

                parseChangeRecord(line);
            }
        } catch (IOException | NumberFormatException ignored) {
            changeDetails.clear();
            changedBlocks.clear();
        }
    }

    private static void saveActiveWorld() {
        if (!dirty || activeWorldKey == null) {
            return;
        }

        try {
            Files.createDirectories(STORAGE_DIR);
            Path file = activeWorldFile();
            Path tempFile = file.resolveSibling(file.getFileName() + ".tmp");

            try (BufferedWriter writer = Files.newBufferedWriter(tempFile, StandardCharsets.UTF_8)) {
                writer.write("# scancheckyou world change memory v1");
                writer.newLine();

                for (Map.Entry<Long, Integer> entry : rememberedBlocks.entrySet()) {
                    writer.write(Long.toString(entry.getKey()));
                    writer.write(' ');
                    writer.write(Integer.toString(entry.getValue()));
                    writer.newLine();
                }
            }

            moveReplacing(tempFile, file);
            saveActiveWorldChanges();
            dirty = false;
        } catch (IOException ignored) {
        }
    }

    private static void saveActiveWorldChanges() throws IOException {
        Path file = activeWorldChangesFile();
        if (changeDetails.isEmpty()) {
            Files.deleteIfExists(file);
            return;
        }

        Path tempFile = file.resolveSibling(file.getFileName() + ".tmp");

        try (BufferedWriter writer = Files.newBufferedWriter(tempFile, StandardCharsets.UTF_8)) {
            writer.write("# scancheckyou world change details v1");
            writer.newLine();

            for (Map.Entry<Long, ChangeRecord> entry : changeDetails.entrySet()) {
                writer.write(serializeChangeRecord(entry.getKey(), entry.getValue()));
                writer.newLine();
            }
        }

        moveReplacing(tempFile, file);
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
