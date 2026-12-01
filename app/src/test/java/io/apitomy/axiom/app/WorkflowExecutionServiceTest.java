package io.apitomy.axiom.app;
import tools.jackson.databind.json.JsonMapper;
import io.apitomy.axiom.agents.spi.AgentResult;
import io.apitomy.axiom.core.entities.SubjectEntity;
import io.apitomy.axiom.core.entities.TaskEntity;
import io.apitomy.axiom.core.entities.WorkflowDefinitionEntity;
import io.apitomy.axiom.core.entities.WorkflowDefinitionVersionEntity;
import io.apitomy.axiom.core.entities.WorkflowEventSubscriptionEntity;
import io.apitomy.axiom.core.entities.WorkflowRunEntity;
import io.apitomy.axiom.core.entities.WorkflowWaitEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import io.restassured.http.ContentType;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Exercises {@link WorkflowExecutionService#onTaskCompleted(long)} for a
 * single-branch linear workflow (start -> action -> end), verifying the run
 * still advances correctly end-to-end via the nodeId-addressed
 * {@code WorkflowEngine.completeNode(workflow, instance, nodeId, result)}
 * call (replacing the removed {@code completeCurrentNode} overload).
 */
@QuarkusTest
class WorkflowExecutionServiceTest {

    @Inject
    WorkflowExecutionService workflowExecutionService;

    @Inject
    TaskExecutionService taskExecutionService;

    @Inject
    OrphanedHumanTaskCleanup orphanedHumanTaskCleanup;

    private static final String LINEAR_CONTENT = """
        {
            "id": "linear-wf",
            "name": "Linear WF",
            "nodes": [
                {"id": "s1", "type": "start", "name": "Start",
                 "config": {}, "position": {"x": 100, "y": 100}},
                {"id": "a1", "type": "action", "name": "Do Something",
                 "config": {"actionType": "test-action"},
                 "position": {"x": 100, "y": 200}},
                {"id": "e1", "type": "end", "name": "End",
                 "config": {}, "position": {"x": 100, "y": 300}}
            ],
            "edges": [
                {"id": "edge1", "source": "s1", "target": "a1",
                 "priority": 0, "isDefault": true},
                {"id": "edge2", "source": "a1", "target": "e1",
                 "priority": 0, "isDefault": true}
            ]
        }
        """;

    /**
     * Completing the single action task of a linear start -> action -> end
     * workflow should advance the run through {@code completeNode(workflow,
     * instance, task.nodeId, result)} and reach the COMPLETED terminal state.
     */
    @Test
    void completingActionTaskAdvancesLinearRunToCompleted() {
        long[] ids = QuarkusTransaction.requiringNew().call(() -> {
            SubjectEntity subject = new SubjectEntity();
            subject.name = "Linear Run Subject";
            subject.type = "other";
            subject.ref = "test/linear-run";
            subject.createdOn = Instant.now();
            subject.updatedOn = Instant.now();
            subject.persist();

            WorkflowDefinitionEntity def = new WorkflowDefinitionEntity();
            def.name = "Linear Run WF";
            def.content = LINEAR_CONTENT;
            def.currentVersion = 1;
            def.createdOn = Instant.now();
            def.updatedOn = Instant.now();
            def.persist();

            WorkflowDefinitionVersionEntity version =
                    new WorkflowDefinitionVersionEntity();
            version.definitionId = def.id;
            version.version = 1;
            version.content = LINEAR_CONTENT;
            version.createdOn = Instant.now();
            version.persist();

            return new long[] { subject.id, def.id };
        });

        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));
        assertEquals("waiting", run.status, "Run should be waiting at the action node");

        long taskId = QuarkusTransaction.requiringNew().call(() -> {
            TaskEntity task = TaskEntity.find("workflowRunId", run.id).firstResult();
            assertNotNull(task, "Action task should have been created");
            assertEquals("a1", task.nodeId, "Task should be addressed to node a1");
            return task.id;
        });

        AgentResult successResult = AgentResult.success("Action completed");
        QuarkusTransaction.requiringNew().run(() ->
                taskExecutionService.onTaskCompleted(taskId, successResult));

        WorkflowRunEntity completedRun = QuarkusTransaction.requiringNew().call(() ->
                WorkflowRunEntity.findById(run.id));
        assertNotNull(completedRun, "Run should still exist");
        assertEquals("completed", completedRun.status,
                "Run should advance to completed after the action node's task completes");
    }

    /**
     * Regression test for the upstream defect tracked as apitomy-flow#38
     * ("completeCurrentNode ignores NodeResult FAILED status; failed async
     * action nodes complete the workflow"), fixed in apitomy-flow-engine
     * 1.0.2. Failing the single action task of a linear
     * start -&gt; action -&gt; end workflow must advance the run to the FAILED
     * terminal state (via {@code completeNode(workflow, instance, nodeId,
     * result)}), not silently to COMPLETED.
     */
    @Test
    void failingActionTaskAdvancesLinearRunToFailed() {
        long[] ids = QuarkusTransaction.requiringNew().call(() -> {
            SubjectEntity subject = new SubjectEntity();
            subject.name = "Linear Failure Subject";
            subject.type = "other";
            subject.ref = "test/linear-failure";
            subject.createdOn = Instant.now();
            subject.updatedOn = Instant.now();
            subject.persist();

            WorkflowDefinitionEntity def = new WorkflowDefinitionEntity();
            def.name = "Linear Failure WF";
            def.content = LINEAR_CONTENT;
            def.currentVersion = 1;
            def.createdOn = Instant.now();
            def.updatedOn = Instant.now();
            def.persist();

            WorkflowDefinitionVersionEntity version =
                    new WorkflowDefinitionVersionEntity();
            version.definitionId = def.id;
            version.version = 1;
            version.content = LINEAR_CONTENT;
            version.createdOn = Instant.now();
            version.persist();

            return new long[] { subject.id, def.id };
        });

        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));
        assertEquals("waiting", run.status, "Run should be waiting at the action node");

        long taskId = QuarkusTransaction.requiringNew().call(() -> {
            TaskEntity task = TaskEntity.find("workflowRunId", run.id).firstResult();
            assertNotNull(task, "Action task should have been created");
            assertEquals("a1", task.nodeId, "Task should be addressed to node a1");
            return task.id;
        });

        AgentResult failureResult = AgentResult.failure("Action failed");
        QuarkusTransaction.requiringNew().run(() ->
                taskExecutionService.onTaskCompleted(taskId, failureResult));

        WorkflowRunEntity failedRun = QuarkusTransaction.requiringNew().call(() ->
                WorkflowRunEntity.findById(run.id));
        assertNotNull(failedRun, "Run should still exist");
        assertEquals("failed", failedRun.status,
                "Run should advance to failed (not completed) after the action "
                        + "node's task fails — regression guard for apitomy-flow#38");
    }

    private static final String WAIT_CONTENT = """
        {
            "id": "wait-wf",
            "name": "Wait WF",
            "nodes": [
                {"id": "s1", "type": "start", "name": "Start",
                 "config": {}, "position": {"x": 100, "y": 100}},
                {"id": "w1", "type": "wait", "name": "Cooldown",
                 "config": {"duration": "PT5M"},
                 "position": {"x": 100, "y": 200}},
                {"id": "e1", "type": "end", "name": "End",
                 "config": {}, "position": {"x": 100, "y": 300}}
            ],
            "edges": [
                {"id": "edge1", "source": "s1", "target": "w1",
                 "priority": 0, "isDefault": true},
                {"id": "edge2", "source": "w1", "target": "e1",
                 "priority": 0, "isDefault": true}
            ]
        }
        """;

    /**
     * Triggering a workflow that parks on a Wait node should create a
     * {@link WorkflowWaitEntity} (not a {@link TaskEntity}) addressed to the
     * wait node, with {@code resumeAt} set to roughly now + the configured
     * duration.
     */
    @Test
    void triggeringWaitWorkflowParksWithoutCreatingATask() {
        long[] ids = createSubjectAndDefinition("Wait Run Subject", WAIT_CONTENT);

        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));
        assertEquals("waiting", run.status, "Run should be waiting at the wait node");

        QuarkusTransaction.requiringNew().run(() -> {
            TaskEntity task = TaskEntity.find("workflowRunId", run.id).firstResult();
            assertNull(task, "Wait nodes must not create a task");

            WorkflowWaitEntity wait =
                    WorkflowWaitEntity.find("runId", run.id).firstResult();
            assertNotNull(wait, "A WorkflowWaitEntity should be created for the wait node");
            assertEquals("w1", wait.nodeId);
            assertTrue(wait.resumeAt.isAfter(Instant.now()),
                    "resumeAt should be in the future");
        });
    }

    /**
     * {@link WorkflowExecutionService#onWaitElapsed(long, String)} should
     * advance a WAITING run parked on a wait node through to completion,
     * mirroring what {@link WorkflowWaitScheduler} does once the wait's
     * duration has elapsed.
     */
    @Test
    void onWaitElapsedAdvancesRunToCompleted() {
        long[] ids = createSubjectAndDefinition("Wait Elapsed Subject", WAIT_CONTENT);

        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));
        assertEquals("waiting", run.status);

        QuarkusTransaction.requiringNew().run(() ->
                workflowExecutionService.onWaitElapsed(run.id, "w1"));

        WorkflowRunEntity completedRun = QuarkusTransaction.requiringNew().call(() ->
                WorkflowRunEntity.findById(run.id));
        assertNotNull(completedRun);
        assertEquals("completed", completedRun.status,
                "Run should advance to completed once the wait node's result is applied");
    }

    private static final String RECEIVE_EVENT_CONTENT = """
        {
            "id": "receive-event-wf",
            "name": "Receive Event WF",
            "nodes": [
                {"id": "s1", "type": "start", "name": "Start",
                 "config": {}, "position": {"x": 100, "y": 100}},
                {"id": "r1", "type": "receive-event", "name": "Await PR Merge",
                 "config": {"eventType": "pr-merged"},
                 "position": {"x": 100, "y": 200}},
                {"id": "e1", "type": "end", "name": "End",
                 "config": {}, "position": {"x": 100, "y": 300}}
            ],
            "edges": [
                {"id": "edge1", "source": "s1", "target": "r1",
                 "priority": 0, "isDefault": true},
                {"id": "edge2", "source": "r1", "target": "e1",
                 "priority": 0, "isDefault": true}
            ]
        }
        """;

    /**
     * Triggering a workflow that parks on a receive-event node should create a
     * {@link WorkflowEventSubscriptionEntity} (not a {@link TaskEntity})
     * addressed to the node, with the denormalized eventType and subjectId.
     */
    @Test
    void triggeringReceiveEventWorkflowParksWithoutCreatingATask() {
        long[] ids = createSubjectAndDefinition(
                "Receive Event Park Subject", RECEIVE_EVENT_CONTENT);

        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));
        assertEquals("waiting", run.status,
                "Run should be waiting at the receive-event node");

        QuarkusTransaction.requiringNew().run(() -> {
            TaskEntity task = TaskEntity.find("workflowRunId", run.id).firstResult();
            assertNull(task, "Receive-event nodes must not create a task");

            WorkflowEventSubscriptionEntity sub = WorkflowEventSubscriptionEntity
                    .find("runId", run.id).firstResult();
            assertNotNull(sub, "A subscription should be created for the receive-event node");
            assertEquals("r1", sub.nodeId);
            assertEquals("pr-merged", sub.eventType);
            assertEquals(ids[0], sub.subjectId);
        });
    }

    /**
     * {@link WorkflowExecutionService#onEventReceived(long, String, Map)}
     * should advance a WAITING run parked on a receive-event node through to
     * completion, mirroring what WorkflowEventDispatcher does when a
     * matching event arrives.
     */
    @Test
    void onEventReceivedAdvancesRunToCompleted() {
        long[] ids = createSubjectAndDefinition(
                "Receive Event Resume Subject", RECEIVE_EVENT_CONTENT);

        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));
        assertEquals("waiting", run.status);

        Map<String, Object> eventMap = Map.of(
                "type", "pr-merged",
                "source", "github",
                "issueRef", "test/repo#1",
                "payload", Map.of("number", 1));
        QuarkusTransaction.requiringNew().run(() ->
                workflowExecutionService.onEventReceived(run.id, "r1", eventMap));

        WorkflowRunEntity completedRun = QuarkusTransaction.requiringNew().call(() ->
                WorkflowRunEntity.findById(run.id));
        assertNotNull(completedRun);
        assertEquals("completed", completedRun.status,
                "Run should advance to completed once the event result is applied");
    }

    /**
     * Since Flow 3.0.5, a receive-event node without {@code outputs} writes
     * nothing from the received event into the run context.
     */
    @Test
    void onEventReceivedWithoutOutputsWritesNothingToContext() throws Exception {
        long[] ids = createSubjectAndDefinition(
                "Receive Event No Outputs Subject", RECEIVE_EVENT_CONTENT);
        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));

        QuarkusTransaction.requiringNew().run(() ->
                workflowExecutionService.onEventReceived(run.id, "r1", Map.of(
                        "type", "pr-merged", "payload", Map.of("number", 4242))));

        JsonNode context = finalContext(run.id);
        assertTrue(context.path("event").isMissingNode(),
                "No event should be written to context: " + context);
        assertTrue(context.path("payload").isMissingNode(),
                "Event payload must not be flat-merged into context: " + context);
    }

    /**
     * A receive-event node with declared {@code outputs} writes only the
     * mapped event values into the run context.
     */
    @Test
    void onEventReceivedWithOutputsWritesMappedValuesToContext() throws Exception {
        String content = RECEIVE_EVENT_CONTENT.replace(
                "\"config\": {\"eventType\": \"pr-merged\"}",
                "\"config\": {\"eventType\": \"pr-merged\", \"outputs\": ["
                        + "{\"contextKey\": \"prNumber\", \"expression\": \"event.payload.number\"}]}");
        long[] ids = createSubjectAndDefinition("Receive Event Outputs Subject", content);
        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));

        QuarkusTransaction.requiringNew().run(() ->
                workflowExecutionService.onEventReceived(run.id, "r1", Map.of(
                        "type", "pr-merged", "payload", Map.of("number", 4242))));

        JsonNode context = finalContext(run.id);
        assertEquals(4242, context.path("prNumber").asInt(), "Mapped output expected: " + context);
        assertTrue(context.path("event").isMissingNode(),
                "Only declared outputs should be written: " + context);
    }

    /**
     * Reads the context of a completed run from its persisted instance state.
     *
     * @param runId the run id
     * @return the run's context JSON
     * @throws Exception if the state cannot be parsed
     */
    private JsonNode finalContext(long runId) throws Exception {
        WorkflowRunEntity done = QuarkusTransaction.requiringNew().call(() ->
                WorkflowRunEntity.findById(runId));
        assertEquals("completed", done.status);
        return new JsonMapper().readTree(done.instanceState).path("context");
    }

    /**
     * Cancelling a run parked on a receive-event node should delete its
     * subscription rows.
     */
    @Test
    void cancellingRunDeletesEventSubscriptions() {
        long[] ids = createSubjectAndDefinition(
                "Receive Event Cancel Subject", RECEIVE_EVENT_CONTENT);

        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));

        QuarkusTransaction.requiringNew().run(() ->
                workflowExecutionService.cancelWorkflowRun(run.id));

        QuarkusTransaction.requiringNew().run(() -> {
            long count = WorkflowEventSubscriptionEntity.count("runId", run.id);
            assertEquals(0, count,
                    "Cancelling the run should delete its event subscriptions");
        });
    }

    private static final String HUMAN_TASK_CONTENT = """
        {
            "id": "human-wf",
            "name": "Human WF",
            "nodes": [
                {"id": "s1", "type": "start", "name": "Start",
                 "config": {}, "position": {"x": 100, "y": 100}},
                {"id": "ht1", "type": "human-task", "name": "Approve",
                 "config": {"description": "Approve the request",
                            "outputs": [{"name": "approved", "type": "boolean",
                                         "required": true, "label": "Approve?"}]},
                 "position": {"x": 100, "y": 200}},
                {"id": "e1", "type": "end", "name": "End",
                 "config": {}, "position": {"x": 100, "y": 300}}
            ],
            "edges": [
                {"id": "edge1", "source": "s1", "target": "ht1",
                 "priority": 0, "isDefault": true},
                {"id": "edge2", "source": "ht1", "target": "e1",
                 "priority": 0, "isDefault": true}
            ]
        }
        """;

    /**
     * Cancelling a run parked on a human-task node marks the pending Inbox task Cancelled (kept
     * for audit history) so it leaves the Inbox and no longer blocks anything.
     */
    @Test
    void cancellingRunCancelsPendingHumanTask() {
        long[] ids = createSubjectAndDefinition("Human Task Cancel Subject", HUMAN_TASK_CONTENT);

        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));
        long taskId = QuarkusTransaction.requiringNew().call(() -> {
            TaskEntity task = TaskEntity.find("workflowRunId", run.id).firstResult();
            assertEquals(HumanTaskStatuses.AWAITING_INPUT, task.status);
            return task.id;
        });
        assertInInbox(taskId, true);

        QuarkusTransaction.requiringNew().run(() ->
                workflowExecutionService.cancelWorkflowRun(run.id));

        QuarkusTransaction.requiringNew().run(() -> {
            TaskEntity task = TaskEntity.findById(taskId);
            assertNotNull(task, "The task must be kept for audit history");
            assertEquals("Cancelled", task.status);
            assertEquals("Cancelled: workflow run " + run.id + " was cancelled", task.output);
            assertNotNull(task.completedOn);
        });
        assertInInbox(taskId, false);
    }

    /**
     * Completing an Inbox task after its run was cancelled loses the race cleanly with a 409.
     */
    @Test
    void completingInboxTaskOfCancelledRunReturns409() {
        long[] ids = createSubjectAndDefinition("Human Task Race Subject", HUMAN_TASK_CONTENT);

        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));
        long taskId = QuarkusTransaction.requiringNew().call(() ->
                TaskEntity.<TaskEntity>find("workflowRunId", run.id).firstResult().id);
        QuarkusTransaction.requiringNew().run(() ->
                workflowExecutionService.cancelWorkflowRun(run.id));

        given()
                .contentType(ContentType.JSON)
                .body("{\"approved\": true}")
                .when()
                    .post("/api/v1/inbox/" + taskId + "/complete")
                .then()
                    .statusCode(409)
                    .body(containsString("workflow run was cancelled"));

        QuarkusTransaction.requiringNew().run(() -> {
            assertEquals("Cancelled", TaskEntity.<TaskEntity>findById(taskId).status);
            assertEquals("cancelled", WorkflowRunEntity.<WorkflowRunEntity>findById(run.id).status);
        });
    }

    /**
     * Pending human tasks left behind by runs that already reached a terminal state (from
     * before the cancel fix) are marked Cancelled by the startup cleanup.
     */
    @Test
    void orphanedHumanTaskCleanupCancelsTasksOfTerminalRuns() {
        long[] ids = createSubjectAndDefinition("Human Task Orphan Subject", HUMAN_TASK_CONTENT);

        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(ids[0], ids[1]));
        QuarkusTransaction.requiringNew().run(() -> {
            WorkflowRunEntity r = WorkflowRunEntity.findById(run.id);
            r.status = "cancelled";
            r.completedOn = Instant.now();
        });

        QuarkusTransaction.requiringNew().run(() -> orphanedHumanTaskCleanup.cancelOrphans());

        QuarkusTransaction.requiringNew().run(() -> {
            TaskEntity task = TaskEntity.find("workflowRunId", run.id).firstResult();
            assertNotNull(task, "The task must be kept for audit history");
            assertEquals("Cancelled", task.status);
            assertEquals("Cancelled: workflow run " + run.id + " was cancelled", task.output);
            assertNotNull(task.completedOn);
        });
    }

    private static void assertInInbox(long taskId, boolean expected) {
        List<Integer> inboxIds = given()
                .when()
                    .get("/api/v1/inbox?limit=1000")
                .then()
                    .statusCode(200)
                    .extract().path("items.id");
        assertEquals(expected, inboxIds.stream().anyMatch(id -> id.longValue() == taskId),
                "Task " + taskId + " Inbox presence");
    }

    /**
     * Creates a subject and a published single-version workflow definition
     * from the given content, returning {id[0]=subjectId, id[1]=definitionId}.
     */
    private long[] createSubjectAndDefinition(String subjectName, String content) {
        return QuarkusTransaction.requiringNew().call(() -> {
            SubjectEntity subject = new SubjectEntity();
            subject.name = subjectName;
            subject.type = "other";
            subject.ref = "test/" + subjectName.toLowerCase().replace(" ", "-");
            subject.createdOn = Instant.now();
            subject.updatedOn = Instant.now();
            subject.persist();

            WorkflowDefinitionEntity def = new WorkflowDefinitionEntity();
            def.name = subjectName + " WF";
            def.content = content;
            def.currentVersion = 1;
            def.createdOn = Instant.now();
            def.updatedOn = Instant.now();
            def.persist();

            WorkflowDefinitionVersionEntity version =
                    new WorkflowDefinitionVersionEntity();
            version.definitionId = def.id;
            version.version = 1;
            version.content = content;
            version.createdOn = Instant.now();
            version.persist();

            return new long[] { subject.id, def.id };
        });
    }

    // Multi-branch (fork/join) per-branch task creation is covered end-to-end,
    // through the full public API (trigger -> inbox -> complete), by
    // WorkflowExecutionParallelTest. A reflection-based unit test invoking the
    // private createTasksForActiveBranches directly is not used here: the
    // injected WorkflowExecutionService is a CDI client proxy, and invoking a
    // private method reflectively on the proxy itself (rather than through
    // the proxy's normal dispatch) runs against the proxy's own uninitialized
    // field state, not the real bean instance's @PostConstruct-initialized
    // state, so workflowEngine is null and the call fails).
}
