package org.freeswitch.esl.client;

import org.freeswitch.esl.client.internal.AsyncCompletions;

import java.util.function.Consumer;

/**
 * Settings shared by inbound and outbound asynchronous commands in this class loader.
 * Call {@link #configure} once before connecting or starting a server. The library
 * copies the settings and starts non-daemon workers only when a completion arrives.
 */
public final class EslClientConfig {
	private int futureSuccessThreads = 8;
	private int futureFailureThreads = 4;
	private int futureThreadKeepAliveSeconds = 60;
	private int maxPendingAsyncRequests = 4096;
	private int maxPendingAsyncRequestsPerConnection = 1024;

	/** @throws IllegalStateException if configuration or initialization already took place */
	public static void configure(Consumer<EslClientConfig> settings) {
		AsyncCompletions.configure(settings);
	}

	/** Reading statistics before the first connection does not freeze configuration. */
	public static EslClientStats stats() {
		return AsyncCompletions.globalStats();
	}

	public int getFutureSuccessThreads() {
		return futureSuccessThreads;
	}

	public void setFutureSuccessThreads(int count) {
		futureSuccessThreads = positive(count, "futureSuccessThreads");
	}

	public int getFutureFailureThreads() {
		return futureFailureThreads;
	}

	public void setFutureFailureThreads(int count) {
		futureFailureThreads = positive(count, "futureFailureThreads");
	}

	public int getFutureThreadKeepAliveSeconds() {
		return futureThreadKeepAliveSeconds;
	}

	public void setFutureThreadKeepAliveSeconds(int seconds) {
		futureThreadKeepAliveSeconds = positive(seconds, "futureThreadKeepAliveSeconds");
	}

	public int getMaxPendingAsyncRequests() {
		return maxPendingAsyncRequests;
	}

	public void setMaxPendingAsyncRequests(int count) {
		maxPendingAsyncRequests = positive(count, "maxPendingAsyncRequests");
	}

	public int getMaxPendingAsyncRequestsPerConnection() {
		return maxPendingAsyncRequestsPerConnection;
	}

	public void setMaxPendingAsyncRequestsPerConnection(int count) {
		maxPendingAsyncRequestsPerConnection = positive(count, "maxPendingAsyncRequestsPerConnection");
	}

	private static int positive(int value, String name) {
		if (value <= 0) {
			throw new IllegalArgumentException(name + " must be positive");
		}
		return value;
	}
}
