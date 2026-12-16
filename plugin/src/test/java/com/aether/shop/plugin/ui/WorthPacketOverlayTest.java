package com.aether.shop.plugin.ui;

import com.aether.config.paper.MessageBundle;
import com.aether.shop.plugin.market.MarketService;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.player.User;
import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WorthPacketOverlayTest {

    private static MessageBundle overlayMessages() {
        return MessageBundle.inMemory(Map.of(
                "overlay.worth-line", "<gray>Worth: {unit}",
                "overlay.badge-buyorder", "",
                "overlay.badge-contract", ""
        ), Locale.US, null);
    }

    @Test
    void nonContainerPacketsSkipViewerLookupAndWorthCache() {
        MarketService market = mock(MarketService.class);
        try (WorthPacketOverlay overlay = new WorthPacketOverlay(market, overlayMessages(), true)) {
            overlay.attachViewer(UUID.randomUUID(), Locale.US);
            PacketSendEvent event = mock(PacketSendEvent.class);
            when(event.getPacketType()).thenReturn(PacketType.Play.Server.KEEP_ALIVE);

            overlay.onPacketSend(event);

            verify(event, never()).getUser();
            verifyNoInteractions(market);
        }
    }

    @Test
    void declareRecipesStillNotifiesDiscoveryCallbackWithoutWorthLookup() {
        MarketService market = mock(MarketService.class);
        try (WorthPacketOverlay overlay = new WorthPacketOverlay(market, overlayMessages(), false)) {
            AtomicReference<UUID> recipesFor = new AtomicReference<>();
            overlay.recipeSent(recipesFor::set);
            PacketSendEvent event = mock(PacketSendEvent.class);
            User user = mock(User.class);
            UUID viewerId = UUID.randomUUID();
            when(event.getPacketType()).thenReturn(PacketType.Play.Server.DECLARE_RECIPES);
            when(event.getUser()).thenReturn(user);
            when(user.getUUID()).thenReturn(viewerId);

            overlay.onPacketSend(event);

            assertEquals(viewerId, recipesFor.get());
            verifyNoInteractions(market);
        }
    }
}
