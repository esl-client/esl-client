package org.freeswitch.esl.client.internal;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.freeswitch.esl.client.transport.message.EslHeaders.Name;
import org.freeswitch.esl.client.transport.message.EslHeaders.Value;
import org.freeswitch.esl.client.transport.message.EslMessage;
import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.nio.channels.ClosedChannelException;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

public class CommandQueueTest {
	private final Handler handler = new Handler(1);
	private final EmbeddedChannel channel = new EmbeddedChannel(handler);

	@After
	public void close() {
		channel.finishAndReleaseAll();
	}

	private static class Handler extends AbstractEslClientHandler {
		final AtomicInteger disconnects = new AtomicInteger();

		Handler(int seconds) {
			super(seconds);
		}

		@Override
		protected void handleEslEvent(ChannelHandlerContext ctx, EslEvent event) {
			fail("Unexpected event");
		}

		@Override
		protected void handleAuthRequest(ChannelHandlerContext ctx) {
			fail("Unexpected authentication");
		}

		@Override
		protected void handleDisconnectionNotice() {
			disconnects.incrementAndGet();
		}
	}

	private static EslMessage message(String contentType) {
		EslMessage message = new EslMessage();
		message.getHeaders().put(Name.CONTENT_TYPE, contentType);
		return message;
	}

	private static EslMessage jobReply(String id) {
		EslMessage reply = message(Value.COMMAND_REPLY);
		reply.getHeaders().put(Name.JOB_UUID, id);
		return reply;
	}

	private static EslMessage jobEvent(String id) {
		EslMessage event = message(Value.TEXT_EVENT_PLAIN);
		event.getBodyLines().add("Event-Name: BACKGROUND_JOB");
		event.getBodyLines().add("Job-UUID: " + id);
		return event;
	}

	private static Throwable failure(Future<?> result) throws Exception {
		try {
			result.get(3, SECONDS);
			throw new AssertionError("Expected an exceptional result");
		} catch (ExecutionException failed) {
			return failed.getCause();
		}
	}

	@Test
	public void repliesMatchFifoIncludingMultilineCommands() throws Exception {
		CompletableFuture<EslMessage> first = handler.sendApiSingleLineCommand(channel, "api status");
		CompletableFuture<EslMessage> second = handler.sendApiMultiLineCommand(channel,
				Arrays.asList("sendmsg", "call-command: execute"));
		channel.runPendingTasks();
		assertEquals("api status\n\n", channel.readOutbound());
		assertEquals("sendmsg\ncall-command: execute\n\n", channel.readOutbound());

		EslMessage api = message(Value.API_RESPONSE);
		EslMessage reply = message(Value.COMMAND_REPLY);
		channel.writeInbound(api, reply);
		assertSame(api, first.get(1, SECONDS));
		assertSame(reply, second.get(1, SECONDS));
		// An unsolicited reply must not dereference an empty queue.
		channel.writeInbound(reply);
		assertTrue(channel.isActive());
	}

	@Test
	public void disconnectFailsCommandsAndBothStagesOfBackgroundJobs() throws Exception {
		CompletableFuture<EslEvent> registered = handler.sendBackgroundApiCommand(channel, "bgapi status");
		channel.runPendingTasks();
		channel.writeInbound(jobReply("job-1"));
		CompletableFuture<EslMessage> first = handler.sendApiSingleLineCommand(channel, "api status");
		CompletableFuture<EslEvent> unconfirmed = handler.sendBackgroundApiCommand(channel, "bgapi status");
		CompletableFuture<EslMessage> last = handler.sendApiMultiLineCommand(channel, Arrays.asList("sendmsg"));
		channel.close();
		for (Future<?> result : Arrays.asList(registered, first, unconfirmed, last)) {
			assertTrue(failure(result) instanceof ClosedChannelException);
		}
		assertTrue(failure(handler.sendApiSingleLineCommand(channel, "api status")) instanceof ClosedChannelException);
		assertEquals(1, handler.disconnects.get());
	}

