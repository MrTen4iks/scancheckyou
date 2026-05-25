package org.example3.scancheckyou.client;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.gizmos.GizmoStyle;
import net.minecraft.gizmos.Gizmos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.util.LinkedHashSet;
import java.util.Set;

public final class TargetHighlighter {
    private static final int SCAN_RADIUS_XZ = 32;
    private static final int SCAN_RADIUS_Y = 16;
    private static final int SCAN_INTERVAL_TICKS = 10;
    private static final int MAX_RENDERED_TARGETS = 1024;
    private static final int MAX_RENDER_DISTANCE_SQUARED = 96 * 96;
    private static final GizmoStyle TARGET_BLOCK_STYLE = GizmoStyle.strokeAndFill(0xFFFF4040, 4.0F, 0x55FF0000);
    private static final GizmoStyle TARGET_ENTITY_STYLE = GizmoStyle.strokeAndFill(0xFFFFD000, 4.0F, 0x55FFAA00);

    private static final Set<Long> trackedBlockPositions = new LinkedHashSet<>();
    private static int ticks;

    private TargetHighlighter() {
    }

    public static void initialize() {
        ClientTickEvents.END_CLIENT_TICK.register(TargetHighlighter::tick);
        LevelRenderEvents.BEFORE_GIZMOS.register(context -> renderTargets());
    }

    private static void tick(Minecraft client) {
        ticks++;

        if (!ScanCheckYouHighlighterConfig.isEnabled() || client.level == null || client.player == null) {
            trackedBlockPositions.clear();
            return;
        }

        if (ticks % SCAN_INTERVAL_TICKS == 0) {
            scanTrackedBlocks(client.level, client.player.blockPosition());
        }
    }

    private static void scanTrackedBlocks(ClientLevel level, BlockPos center) {
        trackedBlockPositions.clear();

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

            BlockState state = level.getBlockState(pos);
            if (ScanCheckYouHighlighterConfig.isTrackedBlock(state.getBlock())) {
                trackedBlockPositions.add(pos.asLong());
            }
        }
    }

    private static void renderTargets() {
        Minecraft client = Minecraft.getInstance();
        if (!ScanCheckYouHighlighterConfig.isEnabled() || client.level == null || client.player == null) {
            return;
        }

        BlockPos playerPos = client.player.blockPosition();
        int rendered = renderBlocks(client.level, playerPos);
        renderEntities(client, playerPos, rendered);
    }

    private static int renderBlocks(ClientLevel level, BlockPos playerPos) {
        int rendered = 0;

        for (Long packedPos : trackedBlockPositions) {
            BlockPos pos = BlockPos.of(packedPos);
            if (!isCloseEnough(playerPos, pos) || !level.isLoaded(pos)) {
                continue;
            }

            BlockState state = level.getBlockState(pos);
            if (!ScanCheckYouHighlighterConfig.isTrackedBlock(state.getBlock())) {
                continue;
            }

            Gizmos.cuboid(pos, 0.03F, TARGET_BLOCK_STYLE).setAlwaysOnTop();
            rendered++;

            if (rendered >= MAX_RENDERED_TARGETS) {
                return rendered;
            }
        }

        return rendered;
    }

    private static void renderEntities(Minecraft client, BlockPos playerPos, int rendered) {
        for (Entity entity : client.level.entitiesForRendering()) {
            if (entity instanceof Player || entity.isRemoved() || !entity.isAlive()) {
                continue;
            }

            if (!ScanCheckYouHighlighterConfig.isTrackedEntity(entity.getType()) || !isCloseEnough(playerPos, entity.blockPosition())) {
                continue;
            }

            AABB box = entity.getBoundingBox().inflate(0.12D);
            Gizmos.cuboid(box, TARGET_ENTITY_STYLE).setAlwaysOnTop();
            rendered++;

            if (rendered >= MAX_RENDERED_TARGETS) {
                return;
            }
        }
    }

    private static boolean isCloseEnough(BlockPos playerPos, BlockPos targetPos) {
        long dx = (long) playerPos.getX() - targetPos.getX();
        long dy = (long) playerPos.getY() - targetPos.getY();
        long dz = (long) playerPos.getZ() - targetPos.getZ();
        return dx * dx + dy * dy + dz * dz <= MAX_RENDER_DISTANCE_SQUARED;
    }
}
