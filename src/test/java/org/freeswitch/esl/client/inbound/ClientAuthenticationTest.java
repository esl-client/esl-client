package org.freeswitch.esl.client.inbound;

import io.netty.channel.ChannelFuture;
import io.netty.channel.EventLoopGroup;
import org.freeswitch.esl.client.internal.Context;
import org.freeswitch.esl.client.transport.CommandResponse;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

/** Control the exact ordering of events and authentication replies on a real socket. */
public class ClientAuthenticationTest {
	private static final String OK = "Content-Type: command/reply\nReply-Text: +OK accepted\n\n";
	private final ExecutorService caller = Executors.newSingleThreadExecutor();
	private final List<String> callbacks = new CopyOnWriteArrayList<>();
	private final CountDownLatch received = new CountDownLatch(1);
	private final CountDownLatch resumeConnect = new CountDownLatch(1);
	private final CountDownLatch replyChecked = new CountDownLatch(1);
	private volatile long now;
	private volatile EventLoopGroup worker;
	private volatile ExecutorService executor;
	private final Client client = new Client() {
		@Override
		long nanoTime() {
			if (worker != null && worker.next().inEventLoop()) {
				replyChecked.countDown();
			}
			return now;
		}

		@Override
		void awaitConnection(SocketAddress address, ChannelFuture connection, long deadline)
				throws InboundConnectionFailure {
			super.awaitConnection(address, connection, deadline);
			// Pause only the caller. Netty must be able to authenticate and deliver events independently.
			try {
				assertTrue(resumeConnect.await(5, SECONDS));
			} catch (InterruptedException e) {
				throw new AssertionError(e);
			}
		}

		@Override
		EventLoopGroup createWorkerGroup(long id) {
			return worker = super.createWorkerGroup(id);
		}

		@Override
		ExecutorService createCallbackExecutor(long id) {
			return executor = super.createCallbackExecutor(id);
		}
	};
	private Socket peer;
	private BufferedReader input;
	private Future<?> connecting;

