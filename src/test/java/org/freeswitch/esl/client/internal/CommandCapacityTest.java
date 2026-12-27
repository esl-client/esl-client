package org.freeswitch.esl.client.internal;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalServerChannel;
import org.freeswitch.esl.client.EslClientConfig;
import org.freeswitch.esl.client.EslClientOverloadedException;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.freeswitch.esl.client.transport.message.EslHeaders.Name;
import org.freeswitch.esl.client.transport.message.EslHeaders.Value;
import org.freeswitch.esl.client.transport.message.EslMessage;
import org.junit.Test;

import java.nio.channels.ClosedChannelException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

public class CommandCapacityTest {
	private static AsyncCompletions completions(int global, int perConnection) {
		EslClientConfig config = new EslClientConfig();
		config.setMaxPendingAsyncRequests(global);
		config.setMaxPendingAsyncRequestsPerConnection(perConnection);
		config.setFutureThreadKeepAliveSeconds(1);
		return new AsyncCompletions(config);
	}

	private static final class Peer implements AutoCloseable {
		final EmbeddedChannel channel = new EmbeddedChannel();
		final AsyncCompletions pool;
		final AsyncCompletions.Connection capacity;
		final CommandQueue queue;

		Peer(AsyncCompletions completions) {
			pool = completions;
			capacity = completions.newConnection();
			queue = new CommandQueue(0, ignored -> {}, capacity);
		}

		void expectWrites(String... commands) {
			channel.runPendingTasks();
			for (String command : commands) {
				assertEquals(command, channel.readOutbound());
			}
			assertNull(channel.readOutbound());
		}

		void awaitPending(int count) throws InterruptedException {
			awaitPending(count, count);
		}

		void awaitPending(int count, int global) throws InterruptedException {
			// Future.get can return before the completion task's finally releases its permit.
			long deadline = System.nanoTime() + SECONDS.toNanos(3);
			while (System.nanoTime() < deadline && (capacity.stats().getPendingAsyncRequests() != count
					|| pool.stats().getPendingAsyncRequests() != global)) {
				Thread.sleep(1);
			}
			assertEquals(count, capacity.stats().getPendingAsyncRequests());
			assertEquals(global, pool.stats().getPendingAsyncRequests());
		}

		@Override
		public void close() {
			queue.terminate(channel, new ClosedChannelException());
			channel.finishAndReleaseAll();
		}
	}

	private static void assertOverloaded(CompletableFuture<?> result) throws Exception {
		assertTrue("Overload must be reported before returning", result.isCompletedExceptionally());
		try {
			result.get(1, SECONDS);
			fail("Expected overload");
		} catch (ExecutionException failure) {
			assertTrue(failure.getCause() instanceof EslClientOverloadedException);
		}
	}

	private static EslMessage jobReply(String id) {
		EslMessage reply = new EslMessage();
		reply.getHeaders().put(Name.CONTENT_TYPE, Value.COMMAND_REPLY);
		reply.getHeaders().put(Name.JOB_UUID, id);
		return reply;
	}

	private static EslEvent jobEvent(String id) {
		EslMessage event = new EslMessage();
		event.getHeaders().put(Name.CONTENT_TYPE, Value.TEXT_EVENT_PLAIN);
		event.getBodyLines().add("Event-Name: BACKGROUND_JOB");
		event.getBodyLines().add("Job-UUID: " + id);
		return new EslEvent(event);
	}

	@Test
	public void localAndGlobalOverloadRejectBeforeWritingAndLeaveConnectionsUsable() throws Exception {
		AsyncCompletions pool = completions(2, 1);
		try (Peer a = new Peer(pool); Peer b = new Peer(pool); Peer c = new Peer(pool)) {
			CompletableFuture<EslMessage> first = a.queue.send(a.channel, "api first");
			assertOverloaded(a.queue.sendBackground(a.channel, "bgapi local-rejected"));
			b.queue.sendBackground(b.channel, "bgapi second");
			assertOverloaded(c.queue.send(c.channel, "api global-rejected"));
			assertEquals(2, pool.stats().getPendingAsyncRequests());
			assertEquals(2, pool.stats().getRejectedAsyncRequests());
			assertEquals(1, a.capacity.stats().getRejectedAsyncRequests());
			assertEquals(0, b.capacity.stats().getRejectedAsyncRequests());
			assertEquals(1, c.capacity.stats().getRejectedAsyncRequests());
			a.expectWrites("api first");
			b.expectWrites("bgapi second");
			c.expectWrites();
			assertTrue(a.channel.isActive());
			assertTrue(c.channel.isActive());

			CompletableFuture<EslMessage> auth = c.queue.authenticate(c.channel, "auth secret");
			c.expectWrites("auth secret");
			EslMessage reply = new EslMessage();
			c.queue.receiveReply(c.channel, reply);
			assertSame(reply, auth.get(1, SECONDS));
			try (Peer outbound = new Peer(pool)) {
				CompletableFuture<EslMessage> handshake = outbound.queue.connect(outbound.channel, "connect");
				outbound.expectWrites("connect");
				outbound.queue.receiveReply(outbound.channel, reply);
				assertSame(reply, handshake.get(1, SECONDS));
			}
			assertEquals(2, pool.stats().getPendingAsyncRequests());
			a.queue.receiveReply(a.channel, reply);
			assertSame(reply, first.get(1, SECONDS));
			a.awaitPending(0, 1);
			c.queue.send(c.channel, "api retry");
			c.expectWrites("api retry");
		}
	}

