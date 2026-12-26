package org.freeswitch.esl.client.outbound;

import io.netty.channel.embedded.EmbeddedChannel;
import org.freeswitch.esl.client.internal.Context;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.freeswitch.esl.client.transport.message.EslHeaders;
import org.freeswitch.esl.client.transport.message.EslMessage;
import org.junit.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

public class OutboundCommandTest {
	@Test
	public void outboundTimeoutClosesOnlyThisChannelAndNotifiesOnce() throws Exception {
		AtomicReference<CompletableFuture<EslEvent>> job = new AtomicReference<>();
		AtomicInteger disconnected = new AtomicInteger();
		CountDownLatch notified = new CountDownLatch(1);
		IClientHandler client = new IClientHandler() {
			@Override
			public void onConnect(Context ctx, EslEvent event) {
				job.set(ctx.sendBackgroundApiCommand("status", null));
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
			assertEquals("connect\n\n", timed.readOutbound());
			EslMessage reply = new EslMessage();
			reply.getHeaders().put(EslHeaders.Name.CONTENT_TYPE, EslHeaders.Value.COMMAND_REPLY);
			timed.writeInbound(reply);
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
