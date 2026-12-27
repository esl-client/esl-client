package org.freeswitch.esl.client.internal;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import org.freeswitch.esl.client.EslClientConfig;
import org.freeswitch.esl.client.EslClientStats;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Admission and completion of public futures, separate from I/O and ordered event delivery. */
public final class AsyncCompletions {
	private static final Logger LOG = LoggerFactory.getLogger(AsyncCompletions.class);
	private static final AtomicReference<AsyncCompletions> INSTANCE = new AtomicReference<>();
	private static final long WARNING_INTERVAL = TimeUnit.MINUTES.toNanos(1);

	private final int globalLimit;
	private final int connectionLimit;
	private final Semaphore globalSlots;
	private final ThreadPoolExecutor success;
	private final ThreadPoolExecutor failure;
	private final AtomicLong rejections = new AtomicLong();
	private final AtomicLong nextRejectionWarning = new AtomicLong(System.nanoTime());
	private final AtomicLong nextPressureWarning = new AtomicLong(System.nanoTime());
	private final AtomicLong nextBacklogWarning = new AtomicLong(System.nanoTime());
	// Only permits awaiting a BACKGROUND_JOB are indexed. Neither a permit nor a
	// connection counter references the channel, command, or application future.
	private final Map<Permit, Long> acknowledgedJobs = new ConcurrentHashMap<>();

	public static void configure(Consumer<EslClientConfig> settings) {
		if (INSTANCE.get() != null) {
			throw new IllegalStateException("ESL client configuration already initialized");
		}
		EslClientConfig config = new EslClientConfig();
		settings.accept(config);
		if (!INSTANCE.compareAndSet(null, new AsyncCompletions(config))) {
			throw new IllegalStateException("ESL client configuration already initialized");
		}
	}

	public static void initialize() {
		shared();
	}

	static AsyncCompletions shared() {
		AsyncCompletions current = INSTANCE.get();
		if (current == null) {
			INSTANCE.compareAndSet(null, new AsyncCompletions(new EslClientConfig()));
			current = INSTANCE.get();
		}
		return current;
	}

	public static EslClientStats globalStats() {
		AsyncCompletions current = INSTANCE.get();
		return current == null ? EslClientStats.empty() : current.stats();
	}

	AsyncCompletions(EslClientConfig config) {
		globalLimit = config.getMaxPendingAsyncRequests();
		connectionLimit = config.getMaxPendingAsyncRequestsPerConnection();
		if (connectionLimit > globalLimit) {
			throw new IllegalArgumentException("Per-connection async limit exceeds the global limit");
		}
		globalSlots = new Semaphore(globalLimit);
		int idleSeconds = config.getFutureThreadKeepAliveSeconds();
		success = pool("success", config.getFutureSuccessThreads(), idleSeconds);
		failure = pool("failure", config.getFutureFailureThreads(), idleSeconds);
	}

	private ThreadPoolExecutor pool(String name, int threads, int idleSeconds) {
		// Every request can become a failure at once. Each queue can hold all
		// admitted requests. A permit can enqueue at most one completion task.
		ThreadPoolExecutor executor = new ThreadPoolExecutor(threads, threads, idleSeconds, TimeUnit.SECONDS,
				new LinkedBlockingQueue<>(globalLimit), new ThreadFactoryBuilder()
				.setNameFormat("esl-future-" + name + "-%d").setDaemon(false).build());
		executor.allowCoreThreadTimeOut(true);
		return executor;
	}

	Connection newConnection() {
		return new Connection();
	}

	EslClientStats stats() {
		return snapshot(null, globalLimit - globalSlots.availablePermits(), rejections.get());
	}

	private EslClientStats snapshot(Connection connection, int pending, long rejected) {
		long now = System.nanoTime();
		long oldest = 0;
		for (Map.Entry<Permit, Long> job : acknowledgedJobs.entrySet()) {
			if (connection == null || job.getKey().connection == connection) {
				oldest = Math.max(oldest, now - job.getValue());
			}
		}
		return new EslClientStats(pending, rejected, TimeUnit.NANOSECONDS.toMillis(oldest),
				success.getActiveCount(), failure.getActiveCount(), success.getQueue().size(), failure.getQueue().size());
	}

	private static boolean shouldWarn(AtomicLong nextWarning) {
		long next = nextWarning.get();
		long now = System.nanoTime();
		return now - next >= 0 && nextWarning.compareAndSet(next, now + WARNING_INTERVAL);
	}

	final class Connection {
		private final Semaphore slots = new Semaphore(connectionLimit);
		private final AtomicLong rejected = new AtomicLong();

		Permit tryAcquire() {
			if (!slots.tryAcquire()) {
				return reject();
			}
			if (!globalSlots.tryAcquire()) {
				slots.release();
				return reject();
			}
			if ((globalSlots.availablePermits() <= globalLimit / 5 || slots.availablePermits() <= connectionLimit / 5)
					&& shouldWarn(nextPressureWarning)) {
				LOG.warn("ESL async capacity at or above 80% (global pending {}, connection pending {})",
						globalLimit - globalSlots.availablePermits(), connectionLimit - slots.availablePermits());
			}
			return new Permit(this);
		}

		private Permit reject() {
			rejected.incrementAndGet();
			long total = rejections.incrementAndGet();
			if (shouldWarn(nextRejectionWarning)) {
				LOG.warn("ESL async request rejected before sending (global limit {}, connection limit {}, total rejected {})",
						globalLimit, connectionLimit, total);
			}
			return null;
		}

		EslClientStats stats() {
			return snapshot(this, connectionLimit - slots.availablePermits(), rejected.get());
		}

		private void release() {
			slots.release();
			globalSlots.release();
		}
	}

	final class Permit {
		private final Connection connection;
		private boolean claimed;
		private boolean acknowledged;

		private Permit(Connection connection) {
			this.connection = connection;
		}

		synchronized void markJobAcknowledged() {
			if (!claimed && !acknowledged) {
				acknowledged = true;
				acknowledgedJobs.put(this, System.nanoTime());
			}
		}

		private synchronized boolean claim() {
			if (claimed) {
				return false;
			}
			claimed = true;
			if (acknowledged) {
				acknowledgedJobs.remove(this);
			}
			return true;
		}

		void release() {
			if (claim()) {
				connection.release();
			}
		}

		void succeed(Runnable action) {
			dispatch(success, action);
		}

		void fail(Runnable action) {
			dispatch(failure, action);
		}

		private void dispatch(ThreadPoolExecutor executor, Runnable action) {
			if (claim()) {
				executor.execute(() -> {
					try {
						action.run();
					} finally {
						// User continuations may run inline during complete(). Keep
						// the slot until they return, even if cancelled concurrently.
						connection.release();
					}
				});
				if (executor.getQueue().remainingCapacity() <= globalLimit / 5 && shouldWarn(nextBacklogWarning)) {
					LOG.warn("ESL completion queue at or above 80% (queued successes {}, queued failures {})",
							success.getQueue().size(), failure.getQueue().size());
				}
			}
		}
	}
}
