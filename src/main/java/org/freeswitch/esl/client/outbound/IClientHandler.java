package org.freeswitch.esl.client.outbound;

import org.freeswitch.esl.client.inbound.IEslEventListener;
import org.freeswitch.esl.client.internal.Context;
import org.freeswitch.esl.client.transport.event.EslEvent;

/**
 * Receives ordered callbacks for an outbound connection. {@link #onDisconnected()}
 * also runs once when the handshake or application initialization fails, so it
 * must tolerate partial initialization or no call to {@link #onConnect}.
 */
public interface IClientHandler extends IEslEventListener {
	/**
	 * Runs on the callback executor after a successful connect reply. Events received
	 * during initialization are delivered in order after this method returns normally.
	 * Throwing an exception closes this connection and discards queued events.
	 * Synchronous commands are supported. Do not wait for a later event callback here.
	 */
	void onConnect(Context ctx, EslEvent event);
}
