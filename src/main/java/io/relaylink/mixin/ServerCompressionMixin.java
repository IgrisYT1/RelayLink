package io.relaylink.mixin;

import io.relaylink.HostSession;
import io.relaylink.config.RelayLinkData;
import io.relaylink.util.MixinHealth;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Applies the host's configured packet compression threshold while hosting via RelayLink
 * (e.g. {@code -1} off for ultra-fast LAN, {@code 256} balanced, {@code 512/1024} lower CPU).
 */
@Mixin(MinecraftServer.class)
public abstract class ServerCompressionMixin {
    @Inject(method = "getCompressionThreshold", at = @At("HEAD"), cancellable = true, require = 0)
    private void relaylink$applyCompressionThreshold(CallbackInfoReturnable<Integer> cir) {
        MixinHealth.markApplied("server_compression");
        if (HostSession.current() != null) {
            cir.setReturnValue(RelayLinkData.compressionThreshold());
        }
    }
}
