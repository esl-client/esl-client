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
package org.freeswitch.esl.client.inbound;

import com.google.common.util.concurrent.MoreExecutors;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.common.util.concurrent.Uninterruptibles;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.freeswitch.esl.client.internal.AbstractEslClientHandler;
import org.freeswitch.esl.client.internal.Context;
import org.freeswitch.esl.client.internal.IModEslApi;
import org.freeswitch.esl.client.transport.CommandResponse;
import org.freeswitch.esl.client.transport.SendMsg;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.freeswitch.esl.client.transport.message.EslMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.SocketAddress;
import java.nio.channels.ClosedChannelException;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkArgument;

/**
 * Entry point to connect to a running FreeSWITCH Event Socket Library module, as a client.
 * <p/>
 * This class provides what the FreeSWITCH documentation refers to as an 'Inbound' connection
 * to the Event Socket module. That is, with reference to the socket listening on the FreeSWITCH
 * server, this client occurs as an inbound connection to the server.
 * <p/>
 * See <a href="http://wiki.freeswitch.org/wiki/Mod_event_socket">http://wiki.freeswitch.org/wiki/Mod_event_socket</a>
 */
public class Client implements IModEslApi {

	private static final AtomicLong SESSION_IDS = new AtomicLong();
	private final AtomicBoolean connecting = new AtomicBoolean();
	private final Logger log = LoggerFactory.getLogger(this.getClass());
	private final List<IEslEventListener> eventListeners = new CopyOnWriteArrayList<>();
	private final AtomicReference<Session> current = new AtomicReference<>();
	private volatile int commandTimeoutSeconds = AbstractEslClientHandler.DEFAULT_COMMAND_TIMEOUT_SECONDS;
	private volatile ExecutorService callbackExecutor;

	public void addEventListener(IEslEventListener listener) {
		if (listener != null) {
			eventListeners.add(listener);
		}
	}

	@Override
	public boolean canSend() {
		Session session = current.get();
		return session != null && session.canSend();
	}

	private Context connectedContext() {
		Session session = current.get();
		if (session == null || !session.canSend()) {
			throw new IllegalStateException("Not connected to FreeSWITCH Event Socket");
		}
		return session.context;
	}

	/**
	 * Set the command reply timeout for subsequent connections (default 60 seconds).
	 * Zero disables it. Does not affect authentication or acknowledged background jobs.
	 * @param seconds non-negative response timeout in seconds
	 */
	public void setCommandTimeoutSeconds(int seconds) {
		checkArgument(seconds >= 0, "Command timeout must be non-negative");
		commandTimeoutSeconds = seconds;
	}

	/**
	 * Use a caller-owned executor for subsequent connections. Callbacks are serialized
	 * per connection. Pass null to restore the default dedicated non-daemon thread.
	 */
	public void setCallbackExecutor(ExecutorService callbackExecutor) {
		this.callbackExecutor = callbackExecutor;
	}

	/**
	 * Attempt to establish an authenticated connection to the nominated FreeSWITCH ESL server socket.
	 * This call will block, waiting for an authentication handshake to occur, or timeout after the
	 * supplied number of seconds.
	 *
	 * @param clientAddress  a SocketAddress representing the endpoint to connect to
	 * @param password       server event socket is expecting (set in event_socket_conf.xml)
	 * @param timeoutSeconds number of seconds to wait for the server socket before aborting
	 */
	public void connect(SocketAddress clientAddress, String password, int timeoutSeconds) throws InboundConnectionFailure {
		if (!connecting.compareAndSet(false, true)) {
			throw new IllegalStateException("Connection attempt already in progress");
		}
		try {
			Session previous = current.get();
			if (previous != null && previous.beginClose()) {
				if (previous.context.canSend()) {
					previous.exit();
				} else {
					// A failed command can wake its caller before Netty delivers channelInactive.
					previous.terminate(new ClosedChannelException());
				}
			}
			Session session = new Session(callbackExecutor);
			current.set(session);
			boolean connected = false;
			try {
				session.open(clientAddress, password, timeoutSeconds);
				connected = true;
			} finally {
				if (!connected) {
					session.terminate(new ClosedChannelException());
				}
			}
		} finally {
			connecting.set(false);
		}
	}

	/**
	 * Sends a FreeSWITCH API command to the server and blocks, waiting for an immediate response from the
	 * server.
	 * <p/>
	 * The outcome of the command from the server is retured in an {@link EslMessage} object.
	 *
	 * @param command API command to send
	 * @param arg     command arguments
	 * @return an {@link EslMessage} containing command results
	 */
	@Override
	public EslMessage sendApiCommand(String command, String arg) {
		return connectedContext().sendApiCommand(command, arg);
	}

