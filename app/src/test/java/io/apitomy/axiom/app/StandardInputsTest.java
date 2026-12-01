package io.apitomy.axiom.app;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import io.apitomy.axiom.core.entities.StreamEventEntity;
import io.apitomy.axiom.core.entities.SubjectEntity;
import io.apitomy.flow.model.Workflow;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Unit tests for the standard workflow inputs registry. */
class StandardInputsTest {

    private static final ObjectMapper MAPPER = new JsonMapper();

    private static Workflow workflow(String startInputsJson) throws Exception {
        return MAPPER.readValue("""
            {"id": "w", "name": "W",
             "nodes": [
               {"id": "s", "type": "start", "name": "Start", "config": {"inputs": %s}, "position": {"x": 0, "y": 0}},
               {"id": "e", "type": "end", "name": "End", "config": {}, "position": {"x": 0, "y": 100}}],
             "edges": [{"id": "x", "source": "s", "target": "e", "priority": 0, "isDefault": false}]}
            """.formatted(startInputsJson), Workflow.class);
    }

    private static SubjectEntity subject() {
        SubjectEntity s = new SubjectEntity();
        s.id = 7L;
        s.name = "PR 12";
        s.type = "pull-request";
        s.ref = "https://github.com/o/r/pull/12";
        s.refSource = "github";
        s.repository = " ";
        return s;
    }

    @Test
    void registryListsSubjectAndEvent() {
        assertEquals(List.of("subject", "event"), StandardInputs.ALL.stream().map(StandardInputs.StandardInput::name).toList());
        assertEquals("object", StandardInputs.find("subject").orElseThrow().type());
        assertTrue(StandardInputs.find("ref").isEmpty());
    }

    @Test
    void subjectValueHasExactlyTheSixFieldsWithBlankAsNull() {
        Map<String, Object> value = StandardInputs.subjectValue(subject());
        assertEquals(List.of("id", "name", "type", "ref", "refSource", "repository"), List.copyOf(value.keySet()));
        assertEquals(7L, value.get("id"));
        assertEquals("PR 12", value.get("name"));
        assertNull(value.get("repository"));
    }

    @Test
    void eventValueIsTheEnvelope() {
        StreamEventEntity e = new StreamEventEntity();
        e.id = UUID.randomUUID();
        e.type = "issue.created";
        e.source = "github";
        e.eventSourceId = "gh";
        e.ref = "r";
        e.timestamp = Instant.parse("2026-10-15T00:00:00Z");
        e.payload = "{\"a\": 1}";
        ObjectNode node = StandardInputs.eventValue(e, MAPPER);
        assertEquals("issue.created", node.path("type").asString());
        assertEquals(1, node.path("payload").path("a").asInt());
        assertFalse(node.has("actor"));
    }

    @Test
    void resolvesOnlyDeclaredInputs() throws Exception {
        JsonNode event = MAPPER.readTree("{\"type\": \"t\"}");
        StandardInputs.Resolution r = StandardInputs.resolve(
                workflow("[{\"name\": \"subject\", \"type\": \"object\", \"required\": true}]"), subject(),
                () -> event);
        assertEquals(List.of("subject"), List.copyOf(r.context().keySet()));
        assertTrue(r.missingRequired().isEmpty());
    }

    @Test
    void optionalUnavailableEventIsAbsentAndRequiredIsReported() throws Exception {
        StandardInputs.Resolution optional = StandardInputs.resolve(
                workflow("[{\"name\": \"event\", \"type\": \"object\", \"required\": false}]"), subject(), null);
        assertFalse(optional.context().containsKey("event"));
        assertTrue(optional.missingRequired().isEmpty());

        StandardInputs.Resolution required = StandardInputs.resolve(
                workflow("[{\"name\": \"event\", \"type\": \"object\", \"required\": true}]"), subject(), null);
        assertEquals(List.of("event"), required.missingRequired());
    }

    @Test
    void noDeclaredInputsGivesEmptyContext() throws Exception {
        JsonNode event = MAPPER.readTree("{}");
        assertTrue(StandardInputs.resolve(workflow("[]"), subject(), () -> event).context().isEmpty());
    }

    @Test
    void eventSupplierIsNotCalledWhenEventIsNotDeclared() throws Exception {
        StandardInputs.Resolution r = StandardInputs.resolve(
                workflow("[{\"name\": \"subject\", \"type\": \"object\", \"required\": true}]"), subject(),
                () -> {
                    throw new AssertionError("event supplier must not be called");
                });
        assertEquals(List.of("subject"), List.copyOf(r.context().keySet()));
    }

    @Test
    void eventValueRejectsInvalidPayloadJsonNamingTheEvent() {
        StreamEventEntity e = new StreamEventEntity();
        e.id = UUID.randomUUID();
        e.type = "issue.created";
        e.payload = "{not json";
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> StandardInputs.eventValue(e, MAPPER));
        assertTrue(ex.getMessage().contains(e.id.toString()), ex.getMessage());
    }
}
