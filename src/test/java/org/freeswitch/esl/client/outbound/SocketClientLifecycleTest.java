package org.freeswitch.esl.client.outbound;

import com.google.common.util.concurrent.Service;
import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import org.freeswitch.esl.client.dptools.Execute;
import org.freeswitch.esl.client.internal.Context;
import org.freeswitch.esl.client.transport.SendMsg;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

public class SocketClientLifecycleTest {
	private static final InetSocketAddress LOOPBACK = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
	private final CompletableFuture<Thread> connected = new CompletableFuture<>();
	private final CountDownLatch firstDisconnect = new CountDownLatch(1);
	private final CountDownLatch eventStarted = new CountDownLatch(1);
	private final CountDownLatch resume = new CountDownLatch(1);
	private final List<String> order = new CopyOnWriteArrayList<>();
	private volatile Thread callbackThread;
	private final IClientHandler handler = new IClientHandler() {
		@Override
		public void onConnect(Context ctx, EslEvent event) {
			connected.complete(Thread.currentThread());
		}

		@Override
		public void onEslEvent(Context ctx, EslEvent event) {
			callbackThread = Thread.currentThread();
			order.add(event.getEventName());
			eventStarted.countDown();
			try {
				resume.await(10, SECONDS);
			} catch (InterruptedException interrupted) {
				Thread.currentThread().interrupt();
			}
		}

		@Override
		public void onDisconnected() {
			order.add("disconnected");
			firstDisconnect.countDown();
		}
	};

	private static <T> T field(Object owner, String name, Class<T> type) throws Exception {
		Field field = owner.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return type.cast(field.get(owner));
	}

	private static BufferedReader connect(Socket socket, SocketClient service) throws Exception {
		return connect(socket, service, "Content-Type: command/reply\nReply-Text: +OK accepted\n\n");
	}

	private static BufferedReader connect(Socket socket, SocketClient service, String frames) throws Exception {
		socket.connect(field(service, "serverChannel", Channel.class).localAddress(), 3000);
		socket.setSoTimeout(3000);
		BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
		assertEquals("connect", input.readLine());
		assertEquals("", input.readLine());
		socket.getOutputStream().write(frames.getBytes(StandardCharsets.US_ASCII));
		return input;
	}

	private static String event(String name) {
		return plainEvent("Event-Name: " + name + "\n\n");
	}

	private static String plainEvent(String body) {
		return "Content-Type: text/event-plain\nContent-Length: " + body.length() + "\n\n" + body;
	}

	private static void assertIoStopped(SocketClient service) throws Exception {
		assertTrue(field(service, "bossGroup", EventLoopGroup.class).isTerminated());
		assertTrue(field(service, "workerGroup", EventLoopGroup.class).isTerminated());
	}

	@Test
	public void outboundSendMessageAndReplyHeadersUseUtf8() throws Exception {
		String text = "\u4f60\u597d \ud83d\ude0a";
		String reply = "+OK \u5df2\u6267\u884c";
		CompletableFuture<String> result = new CompletableFuture<>();
		SocketClient service = new SocketClient(LOOPBACK, () -> new IClientHandler() {
			@Override
			public void onConnect(Context ctx, EslEvent event) {
				try {
					SendMsg message = new SendMsg().addCallCommand("execute")
							.addExecuteAppName("speak").addExecuteAppArg(text);
					result.complete(ctx.sendMessage(message).getReplyText());
				} catch (RuntimeException error) {
					result.completeExceptionally(error);
				}
			}

			@Override
			public void onEslEvent(Context ctx, EslEvent event) {
			}
		});
		service.setCommandTimeoutSeconds(3);
		service.startAsync().awaitRunning(5, SECONDS);
		try (Socket socket = new Socket()) {
			BufferedReader input = connect(socket, service);
			assertEquals("sendmsg", input.readLine());
			assertEquals("call-command: execute", input.readLine());
			assertEquals("execute-app-name: speak", input.readLine());
			assertEquals("execute-app-arg: " + text, input.readLine());
			assertEquals("", input.readLine());
			String response = "Content-Type: command/reply\nReply-Text: " + reply + "\n\n";
			socket.getOutputStream().write(response.getBytes(StandardCharsets.UTF_8));
			assertEquals(reply, result.get(3, SECONDS));
		} finally {
			service.stopAsync().awaitTerminated(5, SECONDS);
		}
	}

