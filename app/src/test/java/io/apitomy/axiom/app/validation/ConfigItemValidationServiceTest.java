package io.apitomy.axiom.app.validation;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import io.apitomy.axiom.core.filters.SubscriptionFilterEvaluator;
import io.apitomy.axiom.core.services.SecretExpiry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Plain unit tests for {@link ConfigItemValidationService} (no Quarkus, no database).
 */
class ConfigItemValidationServiceTest {

    /** Matches the Quarkus ObjectMapper, which ignores unknown properties. */
    private final ObjectMapper mapper = new JsonMapper();
    private ConfigItemValidationService service;

    @BeforeEach
    void setUp() {
        service = new ConfigItemValidationService();
        service.objectMapper = mapper;
        service.filterEvaluator = new SubscriptionFilterEvaluator();
    }

    private JsonNode json(String s) throws Exception {
        return mapper.readTree(s);
    }

    private static ValidationContext secretsWithStatus(Map<String, SecretExpiry.Status> statuses) {
        return new ValidationContext(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(),
                statuses.keySet(), null, null, null, statuses);
    }

    @Test
    void referencingAnExpiredSecretIsAnError() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.TOOL, json("""
            {"name": "t", "description": "d", "parameters": [], "scriptTemplate": "echo hi",
             "environment": {"TOKEN": "${secret:OLD}"}}
            """), secretsWithStatus(Map.of("OLD", SecretExpiry.Status.EXPIRED)));
        List<ConfigProblem> expired = problems.stream().filter(p -> p.code().equals("EXPIRED_SECRET")).toList();
        assertEquals(1, expired.size(), problems.toString());
        assertTrue(expired.get(0).isError());
        assertEquals("environment.TOKEN", expired.get(0).path());
    }

    @Test
    void referencingAnExpiringSecretIsAWarning() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.TOOL, json("""
            {"name": "t", "description": "d", "parameters": [], "scriptTemplate": "echo hi",
             "environment": {"TOKEN": "${secret:SOON}"}}
            """), secretsWithStatus(Map.of("SOON", SecretExpiry.Status.EXPIRING)));
        List<ConfigProblem> expiring = problems.stream().filter(p -> p.code().equals("EXPIRING_SECRET")).toList();
        assertEquals(1, expiring.size(), problems.toString());
        assertFalse(expiring.get(0).isError());
    }

    @Test
    void referencingAValidSecretReportsNothingAboutExpiry() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.TOOL, json("""
            {"name": "t", "description": "d", "parameters": [], "scriptTemplate": "echo hi",
             "environment": {"TOKEN": "${secret:OK}"}}
            """), secretsWithStatus(Map.of("OK", SecretExpiry.Status.VALID)));
        assertTrue(problems.stream().noneMatch(p -> p.code().endsWith("_SECRET")
                && !p.code().equals("UNDECLARED_SECRET")), problems.toString());
    }

    private static ValidationContext names(Set<String> tools, Set<String> toolsets) {
        return new ValidationContext(tools, toolsets, Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), null);
    }

    private static ValidationContext secrets(String... names) {
        return new ValidationContext(Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(names),
                null);
    }

    @Test
    void toolUsingAnUndeclaredSecretWarnsThatItMustBeDeclaredByTheTool() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.TOOL, json("""
            {"name": "gh-comment", "description": "Comments on an issue", "parameters": [],
             "scriptTemplate": "curl -H \\"Authorization: token $GH_TOKEN\\" https://api.github.com"}
            """), secrets("GH_TOKEN"));
        List<ConfigProblem> warnings = problems.stream().filter(p -> p.code().equals("UNDECLARED_SECRET")).toList();
        assertEquals(1, warnings.size(), problems.toString());
        assertEquals("warning", warnings.get(0).severity());
        assertEquals("scriptTemplate", warnings.get(0).path());
        assertEquals("Uses the secret GH_TOKEN. Tools get no secrets automatically and don't inherit the "
                + "calling agent's environment: add GH_TOKEN=${secret:GH_TOKEN} to this tool's environment.",
                warnings.get(0).message());
    }

    @Test
    void toolDeclaringTheSecretItUsesHasNoWarning() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.TOOL, json("""
            {"name": "gh-comment", "description": "Comments on an issue", "parameters": [],
             "scriptTemplate": "curl -H \\"Authorization: token $GH_TOKEN\\" https://api.github.com",
             "environment": {"GH_TOKEN": "${secret:GH_TOKEN}"}}
            """), secrets("GH_TOKEN"));
        assertTrue(problems.stream().noneMatch(p -> p.code().equals("UNDECLARED_SECRET")), problems.toString());
    }

    @Test
    void toolReferencingAnUnknownSecretIsAnError() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.TOOL, json("""
            {"name": "t", "description": "d", "parameters": [], "scriptTemplate": "echo hi",
             "environment": {"TOKEN": "${secret:NOPE}"}}
            """), secrets("GH_TOKEN"));
        List<ConfigProblem> unknown = problems.stream().filter(p -> p.code().equals("UNKNOWN_SECRET")).toList();
        assertEquals(1, unknown.size(), problems.toString());
        assertTrue(unknown.get(0).isError());
        assertEquals("environment.TOKEN", unknown.get(0).path());
    }

    @Test
    void sessionTemplateReferencingAnUnknownSecretIsAnError() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.SESSION_TEMPLATE, json("""
            {"name": "t", "description": "d", "systemPrompt": "p", "templateId": "x", "allowedTools": ["Read"],
             "environment": {"TOKEN": "${secret:NOPE}", "OK": "${secret:GH_TOKEN}"}}
            """), secrets("GH_TOKEN"));
        List<ConfigProblem> unknown = problems.stream().filter(p -> p.code().equals("UNKNOWN_SECRET")).toList();
        assertEquals(1, unknown.size(), problems.toString());
        assertTrue(unknown.get(0).isError());
        assertEquals("environment.TOKEN", unknown.get(0).path());
    }

    @Test
    void githubEventSourceRequiresOwnerRepoEntries() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.EVENT_SOURCE, json("""
            {"id": "gh", "name": "GH", "sourceType": "github", "baseUrl": "https://api.github.com",
             "configuration": {"repositories": ["not-a-repo"]}}
            """), ValidationContext.unchecked());
        assertTrue(problems.stream().anyMatch(p -> p.isError()
                && p.path().equals("configuration.repositories[0]")));
    }

    @Test
    void githubEventSourceAcceptsApiAndRepositoryUrls() throws Exception {
        for (String url : List.of("https://api.github.com", "https://github.com/Apicurio/apicurio-registry",
                "https://github.ibm.com/", "https://github.example.com/api/v3")) {
            List<ConfigProblem> problems = service.validate(ConfigItemType.EVENT_SOURCE, json("""
                {"id": "gh", "name": "GH", "sourceType": "github", "baseUrl": "%s",
                 "configuration": {"repositories": ["o/r"]}}
                """.formatted(url)), ValidationContext.unchecked());
            assertFalse(ConfigItemValidationService.hasErrors(problems), url + ": " + problems);
        }
    }

    @Test
    void githubEventSourceRejectsUnresolvableBaseUrl() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.EVENT_SOURCE, json("""
            {"id": "gh", "name": "GH", "sourceType": "github", "baseUrl": "ftp://github.com",
             "configuration": {"repositories": ["o/r"]}}
            """), ValidationContext.unchecked());
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("INVALID_BASE_URL")
                && p.path().equals("baseUrl")), problems.toString());
    }

    @Test
    void validJiraEventSourcePasses() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.EVENT_SOURCE, json("""
            {"id": "jira-prod", "name": "Jira", "sourceType": "jira", "baseUrl": "https://x.atlassian.net",
             "configuration": {"projects": ["PROJ"]}}
            """), ValidationContext.unchecked());
        assertFalse(ConfigItemValidationService.hasErrors(problems), problems.toString());
    }

    @Test
    void actionTypeMayReferenceToolsetFromSameSession() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.ACTION_TYPE, json("""
            {"name": "triage", "executionMode": "agent", "promptTemplate": "Triage the issue",
             "allowedTools": ["@triage-tools"]}
            """), names(Set.of(), Set.of("triage-tools")));
        assertFalse(ConfigItemValidationService.hasErrors(problems), problems.toString());
    }

    @Test
    void actionTypeRejectsUnknownPromptPlaceholder() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.ACTION_TYPE, json("""
            {"name": "bad", "executionMode": "agent", "promptTemplate": "Subject {{subjectId}}"}
            """), ValidationContext.unchecked());
        assertTrue(ConfigItemValidationService.hasErrors(problems), problems.toString());
    }

    @Test
    void toolsetRejectsUnknownTool() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.TOOLSET, json("""
            {"name": "ts", "tools": ["mcp__axiom-tools__missing"]}
            """), names(Set.of("present"), Set.of()));
        assertTrue(problems.stream().anyMatch(p -> p.code().equals("UNKNOWN_TOOL") && p.path().equals("tools[0]")));
    }

    private static final String VALID_WORKFLOW = """
        {"name": "triage", "content": {
          "id": "triage", "name": "triage",
          "nodes": [
            {"id": "s", "type": "start", "name": "Start", "config": {}, "position": {"x": 0, "y": 0}},
            {"id": "a", "type": "action", "name": "Do", "config": {"actionType": "do-it"},
             "position": {"x": 200, "y": 0}},
            {"id": "e", "type": "end", "name": "End", "config": {}, "position": {"x": 400, "y": 0}}
          ],
          "edges": [
            {"id": "e1", "source": "s", "target": "a", "priority": 0, "isDefault": true},
            {"id": "e2", "source": "a", "target": "e", "priority": 0, "isDefault": true}
          ]}}
        """;

    private static ValidationContext actionTypes(String... names) {
        return new ValidationContext(Set.of(), Set.of(), Set.of(names), Set.of(), Set.of(), Set.of(), Set.of(), null);
    }

    @Test
    void validWorkflowPasses() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(VALID_WORKFLOW),
                actionTypes("do-it"));
        assertFalse(ConfigItemValidationService.hasErrors(problems), problems.toString());
    }

    @Test
    void uppercaseNodeTypeIsRejectedWithHint() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW,
                json(VALID_WORKFLOW.replace("\"type\": \"start\"", "\"type\": \"START\"")), actionTypes("do-it"));
        assertTrue(problems.stream().anyMatch(p -> p.code().equals("WORKFLOW_PARSE_ERROR")
                && p.message().contains("lowercase")), problems.toString());
    }

    @Test
    void sourceNodeIdEdgesAreRejected() throws Exception {
        String bad = VALID_WORKFLOW.replace("\"source\": \"s\", \"target\": \"a\"",
                "\"sourceNodeId\": \"s\", \"targetNodeId\": \"a\"");
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(bad), actionTypes("do-it"));
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("MISSING_EDGE_SOURCE")
                && p.path().equals("content.edges[0]")), problems.toString());
    }

    @Test
    void missingContentIdIsRejected() throws Exception {
        String bad = VALID_WORKFLOW.replace("\"id\": \"triage\", ", "");
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(bad), actionTypes("do-it"));
        assertTrue(ConfigItemValidationService.hasErrors(problems), problems.toString());
    }

    @Test
    void unknownActionTypeIsRejectedAtNodePath() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(VALID_WORKFLOW),
                actionTypes("other"));
        assertTrue(problems.stream().anyMatch(p -> p.code().equals("UNKNOWN_ACTION_TYPE")
                && p.path().startsWith("content.nodes[1]")), problems.toString());
    }

    @Test
    void unknownSdkFunctionIsRejected() throws Exception {
        String bad = VALID_WORKFLOW.replace("\"actionType\": \"do-it\"", "\"actionType\": \"sdk:nope\"");
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(bad), actionTypes("do-it"));
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("UNKNOWN_SDK_FUNCTION")
                && p.path().equals("content.nodes[1].config.actionType")), problems.toString());
    }

    @Test
    void missingActionTypeIsRejected() throws Exception {
        String bad = VALID_WORKFLOW.replace("{\"actionType\": \"do-it\"}", "{}");
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(bad), actionTypes("do-it"));
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("MISSING_ACTION_TYPE")
                && p.path().equals("content.nodes[1].config.actionType")), problems.toString());
    }

    @Test
    void requiredBuiltInStartInputIsRejected() throws Exception {
        String bad = VALID_WORKFLOW.replace("\"name\": \"Start\", \"config\": {}",
                "\"name\": \"Start\", \"config\": {\"inputs\": [{\"name\": \"repository\", \"required\": true}]}");
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(bad), actionTypes("do-it"));
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("INVALID_START_INPUT")
                && p.path().equals("content.nodes[0].config.inputs")), problems.toString());
    }

    @Test
    void requiredEventStartInputIsAccepted() throws Exception {
        String ok = VALID_WORKFLOW.replace("\"name\": \"Start\", \"config\": {}",
                "\"name\": \"Start\", \"config\": {\"inputs\": [{\"name\": \"event\", \"required\": true}]}");
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(ok), actionTypes("do-it"));
        assertTrue(problems.stream().noneMatch(p -> p.code().equals("INVALID_START_INPUT")), problems.toString());
    }

    @Test
    void unknownReceiveEventTypeIsWarning() throws Exception {
        String bad = VALID_WORKFLOW.replace(
                "\"type\": \"action\", \"name\": \"Do\", \"config\": {\"actionType\": \"do-it\"}",
                "\"type\": \"receive-event\", \"name\": \"Wait\", \"config\": {\"eventType\": \"issues\"}");
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(bad), actionTypes("do-it"));
        assertTrue(problems.stream().anyMatch(p -> !p.isError() && p.code().equals("UNKNOWN_EVENT_TYPE")
                && p.path().equals("content.nodes[1].config.eventType")
                && p.message().contains("issue.created")), problems.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"secret.expiring", "secret.expired"})
    void secretReceiveEventTypeIsRecognized(String eventType) throws Exception {
        String workflow = VALID_WORKFLOW.replace(
                "\"type\": \"action\", \"name\": \"Do\", \"config\": {\"actionType\": \"do-it\"}",
                "\"type\": \"receive-event\", \"name\": \"Wait\", \"config\": {\"eventType\": \""
                        + eventType + "\"}");
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(workflow),
                ValidationContext.unchecked());
        assertFalse(ConfigItemValidationService.hasErrors(problems), problems.toString());
        assertTrue(problems.stream().noneMatch(p -> p.code().equals("UNKNOWN_EVENT_TYPE")), problems.toString());
    }

    private static ValidationContext withInputs() {
        return new ValidationContext(Set.of(), Set.of(), Set.of("do-it"), Set.of(), Set.of(), Set.of(), Set.of(),
                Map.of("do-it", Map.of("ref", true, "note", false)));
    }

    private static String withNodeInputs(String inputs) {
        return VALID_WORKFLOW.replace("{\"actionType\": \"do-it\"}",
                "{\"actionType\": \"do-it\", \"inputs\": " + inputs + "}");
    }

    @Test
    void unmappedRequiredInputIsRejected() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW, json(withNodeInputs("{}")),
                withInputs());
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("UNMAPPED_REQUIRED_INPUT")
                && p.path().equals("content.nodes[1].config.inputs")
                && p.message().contains("'ref'")), problems.toString());
    }

    @Test
    void mappedRequiredInputPassesWithOptionalUnmapped() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW,
                json(withNodeInputs("{\"ref\": \"context.subject.ref\"}")), withInputs());
        assertFalse(ConfigItemValidationService.hasErrors(problems), problems.toString());
    }

    @Test
    void unknownInputMappingIsRejected() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW,
                json(withNodeInputs("{\"ref\": \"context.subject.ref\", \"bogus\": \"1\"}")), withInputs());
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("UNKNOWN_INPUT_MAPPING")
                && p.path().equals("content.nodes[1].config.inputs.bogus")), problems.toString());
    }

    @Test
    void blankRequiredInputMappingIsRejected() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW,
                json(withNodeInputs("{\"ref\": \"  \"}")), withInputs());
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("EMPTY_INPUT_MAPPING")
                && p.path().equals("content.nodes[1].config.inputs.ref")), problems.toString());
    }

    @Test
    void invalidElInputMappingIsRejected() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW,
                json(withNodeInputs("{\"ref\": \"context.subject.ref ==\"}")), withInputs());
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("INVALID_INPUT_EXPRESSION")
                && p.path().equals("content.nodes[1].config.inputs.ref")), problems.toString());
    }

    @Test
    void unknownContextKeyInRequiredMappingIsRejected() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW,
                json(withNodeInputs("{\"ref\": \"context.issueUrl\"}")), withInputs());
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("UNKNOWN_CONTEXT_KEY")
                && p.path().equals("content.nodes[1].config.inputs.ref")
                && p.message().contains("issueUrl")), problems.toString());
    }

    @Test
    void unknownContextKeyInOptionalMappingWarns() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW,
                json(withNodeInputs("{\"ref\": \"context.subject.ref\", \"note\": \"context.nothing\"}")), withInputs());
        assertFalse(ConfigItemValidationService.hasErrors(problems), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> !p.isError() && p.code().equals("UNKNOWN_CONTEXT_KEY")
                && p.path().equals("content.nodes[1].config.inputs.note")), problems.toString());
    }

    @Test
    void bareEventReferenceInMappingIsRejected() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW,
                json(withNodeInputs("{\"ref\": \"event.ref\"}")), withInputs());
        assertTrue(problems.stream().anyMatch(p -> p.isError() && p.code().equals("BARE_EVENT_REFERENCE")
                && p.message().contains("context.event")), problems.toString());
    }

    @Test
    void subscriptionMayReferenceWorkflowByName() throws Exception {
        ValidationContext ctx = new ValidationContext(Set.of(), Set.of(), Set.of(), Set.of("triage"),
                Set.of(), Set.of(), Set.of(), null);
        List<ConfigProblem> problems = service.validate(ConfigItemType.SUBSCRIPTION, json("""
            {"name": "s", "filterExpression": "event.type == 'issue.created'",
             "routing": [{"type": "create-workflow", "workflowDefinitionName": "triage"}]}
            """), ctx);
        assertFalse(ConfigItemValidationService.hasErrors(problems), problems.toString());
    }

    @Test
    void subscriptionWithUnknownWorkflowNameFails() throws Exception {
        ValidationContext ctx = new ValidationContext(Set.of(), Set.of(), Set.of(), Set.of("triage"),
                Set.of(), Set.of(), Set.of(), null);
        List<ConfigProblem> problems = service.validate(ConfigItemType.SUBSCRIPTION, json("""
            {"name": "s", "routing": [{"type": "create-workflow", "workflowDefinitionName": "nope"}]}
            """), ctx);
        assertTrue(problems.stream().anyMatch(p -> p.code().equals("UNKNOWN_WORKFLOW_DEFINITION")));
    }

    @Test
    void secretEventTypesInFilterAreRecognized() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.SUBSCRIPTION, json("""
            {"name": "Secret expiration", "filterExpression": "event.type == 'secret.expiring' || event.type == 'secret.expired'"}
            """), ValidationContext.unchecked());
        assertTrue(problems.isEmpty(), problems.toString());
    }

    @Test
    void unknownEventTypeInFilterWarns() throws Exception {
        List<ConfigProblem> problems = service.validate(ConfigItemType.SUBSCRIPTION, json("""
            {"name": "s", "filterExpression": "event.type == 'issues'"}
            """), ValidationContext.unchecked());
        assertTrue(problems.stream().anyMatch(p -> !p.isError() && p.code().equals("UNKNOWN_EVENT_TYPE")));
    }


    @Test
    void warnsWhenANodeOutputShadowsADeclaredInput() throws Exception {
        String content = """
            {"id": "w", "name": "W",
             "nodes": [
               {"id": "s", "type": "start", "name": "Start", "position": {"x": 0, "y": 0},
                "config": {"inputs": [{"name": "event", "type": "object", "required": true}]}},
               {"id": "r", "type": "receive-event", "name": "Await", "position": {"x": 0, "y": 100},
                "config": {"eventType": "issue.comment.created", "outputs": [{"contextKey": "event", "expression": "event"}]}},
               {"id": "h", "type": "human-task", "name": "Review", "position": {"x": 0, "y": 200},
                "config": {"outputs": [{"name": "subject", "type": "string"}]}},
               {"id": "e", "type": "end", "name": "End", "config": {}, "position": {"x": 0, "y": 300}}],
             "edges": [
               {"id": "x1", "source": "s", "target": "r", "priority": 0, "isDefault": false},
               {"id": "x2", "source": "r", "target": "h", "priority": 0, "isDefault": false},
               {"id": "x3", "source": "h", "target": "e", "priority": 0, "isDefault": false}]}
            """;
        List<ConfigProblem> problems = service.validate(ConfigItemType.WORKFLOW,
                json("{\"name\": \"W\", \"content\": " + content + "}"), ValidationContext.unchecked());
        List<ConfigProblem> shadows = problems.stream()
                .filter(p -> p.code().equals("SHADOWS_WORKFLOW_INPUT")).toList();
        assertEquals(1, shadows.size(), problems.toString()); // 'subject' is not declared, so only 'event'
        assertEquals("warning", shadows.get(0).severity());
        assertEquals("content.nodes[1].config", shadows.get(0).path());
        assertEquals("Output 'event' of node 'Await' overwrites the workflow input 'event' for later nodes.",
                shadows.get(0).message());
    }

    @Test
    void warnsWhenAnActionTypeOutputShadowsADeclaredInput() throws Exception {
        String content = """
            {"id": "w", "name": "W",
             "nodes": [
               {"id": "s", "type": "start", "name": "Start", "position": {"x": 0, "y": 0},
                "config": {"inputs": [{"name": "subject", "type": "object", "required": true}]}},
               {"id": "a", "type": "action", "name": "Lookup", "position": {"x": 0, "y": 100},
                "config": {"actionType": "lookup"}},
               {"id": "e", "type": "end", "name": "End", "config": {}, "position": {"x": 0, "y": 200}}],
             "edges": [
               {"id": "x1", "source": "s", "target": "a", "priority": 0, "isDefault": false},
               {"id": "x2", "source": "a", "target": "e", "priority": 0, "isDefault": false}]}
            """;
        ValidationContext ctx = new ValidationContext(Set.of(), Set.of(), Set.of("lookup"), Set.of(), Set.of(),
                Set.of(), Set.of(), Map.of("lookup", Map.of()), Map.of("lookup", Set.of("subject", "other")));
        List<ConfigProblem> shadows = service.validate(ConfigItemType.WORKFLOW,
                json("{\"name\": \"W\", \"content\": " + content + "}"), ctx).stream()
                .filter(p -> p.code().equals("SHADOWS_WORKFLOW_INPUT")).toList();
        assertEquals(1, shadows.size());
        assertEquals("Output 'subject' of node 'Lookup' overwrites the workflow input 'subject' for later nodes.",
                shadows.get(0).message());
    }

    private List<ConfigProblem> jira(String baseUrl, String configuration) throws Exception {
        return service.validate(ConfigItemType.EVENT_SOURCE, json("""
            {"id": "jira-prod", "name": "Jira", "sourceType": "jira", "baseUrl": "%s",
             "configuration": %s}
            """.formatted(baseUrl, configuration)), ValidationContext.unchecked());
    }

    private static List<String> errorPaths(List<ConfigProblem> problems) {
        return problems.stream().filter(ConfigProblem::isError).map(ConfigProblem::path).toList();
    }

    @Test
    void jiraProjectKeysMustBeUppercaseProjectKeys() throws Exception {
        List<ConfigProblem> problems = jira("https://x.atlassian.net",
                "{\"projects\": [\"PROJ\", \"AB_2\", \"proj\", \"A\", \"PROJ-1\", \"P\\\" OR x\"]}");
        assertEquals(List.of("configuration.projects[2]", "configuration.projects[3]",
                "configuration.projects[4]", "configuration.projects[5]"), errorPaths(problems));
        assertTrue(problems.get(0).message().contains("^[A-Z][A-Z0-9_]+$"), problems.get(0).message());
    }

    @Test
    void jiraExtraFieldsAreOptionalNonBlankStrings() throws Exception {
        assertEquals(List.of(), errorPaths(jira("https://x.atlassian.net", "{\"projects\": [\"PROJ\"]}")));
        assertEquals(List.of(), errorPaths(jira("https://x.atlassian.net",
                "{\"projects\": [\"PROJ\"], \"extraFields\": [\"Story Points\", \"Team\"]}")));
        assertEquals(List.of("configuration.extraFields"), errorPaths(jira("https://x.atlassian.net",
                "{\"projects\": [\"PROJ\"], \"extraFields\": \"Story Points\"}")));
        assertEquals(List.of("configuration.extraFields[1]", "configuration.extraFields[2]"),
                errorPaths(jira("https://x.atlassian.net",
                        "{\"projects\": [\"PROJ\"], \"extraFields\": [\"Story Points\", \" \", 5]}")));
    }

    @Test
    void jiraEmailMayBePlainAddressOrSecretReference() throws Exception {
        assertEquals(List.of(), errorPaths(jira("https://x.atlassian.net",
                "{\"projects\": [\"PROJ\"], \"email\": \"user@example.com\"}")));
        assertEquals(List.of(), errorPaths(jira("https://x.atlassian.net",
                "{\"projects\": [\"PROJ\"], \"email\": \"${secret:JIRA_EMAIL}\"}")));
    }

    @Test
    void jiraEmailMustLookLikeAnAddress() throws Exception {
        List<ConfigProblem> problems = jira("https://x.atlassian.net",
                "{\"projects\": [\"PROJ\"], \"email\": \"not-an-email\"}");
        assertEquals(List.of("configuration.email"), errorPaths(problems));
        assertEquals(List.of("configuration.email"), errorPaths(jira("https://x.atlassian.net",
                "{\"projects\": [\"PROJ\"], \"email\": 5}")));
    }

    @Test
    void jiraEmailMissingIsAWarning() throws Exception {
        List<ConfigProblem> problems = jira("https://x.atlassian.net", "{\"projects\": [\"PROJ\"]}");
        assertTrue(problems.stream().anyMatch(p -> !p.isError() && p.code().equals("MISSING_JIRA_EMAIL")
                && p.path().equals("configuration.email")), problems.toString());
    }

    @Test
    void jiraEmailSecretMustExistAndNotBeExpired() throws Exception {
        String item = """
            {"id": "jira-prod", "name": "Jira", "sourceType": "jira", "baseUrl": "https://x.atlassian.net",
             "configuration": {"projects": ["PROJ"], "email": "${secret:%s}"}}
            """;
        List<ConfigProblem> unknown = service.validate(ConfigItemType.EVENT_SOURCE,
                json(item.formatted("NOPE")), secrets("JIRA_EMAIL"));
        assertTrue(unknown.stream().anyMatch(p -> p.code().equals("UNKNOWN_SECRET")
                && p.path().equals("configuration.email")), unknown.toString());

        List<ConfigProblem> expired = service.validate(ConfigItemType.EVENT_SOURCE,
                json(item.formatted("OLD")), secretsWithStatus(Map.of("OLD", SecretExpiry.Status.EXPIRED)));
        assertTrue(expired.stream().anyMatch(p -> p.code().equals("EXPIRED_SECRET")
                && p.path().equals("configuration.email")), expired.toString());

        List<ConfigProblem> ok = service.validate(ConfigItemType.EVENT_SOURCE,
                json(item.formatted("JIRA_EMAIL")), secrets("JIRA_EMAIL"));
        assertTrue(ok.stream().noneMatch(p -> p.path().equals("configuration.email")), ok.toString());
    }

    @Test
    void baseUrlMustStartWithHttpOrHttps() throws Exception {
        List<ConfigProblem> jiraProblems = jira("x.atlassian.net", "{\"projects\": [\"PROJ\"]}");
        assertTrue(jiraProblems.stream().anyMatch(p -> p.isError() && p.code().equals("INVALID_BASE_URL")
                && p.path().equals("baseUrl")), jiraProblems.toString());

        List<ConfigProblem> githubProblems = service.validate(ConfigItemType.EVENT_SOURCE, json("""
            {"id": "gh", "name": "GH", "sourceType": "github", "baseUrl": "github.ibm.com/api/v3",
             "configuration": {"repositories": ["o/r"]}}
            """), ValidationContext.unchecked());
        assertTrue(githubProblems.stream().anyMatch(p -> p.isError() && p.code().equals("INVALID_BASE_URL")),
                githubProblems.toString());

        assertEquals(List.of(), errorPaths(jira("https://x.atlassian.net/", "{\"projects\": [\"PROJ\"]}")));
    }
}
