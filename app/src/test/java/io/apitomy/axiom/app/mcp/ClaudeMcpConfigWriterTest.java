package io.apitomy.axiom.app.mcp;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Tests for the Claude Code / Copilot {@code mcpServers} JSON format.
 */
class ClaudeMcpConfigWriterTest {

    private final ObjectMapper mapper = new JsonMapper();

    @Test
    void writesStdioAndHttpServersWithEscaping() throws Exception {
        Map<String, McpServerDefinition> servers = new LinkedHashMap<>();
        servers.put("gh", McpServerDefinition.stdio("npx", List.of("a \"quoted\" arg"), Map.of("K", "v\\x")));
        servers.put("remote", McpServerDefinition.http("https://x.io/mcp"));

        JsonNode root = mapper.readTree(ClaudeMcpConfigWriter.toJson(mapper, servers));

        JsonNode gh = root.path("mcpServers").path("gh");
        assertEquals("npx", gh.path("command").asString());
        assertEquals("a \"quoted\" arg", gh.path("args").get(0).asString());
        assertEquals("v\\x", gh.path("env").path("K").asString());
        JsonNode remote = root.path("mcpServers").path("remote");
        assertEquals("http", remote.path("type").asString());
        assertEquals("https://x.io/mcp", remote.path("url").asString());
        assertFalse(remote.has("command"));
    }

    @Test
    void emptyServerMapProducesNull() {
        assertNull(ClaudeMcpConfigWriter.toJson(mapper, Map.of()));
    }
    @Test
    void writesSseTypeAndHeaders() throws Exception {
        Map<String, McpServerDefinition> servers = Map.of("r",
                McpServerDefinition.remote("sse", "https://x.io/sse", Map.of("Authorization", "Bearer t"), null));
        JsonNode r = mapper.readTree(ClaudeMcpConfigWriter.toJson(mapper, servers)).path("mcpServers").path("r");
        assertEquals("sse", r.path("type").asString());
        assertEquals("Bearer t", r.path("headers").path("Authorization").asString());
    }
}
