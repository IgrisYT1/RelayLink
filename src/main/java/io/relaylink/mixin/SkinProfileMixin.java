package io.relaylink.mixin;

import com.mojang.authlib.GameProfile;
import io.relaylink.HostSession;
import io.relaylink.config.RelayLinkData;
import io.relaylink.util.SkinFixer;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Restores real Mojang skin textures (value + signature) on offline/cracked profiles right before
 * completing login, so players see each other's skins immediately instead of default Steve/Alex.
 */
@Mixin(ServerLoginPacketListenerImpl.class)
public abstract class SkinProfileMixin {
    @ModifyVariable(method = "finishLoginAndWaitForClient", at = @At("HEAD"), argsOnly = true, require = 0)
    private GameProfile relaylink$applyCachedSkin(GameProfile profile) {
        if (profile == null || HostSession.current() == null || !RelayLinkData.isSkinFixerEnabled()) {
            return profile;
        }
        return SkinFixer.applyCachedTextures(profile);
    }
}
