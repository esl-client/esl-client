package org.freeswitch.esl.client.inbound;

import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import org.freeswitch.esl.client.internal.Context;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.junit.After;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

/** Exercise the different Netty write paths for event-loop and external callers. */
public class ClientCommandConcurrencyTest {
	private static final class TestClient extends Client {
		EventLoop io;

		@Override
		EventLoopGroup createWorkerGroup(long id) {
			EventLoopGroup group = super.createWorkerGroup(id);
			io = group.next();
			return group;
		}
	}

	private final TestClient client = new TestClient();
	private Socket peer;
	private BufferedReader input;

	private void connect(int timeoutSeconds) throws Exception {
		client.setCommandTimeoutSeconds(timeoutSeconds);
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			server.setSoTimeout(3000);
			FutureTask<Void> connecting = new FutureTask<>(() -> {
				client.connect(server.getLocalSocketAddress(), "secret", 5);
				return null;
			});
			Thread caller = new Thread(connecting, "test-esl-connect");
			caller.setDaemon(true);
			caller.start();
			peer = server.accept();
			peer.setSoTimeout(3000);
			input = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.US_ASCII));
			send("Content-Type: auth/request\n\n");
			expect("auth secret");
			send("Content-Type: command/reply\nReply-Text: +OK accepted\n\n");
			connecting.get(3, SECONDS);
		}
	}

	@After
	public void tearDown() throws Exception {
		client.terminate();
		if (peer != null) {
			peer.close();
		}
		if (client.io != null) {
			assertTrue(client.io.terminationFuture().await(5, SECONDS));
		}
	}

	private void send(String frame) throws IOException {
		peer.getOutputStream().write(frame.getBytes(StandardCharsets.US_ASCII));
	}

	private void expect(String command) throws IOException {
		assertEquals(command, input.readLine());
		assertEquals("", input.readLine());
	}

	private void completeJob(String id) throws IOException {
		String event = "Event-Name: BACKGROUND_JOB\nJob-UUID: " + id + "\n\n";
		send("Content-Type: command/reply\nReply-Text: +OK Job-UUID: " + id + "\nJob-UUID: " + id + "\n\n"
				+ "Content-Type: text/event-plain\nContent-Length: " + event.length() + "\n\n" + event);
	}

	private static Throwable failure(Future<?> result) throws Exception {
		try {
			result.get(3, SECONDS);
			throw new AssertionError("Expected failure");
		} catch (ExecutionException error) {
			return error.getCause();
		}
	}

	@Test
	public void eventLoopSubmissionCannotOvertakeExternalSubmission() throws Exception {
		connect(5);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch submitSecond = new CountDownLatch(1);
		Future<CompletableFuture<EslEvent>> fromIo = client.io.submit(() -> {
			entered.countDown();
			assertTrue(submitSecond.await(5, SECONDS));
			return client.sendBackgroundApiCommand("second", null);
		});
		CompletableFuture<EslEvent> first;
		try {
			assertTrue(entered.await(3, SECONDS));
			// The first write is queued while the event loop is busy. A direct
			// write from that loop would put the second command on the wire first.
			first = client.sendBackgroundApiCommand("first", null);
		} finally {
			submitSecond.countDown();
		}
		CompletableFuture<EslEvent> second = fromIo.get(3, SECONDS);
		expect("bgapi first");
		expect("bgapi second");
		completeJob("job-first");
		completeJob("job-second");
		assertEquals("job-first", first.get(3, SECONDS).getEventHeaders().get("Job-UUID"));
		assertEquals("job-second", second.get(3, SECONDS).getEventHeaders().get("Job-UUID"));
	}

	@Test
	public void synchronousApiCallFromJobContinuationCanReadItsReply() throws Exception {
		connect(2);
		CompletableFuture<Void> done = client.sendBackgroundApiCommand("trigger", null).thenAccept(event -> {
			assertEquals(Collections.singletonList("YES"), client.sendApiCommand("status", null).getBodyLines());
			assertFalse(client.io.inEventLoop());
		});
		expect("bgapi trigger");
		completeJob("job-trigger");
		expect("api status");
		send("Content-Type: api/response\nContent-Length: 3\n\nYES");
		done.get(3, SECONDS);
		assertTrue(client.canSend());
	}

	@Test
	public void blockingCallOnEventLoopFailsBeforeSendingAnything() throws Exception {
		connect(0);
		Future<?> rejected = client.io.submit(() -> client.sendApiCommand("forbidden", null));
		assertTrue(failure(rejected) instanceof IllegalStateException);
		CompletableFuture<EslEvent> next = client.sendBackgroundApiCommand("next", null);
		expect("bgapi next");
		completeJob("job-next");
		assertEquals("job-next", next.get(3, SECONDS).getEventHeaders().get("Job-UUID"));
	}

	@Test
	public void queuedCommandCanExpireBeforeTheEventLoopResumes() throws Exception {
		connect(1);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch resume = new CountDownLatch(1);
		Future<?> blocked = client.io.submit(() -> {
			entered.countDown();
			assertTrue(resume.await(6, SECONDS));
			return null;
		});
		try {
			assertTrue(entered.await(3, SECONDS));
			assertTrue(failure(client.sendBackgroundApiCommand("stale", null)) instanceof TimeoutException);
		} finally {
			resume.countDown();
		}
		blocked.get(3, SECONDS);
		assertEquals(-1, input.read());
	}

	@Test
	public void blockedFailureContinuationDoesNotDelayOtherJobsOrDisconnect() throws Exception {
		CountDownLatch disconnected = new CountDownLatch(1);
		client.addEventListener(new IEslEventListener() {
			@Override
			public void onEslEvent(Context ctx, EslEvent event) {
			}

			@Override
			public void onDisconnected() {
				disconnected.countDown();
			}
		});
		connect(0);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch resume = new CountDownLatch(1);
		CompletableFuture<EslEvent> first = client.sendBackgroundApiCommand("first", null)
				.whenComplete((event, error) -> {
					entered.countDown();
					try {
						resume.await(10, SECONDS);
					} catch (InterruptedException interrupted) {
						Thread.currentThread().interrupt();
					}
				});
		CompletableFuture<EslEvent> second = client.sendBackgroundApiCommand("second", null);
		try {
			expect("bgapi first");
			expect("bgapi second");
			peer.close();
			assertTrue(entered.await(3, SECONDS));
			assertTrue(failure(second) instanceof ClosedChannelException);
			assertTrue(disconnected.await(3, SECONDS));
			assertFalse(first.isDone());
		} finally {
			resume.countDown();
		}
		assertTrue(failure(first) instanceof ClosedChannelException);
	}
}
