package org.freeswitch.esl.client.internal;

import io.netty.channel.embedded.EmbeddedChannel;
import org.freeswitch.esl.client.transport.message.EslMessage;
import org.junit.After;
import org.junit.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

/** Advance the clock independently of timer delivery, including a cancelled task already in flight. */
public class CommandDeadlineTest {
	private final EmbeddedChannel channel = new EmbeddedChannel();
	private final ManualTimer timer = new ManualTimer();
	private final AtomicInteger disconnected = new AtomicInteger();
	private long now;
	private final CommandQueue commands = new CommandQueue(AbstractEslClientHandler.DEFAULT_COMMAND_TIMEOUT_SECONDS,
			error -> disconnected.incrementAndGet(), () -> now, timer);

	private static class ManualTimer extends ScheduledThreadPoolExecutor {
		Runnable task;
		long delayNanos;
		ScheduledFuture<?> scheduled;

		ManualTimer() {
			super(1);
			setRemoveOnCancelPolicy(true);
		}

		@Override
		public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
			task = command;
			delayNanos = unit.toNanos(delay);
			scheduled = super.schedule(command, 1, TimeUnit.DAYS);
			return scheduled;
		}
	}

	@After
	public void cleanUp() {
		timer.shutdownNow();
		channel.finishAndReleaseAll();
	}

	@Test
	public void onlyHeadIsScheduledAndNextDeadlineIsMeasuredFromSubmission() throws Exception {
		CompletableFuture<EslMessage> first = commands.send(channel, "api first");
		Runnable stale = timer.task;
		ScheduledFuture<?> initial = timer.scheduled;
		assertEquals(SECONDS.toNanos(60), timer.delayNanos);
		now = SECONDS.toNanos(5);
		CompletableFuture<EslMessage> next = commands.send(channel, "api next");
		assertSame(initial, timer.scheduled);
		now = SECONDS.toNanos(20);
		EslMessage reply = new EslMessage();
		commands.receiveReply(channel, reply);
		assertSame(reply, first.get(1, SECONDS));
		assertTrue(initial.isCancelled());
		assertEquals(SECONDS.toNanos(45), timer.delayNanos);
		assertEquals(1, timer.getQueue().size());

		now = SECONDS.toNanos(65);
		stale.run();
		assertTrue(channel.isOpen());
		assertFalse(next.isDone());
		timer.task.run();
		assertTimedOut(next);
		assertFalse(channel.isOpen());
		assertTrue(timer.getQueue().isEmpty());
	}

	@Test
	public void successfulReplyWinsAgainstAlreadyDispatchedTimer() throws Exception {
		CompletableFuture<EslMessage> first = commands.send(channel, "api status");
		Runnable timeout = timer.task;
		now = SECONDS.toNanos(60) - 1;
		EslMessage response = new EslMessage();
		commands.receiveReply(channel, response);
		now++;
		timeout.run();
		assertSame(response, first.get(1, SECONDS));
		assertTrue(timer.scheduled.isCancelled());
		assertTrue(channel.isOpen());
		assertEquals(0, disconnected.get());
	}

	@Test
	public void timeoutWinsAndLateReplyCannotBeAssignedToNextCommand() throws Exception {
		CompletableFuture<EslMessage> first = commands.send(channel, "api first");
		CompletableFuture<EslMessage> next = commands.send(channel, "api second");
		now = SECONDS.toNanos(60);
		timer.task.run();
		assertFalse(commands.receiveReply(channel, new EslMessage()));
		assertTimedOut(first);
		assertTimedOut(next);
		assertFalse(channel.isOpen());
	}

	@Test
	public void expiredReplyIsRejectedEvenWithDelayedTimer() throws Exception {
		CompletableFuture<EslMessage> result = commands.send(channel, "api first");
		now = SECONDS.toNanos(61);
		commands.receiveReply(channel, new EslMessage());
		assertTimedOut(result);
		assertFalse(channel.isOpen());
	}

	@Test
	public void synchronousCallerEnforcesDeadlineEvenWhenTimerDoesNotRun() {
		CommandQueue guarded = new CommandQueue(1, error -> {}, () -> {
			long current = now;
			now += SECONDS.toNanos(2);
			return current;
		}, timer);
		try {
			guarded.sendAndWait(channel, "api status");
			fail("Late command succeeded");
		} catch (com.google.common.util.concurrent.UncheckedExecutionException error) {
			assertTrue(error.getCause() instanceof TimeoutException);
		}
		assertFalse(channel.isOpen());
		assertTrue(timer.scheduled.isCancelled());
	}

	@Test
	public void disabledTimeoutDoesNotRegisterATask() throws Exception {
		CommandQueue disabled = new CommandQueue(0, error -> {}, () -> now, timer);
		CompletableFuture<EslMessage> result = disabled.send(channel, "api status");
		assertNull(timer.scheduled);
		now = SECONDS.toNanos(600);
		EslMessage response = new EslMessage();
		disabled.receiveReply(channel, response);
		assertSame(response, result.get(1, SECONDS));
	}

	private static void assertTimedOut(CompletableFuture<?> future) throws Exception {
		try {
			future.get(2, SECONDS);
			fail("Expected timeout");
		} catch (ExecutionException failed) {
			assertTrue(failed.getCause() instanceof TimeoutException);
		}
	}
}
