package io.relaylink.compat;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.networking.v1.PacketByteBufs;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

/** Minecraft 1.21.11 compatibility layer. */
public final class PlatformCompat {
    private PlatformCompat() {}

    public static FriendlyByteBuf createBuf() {
        return PacketByteBufs.create();
    }

    public static FriendlyByteBuf emptyBuf() {
        return PacketByteBufs.empty();
    }

    public static void addScreenButton(Screen screen, Button button) {
        Screens.getButtons(screen).add(button);
    }

    public static void replaceScreenButton(Screen screen, Button oldButton, Button newButton) {
        var buttons = Screens.getButtons(screen);
        buttons.remove(oldButton);
        buttons.add(newButton);
    }

    public static void addChatMessage(Minecraft client, Component message) {
        client.gui.getChat().addMessage(message);
    }

    public static @Nullable Screen getScreen(Minecraft client) {
        return client.screen;
    }

    public static void setScreen(Minecraft client, @Nullable Screen screen) {
        client.setScreen(screen);
    }

    public static void showToast(Minecraft client, SystemToast.SystemToastId id, Component title, Component body) {
        SystemToast.addOrUpdate(client.getToastManager(), id, title, body);
    }

    public static boolean publishServer(IntegratedServer server, boolean allowCommands, int port) {
        return server.publishServer(server.getDefaultGameType(), allowCommands, port);
    }

    public static LiteralArgumentBuilder<FabricClientCommandSource> literal(String name) {
        return ClientCommandManager.literal(name);
    }

    public static <T> RequiredArgumentBuilder<FabricClientCommandSource, T> argument(String name, ArgumentType<T> type) {
        return ClientCommandManager.argument(name, type);
    }
}