	@Before
	public void start() throws Exception {
		client.addEventListener(new IEslEventListener() {
			@Override
			public void onEslEvent(Context ctx, EslEvent event) {
				callbacks.add(event.getEventName());
				if ("HEARTBEAT".equals(event.getEventName())) {
					received.countDown();
				}
			}

			@Override
			public void onDisconnected() {
				callbacks.add("disconnected");
			}
		});
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			server.setSoTimeout(3000);
			connecting = caller.submit(() -> {
				client.connect(server.getLocalSocketAddress(), "secret", 5);
				return null;
			});
			peer = server.accept();
			peer.setSoTimeout(3000);
			input = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
		}
	}

	@After
	public void cleanup() throws Exception {
		resumeConnect.countDown();
		client.terminate();
		caller.shutdownNow();
		if (peer != null) {
			peer.close();
		}
	}

	private static String event(String name) {
		String body = "Event-Name: " + name + "\n\n";
		return "Content-Type: text/event-plain\nContent-Length: " + body.length() + "\n\n" + body;
	}

	private void send(String frames) throws IOException {
		peer.getOutputStream().write(frames.getBytes(StandardCharsets.US_ASCII));
	}

	private void requestAuth() throws IOException {
		send("Content-Type: auth/request\n\n");
		assertEquals("auth secret", input.readLine());
		assertEquals("", input.readLine());
		assertFalse(client.canSend());
	}

	private InboundConnectionFailure connectionFailure() throws Exception {
		resumeConnect.countDown();
		try {
			connecting.get(3, SECONDS);
			throw new AssertionError("Expected connect to fail");
		} catch (ExecutionException failed) {
			assertTrue(failed.getCause() instanceof InboundConnectionFailure);
			return (InboundConnectionFailure) failed.getCause();
		}
	}

	private void assertNoCallbacks() throws Exception {
		assertTrue(worker.terminationFuture().await(3, SECONDS));
		assertTrue(executor.awaitTermination(3, SECONDS));
		assertFalse(client.canSend());
		assertTrue(callbacks.toString(), callbacks.isEmpty());
	}

	@Test
	public void onlyEventsFollowingSuccessfulAuthenticationAreDelivered() throws Exception {
		send(event("BEFORE_REQUEST"));
		requestAuth();
		// All three frames can arrive in one read, before connect() wakes up.
		send(event("BEFORE_REPLY") + OK + event("HEARTBEAT"));
		assertTrue(received.await(3, SECONDS));
		assertFalse(connecting.isDone());
		assertEquals(Arrays.asList("HEARTBEAT"), callbacks);
		assertTrue(client.canSend());
		// Delayed scheduling of the caller doesn't invalidate a reply accepted on time.
		now = SECONDS.toNanos(6);
		resumeConnect.countDown();
		connecting.get(3, SECONDS);
	}

	@Test
	public void successAtDeadlineCannotActivateSessionEvenIfCallerIsDelayed() throws Exception {
		requestAuth();
		now = SECONDS.toNanos(5);
		send(OK + event("HEARTBEAT"));
		assertTrue(replyChecked.await(3, SECONDS));
		assertTrue(connectionFailure().getCause() instanceof TimeoutException);
		assertNoCallbacks();
	}

	@Test
	public void rejectedAuthenticationDoesNotDeliverEventsOrDisconnect() throws Exception {
		requestAuth();
		send(event("BEFORE_REPLY") + "Content-Type: command/reply\nReply-Text: -ERR invalid\n\n"
				+ event("AFTER_REJECTION"));
		assertTrue(connectionFailure().getMessage().contains("-ERR invalid"));
		assertNoCallbacks();
	}

	@Test
	public void firstEventCanCloseGracefullyBeforeConnectReturns() throws Exception {
		FutureTask<CommandResponse> closing = new FutureTask<>(client::close);
		client.addEventListener((ctx, event) -> closing.run());
		requestAuth();
		send(OK + event("HEARTBEAT"));
		assertEquals("exit", input.readLine());
		assertEquals("", input.readLine());
		connectionFailure();
		assertFalse(client.canSend());
		send(OK);
		assertTrue(closing.get(3, SECONDS).isOk());
		assertTrue(executor.awaitTermination(3, SECONDS));
		assertEquals(Arrays.asList("HEARTBEAT", "disconnected"), callbacks);
	}

	@Test
	public void closingDropsNewEventsButAcceptsExitReply() throws Exception {
		resumeConnect.countDown();
		requestAuth();
		send(OK + event("HEARTBEAT"));
		connecting.get(3, SECONDS);
		assertTrue(received.await(3, SECONDS));
		Future<EslEvent> pending = client.sendBackgroundApiCommand("status", null);
		assertEquals("bgapi status", input.readLine());
		assertEquals("", input.readLine());
		Future<CommandResponse> closing = caller.submit(client::close);
		assertEquals("exit", input.readLine());
		assertEquals("", input.readLine());
		// Closing only stops listener admission. Existing commands still own their replies.
		String job = "Event-Name: BACKGROUND_JOB\nJob-UUID: pending\n\n";
		send(event("DURING_EXIT")
				+ "Content-Type: command/reply\nReply-Text: +OK Job-UUID: pending\nJob-UUID: pending\n\n"
				+ "Content-Type: text/event-plain\nContent-Length: " + job.length() + "\n\n" + job + OK);
		assertEquals("pending", pending.get(3, SECONDS).getEventHeaders().get("Job-UUID"));
		assertTrue(closing.get(3, SECONDS).isOk());
		assertTrue(executor.awaitTermination(3, SECONDS));
		assertEquals(Arrays.asList("HEARTBEAT", "disconnected"), callbacks);
	}

	@Test
	public void terminationWinsOverSuccessPendingOnTheIoThread() throws Exception {
		requestAuth();
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch resume = new CountDownLatch(1);
		Future<?> blocked = worker.next().submit(() -> {
			entered.countDown();
			assertTrue(resume.await(5, SECONDS));
			return null;
		});
		try {
			assertTrue(entered.await(3, SECONDS));
			send(OK + event("HEARTBEAT"));
			client.terminate();
		} finally {
			resume.countDown();
		}
		blocked.get(3, SECONDS);
		connectionFailure();
		assertNoCallbacks();
	}
}
