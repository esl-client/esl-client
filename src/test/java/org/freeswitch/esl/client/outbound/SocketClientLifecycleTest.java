package org.freeswitch.esl.client.outbound;

import com.google.common.util.concurrent.Service;
import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import org.freeswitch.esl.client.internal.Context;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.*;

public class SocketClientLifecycleTest {
	private static final InetSocketAddress LOOPBACK = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
	private final CountDownLatch firstDisconnect = new CountDownLatch(1);
	private final CountDownLatch eventStarted = new CountDownLatch(1);
	private final CountDownLatch resume = new CountDownLatch(1);
	private final List<String> order = new CopyOnWriteArrayList<>();
	private volatile Thread callbackThread;
	private final IClientHandler handler = new IClientHandler() {
		@Override
		public void onConnect(Context ctx, EslEvent event) {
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

	private static void connect(Socket socket, SocketClient service) throws Exception {
		socket.connect(field(service, "serverChannel", Channel.class).localAddress(), 3000);
		socket.setSoTimeout(3000);
		BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
		assertEquals("connect", input.readLine());
		assertEquals("", input.readLine());
		socket.getOutputStream().write("Content-Type: command/reply\nReply-Text: +OK accepted\n\n"
				.getBytes(StandardCharsets.US_ASCII));
	}

	private static void assertIoStopped(SocketClient service) throws Exception {
		assertTrue(field(service, "bossGroup", EventLoopGroup.class).isTerminated());
		assertTrue(field(service, "workerGroup", EventLoopGroup.class).isTerminated());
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
			String body = "Event-Name: CHANNEL_ANSWER\n\n";
			String event = "Content-Type: text/event-plain\nContent-Length: " + body.length() + "\n\n" + body;
			second.getOutputStream().write(event.getBytes(StandardCharsets.US_ASCII));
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
