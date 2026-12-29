package io.relaylink.mixin.e4mc;

import io.netty.buffer.ByteBuf;
import io.netty.channel.AbstractChannel;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.util.internal.StringUtil;
import java.io.ByteArrayOutputStream;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.atomic.AtomicBoolean;
import link.e4mc.dialtone.DialtoneChannel;
import link.e4mc.iroh.Stream;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Replaces DialtoneChannel's blocking per-packet {@code .join()} write loop with a
 * non-blocking, coalesced async write pump so slow peers never freeze the shared Netty EventLoop.
 */
@Mixin(value = DialtoneChannel.class, remap = false)
public abstract class E4mcDialtoneChannelMixin extends AbstractChannel {
    @Unique
    private static final int RELAYLINK$COALESCE_LIMIT = 64 * 1024;

    @Shadow
    Stream stream;

    @Shadow
    volatile boolean closed;

    @Shadow
    AtomicBoolean writeInFlight;

    protected E4mcDialtoneChannelMixin(Channel parent) {
        super(parent);
    }

    /**
     * @author IgrisGaming (RelayLink)
     * @reason Eliminate synchronous .join() stalls on Netty EventLoop threads and coalesce small packets.
     */
    @Overwrite
    protected void doWrite(ChannelOutboundBuffer in) {
        if (!writeInFlight.compareAndSet(false, true)) {
            return;
        }
        relaylink$pumpAsync(in);
    }

    @Unique
    private void relaylink$pumpAsync(ChannelOutboundBuffer in) {
        if (closed || stream == null) {
            ClosedChannelException ex = new ClosedChannelException();
            while (in.current() != null) {
                in.remove(ex);
            }
            writeInFlight.set(false);
            return;
        }

        ByteArrayOutputStream batch = null;
        while (true) {
            Object msg = in.current();
            if (msg == null) {
                break;
            }
            if (msg instanceof ByteBuf buf) {
                int readable = buf.readableBytes();
                if (readable <= 0) {
                    in.remove();
                    continue;
                }
                if (batch != null && batch.size() + readable > RELAYLINK$COALESCE_LIMIT) {
                    break;
                }
                if (batch == null) {
                    batch = new ByteArrayOutputStream(Math.min(Math.max(readable, 512), RELAYLINK$COALESCE_LIMIT));
                }
                byte[] chunk = new byte[readable];
                buf.readBytes(chunk);
                batch.write(chunk, 0, chunk.length);
                in.remove();
                if (batch.size() >= RELAYLINK$COALESCE_LIMIT) {
                    break;
                }
            } else {
                in.remove(new UnsupportedOperationException(
                        "unsupported message type: " + StringUtil.simpleClassName(msg)));
            }
        }

        if (batch == null || batch.size() == 0) {
            writeInFlight.set(false);
            return;
        }

        final byte[] payload = batch.toByteArray();
        final Stream activeStream = this.stream;
        try {
            activeStream.writeIrohStreamByteArray(payload, 0, payload.length)
                    .whenComplete((ignored, err) -> {
                        if (err != null && !closed) {
                            eventLoop().execute(() -> pipeline().fireExceptionCaught(err));
                        }
                        eventLoop().execute(() -> {
                            if (in.isEmpty()) {
                                writeInFlight.set(false);
                            } else {
                                relaylink$pumpAsync(in);
                            }
                        });
                    });
        } catch (Throwable t) {
            writeInFlight.set(false);
            if (!closed) {
                pipeline().fireExceptionCaught(t);
            }
        }
    }
}