	@Test
	public void exceptionWithoutCauseIsPreservedAndNotifiedOnlyOnce() throws Exception {
		AtomicReference<Throwable> propagated = new AtomicReference<>();
		channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
			@Override
			public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
				propagated.set(cause);
			}
		});
		CompletableFuture<EslEvent> registered = handler.sendBackgroundApiCommand(channel, "bgapi status");
		channel.runPendingTasks();
		channel.writeInbound(jobReply("job-2"));
		CompletableFuture<EslMessage> pending = handler.sendApiSingleLineCommand(channel, "api status");
		IOException reset = new IOException("Connection reset");
		channel.pipeline().fireExceptionCaught(reset);
		channel.pipeline().fireChannelInactive();
		assertSame(reset, failure(registered));
		assertSame(reset, failure(pending));
		assertSame(reset, propagated.get());
		assertFalse(channel.isOpen());
		assertEquals(1, handler.disconnects.get());
	}

	@Test
	public void disconnectNoticeAndChannelInactiveDoNotNotifyTwice() throws Exception {
		CompletableFuture<EslMessage> pending = handler.sendApiSingleLineCommand(channel, "exit");
		channel.writeInbound(message(Value.TEXT_DISCONNECT_NOTICE));
		channel.pipeline().fireChannelInactive();
		assertTrue(failure(pending) instanceof ClosedChannelException);
		assertFalse(channel.isOpen());
		assertEquals(1, handler.disconnects.get());
	}

	@Test
	public void failedWriteRetiresWholeQueueAndKeepsOriginalException() throws Exception {
		CompletableFuture<EslMessage> first = handler.sendApiSingleLineCommand(channel, "api status");
		AtomicReference<ChannelPromise> write = new AtomicReference<>();
		channel.runPendingTasks();
		channel.pipeline().addFirst(new ChannelOutboundHandlerAdapter() {
			@Override
			public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
				write.set(promise);
			}
		});
		CompletableFuture<EslMessage> last = handler.sendApiMultiLineCommand(channel, Arrays.asList("sendmsg"));
		IOException cause = new IOException("Write failed", new IOException("Underlying failure"));
		channel.runPendingTasks();
		write.get().setFailure(cause);
		assertSame(cause, failure(first));
		assertSame(cause, failure(last));
		assertFalse(channel.isActive());
		assertEquals(1, handler.disconnects.get());
	}

	@Test
	public void immediateWriteFailureAlsoReleasesEarlierRequests() throws Exception {
		CompletableFuture<EslMessage> first = handler.sendApiSingleLineCommand(channel, "api status");
		IOException error = new IOException("Write rejected");
		channel.runPendingTasks();
		channel.pipeline().addFirst(new ChannelOutboundHandlerAdapter() {
			@Override
			public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
				promise.setFailure(error);
			}
		});
		CompletableFuture<EslEvent> pending = handler.sendBackgroundApiCommand(channel, "bgapi status");
		channel.runPendingTasks();
		assertSame(error, failure(first));
		assertSame(error, failure(pending));
		assertFalse(channel.isOpen());
		assertEquals(1, handler.disconnects.get());
	}

	@Test
	public void immediateBackgroundEventsCannotOvertakeRegistration() throws Exception {
		for (int i = 0; i < 100; i++) {
			String id = "job-" + i;
			CompletableFuture<EslEvent> job = handler.sendBackgroundApiCommand(channel, "bgapi status");
			channel.runPendingTasks();
			channel.writeInbound(jobReply(id), jobEvent(id));
			assertEquals(id, job.get(1, SECONDS).getEventHeaders().get("Job-UUID"));
		}
	}

	@Test
	public void backgroundJobsCompleteByIdWhenEventsArriveInReverseOrder() throws Exception {
		CompletableFuture<EslEvent> first = handler.sendBackgroundApiCommand(channel, "bgapi first");
		CompletableFuture<EslEvent> second = handler.sendBackgroundApiCommand(channel, "bgapi second");
		channel.runPendingTasks();
		channel.writeInbound(jobReply("a"), jobReply("b"), jobEvent("b"), jobEvent("unrelated"));
		assertEquals("b", second.get(1, SECONDS).getEventHeaders().get("Job-UUID"));
		assertFalse(first.isDone());
		channel.writeInbound(jobEvent("a"));
		assertEquals("a", first.get(1, SECONDS).getEventHeaders().get("Job-UUID"));
	}

	@Test
	public void missingJobIdFailsOnlyThatJob() throws Exception {
		CompletableFuture<EslEvent> job = handler.sendBackgroundApiCommand(channel, "bgapi status");
		CompletableFuture<EslMessage> next = handler.sendApiSingleLineCommand(channel, "api status");
		EslMessage response = message(Value.API_RESPONSE);
		channel.runPendingTasks();
		channel.writeInbound(message(Value.COMMAND_REPLY), response);
		assertTrue(failure(job) instanceof IllegalStateException);
		assertSame(response, next.get(1, SECONDS));
	}

	@Test
	public void timeoutClosesChannelAndFailsRemainingRequestsWithoutLeakingArguments() throws Exception {
		CompletableFuture<EslEvent> job = handler.sendBackgroundApiCommand(channel, "bgapi status");
		channel.runPendingTasks();
		channel.writeInbound(jobReply("registered"));
		CompletableFuture<EslMessage> first = handler.sendApiSingleLineCommand(channel, "api private-argument");
		CompletableFuture<EslEvent> next = handler.sendBackgroundApiCommand(channel, "bgapi status");
		channel.runPendingTasks();
		Throwable cause = failure(first);
		assertTrue(cause instanceof TimeoutException);
		assertFalse(cause.getMessage().contains("private-argument"));
		assertSame(cause, failure(next));
		assertSame(cause, failure(job));
		assertFalse(channel.isOpen());
		assertFalse(new Context(channel, handler).canSend());
	}

	@Test
	public void acknowledgedJobsAndDisabledTimeoutSurviveCommandDeadline() throws Exception {
		Handler disabled = new Handler(0);
		EmbeddedChannel other = new EmbeddedChannel(disabled);
		try {
			CompletableFuture<EslMessage> pending = disabled.sendApiSingleLineCommand(other, "api status");
			CompletableFuture<EslEvent> job = handler.sendBackgroundApiCommand(channel, "bgapi status");
			channel.runPendingTasks();
			other.runPendingTasks();
			channel.writeInbound(jobReply("long-running"));
			Thread.sleep(1150);
			assertTrue(channel.isOpen());
			assertFalse(job.isDone());
			assertFalse(pending.isDone());
			channel.writeInbound(jobEvent("long-running"));
			assertEquals("BACKGROUND_JOB", job.get(1, SECONDS).getEventName());
			other.close();
			assertTrue(failure(pending) instanceof ClosedChannelException);
		} finally {
			other.finishAndReleaseAll();
		}
	}

	@Test
	public void slowContinuationCannotBlockTimeoutOfAnotherConnection() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Handler second = new Handler(1);
		EmbeddedChannel other = new EmbeddedChannel(second);
		try {
			handler.sendBackgroundApiCommand(channel, "bgapi status").whenComplete((result, error) -> {
				entered.countDown();
				try {
					release.await(5, SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				}
			});
			assertTrue(entered.await(3, SECONDS));
			assertTrue(failure(second.sendApiSingleLineCommand(other, "api status")) instanceof TimeoutException);
			assertFalse(other.isOpen());
		} finally {
			release.countDown();
			other.finishAndReleaseAll();
		}
	}

	@Test(timeout = 5000)
	public void concurrentSubmissionsAndDisconnectDoNotStrandRequests() throws Exception {
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			for (int i = 0; i < 100; i++) {
				Handler test = new Handler(0);
				EmbeddedChannel peer = new EmbeddedChannel(test);
				CountDownLatch start = new CountDownLatch(1);
				Future<CompletableFuture<EslMessage>> send = executor.submit(() -> {
					start.await();
					return test.sendApiSingleLineCommand(peer, "api status");
				});
				Future<?> close = executor.submit(() -> {
					start.await();
					test.close(peer);
					return null;
				});
				start.countDown();
				close.get(1, SECONDS);
				assertTrue(failure(send.get(1, SECONDS)) instanceof ClosedChannelException);
				assertEquals(1, test.disconnects.get());
				peer.finishAndReleaseAll();
			}
		} finally {
			executor.shutdownNow();
		}
	}
}