	@Test
	public void successfulAndFailedJobsHoldTheirPermitUntilInlineCallbacksReturn() throws Exception {
		try (Peer peer = new Peer(completions(1, 1))) {
			checkBlockedCallback(peer, true);
			checkBlockedCallback(peer, false);
		}
	}

	private static void checkBlockedCallback(Peer peer, boolean success) throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CompletableFuture<EslEvent> job = peer.queue.sendBackground(peer.channel, "bgapi status");
		CompletableFuture<Throwable> callback = job.handle((result, error) -> {
			entered.countDown();
			try {
				assertTrue(release.await(5, SECONDS));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AssertionError(e);
			}
			return error;
		});
		try {
			peer.expectWrites("bgapi status");
			if (success) {
				peer.queue.receiveReply(peer.channel, jobReply("id"));
				peer.queue.receiveJob("id", jobEvent("id"));
			} else {
				peer.queue.receiveReply(peer.channel, new EslMessage()); // Missing Job-UUID
			}
			assertTrue(entered.await(2, SECONDS));
			assertTrue(job.isDone());
			assertEquals(1, peer.capacity.stats().getPendingAsyncRequests());
			assertOverloaded(peer.queue.send(peer.channel, "api rejected"));
			peer.expectWrites();
		} finally {
			release.countDown();
		}
		Throwable error = callback.get(2, SECONDS);
		if (success) {
			assertNull(error);
		} else {
			assertTrue(error instanceof IllegalStateException);
		}
		peer.awaitPending(0);
	}

	@Test
	public void cancellingBeforeWriteSkipsTheCommandAndReleasesCapacity() throws Exception {
		try (Peer peer = new Peer(completions(1, 1))) {
			assertTrue(peer.queue.send(peer.channel, "api cancelled").cancel(false));
			peer.expectWrites();
			peer.awaitPending(0);
			peer.queue.send(peer.channel, "api retry");
			peer.expectWrites("api retry");
		}
	}

	@Test
	public void cancellingAfterWriteKeepsTheReplySlotUntilAcknowledgement() throws Exception {
		try (Peer peer = new Peer(completions(2, 2))) {
			CompletableFuture<EslEvent> first = peer.queue.sendBackground(peer.channel, "bgapi first");
			CompletableFuture<EslMessage> next = peer.queue.send(peer.channel, "api next");
			peer.expectWrites("bgapi first", "api next");
			assertTrue(first.cancel(false));
			assertOverloaded(peer.queue.send(peer.channel, "api rejected"));
			peer.queue.receiveReply(peer.channel, jobReply("old"));
			peer.awaitPending(1);
			assertFalse(next.isDone());
			EslMessage reply = new EslMessage();
			peer.queue.receiveReply(peer.channel, reply);
			assertSame(reply, next.get(2, SECONDS));
			peer.awaitPending(0);
			assertTrue(first.isCancelled());
		}
	}

	@Test
	public void cancellingAcknowledgedJobReleasesOnceEvenIfTheEventArrivesLater() throws Exception {
		try (Peer peer = new Peer(completions(1, 1))) {
			CompletableFuture<EslEvent> first = peer.queue.sendBackground(peer.channel, "bgapi first");
			peer.expectWrites("bgapi first");
			peer.queue.receiveReply(peer.channel, jobReply("old"));
			assertEquals(1, peer.capacity.stats().getPendingAsyncRequests());
			assertTrue(first.cancel(false));
			peer.awaitPending(0);
			peer.queue.sendBackground(peer.channel, "bgapi next");
			peer.expectWrites("bgapi next");
			peer.queue.receiveJob("old", jobEvent("old"));
			assertOverloaded(peer.queue.send(peer.channel, "api rejected"));
			assertTrue(first.isCancelled());
			assertEquals(1, peer.capacity.stats().getPendingAsyncRequests());
		}
	}

	@Test
	public void disconnectReleasesQueuedWrittenAndAcknowledgedRequests() throws Exception {
		AsyncCompletions pool = completions(3, 3);
		try (Peer peer = new Peer(pool)) {
			CompletableFuture<?> job = peer.queue.sendBackground(peer.channel, "bgapi job");
			CompletableFuture<?> written = peer.queue.send(peer.channel, "api written");
			peer.expectWrites("bgapi job", "api written");
			peer.queue.receiveReply(peer.channel, jobReply("job"));
			CompletableFuture<?> queued = peer.queue.send(peer.channel, "api queued");
			peer.queue.terminate(peer.channel, new ClosedChannelException());
			peer.awaitPending(0);
			peer.expectWrites();
			assertTrue(job.isCompletedExceptionally());
			assertTrue(written.isCompletedExceptionally());
			assertTrue(queued.isCompletedExceptionally());
			assertEquals(0, pool.stats().getPendingAsyncRequests());
		}
	}

	@Test
	public void fullBatchCanFailTogetherWhileTheOnlyFailureWorkerIsBusy() throws Exception {
		int count = 130; // Spans multiple event-loop write batches.
		EslClientConfig config = new EslClientConfig();
		config.setMaxPendingAsyncRequests(count);
		config.setMaxPendingAsyncRequestsPerConnection(count);
		config.setFutureFailureThreads(1);
		config.setFutureThreadKeepAliveSeconds(1);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch resume = new CountDownLatch(1);
		try (Peer peer = new Peer(new AsyncCompletions(config))) {
			CompletableFuture<?>[] results = new CompletableFuture<?>[count];
			String[] commands = new String[count];
			for (int i = 0; i < count; i++) {
				commands[i] = "bgapi job-" + i;
				results[i] = peer.queue.sendBackground(peer.channel, commands[i]);
			}
			results[0].whenComplete((event, error) -> {
				entered.countDown();
				try {
					resume.await(5, SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			});
			try {
				assertOverloaded(peer.queue.send(peer.channel, "api overflow"));
				peer.expectWrites(commands);
				peer.queue.terminate(peer.channel, new ClosedChannelException());
				assertTrue(entered.await(2, SECONDS));
				assertEquals(count, peer.pool.stats().getPendingAsyncRequests());
				assertEquals(count - 1, peer.pool.stats().getQueuedFailureCompletions());
			} finally {
				resume.countDown();
			}
			peer.awaitPending(0);
			for (CompletableFuture<?> result : results) {
				assertTrue(result.isCompletedExceptionally());
			}
		}
	}

	@Test
	public void synchronousCommandsStillWorkAtFullCapacity() throws Exception {
		AsyncCompletions.Connection capacity = completions(1, 1).newConnection();
		CommandQueue queue = new CommandQueue(3, ignored -> {}, capacity);
		AsyncCompletions.Permit held = capacity.tryAcquire();
		assertNotNull(held);
		// EmbeddedChannel considers every caller an I/O thread, so use a real event loop.
		DefaultEventLoopGroup group = new DefaultEventLoopGroup(1);
		EslMessage response = new EslMessage();
		try {
			Channel server = new ServerBootstrap().group(group).channel(LocalServerChannel.class)
					.childHandler(new SimpleChannelInboundHandler<String>() {
						@Override
						protected void channelRead0(ChannelHandlerContext ctx, String msg) {
							ctx.writeAndFlush(response);
						}
					}).bind(LocalAddress.ANY).sync().channel();
			Channel client = new Bootstrap().group(group).channel(LocalChannel.class)
					.handler(new SimpleChannelInboundHandler<EslMessage>() {
						@Override
						protected void channelRead0(ChannelHandlerContext ctx, EslMessage msg) {
							queue.receiveReply(ctx.channel(), msg);
						}
					}).connect(server.localAddress()).sync().channel();
			assertSame(response, queue.sendAndWait(client, "api status"));
			assertEquals(1, capacity.stats().getPendingAsyncRequests());
			assertEquals(0, capacity.stats().getRejectedAsyncRequests());
		} finally {
			held.release();
			group.shutdownGracefully(0, 5, SECONDS).sync();
		}
	}
}
