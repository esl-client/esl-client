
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
connection. `close()` sends `exit` and closes the socket locally even if the
reply fails. `terminate()` also cancels a connection attempt or an in-progress
`close()` without waiting for a reply. Concurrent calls to `connect()` and
attempts to connect during `close()` are rejected.

Each inbound connection owns its I/O group and, by default, a single
non-daemon callback thread. The outbound `SocketClient` owns its groups and
shares a default non-daemon callback thread across accepted connections.
Use `stopAsync().awaitTerminated()` to wait for service shutdown.

Event callbacks run in order per connection. On disconnect, accepted events
drain before `onDisconnected()` and the library shuts down its own executors.
An inbound attempt that never authenticated has no disconnect callback.
A new connection can run while the previous connection's callbacks finish.
Callbacks should return promptly because shutdown does not interrupt them.

To supply your own executor, call `setCallbackExecutor(executor)` before
`connect()` or before starting the outbound service. Keep it available until
callbacks finish. The caller is responsible for shutting it down.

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

