package io.relaylink.mixin;

import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.socket.SocketChannel;
import io.relaylink.util.MixinHealth;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Clean MIT-compatible Netty socket optimizations for smooth multiplayer up to 100 players:
 * disables Nagle coalescing ({@code TCP_NODELAY}), enables pooled ByteBuf allocation,
 * and sets balanced write-buffer watermarks to reduce GC pauses and burst jitter.
 */
@Mixin(Connection.class)
public abstract class NetworkTuningMixin {
    private static final int RELAYLINK$IP_TOS_LOWDELAY = 0x10;
    private static final int RELAYLINK$TCP_BUFFER_BYTES = 512 * 1024;
    // Lower watermarks trigger backpressure sooner to prevent mobile-hotspot bufferbloat spikes.
    private static final WriteBufferWaterMark RELAYLINK$WATER_MARK =
            new WriteBufferWaterMark(32 * 1024, 128 * 1024);

    @Inject(method = "channelActive", at = @At("HEAD"), require = 0)
    private void relaylink$tuneChannel(ChannelHandlerContext ctx, CallbackInfo ci) {
        MixinHealth.markApplied("network_tuning");
        if (ctx == null || ctx.channel() == null) {
            return;
        }
        Channel channel = ctx.channel();
        ChannelConfig config = channel.config();
        try {
            config.setOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT);
        } catch (Throwable ignored) {}
        try {
            config.setOption(ChannelOption.WRITE_BUFFER_WATER_MARK, RELAYLINK$WATER_MARK);
        } catch (Throwable ignored) {}
        if (channel instanceof SocketChannel) {
            try {
                config.setOption(ChannelOption.TCP_NODELAY, true);
            } catch (Throwable ignored) {}
            try {
                config.setOption(ChannelOption.SO_KEEPALIVE, true);
            } catch (Throwable ignored) {}
            try {
                config.setOption(ChannelOption.IP_TOS, RELAYLINK$IP_TOS_LOWDELAY);
            } catch (Throwable ignored) {}
            try {
                config.setOption(ChannelOption.SO_RCVBUF, RELAYLINK$TCP_BUFFER_BYTES);
                config.setOption(ChannelOption.SO_SNDBUF, RELAYLINK$TCP_BUFFER_BYTES);
            } catch (Throwable ignored) {}
        }
    }
}