	@Test
	public void onConnectCanAnswerSynchronouslyBeforeHandlingEvents() throws Exception {
		CompletableFuture<Void> answered = new CompletableFuture<>();
		SocketClient service = new SocketClient(LOOPBACK, () -> new IClientHandler() {
			@Override
			public void onConnect(Context ctx, EslEvent event) {
				try {
					order.add(event.getEventName());
					new Execute(ctx, "test-call").answer();
					order.add("answered");
					answered.complete(null);
				} catch (Exception error) {
					answered.completeExceptionally(error);
				}
			}

			@Override
			public void onEslEvent(Context ctx, EslEvent event) {
				order.add(event.getEventName());
			}

			@Override
			public void onDisconnected() {
				order.add("disconnected");
			}
		});
		service.setCommandTimeoutSeconds(2);
		service.startAsync().awaitRunning(5, SECONDS);
		try (Socket socket = new Socket()) {
			String handshake = "Event-Name: CHANNEL_DATA\nContent-Type: command/reply\nReply-Text: %2BOK%0A\n\n";
			BufferedReader input = connect(socket, service, handshake + event("CHANNEL_CREATE"));
			assertEquals("sendmsg", input.readLine());
			assertEquals("call-command: execute", input.readLine());
			assertEquals("execute-app-name: answer", input.readLine());
			assertEquals("", input.readLine());

			// Reading the reply proves both preceding events passed through the I/O thread
			// while onConnect was still waiting for its synchronous command.
			String reply = "Content-Type: command/reply\nReply-Text: +OK answered\n\n";
			socket.getOutputStream().write((event("CHANNEL_ANSWER") + event("CHANNEL_BRIDGE") + reply)
					.getBytes(StandardCharsets.US_ASCII));
			answered.get(4, SECONDS);
		} finally {
			service.stopAsync().awaitTerminated(5, SECONDS);
		}
		assertEquals(Arrays.asList("CHANNEL_DATA", "answered", "CHANNEL_CREATE", "CHANNEL_ANSWER",
				"CHANNEL_BRIDGE", "disconnected"), order);
	}

	@Test
	public void stopClosesChildrenAndDrainsServiceCallbacksAfterIoStops() throws Exception {
		SocketClient service = new SocketClient(LOOPBACK, () -> handler);
		service.startAsync().awaitRunning(5, SECONDS);
		try (Socket second = new Socket()) {
			try (Socket first = new Socket()) {
				connect(first, service);
			}
			assertTrue(firstDisconnect.await(3, SECONDS));
			ExecutorService callbacks = field(service, "ownedCallbacks", ExecutorService.class);
			assertFalse(callbacks.isShutdown());
			connect(second, service);
			second.getOutputStream().write(event("CHANNEL_ANSWER").getBytes(StandardCharsets.US_ASCII));
			assertTrue(eventStarted.await(3, SECONDS));
			assertFalse(callbackThread.isDaemon());

			service.stopAsync();
			assertEquals(-1, second.getInputStream().read());
			assertTrue(field(service, "workerGroup", EventLoopGroup.class).terminationFuture().await(5, SECONDS));
			assertEquals(Service.State.STOPPING, service.state());
			resume.countDown();
			service.awaitTerminated(5, SECONDS);
			assertIoStopped(service);
			assertTrue(callbacks.isTerminated());
			assertEquals(Arrays.asList("disconnected", "CHANNEL_ANSWER", "disconnected"), order);
		} finally {
			resume.countDown();
			service.stopAsync().awaitTerminated(5, SECONDS);
		}
	}

	@Test
	public void bindFailureReleasesOwnedResourcesBeforeReportingFailure() throws Exception {
		try (ServerSocket occupied = new ServerSocket()) {
			occupied.bind(LOOPBACK);
			SocketClient service = new SocketClient(occupied.getLocalSocketAddress(), () -> handler);
			try {
				service.startAsync().awaitRunning(5, SECONDS);
				fail("Expected bind failure");
			} catch (IllegalStateException expected) {
				assertEquals(Service.State.FAILED, service.state());
				assertTrue(service.failureCause() instanceof BindException);
				assertIoStopped(service);
				assertTrue(field(service, "ownedCallbacks", ExecutorService.class).isTerminated());
			} finally {
				service.stopAsync();
			}
		}
	}

	@Test
	public void stopLeavesCallerExecutorUsable() throws Exception {
		SocketClient service = new SocketClient(LOOPBACK, () -> handler);
		ExecutorService supplied = Executors.newSingleThreadExecutor();
		service.setCallbackExecutor(supplied);
		try (Socket socket = new Socket()) {
			service.startAsync().awaitRunning(5, SECONDS);
			connect(socket, service);
			assertSame(supplied.submit(Thread::currentThread).get(3, SECONDS), connected.get(3, SECONDS));
			service.stopAsync().awaitTerminated(5, SECONDS);
			assertTrue(firstDisconnect.await(3, SECONDS));
			assertIoStopped(service);
			assertNull(field(service, "ownedCallbacks", ExecutorService.class));
			assertTrue(supplied.submit(() -> true).get(3, SECONDS));
		} finally {
			service.stopAsync();
			supplied.shutdownNow();
		}
	}

	@Test
	public void failedOnConnectClosesTheSocketAndNotifiesOnce() throws Exception {
		SocketClient service = new SocketClient(LOOPBACK, () -> new IClientHandler() {
			@Override
			public void onConnect(Context ctx, EslEvent event) {
				order.add("connect");
				throw new IllegalStateException("Cannot initialize call");
			}

			@Override
			public void onEslEvent(Context ctx, EslEvent event) {
				order.add(event.getEventName());
			}

			@Override
			public void onDisconnected() {
				order.add("disconnected");
			}
		});
		service.startAsync().awaitRunning(5, SECONDS);
		try (Socket socket = new Socket()) {
			assertEquals(-1, connect(socket, service).read());
			assertEquals(Service.State.RUNNING, service.state());
		} finally {
			service.stopAsync().awaitTerminated(5, SECONDS);
		}
		assertEquals(Arrays.asList("connect", "disconnected"), order);
	}

