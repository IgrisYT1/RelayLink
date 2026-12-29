package io.relaylink.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;

/** Screen base bridging 26.x's {@code extractRenderState(GuiGraphicsExtractor, ...)} API. */
public abstract class BaseRelayScreen extends Screen {
    public static void playNotificationSound(Minecraft client) {
        client.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.NOTE_BLOCK_PLING, 1.0F));
    }

    protected BaseRelayScreen(Component title) {
        super(title);
    }

    protected interface Canvas {
        void fill(int x1, int y1, int x2, int y2, int color);
        void outline(int x, int y, int w, int h, int color);
        void text(Font font, Component text, int x, int y, int color);
        void text(Font font, String text, int x, int y, int color);
    }

    protected abstract void drawPanel(Canvas canvas);

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        drawPanel(new Canvas() {
            @Override
            public void fill(int x1, int y1, int x2, int y2, int color) {
                graphics.fill(x1, y1, x2, y2, color);
            }

            @Override
            public void outline(int x, int y, int w, int h, int color) {
                graphics.outline(x, y, w, h, color);
            }

            @Override
            public void text(Font font, Component text, int x, int y, int color) {
                graphics.text(font, text, x, y, color);
            }

            @Override
            public void text(Font font, String text, int x, int y, int color) {
                graphics.text(font, text, x, y, color);
            }
        });
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
    }
}
