package io.apitomy.axiom.app.assistant.runtime.opencode;

import tools.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

class OpenCodeSessionPermissionsTest {

    @Test
    void emptyOrNullAllowedToolsProduceNoPermissionBlock() {
        assertNull(OpenCodeSessionPermissions.fromAllowedTools(null));
        assertNull(OpenCodeSessionPermissions.fromAllowedTools(List.of()));
        assertNull(OpenCodeSessionPermissions.fromAllowedTools(List.of(" ")));
    }

    @Test
    void configAssistantToolsMapToAllowRulesWithAskDefault() {
        JsonNode permission = OpenCodeSessionPermissions.fromAllowedTools(List.of(
                "Read(*)", "Write(*)", "Edit(*)", "Bash(ls *)", "Bash(cat *)",
                "mcp__axiom__axiom_list_tools"));

        assertEquals("*", permission.propertyNames().iterator().next());
        assertEquals("ask", permission.path("*").asString());
        assertEquals("allow", permission.path("read").asString());
        assertEquals("allow", permission.path("edit").asString());
        assertEquals("ask", permission.path("bash").path("*").asString());
        assertEquals("allow", permission.path("bash").path("ls *").asString());
        assertEquals("allow", permission.path("bash").path("cat *").asString());
        assertEquals("allow", permission.path("axiom_axiom_list_tools").asString());
    }

    @Test
    void unrestrictedBashWinsOverPatterns() {
        JsonNode permission = OpenCodeSessionPermissions.fromAllowedTools(
                List.of("Bash(ls *)", "Bash(*)", "Bash(cat *)"));

        assertEquals("allow", permission.path("bash").asString());
    }

    @Test
    void bareNamesAndWebToolsMap() {
        JsonNode permission = OpenCodeSessionPermissions.fromAllowedTools(
                List.of("Read", "Glob", "Grep", "WebFetch(*)", "WebSearch(*)", "Task"));

        assertEquals("allow", permission.path("read").asString());
        assertEquals("allow", permission.path("glob").asString());
        assertEquals("allow", permission.path("grep").asString());
        assertEquals("allow", permission.path("webfetch").asString());
        assertEquals("allow", permission.path("websearch").asString());
        assertEquals("allow", permission.path("task").asString());
    }

    @Test
    void wholeMcpServerMapsToWildcardKey() {
        JsonNode permission = OpenCodeSessionPermissions.fromAllowedTools(
                List.of("mcp__github", "mcp__jira__*"));

        assertEquals("allow", permission.path("github_*").asString());
        assertEquals("allow", permission.path("jira_*").asString());
    }

    @Test
    void readWithPathPatternUsesObjectSyntax() {
        JsonNode permission = OpenCodeSessionPermissions.fromAllowedTools(List.of("Read(src/**)"));

        assertEquals("ask", permission.path("read").path("*").asString());
        assertEquals("allow", permission.path("read").path("src/**").asString());
    }

    @Test
    void unknownToolsAreSkipped() {
        JsonNode permission = OpenCodeSessionPermissions.fromAllowedTools(
                List.of("StructuredOutput", "Read(*)"));

        assertFalse(permission.has("structuredoutput"));
        assertFalse(permission.has("StructuredOutput"));
        assertEquals("allow", permission.path("read").asString());
    }

    @Test
    void onlyUnknownToolsFailClosedToAsk() {
        JsonNode permission = OpenCodeSessionPermissions.fromAllowedTools(List.of("StructuredOutput"));

        assertEquals(1, permission.size());
        assertEquals("ask", permission.path("*").asString());
    }

    @Test
    void bareMcpPrefixIsSkipped() {
        JsonNode permission = OpenCodeSessionPermissions.fromAllowedTools(List.of("mcp__", "Read"));

        assertEquals(2, permission.size());
        assertFalse(permission.has("_*"));
        assertEquals("allow", permission.path("read").asString());
    }

    @Test
    void emptyParenthesesAllowWholeTool() {
        JsonNode permission = OpenCodeSessionPermissions.fromAllowedTools(List.of("Read()"));

        assertEquals("allow", permission.path("read").asString());
    }

    @Test
    void mcpServerNameWithUnderscoreMapsToolKey() {
        JsonNode permission = OpenCodeSessionPermissions.fromAllowedTools(List.of("mcp__my_srv__tool"));

        assertEquals("allow", permission.path("my_srv_tool").asString());
    }
}