	/**
	 * Submit a FreeSWITCH API command to the server to be executed in background mode. A synchronous
	 * response from the server provides a UUID to identify the job execution results. When the server
	 * has completed the job execution it fires a BACKGROUND_JOB Event with the execution results.<p/>
	 * Note that this Client must be subscribed in the normal way to BACKGOUND_JOB Events, in order to
	 * receive this event.
	 *
	 * @param command API command to send
	 * @param arg     command arguments
	 * @return String Job-UUID that the server will tag result event with.
	 */
	@Override
	public CompletableFuture<EslEvent> sendBackgroundApiCommand(String command, String arg) {
		return connectedContext().sendBackgroundApiCommand(command, arg);
	}

	/**
	 * Set the current event subscription for this connection to the server.  Examples of the events
	 * argument are:
	 * <pre>
	 *   ALL
	 *   CHANNEL_CREATE CHANNEL_DESTROY HEARTBEAT
	 *   CUSTOM conference::maintenance
	 *   CHANNEL_CREATE CHANNEL_DESTROY CUSTOM conference::maintenance sofia::register sofia::expire
	 * </pre>
	 * Subsequent calls to this method replaces any previous subscriptions that were set.
	 * </p>
	 * Note: current implementation can only process 'plain' events.
	 *
	 * @param format can be { plain | xml }
	 * @param events { all | space separated list of events }
	 * @return a {@link CommandResponse} with the server's response.
	 */
	@Override
	public CommandResponse setEventSubscriptions(EventFormat format, String events) {
		return connectedContext().setEventSubscriptions(format, events);
	}

	/**
	 * Cancel any existing event subscription.
	 *
	 * @return a {@link CommandResponse} with the server's response.
	 */
	@Override
	public CommandResponse cancelEventSubscriptions() {
		return connectedContext().cancelEventSubscriptions();
	}

	/**
	 * Add an event filter to the current set of event filters on this connection. Any of the event headers
	 * can be used as a filter.
	 * </p>
	 * Note that event filters follow 'filter-in' semantics. That is, when a filter is applied
	 * only the filtered values will be received. Multiple filters can be added to the current
	 * connection.
	 * </p>
	 * Example filters:
	 * <pre>
	 *    eventHeader        valueToFilter
	 *    ----------------------------------
	 *    Event-Name         CHANNEL_EXECUTE
	 *    Channel-State      CS_NEW
	 * </pre>
	 *
	 * @param eventHeader   to filter on
	 * @param valueToFilter the value to match
	 * @return a {@link CommandResponse} with the server's response.
	 */
	@Override
	public CommandResponse addEventFilter(String eventHeader, String valueToFilter) {
		return connectedContext().addEventFilter(eventHeader, valueToFilter);
	}

	/**
	 * Delete an event filter from the current set of event filters on this connection.  See
	 *
	 * @param eventHeader   to remove
	 * @param valueToFilter to remove
	 * @return a {@link CommandResponse} with the server's response.
	 */
	@Override
	public CommandResponse deleteEventFilter(String eventHeader, String valueToFilter) {
		return connectedContext().deleteEventFilter(eventHeader, valueToFilter);
	}

	/**
	 * Send a {@link SendMsg} command to FreeSWITCH.  This client requires that the {@link SendMsg}
	 * has a call UUID parameter.
	 *
	 * @param sendMsg a {@link SendMsg} with call UUID
	 * @return a {@link CommandResponse} with the server's response.
	 */
	@Override
	public CommandResponse sendMessage(SendMsg sendMsg) {
		return connectedContext().sendMessage(sendMsg);
	}

	/**
	 * Enable log output.
	 *
	 * @param level using the same values as in console.conf
	 * @return a {@link CommandResponse} with the server's response.
	 */
	@Override
	public CommandResponse setLoggingLevel(LoggingLevel level) {
		return connectedContext().setLoggingLevel(level);
	}

	/**
	 * Disable any logging previously enabled with setLogLevel().
	 *
	 * @return a {@link CommandResponse} with the server's response.
	 */
	@Override
	public CommandResponse cancelLogging() {
		return connectedContext().cancelLogging();
	}

	/**
	 * Close the socket connection
	 *
	 * @return a {@link CommandResponse} with the server's response.
	 */
	public CommandResponse close() {
		Session session = current.get();
		if (session == null || !session.beginClose()) {
			throw new IllegalStateException("Not connected to FreeSWITCH Event Socket");
		}
		return session.exit();
	}

	/** Cancel a pending connection or terminate an active one without waiting for exit. */
	public void terminate() {
		Session session = current.get();
		if (session != null) {
			session.terminate(new ClosedChannelException());
		}
	}

	EventLoopGroup createWorkerGroup(long id) {
		return new NioEventLoopGroup(1, new ThreadFactoryBuilder()
				.setNameFormat("esl-inbound-io-" + id).setDaemon(false).build());
	}

	ExecutorService createCallbackExecutor(long id) {
		return Executors.newSingleThreadExecutor(new ThreadFactoryBuilder()
				.setNameFormat("esl-inbound-callback-" + id).setDaemon(false).build());
	}

