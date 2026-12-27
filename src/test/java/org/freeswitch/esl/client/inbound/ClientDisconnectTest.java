package org.freeswitch.esl.client.inbound;

import com.google.common.util.concurrent.UncheckedExecutionException;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.codec.CorruptedFrameException;
import org.freeswitch.esl.client.internal.Context;
import org.freeswitch.esl.client.internal.IModEslApi.EventFormat;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.freeswitch.esl.client.transport.message.EslMessage;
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
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

/** A local ESL peer controls exactly when the TCP connection is lost. */
public class ClientDisconnectTest {
	private static final class TrackingClient extends Client {
		final List<EventLoopGroup> workers = new CopyOnWriteArrayList<>();
		final List<ExecutorService> executors = new CopyOnWriteArrayList<>();
		CountDownLatch registrationGate;
		LongSupplier clock = System::nanoTime;
		CountDownLatch creatingCallbacks;
		CountDownLatch resumeCreation;

		@Override
		long nanoTime() {
			return clock.getAsLong();
		}

		@Override
		EventLoopGroup createWorkerGroup(long id) {
			EventLoopGroup group = super.createWorkerGroup(id);
			workers.add(group);
			if (registrationGate != null) {
				group.next().execute(() -> awaitGate(registrationGate));
			}
			return group;
		}

		@Override
		ExecutorService createCallbackExecutor(long id) {
			ExecutorService executor = super.createCallbackExecutor(id);
			executors.add(executor);
			if (creatingCallbacks != null) {
				creatingCallbacks.countDown();
				awaitGate(resumeCreation);
			}
			return executor;
		}

		void assertReleased() throws InterruptedException {
			for (EventLoopGroup group : workers) {
				assertTrue("I/O group still running", group.terminationFuture().await(5, SECONDS));
			}
			for (ExecutorService executor : executors) {
				assertTrue("Callback executor still running", executor.awaitTermination(5, SECONDS));
			}
		}
	}

