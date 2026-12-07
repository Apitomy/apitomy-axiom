package io.apitomy.axiom.app;

import io.apitomy.axiom.agents.spi.Agent;
import io.apitomy.axiom.agents.spi.AgentRequest;
import io.apitomy.axiom.agents.spi.AgentResult;
import io.apitomy.axiom.app.rest.SubjectsResourceImpl;
import io.apitomy.axiom.core.entities.SubjectEntity;
import io.apitomy.axiom.core.entities.TaskEntity;
import io.apitomy.axiom.core.entities.WorkflowDefinitionEntity;
import io.apitomy.axiom.core.entities.WorkflowDefinitionVersionEntity;
import io.apitomy.axiom.core.entities.WorkflowRunEntity;
import io.apitomy.axiom.core.services.WorkspaceService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Cancelling a task, directly or through its workflow run, stops the running agent and releases its
 * lease exactly once, even when the killed agent's completion callback fires afterwards.
 */
@QuarkusTest
class TaskCancelReleasesAgentTest {

    @InjectMock
    AgentPool agentPool;

    @InjectMock
    WorkspaceService workspaceService;

    @InjectMock
    McpConfigGenerator mcpConfigGenerator;

    @Inject
    TaskExecutionService taskExecutionService;

    @Inject
    WorkflowExecutionService workflowExecutionService;

    @Inject
    SubjectsResourceImpl subjectsResource;

    private Agent agent;
    private AgentLease lease;
    private CompletableFuture<AgentResult> running;

    @BeforeEach
    void setUp() throws Exception {
        Path workspace = Files.createTempDirectory("axiom-cancel-");
        Mockito.when(workspaceService.ensureWorkspace(ArgumentMatchers.any())).thenReturn(workspace);
        running = new CompletableFuture<>();
        agent = Mockito.mock(Agent.class);
        Mockito.when(agent.execute(ArgumentMatchers.any())).thenReturn(running);
        // Killing the agent process completes its execution, like a real subprocess exit.
        Mockito.doAnswer(inv -> running.complete(AgentResult.failure("killed")))
                .when(agent).cancel(ArgumentMatchers.any());
        lease = new AgentLease(4242L, "fake-agent", agent);
        Mockito.when(agentPool.tryLease(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Optional.of(lease));
    }

    @Test
    void cancelTaskStopsAgentAndReleasesLeaseOnce() {
        Long subjectId = createSubject();
        Long taskId = createTask(subjectId, null);
        taskExecutionService.executeTask(load(taskId));
        String executionId = capturedExecutionId();

        QuarkusTransaction.requiringNew().run(() -> subjectsResource.cancelTask(subjectId, taskId));

        Mockito.verify(agent).cancel(executionId);
        Mockito.verify(agentPool, Mockito.times(1)).release(lease);
        TaskEntity task = load(taskId);
        assertEquals("Failed", task.status);
        assertEquals("Cancelled by user", task.output);
    }

    @Test
    void cancelWorkflowRunStopsAgentAndReleasesLeaseOnce() {
        long[] ids = createSubjectAndWaitingRun();
        Long taskId = createTask(ids[0], ids[1]);
        taskExecutionService.executeTask(load(taskId));
        String executionId = capturedExecutionId();

        QuarkusTransaction.requiringNew().run(() -> workflowExecutionService.cancelWorkflowRun(ids[1]));

        Mockito.verify(agent).cancel(executionId);
        Mockito.verify(agentPool, Mockito.times(1)).release(lease);
        assertEquals("Cancelled: workflow was cancelled", load(taskId).output);
    }

    private String capturedExecutionId() {
        ArgumentCaptor<AgentRequest> request = ArgumentCaptor.forClass(AgentRequest.class);
        Mockito.verify(agent).execute(request.capture());
        assertNotNull(request.getValue().getExecutionId());
        return request.getValue().getExecutionId();
    }

    private static final String WAIT_CONTENT = """
        {
            "id": "cancel-wait-wf",
            "name": "Cancel Wait WF",
            "nodes": [
                {"id": "s1", "type": "start", "name": "Start", "config": {}, "position": {"x": 0, "y": 0}},
                {"id": "w1", "type": "wait", "name": "Wait", "config": {"duration": "PT5M"},
                 "position": {"x": 0, "y": 100}},
                {"id": "e1", "type": "end", "name": "End", "config": {}, "position": {"x": 0, "y": 200}}
            ],
            "edges": [
                {"id": "edge1", "source": "s1", "target": "w1", "priority": 0, "isDefault": true},
                {"id": "edge2", "source": "w1", "target": "e1", "priority": 0, "isDefault": true}
            ]
        }
        """;

    private long[] createSubjectAndWaitingRun() {
        Long subjectId = createSubject();
        Long definitionId = QuarkusTransaction.requiringNew().call(() -> {
            WorkflowDefinitionEntity def = new WorkflowDefinitionEntity();
            def.name = "cancel-wf-" + UUID.randomUUID();
            def.content = WAIT_CONTENT;
            def.currentVersion = 1;
            def.createdOn = Instant.now();
            def.updatedOn = Instant.now();
            def.persist();
            WorkflowDefinitionVersionEntity version = new WorkflowDefinitionVersionEntity();
            version.definitionId = def.id;
            version.version = 1;
            version.content = WAIT_CONTENT;
            version.createdOn = Instant.now();
            version.persist();
            return def.id;
        });
        WorkflowRunEntity run = QuarkusTransaction.requiringNew().call(() ->
                workflowExecutionService.triggerWorkflow(subjectId, definitionId));
        assertEquals("waiting", run.status);
        return new long[] { subjectId, run.id };
    }

    private TaskEntity load(Long taskId) {
        return QuarkusTransaction.requiringNew().call(() -> TaskEntity.<TaskEntity>findById(taskId));
    }

    private Long createSubject() {
        return QuarkusTransaction.requiringNew().call(() -> {
            SubjectEntity subject = new SubjectEntity();
            subject.name = "cancel-" + UUID.randomUUID();
            subject.type = "test-cancel";
            subject.ref = "https://example.com/" + UUID.randomUUID();
            subject.createdOn = Instant.now();
            subject.updatedOn = Instant.now();
            subject.persist();
            return subject.id;
        });
    }

    private Long createTask(Long subjectId, Long workflowRunId) {
        return QuarkusTransaction.requiringNew().call(() -> {
            TaskEntity task = new TaskEntity();
            task.subjectId = subjectId;
            task.actionType = "cancel-action";
            task.createdBy = "user";
            task.status = "Pending";
            task.createdOn = Instant.now();
            task.workflowRunId = workflowRunId;
            task.nodeId = workflowRunId != null ? "w1" : null;
            task.persist();
            return task.id;
        });
    }
}
