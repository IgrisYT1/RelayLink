package io.relaylink.mixin;

import net.minecraft.network.Connection;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ServerLoginPacketListenerImpl.class)
public interface LoginListenerAccessor {
    @Accessor("connection")
    Connection relaylink$connection();

    @Accessor("requestedUsername")
    String relaylink$name();

    @Accessor("tick")
    void relaylink$setTick(int tick);
}
