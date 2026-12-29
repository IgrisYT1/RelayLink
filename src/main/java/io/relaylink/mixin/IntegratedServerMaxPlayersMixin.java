package io.relaylink.mixin;

import io.relaylink.HostSession;
import net.minecraft.client.server.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Dynamically overrides Minecraft's hardcoded 8-player integrated server cap
 * with the host's configured RelayLink limit (2–100 players).
 */
@Mixin(IntegratedServer.class)
public abstract class IntegratedServerMaxPlayersMixin {
    @Inject(method = "getMaxPlayers", at = @At("HEAD"), cancellable = true)
    private void relaylink$applyConfiguredCap(CallbackInfoReturnable<Integer> cir) {
        HostSession session = HostSession.current();
        if (session != null) {
            cir.setReturnValue(session.maxPlayers());
        }
    }
}
