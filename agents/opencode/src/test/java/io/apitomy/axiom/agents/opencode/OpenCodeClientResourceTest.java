package io.apitomy.axiom.agents.opencode;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests that {@link OpenCodeClient} releases the per-request HTTP clients it creates.
 */
class OpenCodeClientResourceTest {

    private static long selectorThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().contains("SelectorManager"))
                .count();
    }

    @Test
    void perRequestClientsAreClosed() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/session", exchange -> {
            byte[] bytes = "{\"id\":\"s1\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();
        try {
            OpenCodeClient client = new OpenCodeClient("127.0.0.1", server.getAddress().getPort());
            long before = selectorThreads();
            for (int i = 0; i < 20; i++) {
                assertEquals("s1", client.createSession("t", 5));
            }
            long deadline = System.currentTimeMillis() + 5000;
            while (selectorThreads() > before && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertTrue(selectorThreads() <= before,
                    "selector threads leaked: " + (selectorThreads() - before));
        } finally {
            server.stop(0);
        }
    }
}
