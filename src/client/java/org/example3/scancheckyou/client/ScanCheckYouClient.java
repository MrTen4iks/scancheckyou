package org.example3.scancheckyou.client;

import net.fabricmc.api.ClientModInitializer;

public class ScanCheckYouClient implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        ScanCheckYouHighlighterConfig.load();
        WorldChangeHighlighter.initialize();
        TargetHighlighter.initialize();
        ClientActivityLogger.initialize();
        ScanCheckYouClientCommands.initialize();
    }
}
