/*
 * Copyright 2010 david varnes.
 *
 * Licensed under the Apache License, version 2.0 (the "License"); 
 * you may not use this file except in compliance with the License. 
 * You may obtain a copy of the License at:
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, 
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. 
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.freeswitch.esl.client.outbound;

import com.google.common.util.concurrent.AbstractService;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.freeswitch.esl.client.internal.AbstractEslClientHandler;
import org.freeswitch.esl.client.internal.AsyncCompletions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.SocketAddress;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Entry point to run a socket client that a running FreeSWITCH Event Socket Library module can
 * make outbound connections to.
 * <p/>
 * This class provides for what the FreeSWITCH documentation refers to as 'Outbound' connections
 * from the Event Socket module. That is, with reference to the module running on the FreeSWITCH
 * server, this client accepts an outbound connection from the server module.
 * <p/>
 * See <a href="http://wiki.freeswitch.org/wiki/Mod_event_socket">http://wiki.freeswitch.org/wiki/Mod_event_socket</a>
 */
public class SocketClient extends AbstractService {

	private final Logger log = LoggerFactory.getLogger(this.getClass());
	private final ChannelGroup channels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE, true);
	private EventLoopGroup bossGroup;
	private EventLoopGroup workerGroup;
	private DefaultEventExecutor ownedCallbacks;
	private volatile ExecutorService callbackExecutor;
	private final IClientHandlerFactory clientHandlerFactory;
	private final SocketAddress bindAddress;

	private Channel serverChannel;
	private volatile int commandTimeoutSeconds = AbstractEslClientHandler.DEFAULT_COMMAND_TIMEOUT_SECONDS;

	public SocketClient(SocketAddress bindAddress, IClientHandlerFactory clientHandlerFactory) {
		this.bindAddress = bindAddress;
		this.clientHandlerFactory = clientHandlerFactory;
	}

	/** Supply an executor before starting the service. Its lifecycle remains with the caller. */
	public void setCallbackExecutor(ExecutorService executor) {
		if (state() != State.NEW) {
			throw new IllegalStateException("Set the callback executor before starting");
		}
		callbackExecutor = executor;
	}

	/**
	 * Set the command reply timeout for subsequently accepted connections.
	 * @param seconds non-negative timeout in seconds, default 60, zero disables it
	 */
	public void setCommandTimeoutSeconds(int seconds) {
		if (seconds < 0) {
			throw new IllegalArgumentException("Command timeout must be non-negative");
		}
		commandTimeoutSeconds = seconds;
	}

	@Override
	protected void doStart() {
		try {
			AsyncCompletions.initialize();
			bossGroup = new NioEventLoopGroup(1, new DefaultThreadFactory("esl-outbound-boss", false));
			workerGroup = new NioEventLoopGroup(0, new DefaultThreadFactory("esl-outbound-io", false));
			ExecutorService callbacks = callbackExecutor;
			if (callbacks == null) {
				ownedCallbacks = new DefaultEventExecutor(new DefaultThreadFactory("esl-outbound-callback", false));
				callbacks = ownedCallbacks;
			}
			OutboundChannelInitializer initializer = new OutboundChannelInitializer(
					clientHandlerFactory, () -> commandTimeoutSeconds, channels).setCallbackExecutor(callbacks);
			serverChannel = new ServerBootstrap()
					.group(bossGroup, workerGroup)
					.channel(NioServerSocketChannel.class)
					.childHandler(initializer)
					.childOption(ChannelOption.TCP_NODELAY, true)
					.childOption(ChannelOption.SO_KEEPALIVE, true)
					.bind(bindAddress).syncUninterruptibly().channel();
			channels.add(serverChannel);
		} catch (Throwable failure) {
			releaseResources(failure);
			return;
		}
		notifyStarted();
		log.info("SocketClient waiting for connections on [{}] ...", serverChannel.localAddress());
	}

	@Override
	protected void doStop() {
		releaseResources(null);
	}

	// Stop accepting connections before draining the workers. A late accepted channel
	// is closed by the stay-closed group. Never wait for an executor on its own thread.
	private void releaseResources(Throwable failure) {
		channels.close();
		if (bossGroup == null) {
			releaseWorkers(failure);
		} else {
			bossGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).addListener(ignored -> releaseWorkers(failure));
		}
	}

	private void releaseWorkers(Throwable failure) {
		if (workerGroup == null) {
			releaseCallbacks(failure);
		} else {
			workerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).addListener(ignored -> releaseCallbacks(failure));
		}
	}

	private void releaseCallbacks(Throwable failure) {
		if (ownedCallbacks == null) {
			finishStop(failure);
		} else {
			ownedCallbacks.shutdownGracefully(0, 5, TimeUnit.SECONDS).addListener(ignored -> finishStop(failure));
		}
	}

	private void finishStop(Throwable failure) {
		if (failure == null) {
			notifyStopped();
			log.info("SocketClient stopped");
		} else {
			notifyFailed(failure);
		}
	}
}
