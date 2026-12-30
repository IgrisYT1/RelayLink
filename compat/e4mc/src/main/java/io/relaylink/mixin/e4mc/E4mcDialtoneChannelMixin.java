package io.relaylink.mixin.e4mc;

import io.netty.buffer.ByteBuf;
import io.netty.channel.AbstractChannel;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.util.internal.StringUtil;
import io.relaylink.util.MixinHealth;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import link.e4mc.dialtone.DialtoneChannel;
import link.e4mc.iroh.Stream;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Replaces DialtoneChannel's blocking per-packet {@code .join()} write loop with a
 * non-blocking, zero-double-copy coalesced async write pump that completes Netty outbound
 * promises only after the matching Iroh stream write succeeds.
 */
@Mixin(value = DialtoneChannel.class, remap = false)
public abstract class E4mcDialtoneChannelMixin extends AbstractChannel {
    // 16 KB keeps small packets coalesced without trapping movement/combat behind big chunk bursts.
    @Unique
    private static final int RELAYLINK$COALESCE_LIMIT = 16 * 1024;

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
     * @reason Eliminate synchronous .join() stalls and double-copy allocations on Netty EventLoop threads,
     *     coalesce small packets up to 16 KB, and defer completing Netty write promises until async write succeeds.
     */
    @Overwrite
    protected void doWrite(ChannelOutboundBuffer in) {
        MixinHealth.markApplied("e4mc_dialtone_async");
        if (!writeInFlight.compareAndSet(false, true)) {
            return;
        }
        relaylink$pumpAsync(in);
    }

    @Unique
    private void relaylink$pumpAsync(ChannelOutboundBuffer in) {
        if (closed || stream == null) {
            relaylink$failOutbound(in, new ClosedChannelException());
            return;
        }

        // Pass 1 (zero allocation): determine exact message count and byte total.
        final int[] countRef = new int[1];
        final int[] sizeRef = new int[1];
        final Throwable[] immediateError = new Throwable[1];

        try {
            in.forEachFlushedMessage(msg -> {
                if (msg instanceof ByteBuf buf) {
                    int readable = buf.readableBytes();
                    if (readable <= 0) {
                        countRef[0]++;
                        return true;
                    }
                    if (sizeRef[0] > 0 && (sizeRef[0] + readable > RELAYLINK$COALESCE_LIMIT || sizeRef[0] + readable < 0)) {
                        return false;
                    }
                    sizeRef[0] += readable;
                    countRef[0]++;
                    return sizeRef[0] < RELAYLINK$COALESCE_LIMIT;
                }
                if (countRef[0] == 0) {
                    immediateError[0] = new UnsupportedOperationException(
                            "unsupported message type: " + StringUtil.simpleClassName(msg));
                }
                return false;
            });
        } catch (Throwable t) {
            relaylink$failOutbound(in, t);
            if (!closed) {
                pipeline().fireExceptionCaught(t);
            }
            return;
        }

        if (immediateError[0] != null) {
            in.remove(immediateError[0]);
            relaylink$continueOrIdle(in);
            return;
        }

        final int completedMessages = countRef[0];
        final int totalBytes = sizeRef[0];
        if (completedMessages == 0) {
            writeInFlight.set(false);
            return;
        }
        if (totalBytes == 0) {
            for (int i = 0; i < completedMessages && in.current() != null; i++) {
                in.remove();
            }
            relaylink$continueOrIdle(in);
            return;
        }

        // Pass 2: allocate one exact-sized byte[] and copy directly without resizing or double-buffering.
        final byte[] payload = new byte[totalBytes];
        final int[] offsetRef = new int[1];
        final int[] copiedRef = new int[1];
        try {
            in.forEachFlushedMessage(msg -> {
                if (copiedRef[0] >= completedMessages) {
                    return false;
                }
                if (msg instanceof ByteBuf buf) {
                    int readable = buf.readableBytes();
                    if (readable > 0) {
                        buf.getBytes(buf.readerIndex(), payload, offsetRef[0], readable);
                        offsetRef[0] += readable;
                    }
                    copiedRef[0]++;
                    return copiedRef[0] < completedMessages;
                }
                return false;
            });
        } catch (Throwable t) {
            relaylink$failOutbound(in, t);
            if (!closed) {
                pipeline().fireExceptionCaught(t);
            }
            return;
        }

        final Stream activeStream = this.stream;
        try {
            CompletableFuture<?> writeFuture = activeStream.writeIrohStreamByteArray(payload, 0, offsetRef[0]);
            if (writeFuture == null) {
                relaylink$finishBatch(in, completedMessages, null);
                return;
            }
            writeFuture.whenComplete((ignored, err) -> {
                if (eventLoop().inEventLoop()) {
                    relaylink$finishBatch(in, completedMessages, err);
                } else {
                    eventLoop().execute(() -> relaylink$finishBatch(in, completedMessages, err));
                }
            });
        } catch (Throwable t) {
            relaylink$failOutbound(in, t);
            if (!closed) {
                pipeline().fireExceptionCaught(t);
            }
        }
    }

    @Unique
    private void relaylink$finishBatch(ChannelOutboundBuffer in, int completedMessages, Throwable err) {
        if (err != null) {
            relaylink$failOutbound(in, err);
            if (!closed) {
                pipeline().fireExceptionCaught(err);
            }
            return;
        }
        // Complete only the exact messages included in this successful write.
        for (int i = 0; i < completedMessages && in.current() != null; i++) {
            in.remove();
        }
        relaylink$continueOrIdle(in);
    }

    @Unique
    private void relaylink$continueOrIdle(ChannelOutboundBuffer in) {
        if (in.isEmpty()) {
            writeInFlight.set(false);
        } else {
            relaylink$pumpAsync(in);
        }
    }

    @Unique
    private void relaylink$failOutbound(ChannelOutboundBuffer in, Throwable cause) {
        while (in.current() != null) {
            in.remove(cause);
        }
        writeInFlight.set(false);
    }
}
