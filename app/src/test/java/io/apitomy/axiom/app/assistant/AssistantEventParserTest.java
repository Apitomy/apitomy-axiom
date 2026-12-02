package io.apitomy.axiom.app.assistant;

import tools.jackson.databind.JsonNode;
import io.apitomy.axiom.app.assistant.AssistantEventParser.SseEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link AssistantEventParser}. Verifies that Claude Code
 * NDJSON stream events are correctly parsed and normalised into typed
 * {@link SseEvent} records matching the claude-pilot POC conventions.
 */
class AssistantEventParserTest {

    private AssistantEventParser parser;

    @BeforeEach
    void setUp() {
        parser = new AssistantEventParser();
    }

    // ── System events ───────────────────────────────────────────────

    @Test
    void parseSystemInitEvent() {
        String line = """
                {"type":"system","subtype":"init","session_id":"sess-123","cwd":"/tmp","model":"sonnet"}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        SseEvent event = events.get(0);
        assertEquals("session_init", event.type());
        assertEquals("sess-123", event.data().path("sessionId").asString());
        assertEquals("sonnet", event.data().path("model").asString());
    }

    @Test
    void parseSystemNonInitIsIgnored() {
        String line = """
                {"type":"system","subtype":"other"}""";

        List<SseEvent> events = parser.parse(line);
        assertTrue(events.isEmpty());
    }

    // ── Assistant events ────────────────────────────────────────────

    @Test
    void parseAssistantTextMessage() {
        String line = """
                {"type":"assistant","message":{"content":[{"type":"text","text":"Hello, I can help."}]}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertEquals("assistant_text", events.get(0).type());
        assertEquals("Hello, I can help.", events.get(0).data().path("text").asString());
    }

    @Test
    void parseAssistantToolUseContent() {
        String line = """
                {"type":"assistant","message":{"content":[{"type":"tool_use","id":"tu-1","name":"Write","input":{"file_path":"tools/test.json"}}]}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertEquals("tool_use", events.get(0).type());
        assertEquals("Write", events.get(0).data().path("name").asString());
        assertEquals("tu-1", events.get(0).data().path("id").asString());
    }

    @Test
    void parseAssistantMultipleContentBlocks() {
        String line = """
                {"type":"assistant","message":{"content":[{"type":"text","text":"Let me write that."},{"type":"tool_use","id":"tu-2","name":"Write","input":{}}]}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(2, events.size());
        assertEquals("assistant_text", events.get(0).type());
        assertEquals("tool_use", events.get(1).type());
    }

    @Test
    void parseAssistantThinkingBlock() {
        String line = """
                {"type":"assistant","message":{"content":[{"type":"thinking","thinking":"reasoning..."}]}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertEquals("thinking", events.get(0).type());
    }

    @Test
    void parseAssistantNoContentArray() {
        String line = """
                {"type":"assistant","message":{}}""";

        List<SseEvent> events = parser.parse(line);
        assertTrue(events.isEmpty());
    }

    // ── User/tool result events ─────────────────────────────────────

    @Test
    void parseUserToolResult() {
        String line = """
                {"type":"user","tool_use_result":{"stdout":"file written","stderr":"","interrupted":false},"message":{"content":[{"type":"tool_result","tool_use_id":"tu-1"}]}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertEquals("tool_result", events.get(0).type());
        assertEquals("tu-1", events.get(0).data().path("toolUseId").asString());
        assertEquals("file written", events.get(0).data().path("stdout").asString());
    }

    @Test
    void parseUserToolResultSuccessHasIsErrorFalse() {
        String line = """
                {"type":"user","tool_use_result":{"stdout":"ok","stderr":"","interrupted":false},"message":{"content":[{"type":"tool_result","tool_use_id":"tu-1"}]}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertTrue(events.get(0).data().has("isError"));
        assertFalse(events.get(0).data().path("isError").asBoolean(true));
    }

    @Test
    void parseUserToolResultErrorWithStringResult() {
        String line = """
                {"type":"user","tool_use_result":"Error: File does not exist","message":{"content":[{"type":"tool_result","tool_use_id":"tu_1","is_error":true,"content":"File does not exist"}]}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertEquals("tool_result", events.get(0).type());
        assertEquals("tu_1", events.get(0).data().path("toolUseId").asString());
        assertTrue(events.get(0).data().path("isError").asBoolean(false));
        assertTrue(events.get(0).data().path("stderr").asString().contains("File does not exist"));
    }

    @Test
    void parseUserWithoutToolResultIsIgnored() {
        String line = """
                {"type":"user","message":{"content":[{"type":"text","text":"hello"}]}}""";

        List<SseEvent> events = parser.parse(line);
        assertTrue(events.isEmpty());
    }

    // ── Result events ───────────────────────────────────────────────

    @Test
    void parseResultEvent() {
        String line = """
                {"type":"result","subtype":"success","session_id":"s-1","total_cost_usd":0.05,"duration_ms":12000}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertEquals("turn_complete", events.get(0).type());
        assertTrue(events.get(0).data().path("success").asBoolean());
        assertEquals(0.05, events.get(0).data().path("costUsd").asDouble(), 0.001);
    }

    // ── Permission request events (sdk_control_request) ─────────────

    @Test
    void parseSdkControlRequest() {
        String line = """
                {"type":"sdk_control_request","request":{"subtype":"permission","request_id":"perm-1","tool_name":"Bash","tool_input":{"command":"ls"}}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertEquals("permission_request", events.get(0).type());
        assertEquals("perm-1", events.get(0).data().path("requestId").asString());
        assertEquals("Bash", events.get(0).data().path("toolName").asString());
    }

    @Test
    void parseSdkControlRequestFromSubagentIncludesSubagentToolUseId() {
        String line = """
                {"type":"sdk_control_request","parent_tool_use_id":"tu-agent-1",\
                "request":{"subtype":"permission","request_id":"perm-3",\
                "tool_name":"Bash","tool_input":{"command":"ls"}}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        SseEvent event = events.get(0);
        assertEquals("permission_request", event.type());
        assertEquals("perm-3", event.data().path("requestId").asString());
        assertEquals("tu-agent-1", event.data().path("subagentToolUseId").asString());
    }

    @Test
    void parseSdkControlRequestWithoutParentHasNoSubagentField() {
        String line = """
                {"type":"sdk_control_request","request":{"subtype":"permission",\
                "request_id":"perm-4","tool_name":"Bash","tool_input":{"command":"ls"}}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertTrue(events.get(0).data().path("subagentToolUseId").isMissingNode());
    }

    @Test
    void parseSdkControlRequestNonPermissionIsIgnored() {
        String line = """
                {"type":"sdk_control_request","request":{"subtype":"other"}}""";

        List<SseEvent> events = parser.parse(line);
        assertTrue(events.isEmpty());
    }

    // ── Permission request events (control_request) ─────────────────

    @Test
    void parseControlRequest() {
        String line = """
                {"type":"control_request","request_id":"perm-2","request":{"subtype":"can_use_tool","tool_name":"Write","description":"Write a file","input":{"file_path":"test.json"}}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertEquals("permission_request", events.get(0).type());
        assertEquals("perm-2", events.get(0).data().path("requestId").asString());
        assertEquals("Write", events.get(0).data().path("toolName").asString());
    }

    @Test
    void parseControlRequestFromSubagentIncludesSubagentToolUseId() {
        String line = """
                {"type":"control_request","request_id":"perm-5",\
                "parent_tool_use_id":"tu-agent-2",\
                "request":{"subtype":"can_use_tool","tool_name":"Write",\
                "description":"Write a file","input":{"file_path":"test.json"}}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        SseEvent event = events.get(0);
        assertEquals("permission_request", event.type());
        assertEquals("perm-5", event.data().path("requestId").asString());
        assertEquals("tu-agent-2", event.data().path("subagentToolUseId").asString());
    }

    @Test
    void parseControlRequestWithoutParentHasNoSubagentField() {
        String line = """
                {"type":"control_request","request_id":"perm-6",\
                "request":{"subtype":"can_use_tool","tool_name":"Write",\
                "description":"Write a file","input":{"file_path":"test.json"}}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertTrue(events.get(0).data().path("subagentToolUseId").isMissingNode());
    }

    @Test
    void parseControlRequestNonCanUseToolIsIgnored() {
        String line = """
                {"type":"control_request","request":{"subtype":"other"}}""";

        List<SseEvent> events = parser.parse(line);
        assertTrue(events.isEmpty());
    }

    // ── Conversation reset ────────────────────────────────────────

    @Test
    void parseConversationResetEvent() {
        String line = """
                {"type":"conversation_reset"}""";

        List<SseEvent> events = parser.parse(line);
        assertEquals(1, events.size());
        assertEquals("conversation_reset", events.get(0).type());
    }

    // ── Tool progress events ──────────────────────────────────────

    @Test
    void parseToolProgressEvent() {
        String line = """
                {"type":"tool_progress","tool_use_id":"tu-42","tool_name":"Bash","elapsed_time_seconds":5}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        SseEvent event = events.get(0);
        assertEquals("tool_progress", event.type());
        assertEquals("tu-42", event.data().path("toolUseId").asString());
        assertEquals("Bash", event.data().path("toolName").asString());
        assertEquals(5, event.data().path("elapsedSeconds").asInt());
    }

    @Test
    void parseToolProgressMissingFieldsIsIgnored() {
        String line = """
                {"type":"tool_progress","tool_use_id":"tu-42"}""";

        List<SseEvent> events = parser.parse(line);
        assertTrue(events.isEmpty());
    }

    // ── Subagent lifecycle events ─────────────────────────────────────

    @Test
    void parseSystemTaskStartedEvent() {
        String line = """
                {"type":"system","subtype":"task_started","task_id":"task-1",\
                "tool_use_id":"tu-agent-1","description":"Explore codebase",\
                "subagent_type":"Explore","task_type":"local_agent"}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        SseEvent event = events.get(0);
        assertEquals("subagent_started", event.type());
        assertEquals("tu-agent-1", event.data().path("toolUseId").asString());
        assertEquals("task-1", event.data().path("taskId").asString());
        assertEquals("Explore codebase", event.data().path("description").asString());
        assertEquals("Explore", event.data().path("subagentType").asString());
    }

    @Test
    void parseSystemTaskStartedNonAgentEmitsBackgroundTask() {
        String line = """
                {"type":"system","subtype":"task_started","task_id":"task-2",\
                "tool_use_id":"tu-bash-1","description":"Run build.sh",\
                "task_type":"background_tool"}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        SseEvent event = events.get(0);
        assertEquals("background_task_started", event.type());
        assertEquals("tu-bash-1", event.data().path("toolUseId").asString());
        assertEquals("task-2", event.data().path("taskId").asString());
        assertEquals("Run build.sh", event.data().path("description").asString());
    }

    @Test
    void parseSystemTaskStartedMissingTaskTypeEmitsBackgroundTask() {
        String line = """
                {"type":"system","subtype":"task_started","task_id":"task-3",\
                "tool_use_id":"tu-bash-2","description":"Start dev server"}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        SseEvent event = events.get(0);
        assertEquals("background_task_started", event.type());
        assertEquals("tu-bash-2", event.data().path("toolUseId").asString());
        assertEquals("Start dev server", event.data().path("description").asString());
    }

    @Test
    void parseSystemTaskProgressEvent() {
        String line = """
                {"type":"system","subtype":"task_progress","task_id":"task-1",\
                "tool_use_id":"tu-agent-1","description":"Reading src/Main.java",\
                "subagent_type":"Explore","last_tool_name":"Read",\
                "usage":{"total_tokens":15000,"tool_uses":5,"duration_ms":8000}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        SseEvent event = events.get(0);
        assertEquals("subagent_progress", event.type());
        assertEquals("tu-agent-1", event.data().path("toolUseId").asString());
        assertEquals("Reading src/Main.java", event.data().path("description").asString());
        assertEquals("Read", event.data().path("lastToolName").asString());
        assertEquals(5, event.data().path("toolCount").asInt());
        assertEquals(8000, event.data().path("durationMs").asLong());
    }

    @Test
    void parseSystemTaskUpdatedCompletedEvent() {
        String line = """
                {"type":"system","subtype":"task_updated","task_id":"task-1",\
                "patch":{"status":"completed","end_time":1700000000000}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        SseEvent event = events.get(0);
        assertEquals("subagent_status", event.type());
        assertEquals("task-1", event.data().path("taskId").asString());
        assertEquals("completed", event.data().path("status").asString());
    }

    @Test
    void parseSystemTaskUpdatedNoStatusIsIgnored() {
        String line = """
                {"type":"system","subtype":"task_updated","task_id":"task-1","patch":{}}""";

        List<SseEvent> events = parser.parse(line);
        assertTrue(events.isEmpty());
    }

    @Test
    void parseSystemTaskNotificationEvent() {
        String line = """
                {"type":"system","subtype":"task_notification","task_id":"task-1",\
                "tool_use_id":"tu-agent-1","status":"completed",\
                "summary":"Found 5 relevant files."}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        SseEvent event = events.get(0);
        assertEquals("subagent_completed", event.type());
        assertEquals("tu-agent-1", event.data().path("toolUseId").asString());
        assertEquals("completed", event.data().path("status").asString());
        assertEquals("Found 5 relevant files.", event.data().path("summary").asString());
    }

    // ── Subagent event suppression ────────────────────────────────────

    @Test
    void parseAssistantWithParentToolUseIdIsIgnored() {
        String line = """
                {"type":"assistant","parent_tool_use_id":"tu-agent-1",\
                "message":{"content":[{"type":"tool_use","id":"tu-sub-1",\
                "name":"Read","input":{"file_path":"src/Main.java"}}]}}""";

        List<SseEvent> events = parser.parse(line);
        assertTrue(events.isEmpty());
    }

    @Test
    void parseAssistantWithNullParentToolUseIdIsProcessed() {
        String line = """
                {"type":"assistant","parent_tool_use_id":null,\
                "message":{"content":[{"type":"text","text":"Hello"}]}}""";

        List<SseEvent> events = parser.parse(line);
        assertEquals(1, events.size());
        assertEquals("assistant_text", events.get(0).type());
    }

    @Test
    void parseUserWithParentToolUseIdIsIgnored() {
        String line = """
                {"type":"user","parent_tool_use_id":"tu-agent-1",\
                "message":{"content":[{"type":"tool_result",\
                "tool_use_id":"tu-sub-1","content":"result"}]}}""";

        List<SseEvent> events = parser.parse(line);
        assertTrue(events.isEmpty());
    }

    // ── Control responses ───────────────────────────────────────────

    @Test
    void parseControlResponseProducesNoEvents() {
        String line = """
                {"type":"control_response","response":{"subtype":"success","request_id":"int-1","response":{"still_queued":[]}}}""";

        assertTrue(parser.parse(line).isEmpty());
    }

    // ── Unknown types ───────────────────────────────────────────────

    @Test
    void parseUnknownTypeReturnsUnhandledEvent() {
        String line = """
                {"type":"something_else","data":"ignored"}""";

        List<SseEvent> events = parser.parse(line);
        assertEquals(1, events.size());
        assertEquals("unhandled_event", events.get(0).type());
        assertEquals("something_else", events.get(0).data().path("rawType").asString());

        String raw = events.get(0).data().path("raw").asString();
        assertFalse(raw.isEmpty(), "raw field should contain the full JSON payload");
        assertTrue(raw.contains("\"type\":\"something_else\""),
                "raw field should contain the original event type");
        assertTrue(raw.contains("\"data\":\"ignored\""),
                "raw field should contain the original event data");
    }

    // ── Edge cases ──────────────────────────────────────────────────

    @Test
    void parseNullReturnsEmpty() {
        assertTrue(parser.parse(null).isEmpty());
    }

    @Test
    void parseEmptyStringReturnsEmpty() {
        assertTrue(parser.parse("").isEmpty());
    }

    @Test
    void parseBlankStringReturnsEmpty() {
        assertTrue(parser.parse("   ").isEmpty());
    }

    @Test
    void parseMalformedJsonReturnsEmpty() {
        assertTrue(parser.parse("this is not json").isEmpty());
    }

    @Test
    void parsePartialJsonReturnsEmpty() {
        assertTrue(parser.parse("{\"type\":").isEmpty());
    }

    // ── toJson serialisation ────────────────────────────────────────

    @Test
    void toJsonProducesValidString() {
        String line = """
                {"type":"system","subtype":"init","session_id":"s-1","cwd":"/tmp","model":"m"}""";

        List<SseEvent> events = parser.parse(line);
        assertEquals(1, events.size());

        String json = events.get(0).toJson();
        assertNotNull(json);
        assertTrue(json.contains("\"sessionId\""));
    }

    // ── Todos and thinking text (#382) ──────────────────────────────

    @Test
    void todoWriteToolUseAlsoEmitsTodosEvent() {
        String line = """
                {"type":"assistant","message":{"content":[{"type":"tool_use","id":"tu1","name":"TodoWrite",\
                "input":{"todos":[{"content":"Write tests","status":"completed","activeForm":"Writing tests"},\
                {"content":"Implement","status":"in_progress","activeForm":"Implementing"}]}}]}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(List.of("tool_use", "todos"), events.stream().map(SseEvent::type).toList());
        assertEquals("TodoWrite", events.get(0).data().path("name").asString());
        JsonNode todos = events.get(1).data().path("todos");
        assertEquals(events.get(0).data().path("input").path("todos"), todos);
        assertEquals(2, todos.size());
        assertEquals("Implement", todos.get(1).path("content").asString());
        assertEquals("in_progress", todos.get(1).path("status").asString());
        assertEquals("Implementing", todos.get(1).path("activeForm").asString());
    }

    @Test
    void thinkingBlockCarriesText() {
        String line = """
                {"type":"assistant","message":{"content":[{"type":"thinking","thinking":"Let me check the file."}]}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertEquals("thinking", events.get(0).type());
        assertEquals("Let me check the file.", events.get(0).data().path("text").asString());
        assertFalse(events.get(0).data().has("id"));
    }

    @Test
    void emptyThinkingBlockHasNoText() {
        String line = """
                {"type":"assistant","message":{"content":[{"type":"thinking","thinking":""}]}}""";

        List<SseEvent> events = parser.parse(line);

        assertEquals(1, events.size());
        assertEquals("thinking", events.get(0).type());
        assertFalse(events.get(0).data().has("text"));
    }
}
