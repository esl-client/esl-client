package org.freeswitch.esl.client;

import java.util.concurrent.RejectedExecutionException;

/** The local asynchronous request limit was reached. The command was never sent. */
public final class EslClientOverloadedException extends RejectedExecutionException {
	private static final long serialVersionUID = 1L;

	public EslClientOverloadedException(String message) {
		super(message);
	}
}
