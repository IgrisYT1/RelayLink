package io.relaylink.mixin.e4mc;

import io.netty.channel.ChannelHandler;
import io.netty.channel.EventLoopGroup;
import io.relaylink.HostSession;
import io.relaylink.compat.CloudRelayBridge;
import link.e4mc.QuiclimeSession;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Keeps plain "Open to LAN" strictly local and lets RelayLink retry dropped cloud relay sessions.
 */
@Mixin(value = QuiclimeSession.class, remap = false)
public abstract class E4mcSessionMixin implements CloudRelayBridge.CopyableSession {
    @Shadow @Final ChannelHandler handler;
    @Shadow @Final EventLoopGroup group;

    @Inject(method = "startAsync", at = @At("HEAD"), cancellable = true)
    private void relaylink$onlyWhenRelayLinkWantsCloud(CallbackInfo ci) {
        HostSession session = HostSession.current();
        if (session == null || !session.shouldUseCloudRelay()) {
            ci.cancel();
        }
    }

    @Override
    public QuiclimeSession relaylink$copy() {
        return new QuiclimeSession(handler, group);
    }
}
