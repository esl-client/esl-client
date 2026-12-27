package org.freeswitch.esl.client.internal;

import org.freeswitch.esl.client.EslClientConfig;
import org.freeswitch.esl.client.EslClientStats;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

/** Use independent completion pools so the suite never replaces the shared configuration. */
public class AsyncCompletionsTest {
	private static EslClientConfig smallConfig() {
		EslClientConfig config = new EslClientConfig();
		config.setFutureSuccessThreads(1);
		config.setFutureFailureThreads(1);
		config.setFutureThreadKeepAliveSeconds(1);
		config.setMaxPendingAsyncRequests(4);
		config.setMaxPendingAsyncRequestsPerConnection(4);
		return config;
	}

	@Test
	public void defaultSettingsAndInvalidLimits() {
		EslClientConfig defaults = new EslClientConfig();
		assertEquals(8, defaults.getFutureSuccessThreads());
		assertEquals(4, defaults.getFutureFailureThreads());
		assertEquals(60, defaults.getFutureThreadKeepAliveSeconds());
		assertEquals(4096, defaults.getMaxPendingAsyncRequests());
		assertEquals(1024, defaults.getMaxPendingAsyncRequestsPerConnection());
		assertInvalid(c -> c.setFutureSuccessThreads(0));
		assertInvalid(c -> c.setFutureFailureThreads(-1));
		assertInvalid(c -> c.setFutureThreadKeepAliveSeconds(0));
		assertInvalid(c -> c.setMaxPendingAsyncRequests(-1));
		assertInvalid(c -> c.setMaxPendingAsyncRequestsPerConnection(0));
		assertInvalid(c -> c.setMaxPendingAsyncRequestsPerConnection(5));
	}

	private static void assertInvalid(Consumer<EslClientConfig> change) {
		EslClientConfig config = smallConfig();
		try {
			change.accept(config);
			new AsyncCompletions(config);
			fail("Expected invalid completion settings to be rejected");
		} catch (IllegalArgumentException expected) {
			// Positive values are checked on assignment and related limits at initialization.
		}
	}

	@Test
	public void oldestJobTracksOnlyAcknowledgedJobsOnTheSelectedConnection() throws Exception {
		AsyncCompletions pool = new AsyncCompletions(smallConfig());
		AsyncCompletions.Connection first = pool.newConnection();
		AsyncCompletions.Connection second = pool.newConnection();
		AsyncCompletions.Permit job = first.tryAcquire();
		AsyncCompletions.Permit other = second.tryAcquire();
		assertEquals(0, pool.stats().getOldestPendingJobMillis());
		job.markJobAcknowledged();
		await(() -> first.stats().getOldestPendingJobMillis() > 0);
		assertTrue(pool.stats().getOldestPendingJobMillis() > 0);
		assertEquals(0, second.stats().getOldestPendingJobMillis());
		job.release();
		job.markJobAcknowledged();
		job.release();
		assertEquals(0, pool.stats().getOldestPendingJobMillis());
		assertEquals(1, pool.stats().getPendingAsyncRequests());
		other.release();
		assertEquals(0, pool.stats().getPendingAsyncRequests());
	}

	@Test
	public void poolsAreIndependentAndRetireNonDaemonWorkersWhenIdle() throws Exception {
		EslClientConfig settings = smallConfig();
		AsyncCompletions pool = new AsyncCompletions(settings);
		settings.setFutureSuccessThreads(2);
		settings.setFutureFailureThreads(2);
		AsyncCompletions.Connection connection = pool.newConnection();
		AtomicReference<Thread> success = new AtomicReference<>();
		AtomicReference<Thread> failure = new AtomicReference<>();
		CountDownLatch started = new CountDownLatch(2);
		CountDownLatch resume = new CountDownLatch(1);
		CountDownLatch queued = new CountDownLatch(2);
		try {
			AsyncCompletions.Permit first = connection.tryAcquire();
			first.succeed(block(success, started, resume));
			connection.tryAcquire().fail(block(failure, started, resume));
			assertTrue(started.await(3, SECONDS));
			assertFalse(success.get().isDaemon());
			assertFalse(failure.get().isDaemon());
			assertTrue(success.get().getName().startsWith("esl-future-success-"));
			assertTrue(failure.get().getName().startsWith("esl-future-failure-"));

			// A late cancellation cannot release a slot already handed to a worker.
			first.release();
			first.fail(queued::countDown);
			connection.tryAcquire().succeed(queued::countDown);
			connection.tryAcquire().fail(queued::countDown);
			EslClientStats stats = pool.stats();
			assertEquals(4, stats.getPendingAsyncRequests());
			assertEquals(1, stats.getActiveSuccessThreads());
			assertEquals(1, stats.getActiveFailureThreads());
			assertEquals(1, stats.getQueuedSuccessCompletions());
			assertEquals(1, stats.getQueuedFailureCompletions());
		} finally {
			resume.countDown();
		}
		assertTrue(queued.await(3, SECONDS));
		await(() -> pool.stats().getPendingAsyncRequests() == 0);
		success.get().join(4000);
		failure.get().join(4000);
		assertFalse(success.get().isAlive());
		assertFalse(failure.get().isAlive());
	}

	private static Runnable block(AtomicReference<Thread> worker, CountDownLatch started, CountDownLatch resume) {
		return () -> {
			worker.set(Thread.currentThread());
			started.countDown();
			try {
				resume.await(8, SECONDS);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
		};
	}

	private static void await(BooleanSupplier condition) throws InterruptedException {
		long deadline = System.nanoTime() + SECONDS.toNanos(3);
		while (!condition.getAsBoolean() && deadline - System.nanoTime() > 0) {
			Thread.sleep(2);
		}
		assertTrue(condition.getAsBoolean());
	}
}
