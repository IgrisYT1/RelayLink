package io.relaylink.mixin.e4mc;

import io.relaylink.util.MixinHealth;
import link.e4mc.dialtone.DialtoneServerChannel;
import link.e4mc.iroh.Endpoint;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Ensures DialtoneServerChannel marks itself closed before blocking on endpoint teardown
 * and avoids NPEs if closed twice.
 */
@Mixin(value = DialtoneServerChannel.class, remap = false)
public abstract class E4mcDialtoneServerChannelMixin {
    @Shadow
    boolean closed;

    @Shadow
    Endpoint endpoint;

    @Shadow
    Thread dispatcher;

    @Inject(method = "doClose", at = @At("HEAD"), cancellable = true, require = 0)
    private void relaylink$safeClose(CallbackInfo ci) {
        MixinHealth.markApplied("e4mc_dialtone_close");
        this.closed = true;
        if (this.endpoint == null) {
            if (this.dispatcher != null) {
                this.dispatcher.interrupt();
                this.dispatcher = null;
            }
            ci.cancel();
        }
    }
}
