package org.example3.scancheckyou.client;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

public final class ScanCheckYouClientCommands {
    private ScanCheckYouClientCommands() {
    }

    public static void initialize() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommands.literal("scancheckyou")
                    .executes(context -> sendStatus(context.getSource()))
                    .then(ClientCommands.literal("on").executes(context -> setEnabled(context.getSource(), true)))
                    .then(ClientCommands.literal("off").executes(context -> setEnabled(context.getSource(), false)))
                    .then(ClientCommands.literal("clear").executes(context -> clearBlockMemory(context.getSource())))
                    .then(ClientCommands.literal("info").executes(context -> showLookedAtChange(context.getSource()))));

            dispatcher.register(ClientCommands.literal("scancheckyouadd")
                    .then(ClientCommands.argument("id", StringArgumentType.greedyString())
                            .suggests((context, builder) -> suggestTargets(builder))
                            .executes(context -> addTarget(
                                    context.getSource(),
                                    StringArgumentType.getString(context, "id")
                            ))));

            dispatcher.register(ClientCommands.literal("scancheckyouremove")
                    .then(ClientCommands.argument("id", StringArgumentType.greedyString())
                            .suggests((context, builder) -> suggestConfiguredTargets(builder))
                            .executes(context -> removeTarget(
                                    context.getSource(),
                                    StringArgumentType.getString(context, "id")
                            ))));

            dispatcher.register(ClientCommands.literal("scancheckyouclear")
                    .executes(context -> clearBlockMemory(context.getSource())));

            dispatcher.register(ClientCommands.literal("scancheckyouinfo")
                    .executes(context -> showLookedAtChange(context.getSource())));

            dispatcher.register(ClientCommands.literal("scancheckyouafk")
                    .executes(context -> sendAfkStatus(context.getSource()))
                    .then(ClientCommands.literal("on").executes(context -> setAfkLogging(context.getSource(), true)))
                    .then(ClientCommands.literal("off").executes(context -> setAfkLogging(context.getSource(), false))));

            dispatcher.register(ClientCommands.literal("scancheckyounear")
                    .executes(context -> showNearbyPlayers(context.getSource())));

            dispatcher.register(ClientCommands.literal("scancheckyoucontainer")
                    .executes(context -> showLastContainerReport(context.getSource())));
        });
    }

    private static int sendStatus(FabricClientCommandSource source) {
        source.sendFeedback(Component.literal("scancheckyou highlight: " + (ScanCheckYouHighlighterConfig.isEnabled() ? "on" : "off")));
        return 1;
    }

    private static int setEnabled(FabricClientCommandSource source, boolean enabled) {
        ScanCheckYouHighlighterConfig.setEnabled(enabled);
        source.sendFeedback(Component.literal("scancheckyou highlight: " + (enabled ? "on" : "off")));
        return 1;
    }

    private static int addTarget(FabricClientCommandSource source, String rawId) {
        ScanCheckYouHighlighterConfig.AddTargetResult result = ScanCheckYouHighlighterConfig.addTarget(rawId);

        if (result.invalid()) {
            source.sendError(Component.literal("Invalid id: " + rawId));
            return 0;
        }

        if (!result.exists()) {
            source.sendError(Component.literal("No block or entity with id: " + result.id()));
            return 0;
        }

        if (result.blockedBlock() && !result.entityExists()) {
            source.sendError(Component.literal("Ore blocks cannot be highlighted: " + result.id()));
            return 0;
        }

        if (!result.added()) {
            source.sendFeedback(Component.literal(result.id() + " is already highlighted"));
            return 1;
        }

        String type = result.blockAdded() && result.entityAdded() ? "block + entity" : result.blockAdded() ? "block" : "entity";
        source.sendFeedback(Component.literal("Added " + type + " highlight: " + result.id()));
        return 1;
    }

    private static int removeTarget(FabricClientCommandSource source, String rawId) {
        ScanCheckYouHighlighterConfig.RemoveTargetResult result = ScanCheckYouHighlighterConfig.removeTarget(rawId);

        if (result.invalid()) {
            source.sendError(Component.literal("Invalid id: " + rawId));
            return 0;
        }

        if (!result.removed()) {
            source.sendFeedback(Component.literal(result.id() + " was not highlighted"));
            return 1;
        }

        String type = result.removedBlock() && result.removedEntity() ? "block + entity" : result.removedBlock() ? "block" : "entity";
        source.sendFeedback(Component.literal("Removed " + type + " highlight: " + result.id()));
        return 1;
    }

    private static int clearBlockMemory(FabricClientCommandSource source) {
        int deletedFiles = WorldChangeHighlighter.clearAllCaches();
        source.sendFeedback(Component.literal("Cleared remembered block cache. Deleted files: " + deletedFiles));
        return 1;
    }

    private static int showLookedAtChange(FabricClientCommandSource source) {
        List<Component> lines = WorldChangeHighlighter.describeLookedAtChange(source.getClient());
        for (Component line : lines) {
            source.sendFeedback(line);
        }
        return 1;
    }

    private static int sendAfkStatus(FabricClientCommandSource source) {
        source.sendFeedback(Component.literal("AFK nearby log: " + (ClientActivityLogger.isAfkLoggingEnabled() ? "on" : "off")));
        return 1;
    }

    private static int setAfkLogging(FabricClientCommandSource source, boolean enabled) {
        ClientActivityLogger.setAfkLoggingEnabled(enabled);
        source.sendFeedback(Component.literal("AFK nearby log: " + (enabled ? "on" : "off")));
        return 1;
    }

    private static int showNearbyPlayers(FabricClientCommandSource source) {
        for (Component line : ClientActivityLogger.describeNearbyPlayers()) {
            source.sendFeedback(line);
        }
        return 1;
    }

    private static int showLastContainerReport(FabricClientCommandSource source) {
        for (Component line : ClientActivityLogger.describeLastContainerReport()) {
            source.sendFeedback(line);
        }
        return 1;
    }

    private static CompletableFuture<Suggestions> suggestTargets(SuggestionsBuilder builder) {
        Stream<Identifier> ids = Stream.concat(
                BuiltInRegistries.BLOCK.keySet().stream()
                        .filter(id -> !ScanCheckYouHighlighterConfig.isBlockedBlockTarget(id)),
                BuiltInRegistries.ENTITY_TYPE.keySet().stream()
        ).distinct();
        return SharedSuggestionProvider.suggestResource(ids, builder);
    }

    private static CompletableFuture<Suggestions> suggestConfiguredTargets(SuggestionsBuilder builder) {
        Stream<Identifier> ids = Stream.concat(
                ScanCheckYouHighlighterConfig.trackedBlockIds().stream(),
                ScanCheckYouHighlighterConfig.trackedEntityIds().stream()
        ).distinct();
        return SharedSuggestionProvider.suggestResource(ids, builder);
    }
}
