package io.apitomy.axiom.app;

import io.apitomy.axiom.agents.spi.Agent;
import io.apitomy.axiom.agents.spi.AgentResult;
import io.apitomy.axiom.core.entities.SubjectEntity;
import io.apitomy.axiom.core.entities.TaskEntity;
import io.apitomy.axiom.core.services.WorkspaceService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Task dispatch must claim a task atomically (a stale dispatcher must not launch a task another
 * dispatcher already started) and must not launch the subject's next task before the transaction that
 * finished the previous one has committed.
 */
@QuarkusTest
class TaskDispatchRaceTest {

    @InjectMock
    AgentPool agentPool;

    @InjectMock
    WorkspaceService workspaceService;

    @InjectMock
    McpConfigGenerator mcpConfigGenerator;

    @Inject
    TaskExecutionService taskExecutionService;

    private Agent agent;
    private AgentLease lease;

    @BeforeEach
    void setUp() throws Exception {
        Path workspace = Files.createTempDirectory("axiom-dispatch-");
        Mockito.when(workspaceService.ensureWorkspace(ArgumentMatchers.any())).thenReturn(workspace);
        agent = Mockito.mock(Agent.class);
        Mockito.when(agent.execute(ArgumentMatchers.any())).thenReturn(new CompletableFuture<AgentResult>());
        lease = new AgentLease(4343L, "fake-agent", agent);
        Mockito.when(agentPool.tryLease(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenReturn(Optional.of(lease));
    }

    @Test
    void staleDispatchOfAlreadyClaimedTaskDoesNotLaunchAndReleasesLease() {
        Long subjectId = createSubject();
        Long taskId = createTask(subjectId);
        TaskEntity stale = load(taskId);
        // Another dispatcher claimed the task after this one read it.
        QuarkusTransaction.requiringNew().run(() ->
                TaskEntity.update("status = 'InProgress' where id = ?1", taskId));

        taskExecutionService.executeTask(stale);

        Mockito.verify(agent, Mockito.never()).execute(ArgumentMatchers.any());
        Mockito.verify(agentPool, Mockito.times(1)).release(lease);
    }

    @Test
    void nextTaskIsNotLaunchedWhenFinishingTransactionRollsBack() {
        Long subjectId = createSubject();
        Long first = createTask(subjectId, "InProgress");
        Long second = createTask(subjectId);

        assertThrows(IllegalStateException.class, () -> QuarkusTransaction.requiringNew().run(() -> {
            taskExecutionService.failTask(first, "boom");
            throw new IllegalStateException("rollback");
        }));

        Mockito.verify(agent, Mockito.never()).execute(ArgumentMatchers.any());
        assertEquals("Pending", load(second).status);
        assertEquals("InProgress", load(first).status);
    }

    @Test
    void nextTaskIsLaunchedOnlyAfterFinishingTransactionCommits() {
        Long subjectId = createSubject();
        Long first = createTask(subjectId, "InProgress");
        Long second = createTask(subjectId);

        QuarkusTransaction.requiringNew().run(() -> {
            taskExecutionService.failTask(first, "boom");
            Mockito.verify(agent, Mockito.never()).execute(ArgumentMatchers.any());
        });

        Mockito.verify(agent, Mockito.times(1)).execute(ArgumentMatchers.any());
        assertEquals("InProgress", load(second).status);
    }

    private TaskEntity load(Long taskId) {
        return QuarkusTransaction.requiringNew().call(() -> TaskEntity.<TaskEntity>findById(taskId));
    }

    private Long createSubject() {
        return QuarkusTransaction.requiringNew().call(() -> {
            SubjectEntity subject = new SubjectEntity();
            subject.name = "dispatch-" + UUID.randomUUID();
            subject.type = "test-dispatch";
            subject.ref = "https://example.com/" + UUID.randomUUID();
            subject.createdOn = Instant.now();
            subject.updatedOn = Instant.now();
            subject.persist();
            return subject.id;
        });
    }

    private Long createTask(Long subjectId) {
        return createTask(subjectId, "Pending");
    }

    private Long createTask(Long subjectId, String status) {
        return QuarkusTransaction.requiringNew().call(() -> {
            TaskEntity task = new TaskEntity();
            task.subjectId = subjectId;
            task.actionType = "dispatch-action";
            task.createdBy = "user";
            task.status = status;
            task.createdOn = Instant.now();
            task.persist();
            return task.id;
        });
    }
}
