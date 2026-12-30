package io.relaylink.mixin;

import io.relaylink.HostSession;
import io.relaylink.RelayLinkMod;
import io.relaylink.util.MixinHealth;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Keeps the integrated server ticking while paused when RelayLink is actively hosting,
 * preventing connected guests from freezing.
 */
@Mixin(IntegratedServer.class)
public class IntegratedServerPauseMixin {
    @Unique
    private static boolean relaylink$pauseNoticeShown;
    @Unique
    private static boolean relaylink$redirectBroken;

    @Redirect(
            method = "tickServer",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;isPaused()Z"),
            require = 0
    )
    private boolean relaylink$keepHostedWorldTicking(Minecraft minecraft) {
        MixinHealth.markApplied("pause_free");
        try {
            if (HostSession.current() != null) {
                if (!relaylink$pauseNoticeShown) {
                    relaylink$pauseNoticeShown = true;
                    RelayLinkMod.LOGGER.info("RelayLink: keeping hosted world ticking while paused (prevents guests from freezing).");
                }
                return false;
            } else {
                relaylink$pauseNoticeShown = false;
            }
        } catch (Throwable t) {
            if (!relaylink$redirectBroken) {
                relaylink$redirectBroken = true;
                RelayLinkMod.LOGGER.debug("RelayLink: could not override singleplayer pause", t);
            }
        }
        return minecraft.isPaused();
    }
}