	private enum State { CONNECTING, CONNECTED, CLOSING, TERMINATED }

	// All resources below belong to this connection only, except a supplied executor.
	private final class Session implements IEslProtocolListener {
		private final long id = SESSION_IDS.incrementAndGet();
		private EventLoopGroup workerGroup;
		private final ExecutorService ownedCallbacks;
		private final Executor callbacks;
		private final CompletableFuture<CommandResponse> authentication = new CompletableFuture<>();

		private volatile State state = State.CONNECTING;
		private ChannelFuture connection;
		private Context context;

		Session(ExecutorService supplied) {
			if (supplied == null) {
				ownedCallbacks = createCallbackExecutor(id);
				callbacks = ownedCallbacks;
			} else {
				ownedCallbacks = null;
				callbacks = MoreExecutors.newSequentialExecutor(supplied);
			}
		}

		boolean canSend() {
			return state == State.CONNECTED && context.canSend();
		}

		void open(SocketAddress address, String password, int timeoutSeconds) throws InboundConnectionFailure {
			log.info("Connecting to {} ...", address);
			long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
			// Publish the channel as part of the same transition that starts the attempt.
			// Neither the TCP wait nor the authentication wait holds the session lock.
			synchronized (this) {
				if (state == State.TERMINATED) {
					throw new InboundConnectionFailure("Connection cancelled");
				}
				workerGroup = createWorkerGroup(id);
				InboundClientHandler handler = new InboundClientHandler(password, this, commandTimeoutSeconds);
				connection = new Bootstrap()
						.group(workerGroup)
						.channel(NioSocketChannel.class)
						.option(ChannelOption.SO_KEEPALIVE, true)
						.handler(new InboundChannelInitializer(handler))
						.connect(address);
				connection.channel().closeFuture().addListener(ignored -> shutdownWorker());
				context = new Context(connection.channel(), handler);
			}
			if (!connection.awaitUninterruptibly(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
				throw new InboundConnectionFailure("Timeout connecting to " + address);
			}
			if (!connection.isSuccess()) {
				throw new InboundConnectionFailure("Could not connect to " + address, connection.cause());
			}
			try {
				CommandResponse response = Uninterruptibles.getUninterruptibly(authentication,
						deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
				if (!response.isOk()) {
					throw new InboundConnectionFailure("Authentication failed: " + response.getReplyText());
				}
			} catch (TimeoutException e) {
				throw new InboundConnectionFailure("Authentication timeout", e);
			} catch (ExecutionException e) {
				throw new InboundConnectionFailure("Authentication failed", e.getCause());
			}
			synchronized (this) {
				if (state == State.TERMINATED || !context.canSend()) {
					throw new InboundConnectionFailure("Disconnected during authentication");
				}
				state = State.CONNECTED;
			}
			log.info("Authenticated");
		}

		synchronized boolean beginClose() {
			if (state == State.TERMINATED) {
				return false;
			}
			if (state != State.CONNECTED) {
				throw new IllegalStateException("Connection is not ready or already closing");
			}
			state = State.CLOSING;
			return true;
		}

		CommandResponse exit() {
			try {
				return new CommandResponse("exit", context.sendCommand("exit"));
			} finally {
				// A peer can acknowledge exit without closing its end of the socket.
				terminate(new ClosedChannelException());
			}
		}

		private void shutdownWorker() {
			workerGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS);
		}

		void terminate(Throwable cause) {
			boolean notify;
			synchronized (this) {
				if (state == State.TERMINATED) {
					return;
				}
				notify = state == State.CONNECTED || state == State.CLOSING;
				state = State.TERMINATED;
				current.compareAndSet(this, null);
			}
			authentication.completeExceptionally(cause);
			try {
				if (connection != null) {
					connection.cancel(false);
					context.closeChannel();
				} else if (workerGroup != null) {
					shutdownWorker();
				}
			} finally {
				// No event can now be submitted after the final notification.
				try {
					if (notify) {
						dispatch(IEslEventListener::onDisconnected);
					}
				} finally {
					if (ownedCallbacks != null) {
						ownedCallbacks.shutdown();
					}
				}
			}
		}

		@Override
		public void authResponseReceived(CommandResponse response) {
			authentication.complete(response);
		}

		@Override
		public synchronized void eventReceived(Context ctx, EslEvent event) {
			if (state != State.TERMINATED) {
				dispatch(listener -> listener.onEslEvent(ctx, event));
			}
		}

		private void dispatch(Consumer<IEslEventListener> action) {
			for (IEslEventListener listener : eventListeners) {
				callbacks.execute(() -> {
					try {
						action.accept(listener);
					} catch (RuntimeException error) {
						log.warn("ESL listener failed", error);
					}
				});
			}
		}

		@Override
		public void disconnected(Throwable cause) {
			terminate(cause);
		}
	}
}
