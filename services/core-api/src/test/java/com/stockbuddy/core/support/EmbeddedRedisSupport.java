package com.stockbuddy.core.support;

import redis.embedded.RedisServer;

import java.io.IOException;
import java.net.ServerSocket;

/**
 * Starts exactly one embedded Redis for the whole test JVM.
 */
public final class EmbeddedRedisSupport {

    public static final String PASSWORD = "test_redis_pwd";

    private static volatile Integer port;
    private static RedisServer server;

    private EmbeddedRedisSupport() {
    }

    public static synchronized int ensureStarted() {
        if (port != null) {
            return port;
        }
        try {
            int freePort = findFreePort();
            server = RedisServer.newRedisServer()
                    .port(freePort)
                    .setting("requirepass " + PASSWORD)
                    .setting("maxmemory-policy noeviction")
                    .build();
            server.start();
            port = freePort;
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    if (server != null && server.isActive()) {
                        server.stop();
                    }
                } catch (IOException ignored) {
                    // JVM is shutting down
                }
            }));
            return port;
        } catch (IOException ex) {
            throw new IllegalStateException("Unable to start embedded Redis for tests", ex);
        }
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
