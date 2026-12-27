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

import com.google.common.util.concurrent.MoreExecutors;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.concurrent.DefaultThreadFactory;
import org.freeswitch.esl.client.internal.AbstractEslClientHandler;
import org.freeswitch.esl.client.internal.Context;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.freeswitch.esl.client.transport.message.EslHeaders.Name;
import org.freeswitch.esl.client.transport.message.EslHeaders.Value;
import org.freeswitch.esl.client.transport.message.EslMessage;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Handles the connect handshake and ordered callbacks for one outbound connection. */
class OutboundClientHandler extends AbstractEslClientHandler {

	private enum Initialization { CONNECTING, INITIALIZING, READY, FAILED }

	private final IClientHandler clientHandler;
	private final Executor callbacks;
	private final ExecutorService ownedCallbacks;
	// Initialization can fail on either the I/O or callback thread. A normal
	// disconnect must still drain events accepted by a successfully initialized handler.
	private volatile Initialization initialization = Initialization.CONNECTING;
	private boolean disconnected;

	public OutboundClientHandler(IClientHandler clientHandler, ExecutorService callbackExecutor) {
		this(clientHandler, callbackExecutor, DEFAULT_COMMAND_TIMEOUT_SECONDS);
	}

	OutboundClientHandler(IClientHandler clientHandler, ExecutorService callbackExecutor, int commandTimeoutSeconds) {
		super(commandTimeoutSeconds);
		this.clientHandler = clientHandler;
		// Direct users of OutboundChannelInitializer may not have a SocketClient owner.
		if (callbackExecutor == null) {
			ownedCallbacks = Executors.newSingleThreadExecutor(new DefaultThreadFactory("esl-outbound-callback", false));
			callbacks = ownedCallbacks;
		} else {
			ownedCallbacks = null;
			callbacks = MoreExecutors.newSequentialExecutor(callbackExecutor);
		}
	}

	@Override
	public void channelActive(final ChannelHandlerContext ctx) throws Exception {
		super.channelActive(ctx);

		log.debug("Received new connection from server, sending connect message");
		sendConnect(ctx.channel()).whenComplete((reply, failure) -> {
			if (failure != null) {
				failInitialization(ctx, failure);
				return;
			}
			try {
				validateConnectReply(reply);
				beginInitialization(ctx, reply);
			} catch (Exception error) {
				failInitialization(ctx, error);
			}
		});
	}

	@Override
	protected void channelRead0(ChannelHandlerContext ctx, EslMessage message) throws Exception {
		if (initialization == Initialization.CONNECTING) {
			String type = message.getContentType();
			// Discard premature events before parsing their contents. Once the
			// handshake succeeds, BGAPI results must reach the command queue as usual.
			if (Value.TEXT_EVENT_PLAIN.equals(type) || Value.TEXT_EVENT_XML.equals(type)) {
				return;
			}
			if (!Value.COMMAND_REPLY.equals(type) && !Value.TEXT_DISCONNECT_NOTICE.equals(type)) {
				failInitialization(ctx, new IllegalArgumentException("Expected command/reply for Outbound connect"));
				return;
			}
		}
		super.channelRead0(ctx, message);
	}

	private static void validateConnectReply(EslMessage reply) throws UnsupportedEncodingException {
		String text = reply.getHeaderValue(Name.REPLY_TEXT);
		if (text == null) {
			throw new IllegalArgumentException("Missing Outbound connect Reply-Text");
		}
		// FreeSWITCH can serialize "+OK\n" as "%2BOK%0A". Preserve a literal
		// plus sign too, since URLDecoder would otherwise convert it to a space.
		String decoded = URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8.name()).trim();
		if (decoded.startsWith("-ERR")) {
			throw new IllegalArgumentException("FreeSWITCH rejected Outbound connect (-ERR)");
		}
		if (!decoded.startsWith(Value.OK) || (decoded.length() > Value.OK.length()
				&& !Character.isWhitespace(decoded.charAt(Value.OK.length())))) {
			throw new IllegalArgumentException("Invalid Outbound connect Reply-Text");
		}
	}

	private synchronized void beginInitialization(ChannelHandlerContext ctx, EslMessage reply) {
		if (disconnected || initialization != Initialization.CONNECTING) {
			return;
		}
		// Enqueue onConnect before Netty reads the next event, including in the same packet.
		initialization = Initialization.INITIALIZING;
		callbacks.execute(() -> {
			try {
				clientHandler.onConnect(new Context(ctx.channel(), this), new EslEvent(reply, true));
				initialization = Initialization.READY;
			} catch (Throwable failure) {
				failInitialization(ctx, failure);
			}
		});
	}

	private void failInitialization(ChannelHandlerContext ctx, Throwable failure) {
		Initialization previous;
		synchronized (this) {
			previous = initialization;
			if (previous == Initialization.FAILED) {
				return;
			}
			initialization = Initialization.FAILED;
		}
		if (ctx.channel().isOpen()) {
			ctx.close();
		}
		if (previous == Initialization.CONNECTING) {
			log.warn("Outbound handshake failed on channel {} ({})", ctx.channel().id(), failure.toString());
		} else {
			log.warn("Outbound initialization failed on channel {}", ctx.channel().id(), failure);
		}
	}

	@Override
	protected synchronized void handleEslEvent(final ChannelHandlerContext ctx, final EslEvent event) {
		if (disconnected || initialization == Initialization.FAILED) {
			return;
		}
		callbacks.execute(() -> {
			// Tasks already queued behind a failed onConnect must also be skipped.
			if (initialization == Initialization.READY) {
				clientHandler.onEslEvent(new Context(ctx.channel(), this), event);
			}
		});
	}

	@Override
	protected void handleAuthRequest(ChannelHandlerContext ctx) {
		// This should not happen in outbound mode
		log.warn("Auth request received in outbound mode, ignoring");
	}

	@Override
	protected synchronized void handleDisconnectionNotice() {
		if (disconnected) {
			return;
		}
		disconnected = true;
		try {
			callbacks.execute(clientHandler::onDisconnected);
		} finally {
			if (ownedCallbacks != null) {
				ownedCallbacks.shutdown();
			}
		}
	}
}
