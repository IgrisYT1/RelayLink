package io.relaylink.compat;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.networking.v1.FriendlyByteBufs;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

/** Minecraft 26.2+ compatibility layer (Gui-hosted screen/toast, Hud chat, MultiplayerScope). */
public final class PlatformCompat {
    private PlatformCompat() {}

    public static FriendlyByteBuf createBuf() {
        return FriendlyByteBufs.create();
    }

    public static FriendlyByteBuf emptyBuf() {
        return FriendlyByteBufs.empty();
    }

    public static void addScreenButton(Screen screen, Button button) {
        Screens.getWidgets(screen).add(button);
    }

    public static void replaceScreenButton(Screen screen, Button oldButton, Button newButton) {
        var widgets = Screens.getWidgets(screen);
        widgets.remove(oldButton);
        widgets.add(newButton);
    }

    public static void addChatMessage(Minecraft client, Component message) {
        client.gui.hud.getChat().addClientSystemMessage(message);
    }

    public static @Nullable Screen getScreen(Minecraft client) {
        return client.gui.screen();
    }

    public static void setScreen(Minecraft client, @Nullable Screen screen) {
        client.gui.setScreen(screen);
    }

    public static void showToast(Minecraft client, SystemToast.SystemToastId id, Component title, Component body) {
        SystemToast.addOrUpdate(client.gui.toastManager(), id, title, body);
    }

    public static boolean publishServer(IntegratedServer server, boolean allowCommands, int port) {
        return server.publishServer(MinecraftServer.MultiplayerScope.LAN, server.getDefaultGameType(), allowCommands, port);
    }

    public static LiteralArgumentBuilder<FabricClientCommandSource> literal(String name) {
        return ClientCommands.literal(name);
    }

    public static <T> RequiredArgumentBuilder<FabricClientCommandSource, T> argument(String name, ArgumentType<T> type) {
        return ClientCommands.argument(name, type);
    }
}
