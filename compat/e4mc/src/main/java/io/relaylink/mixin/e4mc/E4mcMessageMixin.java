package io.relaylink.mixin.e4mc;

import io.relaylink.HostSession;
import io.relaylink.compat.CloudRelayBridge;
import link.e4mc.Mirror;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Intercepts e4mc's chat announcements so RelayLink captures the free cloud relay address
 * and shows clean RelayLink RL-... invite codes instead of raw chat spam.
 */
@Mixin(value = Mirror.class, remap = false)
public abstract class E4mcMessageMixin {
    @Inject(method = "addMessage", at = @At("HEAD"), cancellable = true)
    private static void relaylink$captureCloudDomain(Component message, CallbackInfo ci) {
        if (HostSession.current() == null || message == null) {
            return;
        }
        if (!(message.getContents() instanceof TranslatableContents text)) {
            return;
        }
        Object[] args = text.getArgs();
        if (text.getKey().equals("text.e4mc_minecraft.domainAssigned")
                && args != null && args.length > 0
                && args[0] instanceof Component domain
                && domain.getStyle() != null
                && domain.getStyle().getClickEvent() instanceof ClickEvent.CopyToClipboard(String address)) {
            CloudRelayBridge.onDomainAssigned(address);
            ci.cancel();
            return;
        }
        if (text.getKey().equals("text.e4mc_minecraft.error")) {
            CloudRelayBridge.onError();
            ci.cancel();
        }
    }
}
