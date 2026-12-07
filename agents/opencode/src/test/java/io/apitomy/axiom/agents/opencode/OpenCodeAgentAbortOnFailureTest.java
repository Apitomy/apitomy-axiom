package io.apitomy.axiom.agents.opencode;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.apitomy.axiom.agents.spi.AgentRequest;
import io.apitomy.axiom.agents.spi.AgentResult;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Tests that {@link OpenCodeAgent} aborts the OpenCode session when sending the prompt fails.
 */
class OpenCodeAgentAbortOnFailureTest {

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Test
    void abortsSessionWhenPromptFails() throws Exception {
        AtomicInteger aborts = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/session")) {
                respond(exchange, 200, "{\"id\":\"s1\"}");
            } else if (path.equals("/session/s1/abort")) {
                aborts.incrementAndGet();
                respond(exchange, 200, "true");
            } else {
                respond(exchange, 500, "{\"name\":\"Boom\",\"data\":{\"message\":\"fail\"}}");
            }
        });
        server.start();
        try {
            OpenCodeClient client = new OpenCodeClient("127.0.0.1", server.getAddress().getPort());
            OpenCodeAgent agent = new OpenCodeAgent() {
                @Override
                OpenCodeClient getOrStartServer() {
                    return client;
                }
            };
            agent.defaultModel = Optional.empty();
            agent.defaultTimeoutSeconds = 5;

            AgentResult result = agent.execute(AgentRequest.builder().prompt("hi").build()).get();

            assertFalse(result.success());
            assertEquals(1, aborts.get());
        } finally {
            server.stop(0);
        }
    }
}
