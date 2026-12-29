package io.relaylink.mixin;

import net.minecraft.client.server.IntegratedServer;
import net.minecraft.client.server.LanServerPinger;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(IntegratedServer.class)
public interface IntegratedServerAccessor {
    @Accessor("publishedPort")
    void relaylink$setPublishedPort(int port);

    @Accessor("lanPinger")
    @Nullable LanServerPinger relaylink$lanPinger();

    @Accessor("lanPinger")
    void relaylink$setLanPinger(@Nullable LanServerPinger pinger);
}
