package org.freeswitch.esl.client.outbound;

import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.string.StringEncoder;
import org.freeswitch.esl.client.internal.AbstractEslClientHandler;
import org.freeswitch.esl.client.transport.message.EslFrameDecoder;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.function.IntSupplier;

public class OutboundChannelInitializer extends ChannelInitializer<SocketChannel> {

    private final IClientHandlerFactory clientHandlerFactory;
    private final IntSupplier timeoutSeconds;
    private final ChannelGroup channels;
    private volatile ExecutorService callbackExecutor;

    public OutboundChannelInitializer(IClientHandlerFactory clientHandlerFactory) {
        this(clientHandlerFactory, () -> AbstractEslClientHandler.DEFAULT_COMMAND_TIMEOUT_SECONDS, null);
    }

    OutboundChannelInitializer(IClientHandlerFactory clientHandlerFactory, IntSupplier timeoutSeconds,
                               ChannelGroup channels) {
        this.channels = channels;
        this.clientHandlerFactory = clientHandlerFactory;
        this.timeoutSeconds = timeoutSeconds;
    }

    public OutboundChannelInitializer setCallbackExecutor(ExecutorService callbackExecutor) {
        this.callbackExecutor = callbackExecutor;
        return this;
    }

    @Override
    protected void initChannel(SocketChannel ch) throws Exception {
        if (channels != null) {
            channels.add(ch);
        }
        ChannelPipeline pipeline = ch.pipeline();
        // Add the text line codec combination first
        pipeline.addLast("encoder", new StringEncoder(StandardCharsets.UTF_8));
        // Note that outbound mode requires the decoder to treat many 'headers' as body lines
        pipeline.addLast("decoder", new EslFrameDecoder(8092, true));

        // now the outbound client logic
        pipeline.addLast("clientHandler",
                new OutboundClientHandler(
                        clientHandlerFactory.createClientHandler(),
                        callbackExecutor, timeoutSeconds.getAsInt()));
    }
}
