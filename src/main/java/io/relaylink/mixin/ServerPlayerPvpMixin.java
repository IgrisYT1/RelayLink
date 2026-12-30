package io.relaylink.mixin;

import io.relaylink.HostSession;
import io.relaylink.config.RelayLinkData;
import io.relaylink.util.MixinHealth;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Cross-version PvP toggle controlled directly from RelayLink Settings while hosting.
 */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerPvpMixin {
    @Inject(method = "canHarmPlayer", at = @At("HEAD"), cancellable = true, require = 0)
    private void relaylink$enforcePvpSetting(Player target, CallbackInfoReturnable<Boolean> cir) {
        MixinHealth.markApplied("pvp_control");
        if (HostSession.current() != null && !RelayLinkData.isPvpEnabled()) {
            cir.setReturnValue(false);
        }
    }
}
