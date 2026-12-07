package io.apitomy.axiom.app;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import io.apitomy.axiom.core.entities.StreamEventEntity;
import io.apitomy.axiom.core.entities.WorkflowRunEntity;
import io.quarkus.narayana.jta.QuarkusTransaction;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SdkResourceTest {

    private static final String SDK_PATH = "/api/v1/sdk/functions";

    @Inject
    SdkCallService sdkCallService;

    @Inject
    WorkflowExecutionService workflowExecutionService;

    @Test
    void testListAllFunctions() {
        given()
            .when()
                .get(SDK_PATH)
            .then()
                .statusCode(200)
                .body("size()", equalTo(22))
                .body("name", hasItems(
                    "axiom_add_subject_label",
                    "axiom_fire_event",
                    "axiom_list_subjects",
                    "axiom_get_subject",
                    "axiom_list_agents",
                    "axiom_get_workflow_run",
                    "axiom_add_run_label",
                    "axiom_remove_run_label",
                    "axiom_list_subject_runs"))
                .body("[0].name", notNullValue())
                .body("[0].description", notNullValue())
                .body("[0].parameters", notNullValue());
    }

    @Test
    void testListSdkCallOnlyFunctions() {
        given()
            .queryParam("sdkCallOnly", true)
            .when()
                .get(SDK_PATH)
            .then()
                .statusCode(200)
                .body("size()", greaterThan(0))
                .body("sdkCallSupported", everyItem(equalTo(true)))
                .body("name", hasItems(
                    "axiom_add_subject_label",
                    "axiom_fire_event",
                    "axiom_create_subject"));
    }

    @Test
    void testSdkCallOnlyExcludesNonSdkCallFunctions() {
        given()
            .queryParam("sdkCallOnly", true)
            .when()
                .get(SDK_PATH)
            .then()
                .statusCode(200)
                .body("name", not(hasItems(
                    "axiom_list_tools",
                    "axiom_get_activity_log")));
    }

    /**
     * runId is a required parameter of axiom_get_workflow_run (no engine-agnostic calling-task default).
     */
    @Test
    void getWorkflowRunRequiresRunId() {
        given()
            .when()
                .get(SDK_PATH)
            .then()
                .statusCode(200)
                .body("find { it.name == 'axiom_get_workflow_run' }.parameters[0].name", equalTo("runId"))
                .body("find { it.name == 'axiom_get_workflow_run' }.parameters[0].required", equalTo(true));
    }

    @Test
    void testFunctionHasTypedParameters() {
        given()
            .when()
                .get(SDK_PATH)
            .then()
                .statusCode(200)
                .body("find { it.name == 'axiom_get_subject' }.parameters.size()",
                    equalTo(1))
                .body("find { it.name == 'axiom_get_subject' }.parameters[0].name",
                    equalTo("subjectId"))
                .body("find { it.name == 'axiom_get_subject' }.parameters[0].type",
                    equalTo("number"))
                .body("find { it.name == 'axiom_get_subject' }.parameters[0].required",
                    equalTo(true));
    }

    /**
     * Reports were removed: their SDK functions are no longer listed, and calling one is
     * handled like any other unknown function. The SDK resource only lists functions, so the
     * call is made through {@link SdkCallService}, which backs workflow {@code sdk:} calls.
     */
    @Test
    void removedReportFunctionsAreUnknown() {
        given()
            .when()
                .get(SDK_PATH)
            .then()
                .statusCode(200)
                .body("name", not(hasItems("axiom_add_report_label")))
                .body("name", not(hasItems("axiom_remove_report_label")))
                .body("name", not(hasItems("axiom_list_report_definitions")))
                .body("name", not(hasItems("axiom_list_reports")));

        SdkCallService.SdkCallResult result = sdkCallService.execute("axiom_list_reports", Map.of());
        assertFalse(result.success());
        assertTrue(result.output().startsWith("Unknown SDK function"), result.output());
    }

    /**
     * Action types run only from workflow action nodes, so the SDK no longer offers task creation.
     */
    @Test
    void createTaskFunctionIsUnknown() {
        given()
            .when()
                .get(SDK_PATH)
            .then()
                .statusCode(200)
                .body("name", not(hasItems("axiom_create_task")));

        SdkCallService.SdkCallResult result = sdkCallService.execute("axiom_create_task", Map.of());
        assertFalse(result.success());
        assertTrue(result.output().startsWith("Unknown SDK function"), result.output());
    }

    /**
     * The subject lifecycle was removed: closing and reopening subjects are no longer SDK functions.
     */
    @Test
    void closeSubjectFunctionIsUnknown() {
        given()
            .when()
                .get(SDK_PATH)
            .then()
                .statusCode(200)
                .body("name", not(hasItems("axiom_close_subject", "axiom_reopen_subject")));

        for (String name : new String[] {"axiom_close_subject", "axiom_reopen_subject"}) {
            SdkCallService.SdkCallResult result = sdkCallService.execute(name, Map.of("subjectId", 1));
            assertFalse(result.success());
            assertTrue(result.output().startsWith("Unknown SDK function"), result.output());
        }
    }

    /**
     * axiom_add_run_label and axiom_remove_run_label change a run's labels; adding an existing label is a no-op.
     */
    @Test
    void addAndRemoveRunLabel() {
        long subjectId = TestFixtures.createSubject("sdk-run-labels");
        long definitionId = TestFixtures.createWaitDefinition("SDK Run Labels");
        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(subjectId, definitionId,
                        new RunRequest(null, java.util.List.of("trigger:manual")), null));

        SdkCallService.SdkCallResult added = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_add_run_label", Map.of("runId", run.id, "label", "triaged")));
        assertTrue(added.success(), added.output());
        QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_add_run_label", Map.of("runId", run.id, "label", "triaged")));
        assertEquals(java.util.List.of("trigger:manual", "triaged"), runLabels(run.id));

        SdkCallService.SdkCallResult removed = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_remove_run_label",
                        Map.of("runId", run.id, "label", "trigger:manual")));
        assertTrue(removed.success(), removed.output());
        assertEquals(java.util.List.of("triaged"), runLabels(run.id));

        SdkCallService.SdkCallResult missing = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_add_run_label", Map.of("runId", 99999999L, "label", "x")));
        assertFalse(missing.success());
    }

    /**
     * axiom_fire_event copies the declared issueRef parameter into the event's top-level ref.
     */
    @Test
    void fireEventSetsTopLevelRefFromIssueRef() {
        StreamEventEntity event = fireEvent(Map.of(
                "source", "internal",
                "eventType", "sdk.ref.test",
                "issueRef", "maven:com.example:lib:1.2.3",
                "payload", "{}"));
        assertEquals("maven:com.example:lib:1.2.3", event.ref);
    }

    /**
     * axiom_fire_event still honors the legacy 'ref' parameter when 'issueRef' is absent.
     */
    @Test
    void fireEventFallsBackToLegacyRef() {
        StreamEventEntity event = fireEvent(Map.of(
                "source", "internal",
                "eventType", "sdk.ref.legacy",
                "ref", "owner/repo#42",
                "payload", "{}"));
        assertEquals("owner/repo#42", event.ref);
    }

    /**
     * axiom_fire_event serializes a structured (map) payload to JSON instead of calling toString().
     */
    @Test
    void fireEventSerializesMapPayload() {
        StreamEventEntity event = fireEvent(Map.of(
                "source", "internal",
                "eventType", "sdk.payload.map",
                "payload", Map.of("version", "1.2.3")));
        assertEquals("{\"version\":\"1.2.3\"}", event.payload.replace(" ", ""));
    }

    /**
     * axiom_fire_event rejects a string payload that is not valid JSON.
     */
    @Test
    void fireEventRejectsInvalidJsonPayload() {
        SdkCallService.SdkCallResult result = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_fire_event", Map.of(
                        "source", "internal",
                        "eventType", "sdk.payload.invalid",
                        "payload", "{not json")));
        assertFalse(result.success());
    }

    /**
     * Fires an event through the SDK, then loads and deletes the persisted event.
     */
    private StreamEventEntity fireEvent(Map<String, Object> params) {
        SdkCallService.SdkCallResult result = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_fire_event", params));
        assertTrue(result.success(), result.output());

        UUID eventId = UUID.fromString((String) result.outputMap().get("eventId"));
        StreamEventEntity event = QuarkusTransaction.requiringNew().call(() ->
                StreamEventEntity.<StreamEventEntity>findById(eventId));
        QuarkusTransaction.requiringNew().run(() -> StreamEventEntity.deleteById(eventId));
        return event;
    }

    private static java.util.List<String> runLabels(long runId) {
        return QuarkusTransaction.requiringNew().call(() ->
                new java.util.ArrayList<>(WorkflowRunEntity.<WorkflowRunEntity>findById(runId).labels));
    }

    /**
     * axiom_get_workflow_run returns the run's title and labels.
     */
    @Test
    void getWorkflowRunReturnsRunMetadata() {
        long subjectId = TestFixtures.createSubject("sdk-get-run");
        long definitionId = TestFixtures.createWaitDefinition("SDK Get Run");
        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(subjectId, definitionId,
                        new RunRequest("SDK run", java.util.List.of("team:core")), null));

        SdkCallService.SdkCallResult result = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_get_workflow_run", Map.of("runId", run.id)));

        assertTrue(result.success(), result.output());
        assertEquals("SDK run", result.outputMap().get("title"));
        assertEquals(java.util.List.of("team:core"), result.outputMap().get("labels"));
        assertEquals(subjectId, result.outputMap().get("subjectId"));
        assertEquals("waiting", result.outputMap().get("status"));

        SdkCallService.SdkCallResult missing = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_get_workflow_run", Map.of("runId", 99999999L)));
        assertFalse(missing.success());
        assertTrue(missing.output().contains("not found"), missing.output());

        SdkCallService.SdkCallResult noRunId = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_get_workflow_run", Map.of()));
        assertFalse(noRunId.success());
        assertEquals("runId is required", noRunId.output());
    }

    /**
     * axiom_list_subject_runs lists a subject's runs, newest first.
     */
    @Test
    @SuppressWarnings("unchecked")
    void listSubjectRunsReturnsRunsNewestFirst() {
        long subjectId = TestFixtures.createSubject("sdk-list-runs");
        long defA = TestFixtures.createWaitDefinition("SDK List A");
        long defB = TestFixtures.createWaitDefinition("SDK List B");
        WorkflowRunEntity first = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(subjectId, defA));
        WorkflowRunEntity second = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(subjectId, defB));

        SdkCallService.SdkCallResult result = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_list_subject_runs", Map.of("subjectId", subjectId)));

        assertTrue(result.success(), result.output());
        List<Map<String, Object>> runs = (List<Map<String, Object>>) result.outputMap().get("runs");
        assertEquals(2, runs.size());
        assertEquals(second.id, runs.get(0).get("id"));
        assertEquals(first.id, runs.get(1).get("id"));
    }

    /**
     * A direct axiom_update_subject call honors name, body, and labels, like the agent/REST path.
     */
    @Test
    void updateSubjectHonorsBodyAndLabels() {
        long subjectId = TestFixtures.createSubject("sdk-update-subject");

        SdkCallService.SdkCallResult result = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_update_subject", Map.of(
                        "subjectId", subjectId,
                        "name", "Renamed",
                        "body", "New body",
                        "labels", " a, b ,,c")));
        assertTrue(result.success(), result.output());

        io.apitomy.axiom.core.entities.SubjectEntity subject = QuarkusTransaction.requiringNew().call(() ->
                io.apitomy.axiom.core.entities.SubjectEntity.findById(subjectId));
        assertEquals("Renamed", subject.name);
        assertEquals("New body", subject.body);
        assertEquals(List.of("a", "b", "c"), subject.labels);

        SdkCallService.SdkCallResult missing = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_update_subject", Map.of("subjectId", 99999999L)));
        assertFalse(missing.success());
    }

    /**
     * A direct axiom_list_subjects call honors filterLabels (AND logic).
     */
    @Test
    @SuppressWarnings("unchecked")
    void listSubjectsHonorsFilterLabels() {
        long both = TestFixtures.createSubject("sdk-filter-labels-both");
        long one = TestFixtures.createSubject("sdk-filter-labels-one");
        String x = "lx-" + UUID.randomUUID();
        String y = "ly-" + UUID.randomUUID();
        QuarkusTransaction.requiringNew().run(() -> {
            sdkCallService.execute("axiom_update_subject", Map.of("subjectId", both, "labels", x + "," + y));
            sdkCallService.execute("axiom_update_subject", Map.of("subjectId", one, "labels", x));
        });

        SdkCallService.SdkCallResult result = QuarkusTransaction.requiringNew().call(() ->
                sdkCallService.execute("axiom_list_subjects", Map.of("filterLabels", x + ", " + y)));
        assertTrue(result.success(), result.output());
        List<Map<String, Object>> subjects = (List<Map<String, Object>>) result.outputMap().get("subjects");
        assertEquals(List.of(both), subjects.stream().map(m -> m.get("id")).toList());
    }
}
