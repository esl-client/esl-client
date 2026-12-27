/*
 * Copyright 2010 david varnes.
 *
 * Licensed under the Apache License, version 2.0 (the "License"); 
 * you may not use this file except in compliance with the License. 
 * You may obtain a copy of the License at:
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, 
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. 
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.freeswitch.esl.client.inbound;

import org.freeswitch.esl.client.internal.Context;
import org.freeswitch.esl.client.transport.event.EslEvent;

/**
 * Interface for observers wanting to be notified of incoming FreeSWITCH Event Socket events.
 * <p/>
 * Each connection delivers events in wire order from successful authentication until
 * closing begins. The first callback can run before {@link Client#connect} returns.
 * <p/>
 * This design ensures that incoming event processing is not blocked by any long-running listener process.
 * However multiple listeners will be notified sequentially, and so one slow listener can cause latency
 * to other listeners.
 */
public interface IEslEventListener {
	/**
	 * Signal of a server initiated event.
	 *
	 * @param event as an {@link EslEvent}
	 */
	void onEslEvent(Context ctx, EslEvent event);

	/**
	 * Called once per authenticated connection after its accepted events have drained.
	 * When reconnecting, the replacement may already be active at this point.
	 */
	default void onDisconnected() {
	}

}
