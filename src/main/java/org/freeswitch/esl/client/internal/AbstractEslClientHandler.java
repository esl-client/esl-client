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
package org.freeswitch.esl.client.internal;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import org.freeswitch.esl.client.EslClientStats;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.freeswitch.esl.client.transport.event.EslEventHeaderNames;
import org.freeswitch.esl.client.transport.message.EslHeaders.Value;
import org.freeswitch.esl.client.transport.message.EslMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.channels.ClosedChannelException;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Strings.isNullOrEmpty;

/** Dispatches ESL messages and ordered command replies for one connection. */
public abstract class AbstractEslClientHandler extends SimpleChannelInboundHandler<EslMessage> {

	public static final String MESSAGE_TERMINATOR = "\n\n";
	public static final String LINE_TERMINATOR = "\n";
	public static final int DEFAULT_COMMAND_TIMEOUT_SECONDS = 60;

	protected final Logger log = LoggerFactory.getLogger(this.getClass());
	private final CommandQueue commands;

	public AbstractEslClientHandler() {
		this(DEFAULT_COMMAND_TIMEOUT_SECONDS);
	}

	protected AbstractEslClientHandler(int commandTimeoutSeconds) {
		commands = new CommandQueue(commandTimeoutSeconds, this::handleDisconnectionNotice);
	}

	EslClientStats stats() {
		return commands.stats();
	}

	boolean isTerminated() {
		return commands.isTerminated();
	}

	@Override
	public void exceptionCaught(ChannelHandlerContext ctx, Throwable e) throws Exception {
		commands.terminate(ctx.channel(), e, () -> ctx.fireExceptionCaught(e));
	}

	@Override
	public void channelInactive(ChannelHandlerContext ctx) throws Exception {
		commands.channelInactive(ctx.channel());
		ctx.fireChannelInactive();
	}

	@Override
	protected void channelRead0(ChannelHandlerContext ctx, EslMessage message) throws Exception {
		if (commands.isTerminated()) {
			return;
		}
		String contentType = message.getContentType();
		if (Value.TEXT_EVENT_PLAIN.equals(contentType) || Value.TEXT_EVENT_XML.equals(contentType)) {
			EslEvent event = new EslEvent(message);
			if ("BACKGROUND_JOB".equals(event.getEventName())) {
				String id = event.getEventHeaders().get(EslEventHeaderNames.JOB_UUID);
				if (id != null) {
					commands.receiveJob(id, event);
				}
			} else {
				handleEslEvent(ctx, event);
			}
		} else {
			handleEslMessage(ctx, message);
		}
	}

	protected void handleEslMessage(ChannelHandlerContext ctx, EslMessage message) {
		log.debug("Received message: [{}]", message);
		switch (message.getContentType()) {
			case Value.API_RESPONSE:
			case Value.COMMAND_REPLY:
				if (!commands.receiveReply(ctx.channel(), message)) {
					log.warn("Ignoring ESL reply without a pending command");
				}
				break;

			case Value.AUTH_REQUEST:
				handleAuthRequest(ctx);
				break;

			case Value.TEXT_DISCONNECT_NOTICE:
				commands.terminate(ctx.channel(), new ClosedChannelException());
				break;

			default:
				log.warn("Unexpected message content type [{}]", message.getContentType());
		}
	}

	protected CompletableFuture<EslMessage> sendAuthentication(Channel channel, String command) {
		return commands.authenticate(channel, command + MESSAGE_TERMINATOR);
	}

	protected CompletableFuture<EslMessage> sendConnect(Channel channel) {
		return commands.connect(channel, "connect" + MESSAGE_TERMINATOR);
	}

	public CompletableFuture<EslMessage> sendApiSingleLineCommand(Channel channel, String command) {
		return commands.send(channel, command + MESSAGE_TERMINATOR);
	}

	public CompletableFuture<EslMessage> sendSyncApiCommand(Channel channel, String command, String arg) {
		checkArgument(!isNullOrEmpty(command), "command may not be null or empty");
		checkArgument(!isNullOrEmpty(arg), "arg may not be null or empty");
		return sendApiSingleLineCommand(channel, "api " + command + ' ' + arg);
	}

	public CompletableFuture<EslMessage> sendApiMultiLineCommand(Channel channel, List<String> commandLines) {
		return commands.send(channel, String.join(LINE_TERMINATOR, commandLines) + MESSAGE_TERMINATOR);
	}

	public CompletableFuture<EslEvent> sendBackgroundApiCommand(Channel channel, String command) {
		return commands.sendBackground(channel, command + MESSAGE_TERMINATOR);
	}

	EslMessage sendAndWait(Channel channel, String command) {
		return commands.sendAndWait(channel, command + MESSAGE_TERMINATOR);
	}

	void close(Channel channel) {
		commands.terminate(channel, new ClosedChannelException());
	}

	protected abstract void handleEslEvent(ChannelHandlerContext ctx, EslEvent event);

	protected abstract void handleAuthRequest(ChannelHandlerContext ctx);

	protected void handleDisconnectionNotice(Throwable cause) {
		handleDisconnectionNotice();
	}

	protected abstract void handleDisconnectionNotice();
}
