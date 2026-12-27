
esl-client
==============================================================================

[![Travis](https://img.shields.io/travis/mgodave/esl-client.svg)](https://travis-ci.org/mgodave/esl-client)
[![Maven Central](https://img.shields.io/maven-central/v/org.freeswitch.esl.client/org.freeswitch.esl.client.svg)](http://search.maven.org/#artifactdetails%7Corg.freeswitch.esl.client%7Corg.freeswitch.esl.client%7C0.9.2%7Cbundle)

**esl-client** is a Java-based Event Socket Library for the
[FreeSWITCH](https://freeswitch.org/) project.

This project is a fork of the unmaintained, original project at
<https://freeswitch.org/stash/projects/FS/repos/freeswitch-contrib/browse/dvarnes/java/esl-client>

Status: In Progress...

Connection and callback lifecycle
------------------------------------------------------------------------------

An inbound `Client` can reconnect after `close()`, `terminate()`, or a lost
connection. Calling `connect()` on an active client terminates the old session
without sending `exit` or waiting for its callbacks. Pending requests fail and
the old session stays closed even if the new attempt fails. The timeout passed
to `connect()` covers retiring the old session, TCP setup and authentication.

Explicit `close()` sends `exit` and closes the socket locally even if the reply
fails. `terminate()` also cancels a connection attempt or an in-progress `close()`
without waiting for a reply. Concurrent calls to `connect()` and attempts to
connect during `close()` are rejected.

Each inbound connection owns its I/O group and, by default, a single
non-daemon callback thread. The outbound `SocketClient` owns its groups and
shares a default non-daemon callback thread across accepted connections.
Use `stopAsync().awaitTerminated()` to wait for service shutdown.

Inbound listeners receive events only from successful authentication until
closing begins. An event following the authentication reply can reach a
listener before `connect()` returns. Earlier events are discarded.

Event callbacks run in order per connection. On disconnect, accepted events
drain before `onDisconnected()` and the library shuts down its own executors.
Each authenticated inbound session issues one disconnect notification, including
when replaced. An attempt that never authenticated has no disconnect callback.
A new connection can run while the previous connection's callbacks finish.
Callbacks should return promptly because shutdown does not interrupt them.

Outbound connections require a `command/reply` with an explicit `+OK` in
`Reply-Text`. The handshake accepts plain and URL-encoded values, including
`+OK accepted` and `%2BOK%0A`. Events before the reply are discarded.

After a successful handshake, `onConnect()` runs on the callback executor.
It can issue synchronous commands such as `Execute.answer()` and receive
BGAPI results. Event callbacks wait for `onConnect()` to return normally,
so avoid waiting for an event callback inside it.

If the handshake fails or `onConnect()` throws, the library closes only that
connection and skips its queued events. The handler receives `onDisconnected()`
once, even if `onConnect()` never ran or initialized only part of the call.

To supply your own executor, call `setCallbackExecutor(executor)` before
`connect()` or before starting the outbound service. Use an executor that
runs callbacks on separate threads, including under load. Keep it available
until callbacks finish. The caller is responsible for shutting it down.

Command ordering and asynchronous capacity
------------------------------------------------------------------------------

Each connection submits all writes through its Netty event loop in FIFO order.
A blocking ESL call on that connection's I/O thread throws `IllegalStateException`
before sending. Public asynchronous futures complete on separate success and
failure pools shared by inbound and outbound connections in this class loader.
`setCallbackExecutor()` controls event listeners independently.

The defaults below apply without configuration. To change them, call
`org.freeswitch.esl.client.EslClientConfig.configure` once, before the first
`Client.connect()` or `SocketClient.startAsync()`. All values must be positive,
and the per-connection limit cannot exceed the global limit. Configuration
after initialization throws `IllegalStateException`.

```java
EslClientConfig.configure(config -> {
    config.setFutureSuccessThreads(8);
    config.setFutureFailureThreads(4);
    config.setFutureThreadKeepAliveSeconds(60);
    config.setMaxPendingAsyncRequests(4096);
    config.setMaxPendingAsyncRequestsPerConnection(1024);
});
```

Capacity is reserved before sending. A full limit returns a future already
failed with `EslClientOverloadedException`. The command was never sent and
the connection stays open. Treat this as local backpressure in health checks.
Synchronous commands and internal handshakes remain available.

A request holds its slot while queued, waiting for a reply or background job,
and while the library completes the future, including inline continuations.
Cancellation before writing skips the command. After a write its reply slot
must be consumed or the connection closed. Cancelling an acknowledged job
releases the slot locally and does not stop the job on FreeSWITCH.

Workers start on demand and are non-daemon threads. They can delay JVM
exit until the idle timeout elapses. Each pool's queue can hold the global
request limit. Blocking all workers in a pool delays further completions.
For slow continuations, use an async stage with your own executor.

`EslClientConfig.stats()` reports global counts. `Client.getAsyncStats()`
and `Context.getAsyncStats()` report connection counts. Snapshots include
pending requests, rejections, the age of the oldest acknowledged job in
milliseconds, and shared pool activity and queue sizes. Capacity and queue
warnings start at 80% and are rate limited.

ESL message encoding
------------------------------------------------------------------------------

Inbound and outbound connections use UTF-8 for commands, headers and message
bodies regardless of the JVM default charset. Invalid UTF-8 sequences in text
are replaced with U+FFFD. Header limits and `Content-Length` count bytes.

A reply with `Content-Length: 0` is delivered as soon as its headers end.
The length header remains available and an empty body yields an empty list.
A malformed, negative or overflowing length closes the affected connection
and fails pending commands with a protocol error.

Command reply timeout
------------------------------------------------------------------------------

Inbound `Client` and outbound `SocketClient` use a **60 second** command
reply timeout by default. Call `setCommandTimeoutSeconds(120)` to change it
or `setCommandTimeoutSeconds(0)` to disable it. Negative values are invalid.
Each connection takes its setting when it is created.

The timer starts when a command is submitted. It covers API calls, subscriptions,
`sendmsg`, `exit`, and the initial BGAPI reply. After FreeSWITCH acknowledges a
BGAPI job, the job waits for its `BACKGROUND_JOB` event until completion or
disconnect. Inbound TCP connection and authentication still use the timeout
passed to `connect`.

ESL matches ordinary replies in order. A timeout or write failure closes that
connection and fails its pending requests so that a late reply cannot be
assigned to another command. Synchronous calls report the failure through
Guava's unchecked wrapper. Asynchronous calls complete exceptionally. The
library does not replay commands. A timed-out operation may have run on the
server, so check its outcome before retrying.


Example
------------------------------------------------------------------------------

```java
package com.ecovate.freeswitch.lb;

import com.google.common.base.Throwables;
import org.freeswitch.esl.client.inbound.Client;
import org.freeswitch.esl.client.inbound.IEslEventListener;
import org.freeswitch.esl.client.internal.IModEslApi.EventFormat;
import org.freeswitch.esl.client.outbound.Context;
import org.freeswitch.esl.client.outbound.IClientHandler;
import org.freeswitch.esl.client.outbound.IClientHandlerFactory;
import org.freeswitch.esl.client.outbound.SocketClient;
import org.freeswitch.esl.client.transport.event.EslEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;

public class FreeSwitchEventListener {

  private static Logger logger = LoggerFactory.getLogger(FreeSwitchEventListener.class);

  public static void main(String[] args) {
    try {

      final Client inboudClient = new Client();
      inboudClient.connect(new InetSocketAddress("localhost", 8021), "ClueCon", 10);
      inboudClient.addEventListener(new IEslEventListener() {
        @Override
        public void onEslEvent(EslEvent eslEvent) {

        }
      });
      inboudClient.setEventSubscriptions(EventFormat.PLAIN, "all");

      final SocketClient outboundServer = new SocketClient(
        new InetSocketAddress("localhost", 8084),
        new IClientHandlerFactory() {
          @Override
          public IClientHandler createClientHandler() {
            return new IClientHandler() {
              @Override
              public void handleEslEvent(Context context, EslEvent eslEvent) {
              }

              @Override
              public void onConnect(Context context, EslEvent eslEvent) {
              }
            };
          }
        });


    } catch (Throwable t) {
      Throwables.propagate(t);
    }
  }

}
```

Authors
------------------------------------------------------------------------------

- [Dan Cunningham](mailto:dan.cunningham@readytalk.com)
- [Dave Rusek](mailto:dave.rusek@readytalk.com)
- [David Varnes](mailto:david.varnes@gmail.com) (original author)
- [Tobias Bieniek](https://github.com/Turbo87)

License
------------------------------------------------------------------------------

**esl-client** is licensed under the [Apache License, version 2](LICENSE).

