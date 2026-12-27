package org.freeswitch.esl.client.internal;

import com.google.common.util.concurrent.UncheckedExecutionException;
import com.google.common.util.concurrent.Uninterruptibles;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import org.freeswitch.esl.client.EslClientOverloadedException;
import org.freeswitch.esl.client.EslClientStats;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.freeswitch.esl.client.transport.message.EslHeaders.Name;
import org.freeswitch.esl.client.transport.message.EslMessage;

import java.nio.channels.ClosedChannelException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import static com.google.common.util.concurrent.Futures.getUnchecked;
import static java.util.concurrent.TimeUnit.NANOSECONDS;

/**
 * One writer per connection. The oldest command awaiting a reply, or the first
 * unsent command if there are no outstanding writes, owns the deadline timer.
 * Only the first reply to a BGAPI command is ordered.
 * Once acknowledged, a job is matched by UUID and has no command deadline.
 */
final class CommandQueue {
	private static final int WRITE_BATCH_SIZE = 64;
	private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, task -> {
		Thread thread = new Thread(task, "esl-command-timeout");
		thread.setDaemon(true);
		return thread;
	});

	static {
		TIMER.setRemoveOnCancelPolicy(true);
	}

	private final Object syncLock = new Object();
	private final Deque<PendingCommand> outgoing = new ArrayDeque<>();
	private final Deque<PendingCommand> awaitingReply = new ArrayDeque<>();
	private final Map<String, PendingCommand> backgroundJobs = new HashMap<>();
	private final AsyncCompletions.Connection capacity;
	private boolean drainScheduled;
	private final Consumer<Throwable> disconnected;
	private boolean disconnectNotified;
	private final long timeoutNanos;
	private final LongSupplier nanoTime;
	private final ScheduledExecutorService scheduler;
	private ScheduledFuture<?> timeoutTask;
	private volatile Throwable failure;

	CommandQueue(int timeoutSeconds, Consumer<Throwable> disconnected) {
		this(timeoutSeconds, disconnected, AsyncCompletions.shared().newConnection());
	}

	CommandQueue(int timeoutSeconds, Consumer<Throwable> disconnected, AsyncCompletions.Connection capacity) {
		this(timeoutSeconds, disconnected, System::nanoTime, TIMER, capacity);
	}

	CommandQueue(int timeoutSeconds, Consumer<Throwable> disconnected,
				 LongSupplier nanoTime, ScheduledExecutorService scheduler) {
		this(timeoutSeconds, disconnected, nanoTime, scheduler, AsyncCompletions.shared().newConnection());
	}

	private CommandQueue(int timeoutSeconds, Consumer<Throwable> disconnected, LongSupplier nanoTime,
						 ScheduledExecutorService scheduler, AsyncCompletions.Connection capacity) {
		if (timeoutSeconds < 0) {
			throw new IllegalArgumentException("Command timeout must be non-negative");
		}
		this.timeoutNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds);
		this.disconnected = disconnected;
		this.nanoTime = nanoTime;
		this.scheduler = scheduler;
		this.capacity = capacity;
	}

	EslClientStats stats() {
		return capacity.stats();
	}

	boolean isTerminated() {
		return failure != null;
	}

	CompletableFuture<EslMessage> send(Channel channel, String message) {
		return submit(channel, message, Kind.COMMAND).reply;
	}

	// Inbound authentication already has a deadline covering the entire handshake.
	CompletableFuture<EslMessage> authenticate(Channel channel, String message) {
		return submit(channel, message, Kind.AUTH).reply;
	}

	// Like authentication, the outbound handshake has no user continuations.
	// It has a normal command deadline and must enqueue onConnect before later events.
	CompletableFuture<EslMessage> connect(Channel channel, String message) {
		return submit(channel, message, Kind.CONNECT).reply;
	}

	CompletableFuture<EslEvent> sendBackground(Channel channel, String message) {
		return submit(channel, message, Kind.BACKGROUND).job;
	}

	static void checkBlockingAllowed(Channel channel) {
		if (channel.eventLoop().inEventLoop()) {
			throw new IllegalStateException("Cannot wait for an ESL reply on the channel's I/O thread");
		}
	}

	EslMessage sendAndWait(Channel channel, String message) {
		checkBlockingAllowed(channel);
		PendingCommand command = submit(channel, message, Kind.SYNC);
		if (timeoutNanos > 0) {
			try {
				return Uninterruptibles.getUninterruptibly(command.reply,
						command.deadlineNanos - nanoTime.getAsLong(), NANOSECONDS);
			} catch (TimeoutException timeout) {
				// The caller can enforce the same deadline even if the timer is delayed.
				expire(channel, null);
				// A reply may have won the lock just before the timed wait ended.
				if (command.received != null) {
					return command.received;
				}
				if (!command.reply.isDone()) {
					throw new UncheckedExecutionException(failure != null ? failure : timeout);
				}
			} catch (ExecutionException failed) {
				// Translate the completed future using the same Guava API as before.
			}
		}
		return getUnchecked(command.reply);
	}

	private PendingCommand submit(Channel channel, String message, Kind kind) {
		PendingCommand command;
		Termination termination = null;
		synchronized (syncLock) {
			boolean async = kind == Kind.COMMAND || kind == Kind.BACKGROUND;
			boolean active = !isTerminated() && channel.isActive();
			AsyncCompletions.Permit permit = active && async ? capacity.tryAcquire() : null;
			command = new PendingCommand(message, kind, nanoTime.getAsLong() + timeoutNanos, permit);
			// No caller has received this future yet. Rejections never consume a
			// completion slot or put a command on the wire.
			if (!active) {
				command.fail(new ClosedChannelException());
				if (!isTerminated()) {
					termination = stop(new ClosedChannelException());
				}
			} else if (async && permit == null) {
				command.fail(new EslClientOverloadedException("ESL async request limit reached. Command not sent"));
			} else {
				if (async) {
					command.result().whenComplete((value, error) -> {
						if (command.result().isCancelled()) {
							cancel(channel, command);
						}
					});
				}
				outgoing.addLast(command);
				try {
					if (oldestCommand() == command) {
						scheduleHead(channel);
					}
					if (!drainScheduled) {
						// Always enqueue, including submissions from the event loop itself.
						drainScheduled = true;
						channel.eventLoop().execute(() -> drain(channel));
					}
				} catch (RuntimeException error) {
					termination = stop(error);
				}
			}
		}
		if (termination != null) {
			termination.finish(channel, null);
		}
		return command;
	}

	private PendingCommand oldestCommand() {
		return awaitingReply.isEmpty() ? outgoing.peekFirst() : awaitingReply.getFirst();
	}

	// A cancelled write still owns its FIFO position until the peer replies.
	// Once acknowledged, a cancelled job can be forgotten immediately.
	private void cancel(Channel channel, PendingCommand command) {
		synchronized (syncLock) {
			boolean first = oldestCommand() == command;
			if (outgoing.remove(command)) {
				if (first) {
					cancelTimer();
					scheduleHead(channel);
				}
			} else if (command.jobId == null || !backgroundJobs.remove(command.jobId, command)) {
				return;
			}
		}
		command.permit.release();
	}

	// Only this task writes to the channel. Yield between batches so continuous
	// submissions cannot monopolize an event loop shared with other connections.
	private void drain(Channel channel) {
		try {
			for (int i = 0; i < WRITE_BATCH_SIZE; i++) {
				ChannelFuture write;
				synchronized (syncLock) {
					if (outgoing.isEmpty()) {
						drainScheduled = false;
						return;
					}
					if (!channel.isActive()) {
						throw new ClosedChannelException();
					}
					PendingCommand first = oldestCommand();
					if (isExpired(first)) {
						throw first.timeout();
					}
					PendingCommand command = outgoing.getFirst();
					if (command.permit != null && command.result().isCancelled()) {
						cancel(channel, command);
						continue;
					}
					awaitingReply.addLast(outgoing.removeFirst());
					write = channel.writeAndFlush(command.message);
					command.message = null;
				}
				if (write.isDone()) {
					if (!write.isSuccess()) {
						terminate(channel, writeFailure(write));
						return;
					}
				} else {
					write.addListener((ChannelFuture result) -> {
						if (!result.isSuccess()) {
							terminate(channel, writeFailure(result));
						}
					});
				}
			}
			channel.eventLoop().execute(() -> drain(channel));
		} catch (Exception error) {
			terminate(channel, error);
		}
	}

	private static Throwable writeFailure(ChannelFuture write) {
		return write.cause() != null ? write.cause() : new ClosedChannelException();
	}

	boolean receiveReply(Channel channel, EslMessage message) {
		PendingCommand command;
		Termination expired = null;
		synchronized (syncLock) {
			command = awaitingReply.peekFirst();
			if (command == null) {
				return false;
			}
			if (isExpired(command)) {
				// A late reply cannot succeed just because the timer thread was delayed.
				expired = stop(command.timeout());
			} else {
				awaitingReply.removeFirst();
				cancelTimer();
				scheduleHead(channel);
				if (command.job != null) {
					if (command.job.isCancelled()) {
						command.permit.release();
						return true;
					}
					String jobId = message.getHeaderValue(Name.JOB_UUID);
					if (jobId != null && !jobId.isEmpty() && !backgroundJobs.containsKey(jobId)) {
						// Transfer ownership before the next event or a concurrent disconnect.
						command.jobId = jobId;
						command.permit.markJobAcknowledged();
						backgroundJobs.put(jobId, command);
						return true;
					}
				} else if (command.kind == Kind.SYNC) {
					command.received = message;
				}
			}
		}
		if (expired != null) {
			expired.finish(channel, null);
		} else if (command.job == null) {
			command.completeReply(message);
		} else {
			command.fail(new IllegalStateException("Missing or duplicate Job-UUID header in bgapi response"));
		}
		return true;
	}

	void receiveJob(String id, EslEvent event) {
		PendingCommand command;
		synchronized (syncLock) {
			command = backgroundJobs.remove(id);
		}
		if (command != null) {
			command.permit.succeed(() -> command.job.complete(event));
		}
	}

	private void scheduleHead(Channel channel) {
		PendingCommand head = oldestCommand();
		if (head != null && head.kind != Kind.AUTH && timeoutNanos > 0) {
			timeoutTask = scheduler.schedule(() -> expire(channel, head),
					head.deadlineNanos - nanoTime.getAsLong(), NANOSECONDS);
		}
	}

	private void cancelTimer() {
		if (timeoutTask != null) {
			timeoutTask.cancel(false);
			timeoutTask = null;
		}
	}

	private boolean isExpired(PendingCommand head) {
		return timeoutNanos > 0 && head.kind != Kind.AUTH && head.deadlineNanos - nanoTime.getAsLong() <= 0;
	}

	private void expire(Channel channel, PendingCommand expected) {
		Termination termination;
		synchronized (syncLock) {
			PendingCommand head = oldestCommand();
			if (head == null || (expected != null && head != expected)
					|| !isExpired(head)) {
				return;
			}
			termination = stop(head.timeout());
		}
		termination.finish(channel, null);
	}

	void channelInactive(Channel channel) {
		terminate(channel, new ClosedChannelException());
		// A timer may have initiated closure from a different thread.
		if (failure instanceof TimeoutException) {
			notifyDisconnected();
		}
	}

	private synchronized void notifyDisconnected() {
		if (!disconnectNotified) {
			disconnectNotified = true;
			disconnected.accept(failure);
		}
	}

	void terminate(Channel channel, Throwable cause) {
		terminate(channel, cause, null);
	}

	void terminate(Channel channel, Throwable cause, Runnable propagate) {
		Termination termination;
		synchronized (syncLock) {
			if (isTerminated()) {
				return;
			}
			termination = stop(cause);
		}
		termination.finish(channel, propagate);
	}

	// Detach all requests while holding syncLock. No new request can be admitted.
	private Termination stop(Throwable cause) {
		failure = cause;
		cancelTimer();
		Termination termination = new Termination();
		termination.detach(awaitingReply);
		termination.detach(outgoing);
		termination.callbacks.addAll(backgroundJobs.values());
		backgroundJobs.clear();
		return termination;
	}

	private final class Termination {
		final List<PendingCommand> waiters = new ArrayList<>();
		final List<PendingCommand> callbacks = new ArrayList<>();

		void detach(Deque<PendingCommand> commands) {
			for (PendingCommand command : commands) {
				(command.permit == null ? waiters : callbacks).add(command);
			}
			commands.clear();
		}

		void finish(Channel channel, Runnable propagate) {
			// Unblock synchronous callers first. A listener may need a caller's lock.
			waiters.forEach(command -> command.fail(failure));
			try {
				if (propagate != null) {
					propagate.run();
				}
			} finally {
				ChannelFuture close = channel.close();
				// Each permit hands off one independent failure task. Never wait for
				// application continuations before notifying the connection owner.
				callbacks.forEach(command -> command.fail(failure));
				if (failure instanceof TimeoutException) {
					close.addListener(ignored -> notifyDisconnected());
				} else {
					notifyDisconnected();
				}
			}
		}
	}

	private enum Kind { SYNC, COMMAND, BACKGROUND, AUTH, CONNECT }

	private static final class PendingCommand {
		final Kind kind;
		final AsyncCompletions.Permit permit;
		String message;
		String jobId;
		final CompletableFuture<EslMessage> reply;
		final CompletableFuture<EslEvent> job;
		final long deadlineNanos;
		final String name;
		volatile EslMessage received;

		PendingCommand(String message, Kind kind, long deadlineNanos, AsyncCompletions.Permit permit) {
			this.message = message;
			this.permit = permit;
			this.kind = kind;
			this.job = kind == Kind.BACKGROUND ? new CompletableFuture<>() : null;
			this.reply = job == null ? new CompletableFuture<>() : null;
			this.deadlineNanos = deadlineNanos;
			// Never include arguments such as credentials or phone numbers in errors.
			int end = 0;
			while (end < message.length() && !Character.isWhitespace(message.charAt(end))) {
				end++;
			}
			this.name = message.substring(0, end);
		}

		TimeoutException timeout() {
			return new TimeoutException("ESL command timed out: " + name);
		}

		CompletableFuture<?> result() {
			return job == null ? reply : job;
		}

		void completeReply(EslMessage response) {
			if (permit == null) {
				reply.complete(response);
			} else {
				permit.succeed(() -> reply.complete(response));
			}
		}

		void fail(Throwable failure) {
			if (permit == null) {
				result().completeExceptionally(failure);
			} else if (result().isCancelled()) {
				permit.release();
			} else {
				permit.fail(() -> result().completeExceptionally(failure));
			}
		}
	}
}
