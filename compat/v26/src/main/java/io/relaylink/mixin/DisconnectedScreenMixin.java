package io.relaylink.mixin;

import io.relaylink.Guest;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Adds automatic reconnect & recovery controls directly on the disconnect screen
 * (Minecraft 26.x {@code GuiGraphicsExtractor} API).
 */
@Mixin(DisconnectedScreen.class)
public abstract class DisconnectedScreenMixin extends Screen {
    protected DisconnectedScreenMixin(Component title) {
        super(title);
    }

    @Inject(method = "init", at = @At("TAIL"))
    private void relaylink$addReconnectControls(CallbackInfo ci) {
        Guest.onDisconnectedScreen();
        if (!Guest.canOfferReconnect()) {
            return;
        }
        int btnY = Math.min(this.height - 28, this.height / 2 + 54);
        this.addRenderableWidget(Button.builder(
                        Component.translatable("relaylink.reconnect.now"),
                        b -> Guest.triggerReconnectNow(this.minecraft, this))
                .bounds(this.width / 2 - 102, btnY, 100, 20)
                .build());
        this.addRenderableWidget(Button.builder(
                        Component.translatable("relaylink.reconnect.cancel"),
                        b -> {
                            Guest.cancelAutoReconnect();
                            b.active = false;
                        })
                .bounds(this.width / 2 + 2, btnY, 100, 20)
                .build());
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        if (!Guest.canOfferReconnect()) {
            return;
        }
        long sec = Guest.reconnectCountdownSeconds();
        int attempt = Guest.reconnectAttempt();
        if (sec > 0 && attempt > 0) {
            String msg = "RelayLink: Auto-reconnecting in " + sec + "s (attempt " + attempt + ")...";
            int textY = Math.min(this.height - 42, this.height / 2 + 40);
            graphics.centeredText(this.font, msg, this.width / 2, textY, 0xFF38BDF8);
        }
    }
}