	private static void awaitGate(CountDownLatch gate) {
		try {
			gate.await(10, SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private final TrackingClient client = new TrackingClient();
	private final Object containerLock = new Object();
	private final CountDownLatch disconnected = new CountDownLatch(1);
	private final AtomicInteger callbacks = new AtomicInteger();
	private final ExecutorService caller = Executors.newFixedThreadPool(2, task -> {
		Thread thread = new Thread(task, "test-esl-caller");
		thread.setDaemon(true);
		return thread;
	});

	private ServerSocket server;
	private Socket peer;
	private BufferedReader input;

	@Before
	public void setUp() throws IOException {
		server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
		server.setSoTimeout(3000);
		client.addEventListener(new IEslEventListener() {
			@Override
			public void onEslEvent(Context ctx, EslEvent event) {
			}

			@Override
			public void onDisconnected() {
				synchronized (containerLock) {
					callbacks.incrementAndGet();
					disconnected.countDown();
				}
			}
		});
	}

	@After
	public void tearDown() throws Exception {
		if (peer != null) {
			peer.close();
		}
		server.close();
		client.terminate();
		caller.shutdownNow();
		client.assertReleased();
	}

	private Future<?> accept() throws IOException {
		Future<?> connecting = startConnect(5);
		acceptPeer();
		return connecting;
	}

	private Future<?> startConnect(int timeout) {
		return caller.submit(() -> {
			client.connect(server.getLocalSocketAddress(), "secret", timeout);
			return null;
		});
	}

	private void acceptPeer() throws IOException {
		peer = server.accept();
		peer.setSoTimeout(3000);
		input = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
	}

	private void sendEvent(String name) throws IOException {
		String body = "Event-Name: " + name + "\n\n";
		String frame = "Content-Type: text/event-plain\nContent-Length: " + body.length() + "\n\n" + body;
		peer.getOutputStream().write(frame.getBytes(StandardCharsets.US_ASCII));
	}

	private void send(String message) throws IOException {
		peer.getOutputStream().write((message + "\n\n").getBytes(StandardCharsets.US_ASCII));
	}

	private void sendApiResponse(String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		send("Content-Type: api/response\nContent-Length: " + bytes.length);
		peer.getOutputStream().write(bytes);
	}

	private void expect(String command) throws IOException {
		assertEquals(command, input.readLine());
		assertEquals("", input.readLine());
	}

	private void connect() throws Exception {
		authenticate(accept());
	}

	private void authenticate(Future<?> connecting) throws Exception {
		send("Content-Type: auth/request");
		expect("auth secret");
		send("Content-Type: command/reply\nReply-Text: +OK accepted");
		connecting.get(3, SECONDS);
		assertTrue(client.canSend());
	}

	private static Throwable failure(Future<?> result) throws Exception {
		try {
			result.get(3, SECONDS);
			throw new AssertionError("Expected an exceptional result");
		} catch (ExecutionException failed) {
			return failed.getCause();
		}
	}

	@Test
	public void emptyApiReplyCompletesWithoutAnotherFrameAndConnectionStaysUsable() throws Exception {
		connect();
		Future<EslMessage> first = caller.submit(() -> client.sendApiCommand("status", null));
		expect("api status");
		send("Content-Type: api/response\nContent-Length: 0");
		// Do not send another byte or close the peer until the empty reply arrives.
		EslMessage empty = first.get(2, SECONDS);
		assertEquals(Integer.valueOf(0), empty.getContentLength());
		assertTrue(empty.getBodyLines().isEmpty());

		Future<EslMessage> next = caller.submit(() -> client.sendApiCommand("status", null));
		expect("api status");
		sendApiResponse("OK");
		assertEquals(Arrays.asList("OK"), next.get(2, SECONDS).getBodyLines());
		assertTrue(client.canSend());
	}

	@Test
	public void apiArgumentsAndRepliesUseUtf8OnTheWire() throws Exception {
		connect();
		String argument = "\u4e2d\u6587 \ud83d\ude0a";
		Future<EslMessage> command = caller.submit(() -> client.sendApiCommand("echo", argument));
		expect("api echo " + argument);
		sendApiResponse(argument);
		assertEquals(Arrays.asList(argument), command.get(2, SECONDS).getBodyLines());
	}

	@Test
	public void invalidContentLengthFailsPendingCommandAndDisconnectsOnce() throws Exception {
		connect();
		Future<EslMessage> command = caller.submit(() -> client.sendApiCommand("status", null));
		expect("api status");
		send("Content-Type: api/response\nContent-Length: -1");
		Throwable error = failure(command);
		assertTrue(error instanceof UncheckedExecutionException);
		assertTrue(error.getCause() instanceof CorruptedFrameException);
		assertEquals(-1, input.read());
		client.assertReleased();
		assertFalse(client.canSend());
		assertEquals(1, callbacks.get());
	}

	@Test
	public void subscriptionDisconnectReleasesCallerBeforeListenerNeedsItsLock() throws Exception {
		client.setCommandTimeoutSeconds(0);
		connect();
		Future<?> subscription = caller.submit(() -> {
			synchronized (containerLock) {
				return client.setEventSubscriptions(EventFormat.PLAIN, "all");
			}
		});
		expect("event plain all");
		peer.close();
		Throwable error = failure(subscription);
		assertTrue(error instanceof UncheckedExecutionException);
		assertTrue(error.getCause() instanceof ClosedChannelException);
		assertTrue(disconnected.await(2, SECONDS));
		assertEquals(1, callbacks.get());
		assertFalse(client.canSend());
	}

	@Test
	public void missingExitReplyDoesNotStrandClose() throws Exception {
		connect();
		Future<?> exit = caller.submit(client::close);
		expect("exit");
		peer.close();
		assertTrue(failure(exit).getCause() instanceof ClosedChannelException);
		assertTrue(disconnected.await(2, SECONDS));
		assertFalse(client.canSend());
	}

	@Test
	public void resetDuringCommandReleasesWaitingThread() throws Exception {
		connect();
		Future<?> command = caller.submit(() -> client.sendApiCommand("status", null));
		expect("api status");
		peer.setSoLinger(true, 0);
		peer.close();
		assertTrue(failure(command).getCause() instanceof IOException);
		assertTrue(disconnected.await(2, SECONDS));
		assertEquals(1, callbacks.get());
	}

	@Test
	public void silentPeerTimesOutWithoutExitAndNextSessionAuthenticatesAgain() throws Exception {
		client.setCommandTimeoutSeconds(1);
		connect();
		client.setCommandTimeoutSeconds(0);
		Future<?> command = caller.submit(() -> client.sendApiCommand("status", null));
		expect("api status");
		assertTrue(failure(command).getCause() instanceof TimeoutException);
		assertEquals(-1, input.read());
		assertTrue(disconnected.await(2, SECONDS));
		assertFalse(client.canSend());
		peer.close();

		connect();
		Future<?> subscription = caller.submit(() -> client.setEventSubscriptions(EventFormat.PLAIN, "all"));
		expect("event plain all");
		send("Content-Type: command/reply\nReply-Text: +OK subscribed");
		subscription.get(2, SECONDS);
		assertTrue(client.canSend());
	}

	@Test
	public void disconnectNoticeNotifiesOnceAndSilentReconnectCannotReuseAuthentication() throws Exception {
		connect();
		send("Content-Type: text/disconnect-notice");
		assertEquals(-1, input.read());
		peer.close();
		client.assertReleased();
		assertEquals(1, callbacks.get());

		Future<?> retry = startConnect(1);
		acceptPeer();
		assertFalse(client.canSend());
		Throwable error = failure(retry);
		assertTrue(error instanceof InboundConnectionFailure);
		assertTrue(error.getCause() instanceof TimeoutException);
		assertEquals(-1, input.read());
		client.assertReleased();
		assertFalse(client.canSend());
		assertEquals(1, callbacks.get());
	}

	@Test
	public void disconnectWhileAuthenticatingFailsBeforeConnectDeadline() throws Exception {
		Future<?> connecting = accept();
		send("Content-Type: auth/request");
		expect("auth secret");
		peer.close();
		assertTrue(failure(connecting) instanceof InboundConnectionFailure);
		assertFalse(client.canSend());
	}

	@Test
	public void terminateDuringAuthenticationCancelsAttemptAndAllowsRetry() throws Exception {
		Future<?> connecting = accept();
		send("Content-Type: auth/request");
		expect("auth secret");
		assertConcurrentConnectRejected();
		client.terminate();
		client.terminate();
		assertTrue(failure(connecting) instanceof InboundConnectionFailure);
		assertEquals(-1, input.read());
		client.assertReleased();
		assertEquals(0, callbacks.get());
		peer.close();
		connect();
	}

	@Test
	public void terminateAbortsExitEvenWhenReplyTimeoutIsDisabled() throws Exception {
		client.setCommandTimeoutSeconds(0);
		connect();
		Future<?> closing = caller.submit(client::close);
		expect("exit");
		assertFalse(client.canSend());
		assertConcurrentConnectRejected();
		client.terminate();
		assertTrue(failure(closing).getCause() instanceof ClosedChannelException);
		assertEquals(-1, input.read());
		client.assertReleased();
		assertEquals(1, callbacks.get());
	}

	private void assertConcurrentConnectRejected() throws Exception {
		try {
			client.connect(server.getLocalSocketAddress(), "secret", 1);
			fail("Overlapping connect should fail immediately");
		} catch (IllegalStateException expected) {
			assertEquals(1, client.workers.size());
		}
	}

	private Future<?> replaceActiveConnection(int timeout) throws IOException {
		Future<?> replacement = startConnect(timeout);
		assertEquals("Reconnect must close the silent peer without sending exit", -1, input.read());
		peer.close();
		acceptPeer();
		return replacement;
	}

	@Test
	public void activeReconnectSkipsExitAndExplicitCloseStillWaitsForReply() throws Exception {
		connect();
		authenticate(replaceActiveConnection(5));
		assertTrue(client.workers.get(0).terminationFuture().await(3, SECONDS));
		assertTrue(client.executors.get(0).awaitTermination(3, SECONDS));
		assertEquals(1, callbacks.get());
		assertTrue(client.canSend());

		Future<?> closing = caller.submit(client::close);
		expect("exit");
		assertFalse(closing.isDone());
		send("Content-Type: command/reply\nReply-Text: +OK bye");
		closing.get(3, SECONDS);
		assertEquals(-1, input.read());
		client.assertReleased();
		assertEquals(2, callbacks.get());
	}

	@Test
	public void activeReconnectFailsPendingCommandsEvenWithReplyTimeoutDisabled() throws Exception {
		CountDownLatch afterJobReply = new CountDownLatch(1);
		client.addEventListener((ctx, event) -> afterJobReply.countDown());
		client.setCommandTimeoutSeconds(0);
		connect();
		Future<?> job = client.sendBackgroundApiCommand("status", null);
		expect("bgapi status");
		send("Content-Type: command/reply\nReply-Text: +OK Job-UUID: old\nJob-UUID: old");
		// The event proves the preceding BGAPI reply was processed before reconnect.
		sendEvent("CHANNEL_ANSWER");
		assertTrue(afterJobReply.await(3, SECONDS));
		assertFalse(job.isDone());
		Future<?> unacknowledged = client.sendBackgroundApiCommand("version", null);
		expect("bgapi version");
		Future<?> command = caller.submit(() -> client.sendApiCommand("status", null));
		expect("api status");

		Future<?> replacement = replaceActiveConnection(5);
		assertTrue(failure(command).getCause() instanceof ClosedChannelException);
		assertTrue(failure(unacknowledged) instanceof ClosedChannelException);
		assertTrue(failure(job) instanceof ClosedChannelException);
		authenticate(replacement);
		Future<EslMessage> next = caller.submit(() -> client.sendApiCommand("status", null));
		expect("api status");
		sendApiResponse("OK");
		assertEquals(Arrays.asList("OK"), next.get(2, SECONDS).getBodyLines());
	}

	@Test
	public void activeReconnectDoesNotWaitForBlockedEventListener() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch resume = new CountDownLatch(1);
		client.addEventListener((ctx, event) -> {
			started.countDown();
			awaitGate(resume);
		});
		connect();
		try {
			sendEvent("CHANNEL_ANSWER");
			assertTrue(started.await(3, SECONDS));
			authenticate(replaceActiveConnection(5));
			assertTrue(client.workers.get(0).terminationFuture().await(3, SECONDS));
			assertEquals(0, callbacks.get());
		} finally {
			resume.countDown();
		}
		assertTrue(client.executors.get(0).awaitTermination(3, SECONDS));
		assertEquals(1, callbacks.get());
		assertTrue(client.canSend());
	}

	@Test
	public void retiringOldConnectionConsumesReplacementDeadline() throws Exception {
		connect();
		// Simulate a full second spent retiring the old connection, without sleeping.
		ExecutorService oldCallbacks = client.executors.get(0);
		client.clock = () -> oldCallbacks.isShutdown() ? SECONDS.toNanos(1) : 0;
		Throwable error = failure(startConnect(1));
		assertTrue(error instanceof InboundConnectionFailure);
		assertTrue(error.getCause() instanceof TimeoutException);
		assertEquals(-1, input.read());
		assertEquals(1, client.workers.size());
		assertEquals(1, client.executors.size());
		client.assertReleased();
		assertEquals(1, callbacks.get());
		assertFalse(client.canSend());
	}

	@Test
	public void terminateDuringReplacementCancelsUnpublishedConnection() throws Exception {
		connect();
		client.creatingCallbacks = new CountDownLatch(1);
		client.resumeCreation = new CountDownLatch(1);
		Future<?> replacement = startConnect(5);
		try {
			assertTrue(client.creatingCallbacks.await(3, SECONDS));
			assertEquals(-1, input.read());
			client.terminate();
		} finally {
			client.resumeCreation.countDown();
		}
		assertTrue(failure(replacement) instanceof InboundConnectionFailure);
		assertEquals(1, client.workers.size());
		assertEquals(2, client.executors.size());
		client.assertReleased();
		assertEquals(1, callbacks.get());
		assertFalse(client.canSend());
		peer.close();
		connect();
	}

	@Test
	public void silentReplacementReleasesBothSessionsAndNotifiesOnlyOldConnection() throws Exception {
		connect();
		Future<?> replacement = replaceActiveConnection(1);
		Throwable error = failure(replacement);
		assertTrue(error instanceof InboundConnectionFailure);
		assertTrue(error.getCause() instanceof TimeoutException);
		assertEquals(-1, input.read());
		client.assertReleased();
		assertEquals(1, callbacks.get());
		assertFalse(client.canSend());
	}

	@Test
	public void authenticationRejectionAndTimeoutReleaseBothExecutors() throws Exception {
		Future<?> rejected = accept();
		send("Content-Type: auth/request");
		expect("auth secret");
		send("Content-Type: command/reply\nReply-Text: -ERR invalid");
		assertTrue(failure(rejected) instanceof InboundConnectionFailure);
		assertEquals(-1, input.read());
		peer.close();
		client.assertReleased();

		Future<?> silent = startConnect(1);
		acceptPeer();
		assertTrue(failure(silent).getCause() instanceof TimeoutException);
		assertEquals(-1, input.read());
		client.assertReleased();
		assertEquals(0, callbacks.get());
	}

	@Test
	public void failedTcpConnectReleasesBothExecutors() throws Exception {
		SocketAddress address = server.getLocalSocketAddress();
		server.close();
		try {
			client.connect(address, "secret", 3);
			fail("Expected connection failure");
		} catch (InboundConnectionFailure expected) {
			assertFalse(client.canSend());
		}
		client.assertReleased();
	}

	@Test
	public void timeoutWhileRegisteringChannelReleasesBothExecutors() throws Exception {
		client.registrationGate = new CountDownLatch(1);
		try {
			Throwable error = failure(startConnect(1));
			assertTrue(error.toString(), error instanceof InboundConnectionFailure);
			assertTrue(error.getMessage().startsWith("Timeout connecting"));
		} finally {
			client.registrationGate.countDown();
		}
		client.assertReleased();
	}

	@Test
	public void blockedListenerDrainsInOrderWithoutHoldingIoOrTheNextConnection() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch resume = new CountDownLatch(1);
		List<String> order = new CopyOnWriteArrayList<>();
		AtomicReference<Thread> callback = new AtomicReference<>();
		client.addEventListener(new IEslEventListener() {
			@Override
			public void onEslEvent(Context ctx, EslEvent event) {
				order.add(event.getEventName());
				callback.set(Thread.currentThread());
				started.countDown();
				awaitGate(resume);
			}

			@Override
			public void onDisconnected() {
				order.add("disconnected");
			}
		});
		connect();
		try {
			sendEvent("CHANNEL_ANSWER");
			assertTrue(started.await(3, SECONDS));
			assertFalse(callback.get().isDaemon());
			sendEvent("CHANNEL_DESTROY");
			peer.close();
			assertTrue(client.workers.get(0).terminationFuture().await(3, SECONDS));
			assertTrue(client.executors.get(0).isShutdown());
			assertFalse(client.executors.get(0).isTerminated());
			assertEquals(Arrays.asList("CHANNEL_ANSWER"), order);
			connect();
		} finally {
			resume.countDown();
		}
		assertTrue(client.executors.get(0).awaitTermination(3, SECONDS));
		assertEquals(Arrays.asList("CHANNEL_ANSWER", "CHANNEL_DESTROY", "disconnected"), order);
		assertEquals(1, callbacks.get());
		assertTrue(client.canSend());
	}

	@Test
	public void slowJobContinuationCannotKeepTimedOutSessionAlive() throws Exception {
		verifyCleanupDuringJobContinuation(true);
	}

	@Test
	public void slowJobContinuationCannotKeepDisconnectedSessionAlive() throws Exception {
		verifyCleanupDuringJobContinuation(false);
	}

	private void verifyCleanupDuringJobContinuation(boolean timeout) throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch resume = new CountDownLatch(1);
		client.setCommandTimeoutSeconds(timeout ? 1 : 0);
		connect();
		sendEvent("CHANNEL_ANSWER");
		Future<?> completion = client.sendBackgroundApiCommand("status", null).whenComplete((event, error) -> {
			started.countDown();
			awaitGate(resume);
		});
		try {
			expect("bgapi status");
			if (!timeout) {
				peer.close();
			}
			assertTrue(started.await(3, SECONDS));
			if (timeout) {
				assertEquals(-1, input.read());
				peer.close();
			}
			assertTrue(disconnected.await(2, SECONDS));
			client.assertReleased();
			connect();
		} finally {
			resume.countDown();
		}
		Throwable cause = failure(completion);
		assertTrue(timeout ? cause instanceof TimeoutException : cause instanceof ClosedChannelException);
		assertTrue(client.canSend());
		assertEquals(1, callbacks.get());
	}

	@Test
	public void repeatedDisconnectsAndTerminationsReleaseEverySession() throws Exception {
		for (int i = 0; i < 10; i++) {
			connect();
			if (i % 2 == 0) {
				client.terminate();
				client.terminate();
				assertEquals(-1, input.read());
			}
			peer.close();
			client.assertReleased();
			assertEquals(i + 1, callbacks.get());
			assertFalse(client.canSend());
		}
	}

	@Test
	public void borrowedExecutorBelongsToCallerAndIsSelectedPerConnection() throws Exception {
		ExecutorService supplied = Executors.newFixedThreadPool(2);
		try {
			client.setCallbackExecutor(supplied);
			connect();
			client.setCallbackExecutor(null);
			client.terminate();
			assertTrue(disconnected.await(3, SECONDS));
			peer.close();
			client.assertReleased();
			assertTrue(client.executors.isEmpty());
			assertTrue(supplied.submit(() -> true).get(3, SECONDS));
			connect();
			assertEquals(1, client.executors.size());
		} finally {
			client.terminate();
			supplied.shutdownNow();
		}
	}

	@Test(expected = IllegalArgumentException.class)
	public void negativeTimeoutIsRejected() {
		client.setCommandTimeoutSeconds(-1);
	}
}
