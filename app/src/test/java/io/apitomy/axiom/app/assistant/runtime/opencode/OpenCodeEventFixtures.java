package io.apitomy.axiom.app.assistant.runtime.opencode;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.core.JacksonException;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Loads OpenCode SSE event streams captured from a real {@code opencode serve}.
 */
final class OpenCodeEventFixtures {

    private static final ObjectMapper MAPPER = new JsonMapper();

    private OpenCodeEventFixtures() {
    }

    static List<JsonNode> load(String fileName) {
        String resource = "/opencode/events/" + fileName;
        try (InputStream in = OpenCodeEventFixtures.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalArgumentException("Missing fixture " + resource);
            }
            List<JsonNode> events = new ArrayList<>();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isBlank()) {
                    events.add(MAPPER.readTree(line));
                }
            }
            return events;
        } catch (JacksonException | IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static JsonNode first(List<JsonNode> events, Predicate<JsonNode> predicate) {
        return events.stream().filter(predicate).findFirst()
                .orElseThrow(() -> new AssertionError("No fixture event matches predicate"));
    }

    static boolean isSessionScoped(JsonNode event) {
        JsonNode properties = event.path("properties");
        return !properties.path("sessionID").asString("").isEmpty()
                || !properties.path("part").path("sessionID").asString("").isEmpty()
                || !properties.path("info").path("sessionID").asString("").isEmpty();
    }

    static Predicate<JsonNode> toolPart(String tool, String status) {
        return event -> "message.part.updated".equals(event.path("type").asString())
                && "tool".equals(event.path("properties").path("part").path("type").asString())
                && tool.equals(event.path("properties").path("part").path("tool").asString())
                && status.equals(event.path("properties").path("part").path("state").path("status").asString());
    }

    static Predicate<JsonNode> partOfType(String partType) {
        return event -> "message.part.updated".equals(event.path("type").asString())
                && partType.equals(event.path("properties").path("part").path("type").asString());
    }
}
