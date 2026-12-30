package io.relaylink.mixin;

import io.relaylink.HostSession;
import io.relaylink.config.RelayLinkData;
import io.relaylink.util.MixinHealth;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;

/**
 * Extends the server keep-alive timeout from 15s to 60s when Hotspot Keep-Alive Boost is enabled,
 * preventing unnecessary disconnects during brief mobile-hotspot or Wi-Fi lag spikes.
 */
@Mixin(ServerCommonPacketListenerImpl.class)
public abstract class KeepAliveTimeoutMixin {
    private static final long RELAYLINK$HOTSPOT_TIMEOUT_MS = 60_000L;

    @ModifyConstant(method = "keepConnectionAlive", constant = @Constant(longValue = 15_000L), require = 0)
    private long relaylink$extendKeepAliveTimeout(long original) {
        MixinHealth.markApplied("keepalive_timeout");
        if (HostSession.current() != null && RelayLinkData.isHotspotKeepAlive()) {
            return RELAYLINK$HOTSPOT_TIMEOUT_MS;
        }
        return original;
    }
}
