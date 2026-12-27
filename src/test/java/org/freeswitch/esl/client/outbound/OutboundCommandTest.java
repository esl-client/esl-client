package org.freeswitch.esl.client.outbound;

import io.netty.channel.embedded.EmbeddedChannel;
import org.freeswitch.esl.client.internal.Context;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.freeswitch.esl.client.transport.message.EslHeaders;
import org.freeswitch.esl.client.transport.message.EslMessage;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

public class OutboundCommandTest {
	private static EslMessage connectReply(String text) {
		EslMessage reply = new EslMessage();
		reply.getHeaders().put(EslHeaders.Name.CONTENT_TYPE, EslHeaders.Value.COMMAND_REPLY);
		if (text != null) {
			reply.getHeaders().put(EslHeaders.Name.REPLY_TEXT, text);
		}
		reply.getBodyLines().add("Event-Name: CHANNEL_DATA");
		return reply;
	}

	private static final class Handshake implements IClientHandler {
		final List<String> calls = new CopyOnWriteArrayList<>();
		final CountDownLatch connected = new CountDownLatch(1);
		final CountDownLatch disconnected = new CountDownLatch(1);

		@Override
		public void onConnect(Context ctx, EslEvent event) {
			calls.add("connect " + event.getEventName());
			connected.countDown();
		}

		@Override
		public void onEslEvent(Context ctx, EslEvent event) {
			calls.add(event.getEventName());
		}

		@Override
		public void onDisconnected() {
			calls.add("disconnected");
			disconnected.countDown();
		}

		EmbeddedChannel open(int timeoutSeconds) {
			EmbeddedChannel channel = new EmbeddedChannel(new OutboundClientHandler(
					this, ForkJoinPool.commonPool(), timeoutSeconds));
			channel.runPendingTasks();
			assertEquals("connect\n\n", channel.readOutbound());
			return channel;
		}
	}

	@Test
	public void plainAndEncodedSuccessIgnoreEventsBeforeConnectReply() throws Exception {
		for (String text : Arrays.asList("+OK", "+OK accepted", "%2BOK%0A", "+OK%20accepted")) {
			Handshake handshake = new Handshake();
			EmbeddedChannel channel = handshake.open(0);
			try {
				EslMessage early = new EslMessage();
				early.getHeaders().put(EslHeaders.Name.CONTENT_TYPE, EslHeaders.Value.TEXT_EVENT_PLAIN);
				early.getBodyLines().add("Event-Name: BEFORE_REPLY");
				channel.writeInbound(early);
				// Premature events must not even run the event parser.
				EslMessage malformed = new EslMessage();
				malformed.getHeaders().put(EslHeaders.Name.CONTENT_TYPE, EslHeaders.Value.TEXT_EVENT_PLAIN);
				malformed.getBodyLines().add("Event-Name: %ZZ");
				channel.writeInbound(malformed);
				EslMessage xml = new EslMessage();
				xml.getHeaders().put(EslHeaders.Name.CONTENT_TYPE, EslHeaders.Value.TEXT_EVENT_XML);
				channel.writeInbound(xml);
				channel.writeInbound(connectReply(text));
				assertTrue(text, handshake.connected.await(3, SECONDS));
				assertTrue(text, channel.isActive());
			} finally {
				channel.finishAndReleaseAll();
			}
			assertTrue(text, handshake.disconnected.await(3, SECONDS));
			assertEquals(text, Arrays.asList("connect CHANNEL_DATA", "disconnected"), handshake.calls);
		}
	}

	private static void assertRejected(EslMessage reply) throws Exception {
		Handshake handshake = new Handshake();
		EmbeddedChannel channel = handshake.open(0);
		String text = reply.getHeaderValue(EslHeaders.Name.REPLY_TEXT);
		try {
			channel.writeInbound(reply);
			assertTrue(text, handshake.disconnected.await(3, SECONDS));
			assertFalse(text, channel.isActive());
		} finally {
			channel.finishAndReleaseAll();
		}
		assertEquals(text, Arrays.asList("disconnected"), handshake.calls);
	}

	@Test
	public void rejectedOrMalformedConnectReplyOnlyNotifiesDisconnect() throws Exception {
		for (String text : Arrays.asList("-ERR invalid", "%2DERR%20invalid", null, "", "  ", "OK",
				"+OKAY", "%2BOK%ZZ")) {
			assertRejected(connectReply(text));
		}
		EslMessage badChannelData = connectReply("+OK");
		badChannelData.getBodyLines().add("Caller-Caller-ID-Name: %ZZ");
		assertRejected(badChannelData);
	}

	@Test
	public void connectRequiresCommandReplyEvenWhenReplyTextIsPositive() throws Exception {
		for (String type : Arrays.asList(EslHeaders.Value.API_RESPONSE, EslHeaders.Value.AUTH_REQUEST,
				"unexpected/type", null)) {
			EslMessage wrongType = connectReply("+OK");
			wrongType.getHeaders().put(EslHeaders.Name.CONTENT_TYPE, type);
			assertRejected(wrongType);
		}
	}

	@Test
	public void silentPeerTimesOutBeforeConnectAndOnlyNotifiesDisconnect() throws Exception {
		Handshake handshake = new Handshake();
		EmbeddedChannel channel = handshake.open(1);
		try {
			assertTrue(handshake.disconnected.await(3, SECONDS));
			assertFalse(channel.isActive());
		} finally {
			channel.finishAndReleaseAll();
		}
		assertEquals(Arrays.asList("disconnected"), handshake.calls);
	}

	@Test
	public void outboundTimeoutClosesOnlyThisChannelAndNotifiesOnce() throws Exception {
		AtomicReference<CompletableFuture<EslEvent>> job = new AtomicReference<>();
		CountDownLatch submitted = new CountDownLatch(1);
		AtomicInteger disconnected = new AtomicInteger();
		CountDownLatch notified = new CountDownLatch(1);
		IClientHandler client = new IClientHandler() {
			@Override
			public void onConnect(Context ctx, EslEvent event) {
				job.set(ctx.sendBackgroundApiCommand("status", null));
				submitted.countDown();
			}

			@Override
			public void onEslEvent(Context ctx, EslEvent event) {
				fail("Unexpected event");
			}

			@Override
			public void onDisconnected() {
				disconnected.incrementAndGet();
				notified.countDown();
			}
		};

		EmbeddedChannel timed = new EmbeddedChannel(new OutboundClientHandler(client, ForkJoinPool.commonPool(), 1));
		EmbeddedChannel other = new EmbeddedChannel(new OutboundClientHandler(client, ForkJoinPool.commonPool(), 0));
		try {
			timed.runPendingTasks();
			other.runPendingTasks();
			assertEquals("connect\n\n", timed.readOutbound());
			timed.writeInbound(connectReply("+OK"));
			assertTrue(submitted.await(2, SECONDS));
			timed.runPendingTasks();
			assertEquals("bgapi status\n\n", timed.readOutbound());
			try {
				job.get().get(3, SECONDS);
				fail("Expected a BGAPI reply timeout");
			} catch (ExecutionException error) {
				assertTrue(error.getCause() instanceof TimeoutException);
			}
			assertTrue(notified.await(2, SECONDS));
			assertEquals(1, disconnected.get());
			assertFalse(timed.isActive());
			assertTrue(other.isActive());
		} finally {
			timed.finishAndReleaseAll();
			other.finishAndReleaseAll();
		}
	}
}
