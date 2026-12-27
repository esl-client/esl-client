package org.freeswitch.esl.client;

/**
 * Snapshot of asynchronous command activity. Request counts and job age cover
 * the selected connection or all connections. Worker and queue sizes always
 * refer to the shared completion pools.
 */
public final class EslClientStats {
	private static final EslClientStats EMPTY = new EslClientStats(0, 0, 0, 0, 0, 0, 0);

	private final int pendingAsyncRequests;
	private final long rejectedAsyncRequests;
	private final long oldestPendingJobMillis;
	private final int activeSuccessThreads;
	private final int activeFailureThreads;
	private final int queuedSuccessCompletions;
	private final int queuedFailureCompletions;

	public EslClientStats(int pendingAsyncRequests, long rejectedAsyncRequests, long oldestPendingJobMillis,
						  int activeSuccessThreads, int activeFailureThreads,
						  int queuedSuccessCompletions, int queuedFailureCompletions) {
		this.pendingAsyncRequests = pendingAsyncRequests;
		this.rejectedAsyncRequests = rejectedAsyncRequests;
		this.oldestPendingJobMillis = oldestPendingJobMillis;
		this.activeSuccessThreads = activeSuccessThreads;
		this.activeFailureThreads = activeFailureThreads;
		this.queuedSuccessCompletions = queuedSuccessCompletions;
		this.queuedFailureCompletions = queuedFailureCompletions;
	}

	public static EslClientStats empty() {
		return EMPTY;
	}

	/** Includes queued completions and synchronous continuations still running. */
	public int getPendingAsyncRequests() {
		return pendingAsyncRequests;
	}

	public long getRejectedAsyncRequests() {
		return rejectedAsyncRequests;
	}

	/** Age since the oldest outstanding BGAPI acknowledgment, or zero if none. */
	public long getOldestPendingJobMillis() {
		return oldestPendingJobMillis;
	}

	public int getActiveSuccessThreads() {
		return activeSuccessThreads;
	}

	public int getActiveFailureThreads() {
		return activeFailureThreads;
	}

	public int getQueuedSuccessCompletions() {
		return queuedSuccessCompletions;
	}

	public int getQueuedFailureCompletions() {
		return queuedFailureCompletions;
	}
}
