package io.apitomy.axiom.app.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.apitomy.axiom.app.assistant.AssistantEventParser.SseEvent;
import io.apitomy.axiom.app.assistant.runtime.InteractiveSessionDriver;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AssistantSessionDriverDelegationTest {

    @Test
    void sessionDelegatesRuntimeCallsToDriver() throws Exception {
        RecordingDriver driver = new RecordingDriver();
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "claude-code", null, null, driver);

        session.start();
        session.sendMessage("hello");
        JsonNode toolInput = JsonNodeFactory.instance.objectNode().put("field", "value");
        session.respondToPermission("p1", true, toolInput);
        boolean alive = session.isAlive();
        AssistantSession.Status status = session.getStatus();
        String errorMessage = session.getErrorMessage();
        session.interrupt();
        session.destroy();

        assertEquals(1, driver.startCalls);
        assertEquals("hello", driver.lastMessage);
        assertEquals("p1", driver.lastPermissionId);
        assertTrue(driver.lastPermissionAllow);
        assertSame(toolInput, driver.lastPermissionToolInput);
        assertTrue(alive);
        assertEquals(AssistantSession.Status.ERROR, status);
        assertEquals("driver-error", errorMessage);
        assertEquals(1, driver.interruptCalls);
        assertEquals(1, driver.destroyCalls);
    }

    @Test
    void alwaysAllowIsDelegatedAndRecorded() throws Exception {
        RecordingDriver driver = new RecordingDriver();
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "opencode", null, null, driver);
        session.start();

        session.respondToPermission("p1", true, true, null);

        assertTrue(driver.lastPermissionAllow);
        assertEquals(Boolean.TRUE, driver.lastPermissionAlways);
        SseEvent resolved = session.getEventHistory().stream()
                .filter(e -> "permission_resolved".equals(e.type())).reduce((a, b) -> b).orElseThrow();
        assertTrue(resolved.data().path("always").asBoolean());
    }

    @Test
    void alwaysIsIgnoredWhenDenying() throws Exception {
        RecordingDriver driver = new RecordingDriver();
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "opencode", null, null, driver);
        session.start();

        session.respondToPermission("p1", false, true, null);

        assertEquals(Boolean.FALSE, driver.lastPermissionAlways);
        SseEvent resolved = session.getEventHistory().stream()
                .filter(e -> "permission_resolved".equals(e.type())).reduce((a, b) -> b).orElseThrow();
        assertTrue(resolved.data().path("always").isMissingNode());
    }

    @Test
    void allowAllMarksRecordedPermissionRequestAsAutoApproved() throws Exception {
        RecordingDriver driver = new RecordingDriver();
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "claude-code", null, null, driver);
        session.start();
        session.setAllowAll(true);

        ObjectNode data = JsonNodeFactory.instance.objectNode()
                .put("requestId", "p1").put("toolName", "Bash");
        session.handlePermissionEvent(new SseEvent("permission_request", data));

        SseEvent request = session.getEventHistory().stream()
                .filter(e -> "permission_request".equals(e.type())).findFirst().orElseThrow();
        assertTrue(request.data().path("autoApproved").asBoolean());
        assertEquals("p1", driver.lastPermissionId);
    }

    @Test
    void permissionRequestNeedingUserIsNotMarkedAutoApproved() throws Exception {
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "claude-code", null, null, new RecordingDriver());
        session.start();
        session.setAllowAll(true);

        ObjectNode data = JsonNodeFactory.instance.objectNode()
                .put("requestId", "q1").put("toolName", "AskUserQuestion");
        session.handlePermissionEvent(new SseEvent("permission_request", data));

        SseEvent request = session.getEventHistory().stream()
                .filter(e -> "permission_request".equals(e.type())).findFirst().orElseThrow();
        assertTrue(request.data().path("autoApproved").isMissingNode());
    }

    @Test
    void sendMessageRecordsDisplayTextButSendsAgentText() throws Exception {
        RecordingDriver driver = new RecordingDriver();
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "opencode", null, null, driver);
        session.start();

        session.sendMessage("hello", "[context]\n\nhello");

        assertEquals("[context]\n\nhello", driver.lastMessage);
        List<SseEvent> userMessages = session.getEventHistory().stream()
                .filter(e -> "user_message".equals(e.type())).toList();
        assertEquals(1, userMessages.size());
        assertEquals("hello", userMessages.get(0).data().path("content").asText());
    }

    @Test
    void failedDeliveryRecordsMessageNotDeliveredAfterUserMessage() throws Exception {
        RecordingDriver driver = new RecordingDriver();
        driver.sendFailure = new IOException("connection refused");
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "opencode", null, null, driver);
        session.start();

        IOException thrown = assertThrows(IOException.class, () -> session.sendMessage("hello"));

        assertSame(driver.sendFailure, thrown);
        List<SseEvent> history = session.getEventHistory();
        SseEvent userMessage = history.get(history.size() - 2);
        SseEvent error = history.get(history.size() - 1);
        assertEquals("user_message", userMessage.type());
        assertEquals("hello", userMessage.data().path("content").asText());
        assertEquals("session_error", error.type());
        assertEquals("MessageNotDelivered", error.data().path("name").asText());
        assertEquals("Message was not delivered: connection refused", error.data().path("message").asText());
    }

    @Test
    void failedDeliveryWithoutMessageUsesExceptionType() throws Exception {
        RecordingDriver driver = new RecordingDriver();
        driver.sendFailure = new IllegalStateException();
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "opencode", null, null, driver);
        session.start();

        assertThrows(IllegalStateException.class, () -> session.sendMessage("hello"));

        List<SseEvent> history = session.getEventHistory();
        assertEquals("Message was not delivered: IllegalStateException",
                history.get(history.size() - 1).data().path("message").asText());
    }

    @Test
    void sessionCostUsesCumulativeTurnCostAndSumsTokens() throws Exception {
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "claude-code", null, null, new RecordingDriver());
        session.start();

        session.handleDriverEvent(turnComplete(0.0293125, 10, 198, 4511));
        session.handleDriverEvent(turnComplete(0.03579, 22660, 44, 1419));
        session.handleDriverEvent(turnComplete(0.0, 0, 0, 0));

        assertEquals(0.03579, session.getTotalCostUsd(), 1e-9);
        assertEquals(22670, session.getTotalInputTokens());
        assertEquals(242, session.getTotalOutputTokens());
        assertEquals(5930, session.getTotalDurationMs());
        assertEquals(3, session.getTurnCount());
    }

    @Test
    void sessionCostCarriesAcrossConversationReset() throws Exception {
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "claude-code", null, null, new RecordingDriver());
        session.start();

        session.handleDriverEvent(turnComplete(0.0291675, 10, 20, 100));
        session.handleDriverEvent(new SseEvent("conversation_reset", JsonNodeFactory.instance.objectNode()));
        session.handleDriverEvent(turnComplete(0.0, 0, 0, 0));
        session.handleDriverEvent(turnComplete(0.0133689, 5, 6, 50));

        assertEquals(0.0291675 + 0.0133689, session.getTotalCostUsd(), 1e-9);
    }

    @Test
    void turnCompleteEventsCarrySessionCostAcrossConversationReset() throws Exception {
        AssistantSession session = new AssistantSession(
                "test", "general-assistant", Path.of("/tmp/s"), Path.of("/tmp/w"),
                List.of(), Map.of(), "claude-code", null, null, new RecordingDriver());
        session.start();
        List<SseEvent> seen = new java.util.ArrayList<>();
        session.addListener(e -> {
            if ("turn_complete".equals(e.type())) {
                seen.add(e);
            }
        });

        session.handleDriverEvent(turnComplete(0.0291675, 10, 20, 100));
        session.handleDriverEvent(new SseEvent("conversation_reset", JsonNodeFactory.instance.objectNode()));
        session.handleDriverEvent(turnComplete(0.0, 0, 0, 0));
        session.handleDriverEvent(turnComplete(0.0133689, 5, 6, 50));

        assertEquals(3, seen.size());
        assertEquals(0.0291675, seen.get(0).data().path("sessionCostUsd").asDouble(-1), 1e-9);
        assertEquals(0.0291675, seen.get(0).data().path("costUsd").asDouble(-1), 1e-9);
        assertEquals(0.0291675 + 0.0133689, seen.get(2).data().path("sessionCostUsd").asDouble(-1), 1e-9);
        assertEquals(0.0133689, seen.get(2).data().path("costUsd").asDouble(-1), 1e-9);

        List<SseEvent> history = session.getEventHistory();
        SseEvent lastTurn = history.stream().filter(e -> "turn_complete".equals(e.type()))
                .reduce((a, b) -> b).orElseThrow();
        assertEquals(0.0291675 + 0.0133689, lastTurn.data().path("sessionCostUsd").asDouble(-1), 1e-9);
        assertEquals(0.0133689, lastTurn.data().path("costUsd").asDouble(-1), 1e-9);
    }

    private static SseEvent turnComplete(double cost, long in, long out, long durationMs) {
        ObjectNode data = JsonNodeFactory.instance.objectNode();
        data.put("costUsd", cost);
        data.put("inputTokens", in);
        data.put("outputTokens", out);
        data.put("durationMs", durationMs);
        return new SseEvent("turn_complete", data);
    }

    static class RecordingDriver implements InteractiveSessionDriver {
        int startCalls;
        int interruptCalls;
        int destroyCalls;
        String lastMessage;
        String lastPermissionId;
        boolean lastPermissionAllow;
        Boolean lastPermissionAlways;
        JsonNode lastPermissionToolInput;
        Exception sendFailure;

        @Override
        public void start() {
            startCalls++;
        }

        @Override
        public void sendUserMessage(String message) throws IOException {
            lastMessage = message;
            if (sendFailure instanceof IOException ioException) {
                throw ioException;
            }
            if (sendFailure instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
        }

        @Override
        public void respondToPermission(String permissionId, boolean allow, JsonNode toolInput) {
            lastPermissionId = permissionId;
            lastPermissionAllow = allow;
            lastPermissionToolInput = toolInput;
        }

        @Override
        public void respondToPermission(String permissionId, boolean allow, boolean always,
                                        JsonNode toolInput) {
            respondToPermission(permissionId, allow, toolInput);
            lastPermissionAlways = always;
        }

        @Override
        public void interrupt() {
            interruptCalls++;
        }

        @Override
        public void destroy() {
            destroyCalls++;
        }

        @Override
        public boolean isAlive() {
            return true;
        }

        @Override
        public AssistantSession.Status getStatus() {
            return AssistantSession.Status.ERROR;
        }

        @Override
        public String getErrorMessage() {
            return "driver-error";
        }
    }
}