	@Test
	public void rejectedHandshakeClosesOnlyThatSocket() throws Exception {
		SocketClient service = new SocketClient(LOOPBACK, () -> handler);
		service.startAsync().awaitRunning(5, SECONDS);
		resume.countDown();
		try (Socket active = new Socket(); Socket rejected = new Socket()) {
			connect(active, service);
			connected.get(3, SECONDS);
			String error = "Content-Type: command/reply\nReply-Text: -ERR rejected\n\n";
			BufferedReader input = connect(rejected, service, error + event("INVALID"));
			assertEquals(-1, input.read());
			assertTrue(firstDisconnect.await(3, SECONDS));
			assertEquals(Service.State.RUNNING, service.state());
			active.getOutputStream().write(event("CHANNEL_ANSWER").getBytes(StandardCharsets.US_ASCII));
			assertTrue(eventStarted.await(3, SECONDS));
		} finally {
			service.stopAsync().awaitTerminated(5, SECONDS);
		}
		assertEquals(Arrays.asList("disconnected", "CHANNEL_ANSWER", "disconnected"), order);
	}

	@Test
	public void failedOnConnectDiscardsQueuedEventsAfterBackgroundJobCompletes() throws Exception {
		verifyQueuedEventsOnFailure(false);
	}

	@Test
	public void disconnectDuringFailingOnConnectNotifiesOnceAndDiscardsQueuedEvents() throws Exception {
		verifyQueuedEventsOnFailure(true);
	}

	private void verifyQueuedEventsOnFailure(boolean disconnectFirst) throws Exception {
		CompletableFuture<EslEvent> job = new CompletableFuture<>();
		SocketClient service = new SocketClient(LOOPBACK, () -> new IClientHandler() {
			@Override
			public void onConnect(Context ctx, EslEvent event) {
				order.add("connect");
				try {
					job.complete(ctx.sendBackgroundApiCommand("status", null).get(3, SECONDS));
					if (!resume.await(5, SECONDS)) {
						throw new AssertionError("Timed out waiting to fail initialization");
					}
				} catch (Exception error) {
					job.completeExceptionally(error);
					throw new AssertionError(error);
				}
				order.add("failed");
				throw new IllegalStateException("Cannot initialize call");
			}

			@Override
			public void onEslEvent(Context ctx, EslEvent event) {
				order.add(event.getEventName());
			}

			@Override
			public void onDisconnected() {
				order.add("disconnected");
			}
		});
		service.startAsync().awaitRunning(5, SECONDS);
		try (Socket socket = new Socket()) {
			BufferedReader input = connect(socket, service);
			assertEquals("bgapi status", input.readLine());
			assertEquals("", input.readLine());
			// The matching job completes only after Netty has processed both pending events.
			String frames = event("CHANNEL_ANSWER") + event("CHANNEL_BRIDGE")
					+ "Content-Type: command/reply\nReply-Text: +OK Job-UUID: init\nJob-UUID: init\n\n"
					+ plainEvent("Event-Name: BACKGROUND_JOB\nJob-UUID: init\n\n");
			socket.getOutputStream().write(frames.getBytes(StandardCharsets.US_ASCII));
			assertEquals("init", job.get(4, SECONDS).getEventHeaders().get("Job-UUID"));
			assertEquals(Arrays.asList("connect"), order);
			if (disconnectFirst) {
				socket.shutdownOutput();
				assertEquals(-1, input.read());
			}
			resume.countDown();
			if (!disconnectFirst) {
				assertEquals(-1, input.read());
			}
		} finally {
			resume.countDown();
			service.stopAsync().awaitTerminated(5, SECONDS);
		}
		assertEquals(Arrays.asList("connect", "failed", "disconnected"), order);
	}

	@Test
	public void stopBeforeStartAllocatesNoExecutors() throws Exception {
		SocketClient service = new SocketClient(LOOPBACK, () -> handler);
		service.stopAsync().awaitTerminated(3, SECONDS);
		assertNull(field(service, "bossGroup", EventLoopGroup.class));
		assertNull(field(service, "workerGroup", EventLoopGroup.class));
		assertNull(field(service, "ownedCallbacks", ExecutorService.class));
	}

	@Test
	public void standaloneHandlerReleasesItsOwnExecutorAfterDisconnect() throws Exception {
		OutboundClientHandler standalone = new OutboundClientHandler(handler, null);
		EmbeddedChannel channel = new EmbeddedChannel(standalone);
		channel.finishAndReleaseAll();
		assertTrue(field(standalone, "ownedCallbacks", ExecutorService.class).awaitTermination(3, SECONDS));
		assertEquals(Arrays.asList("disconnected"), order);
	}
}
