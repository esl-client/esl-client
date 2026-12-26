package org.freeswitch.esl.client.internal;

import com.google.common.util.concurrent.UncheckedExecutionException;
import com.google.common.util.concurrent.Uninterruptibles;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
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
 * One FIFO per connection. Only the first reply to a BGAPI command is ordered.
 * Once acknowledged, a job is matched by UUID and has no command deadline.
 */
final class CommandQueue {
	private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, task -> {
		Thread thread = new Thread(task, "esl-command-timeout");
		thread.setDaemon(true);
		return thread;
	});

	static {
		TIMER.setRemoveOnCancelPolicy(true);
	}

	private final Object syncLock = new Object();
	private final Deque<PendingCommand> apiCalls = new ArrayDeque<>();
	private final Map<String, CompletableFuture<EslEvent>> backgroundJobs = new HashMap<>();
	private final Consumer<Throwable> disconnected;
	private boolean disconnectNotified;
	private final long timeoutNanos;
	private final LongSupplier nanoTime;
	private final ScheduledExecutorService scheduler;
	private ScheduledFuture<?> timeoutTask;
	private volatile Throwable failure;

	CommandQueue(int timeoutSeconds, Consumer<Throwable> disconnected) {
		this(timeoutSeconds, disconnected, System::nanoTime, TIMER);
	}

	CommandQueue(int timeoutSeconds, Consumer<Throwable> disconnected,
				 LongSupplier nanoTime, ScheduledExecutorService scheduler) {
		if (timeoutSeconds < 0) {
			throw new IllegalArgumentException("Command timeout must be non-negative");
		}
		this.timeoutNanos = TimeUnit.SECONDS.toNanos(timeoutSeconds);
		this.disconnected = disconnected;
		this.nanoTime = nanoTime;
		this.scheduler = scheduler;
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

	CompletableFuture<EslEvent> sendBackground(Channel channel, String message) {
		return submit(channel, message, Kind.BACKGROUND).job;
	}

	EslMessage sendAndWait(Channel channel, String message) {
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
		ChannelFuture write = null;
		Termination termination = null;
		synchronized (syncLock) {
			// Registration and submission must follow exactly the same order on the wire.
			command = new PendingCommand(message, kind, nanoTime.getAsLong() + timeoutNanos);
			if (!isTerminated()) {
				apiCalls.addLast(command);
				try {
					write = writeCommand(channel, message);
					if (write.isDone() && !write.isSuccess() && !isTerminated()) {
						termination = stop(writeFailure(write));
					}
				} catch (Exception error) {
					if (!isTerminated()) {
						termination = stop(error);
					}
				}
			}
		}

		if (termination != null) {
			termination.finish(channel, null);
		} else if (write == null) {
			command.fail(new ClosedChannelException());
		} else if (!write.isSuccess()) {
			// Even a listener on an already failed write may run immediately.
			write.addListener((ChannelFuture result) -> {
				if (!result.isSuccess()) {
					terminate(channel, writeFailure(result));
				}
			});
		}
		return command;
	}

	private ChannelFuture writeCommand(Channel channel, String message) throws ClosedChannelException, TimeoutException {
		if (!channel.isActive()) {
			throw new ClosedChannelException();
		}
		if (apiCalls.size() == 1) {
			scheduleHead(channel);
		} else if (isExpired(apiCalls.getFirst())) {
			throw apiCalls.getFirst().timeout();
		}
		return channel.writeAndFlush(message);
	}

	private static Throwable writeFailure(ChannelFuture write) {
		return write.cause() != null ? write.cause() : new ClosedChannelException();
	}

	boolean receiveReply(Channel channel, EslMessage message) {
		PendingCommand command;
		Termination expired = null;
		synchronized (syncLock) {
			command = apiCalls.peekFirst();
			if (command == null) {
				return false;
			}
			if (isExpired(command)) {
				// A late reply cannot succeed just because the timer thread was delayed.
				expired = stop(command.timeout());
			} else {
				apiCalls.removeFirst();
				cancelTimer();
				scheduleHead(channel);
				if (command.job != null) {
					String jobId = message.getHeaderValue(Name.JOB_UUID);
					if (jobId != null && !jobId.isEmpty() && !backgroundJobs.containsKey(jobId)) {
						// Transfer ownership before the next event or a concurrent disconnect.
						backgroundJobs.put(jobId, command.job);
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
			command.reply.complete(message);
		} else {
			command.fail(new IllegalStateException("Missing or duplicate Job-UUID header in bgapi response"));
		}
		return true;
	}

	void receiveJob(String id, EslEvent event) {
		CompletableFuture<EslEvent> job;
		synchronized (syncLock) {
			job = backgroundJobs.remove(id);
		}
		if (job != null) {
			job.complete(event);
		}
	}

	private void scheduleHead(Channel channel) {
		PendingCommand head = apiCalls.peekFirst();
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
			PendingCommand head = apiCalls.peekFirst();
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
		// A timeout closes the channel before it completes public futures off the
		// timer thread. Their continuations must not delay executor cleanup.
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
		for (PendingCommand command : apiCalls) {
			if (command.kind == Kind.SYNC) {
				termination.waiters.add(command.reply);
			} else {
				termination.callbacks.add(command.job != null ? command.job : command.reply);
			}
		}
		apiCalls.clear();
		termination.callbacks.addAll(backgroundJobs.values());
		backgroundJobs.clear();
		return termination;
	}

	private final class Termination {
		final List<CompletableFuture<?>> waiters = new ArrayList<>();
		final List<CompletableFuture<?>> callbacks = new ArrayList<>();

		void finish(Channel channel, Runnable propagate) {
			// Private synchronous waiters have no callbacks. Release them first because
			// onDisconnected may need a lock held by a caller waiting for a reply.
			waiters.forEach(waiter -> waiter.completeExceptionally(failure));
			try {
				if (propagate != null) {
					propagate.run();
				}
			} finally {
				channel.close();
				if (failure instanceof TimeoutException) {
					// Never run user code on TIMER. channelInactive can also deliver
					// the notification if a continuation blocks this task.
					CompletableFuture.runAsync(() -> {
						failCallbacks();
						notifyDisconnected();
					});
				} else {
					// An exceptional completion can run arbitrary user code inline.
					// Keep it off the closing thread, which may be the I/O thread.
					if (!callbacks.isEmpty()) {
						CompletableFuture.runAsync(this::failCallbacks);
					}
					notifyDisconnected();
				}
			}
		}

		void failCallbacks() {
			callbacks.forEach(callback -> callback.completeExceptionally(failure));
		}
	}

	private enum Kind { SYNC, COMMAND, BACKGROUND, AUTH }

	private static final class PendingCommand {
		final Kind kind;
		final CompletableFuture<EslMessage> reply;
		final CompletableFuture<EslEvent> job;
		final long deadlineNanos;
		final String name;
		volatile EslMessage received;

		PendingCommand(String message, Kind kind, long deadlineNanos) {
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

		void fail(Throwable failure) {
			(job == null ? reply : job).completeExceptionally(failure);
		}
	}
}
