package io.relaylink.mixin.e4mc;

import io.relaylink.RelayLinkMod;
import io.relaylink.util.MixinHealth;
import link.e4mc.iroh.Endpoint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Allows opt-in Fast P2P mode: when enabled in RelayLink Settings, keeps direct IP addresses
 * in Dialtone's Iroh ticket so peer-to-peer hole-punching skips extra relay rendezvous steps.
 */
@Mixin(value = Endpoint.class, remap = false)
public abstract class E4mcEndpointMixin {
    @Inject(method = "sanitizeTicket", at = @At("HEAD"), cancellable = true, require = 0)
    private static void relaylink$allowDirectIpWhenFastP2p(String ticket, CallbackInfoReturnable<String> cir) {
        MixinHealth.markApplied("e4mc_fast_p2p");
        if (RelayLinkMod.isFastP2pEnabled()) {
            cir.setReturnValue(ticket);
        }
    }
}
