package io.apitomy.axiom.app;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.apitomy.axiom.api.beans.OutputSchema;
import io.apitomy.axiom.app.summary.RunSummaryService;
import io.apitomy.axiom.core.entities.ActionTypeEntity;
import io.apitomy.axiom.core.entities.ActivityLogEntity;
import io.apitomy.axiom.core.entities.SubjectEntity;
import io.apitomy.axiom.core.entities.TaskEntity;
import io.apitomy.axiom.core.entities.TraceNodeEntity;
import io.apitomy.axiom.core.entities.WorkflowDefinitionEntity;
import io.apitomy.axiom.core.entities.WorkflowDefinitionVersionEntity;
import io.apitomy.axiom.core.entities.WorkflowEventSubscriptionEntity;
import io.apitomy.axiom.core.entities.WorkflowRunEntity;
import io.apitomy.axiom.core.entities.WorkflowRunResumeEntity;
import io.apitomy.axiom.core.entities.WorkflowWaitEntity;
import io.apitomy.axiom.core.events.SseEvent;
import io.apitomy.axiom.core.logging.LogContext;
import io.apitomy.axiom.core.services.ActionTypeIoValidator;
import io.apitomy.axiom.core.tracing.TraceContext;
import io.apitomy.axiom.core.tracing.TraceService;
import io.apitomy.flow.engine.WorkflowEngine;
import io.apitomy.flow.engine.WorkflowValidationException;
import io.apitomy.flow.model.ActionInfo;
import io.apitomy.flow.model.ActiveBranch;
import io.apitomy.flow.model.EventLookback;
import io.apitomy.flow.model.HumanTaskInfo;
import io.apitomy.flow.model.InstanceStatus;
import io.apitomy.axiom.core.entities.StreamEventEntity;
import io.apitomy.flow.model.NodeType;
import io.apitomy.flow.model.ReceiveEventInfo;
import io.apitomy.flow.model.WaitInfo;
import io.apitomy.flow.model.Workflow;
import io.apitomy.flow.model.WorkflowInstance;
import io.apitomy.flow.model.WorkflowNode;
import io.apitomy.flow.spi.NodeExecutionContext;
import io.apitomy.flow.spi.NodeExecutor;
import io.apitomy.flow.spi.NodeExecutorProvider;
import io.apitomy.flow.spi.NodeResult;
import io.apitomy.flow.spi.NodeResultStatus;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

@ApplicationScoped
public class WorkflowExecutionService {

    private static final Logger LOG = Logger.getLogger(WorkflowExecutionService.class);
    private static final Set<NodeType> SUPPORTED_NODE_TYPES =
            Set.of(NodeType.START, NodeType.END, NodeType.ACTION, NodeType.HUMAN_TASK,
                    NodeType.WAIT, NodeType.RECEIVE_EVENT);

    private static final int MAX_TITLE_LENGTH = 500;

    @Inject
    OrphanedHumanTaskCleanup orphanedHumanTaskCleanup;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    Event<SseEvent> sseEvents;

    @Inject
    Event<EventLookbackRequested> lookbackRequests;

    @Inject
    TraceService traceService;

    @Inject
    TaskExecutionService taskExecutionService;

    @Inject
    SdkCallService sdkCallService;

    @Inject
    RunSummaryService runSummaryService;

    private WorkflowEngine workflowEngine;

    @PostConstruct
    void init() {
        NodeExecutorProvider provider = actionType -> new NodeExecutor() {
            @Override
            public String actionType() {
                return actionType;
            }

            @Override
            public NodeResult execute(NodeExecutionContext context) {
                return new NodeResult(NodeResultStatus.PENDING, Map.of());
            }
        };
        this.workflowEngine = new WorkflowEngine(provider, List.of(), null);
    }

    /**
     * Triggers a workflow on a subject with optional run metadata (title, labels). The run's initial context
     * holds the standard inputs its Start node declares. When {@code origin} is non-null the run records the event and ledger entry that
     * started it, and its trace records the event.
     *
     * @param subjectId    the subject to run the workflow on
     * @param definitionId the workflow definition to instantiate
     * @param request      optional run parameters; null is treated as {@link RunRequest#EMPTY}
     * @param origin       the event that started the run; null if not started by an event
     * @return the created workflow run entity
     */
    @Transactional
    public WorkflowRunEntity triggerWorkflow(long subjectId, long definitionId,
                                              RunRequest request, EventOrigin origin) {
        RunRequest effective = request != null ? request : RunRequest.EMPTY;
        try (LogContext logCtx = LogContext.create().subjectId(subjectId)) {
            return startRun(subjectId, definitionId, effective, origin, logCtx);
        }
    }

    /**
     * Triggers a workflow on a subject (e.g. manually). The run has no trigger event.
     *
     * @param subjectId    the subject to run the workflow on
     * @param definitionId the workflow definition to instantiate
     * @return the created workflow run entity
     */
    @Transactional
    public WorkflowRunEntity triggerWorkflow(long subjectId, long definitionId) {
        return triggerWorkflow(subjectId, definitionId, RunRequest.EMPTY, null);
    }

    private WorkflowRunEntity startRun(long subjectId, long definitionId, RunRequest request,
                                       EventOrigin origin, LogContext logCtx) {
        SubjectEntity subject = SubjectEntity.findById(subjectId);
        if (subject == null) {
            throw new WebApplicationException("Subject not found", 404);
        }

        WorkflowRunEntity activeRun = WorkflowRunEntity
                .find("subjectId = ?1 and definitionId = ?2 and status in ?3",
                        subjectId, definitionId, List.of("running", "waiting"))
                .firstResult();
        if (activeRun != null) {
            throw new WorkflowRunConflictException(subjectId, definitionId);
        }

        WorkflowDefinitionEntity definition =
                WorkflowDefinitionEntity.findById(definitionId);
        if (definition == null) {
            throw new WebApplicationException(
                    "Workflow definition not found", 404);
        }
        if (definition.currentVersion == null) {
            throw new WebApplicationException(
                    "Workflow definition has no published version", 400);
        }

        WorkflowDefinitionVersionEntity version =
                WorkflowDefinitionVersionEntity
                        .find("definitionId = ?1 and version = ?2",
                                definitionId, definition.currentVersion)
                        .firstResult();
        if (version == null) {
            throw new WebApplicationException(
                    "Published version not found", 400);
        }

        Workflow workflow = deserializeWorkflow(version.content);

        validateNodeTypes(workflow);

        // Resolved lazily: the event is loaded and parsed only when the Start node declares it.
        Supplier<JsonNode> eventValue = () -> {
            if (origin == null || origin.eventId() == null) {
                return null;
            }
            StreamEventEntity event = StreamEventEntity.findById(origin.eventId());
            return event != null ? StandardInputs.eventValue(event, objectMapper) : null;
        };
        StandardInputs.Resolution resolution = StandardInputs.resolve(workflow, subject, eventValue);
        if (!resolution.missingRequired().isEmpty()) {
            String message = "Cannot start workflow \"" + definition.name + "\": required input(s) not available: "
                    + String.join(", ", resolution.missingRequired());
            // The message constructor keeps getMessage() meaningful for schedule trigger outcomes.
            throw new WebApplicationException(message,
                    Response.status(400).entity(Map.of("message", message)).build());
        }
        Map<String, Object> context = new HashMap<>(resolution.context());

        WorkflowInstance instance;
        try {
            instance = workflowEngine.startWorkflow(workflow, context);
        } catch (IllegalArgumentException | WorkflowValidationException e) {
            String message = e.getMessage() != null ? e.getMessage() : "Workflow could not be started.";
            throw new WebApplicationException(
                    Response.status(400)
                            .entity(Map.of("message", message))
                            .build());
        }

        WorkflowRunEntity entity = new WorkflowRunEntity();
        entity.subjectId = subjectId;
        entity.definitionId = definitionId;
        entity.definitionVersion = definition.currentVersion;
        entity.title = resolveTitle(request.title());
        entity.labels = RunLabels.normalize(request.labels());
        Map<String, Object> storedInputs = new LinkedHashMap<>(resolution.context());
        storedInputs.remove(StandardInputs.EVENT); // the event is linked as the run's trigger
        entity.inputs = storedInputs.isEmpty() ? null : toJsonOrNull(storedInputs);
        entity.startedOn = Instant.now();
        if (origin != null) {
            entity.triggerEventId = origin.eventId();
            entity.triggerLedgerId = origin.ledgerId();
        }
        persistInstanceState(entity, instance);
        entity.persist();
        logCtx.workflowRunId(entity.id);

        try {
            TraceContext traceCtx = traceService.createTrace(
                    "workflow",
                    "Workflow: " + definition.name,
                    entity.triggerEventId, subject.id,
                    "workflow", "Workflow: " + definition.name,
                    "workflow-run", entity.id);
            entity.traceId = traceCtx.traceId();
            logCtx.traceId(entity.traceId);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to create trace for workflow run %d", entity.id);
        }

        if (instance.status() == InstanceStatus.WAITING) {
            createTasksForActiveBranches(workflow, instance, entity);
        } else if (instance.status() == InstanceStatus.COMPLETED
                || instance.status() == InstanceStatus.FAILED) {
            // The run finished synchronously during start; close its trace now since
            // no task/wait/event callback will ever do it.
            if (entity.completedOn == null) {
                entity.completedOn = Instant.now();
            }
            completeRunTrace(entity,
                    instance.status() == InstanceStatus.COMPLETED ? "completed" : "failed");
            onRunTerminal(entity);
        }

        logActivity(subjectId, "workflow-started",
                "Workflow started: " + definition.name, entity.traceId);
        sseEvents.fire(SseEvent.workflowUpdated(
                entity.subjectId, entity.id, entity.status));

        return entity;
    }

    /**
     * Called when a workflow-spawned task completes, advancing the workflow.
     */
    @Transactional
    public void onTaskCompleted(long taskId) {
        TaskEntity task = TaskEntity.findById(taskId);
        if (task == null || task.workflowRunId == null) {
            return;
        }
        try (LogContext ignored = LogContext.create()
                .traceId(task.traceId)
                .subjectId(task.subjectId)
                .taskId(task.id)
                .workflowRunId(task.workflowRunId)) {
            advanceAfterTask(task);
        }
    }

    private void advanceAfterTask(TaskEntity task) {
        long taskId = task.id;

        WorkflowRunEntity entity =
                WorkflowRunEntity.findById(task.workflowRunId, LockModeType.PESSIMISTIC_WRITE);
        if (entity == null) {
            LOG.warnf("Workflow instance %d not found for task %d",
                    task.workflowRunId, taskId);
            return;
        }
        // A run that already ended (e.g. cancelled or failed) cannot accept node results: the engine
        // would throw and mark the caller's transaction rollback-only (#343).
        if (isTerminal(entity)) {
            LOG.infof("Workflow run %d is already %s; not advancing it for task %d",
                    entity.id, entity.status, taskId);
            return;
        }

        Workflow workflow = loadWorkflowContent(
                entity.definitionId, entity.definitionVersion);
        WorkflowInstance instance = deserializeInstance(entity.instanceState);
        if (instance.status() != InstanceStatus.WAITING) {
            LOG.debugf("Workflow run %d instance is %s, not WAITING; ignoring completion of task %d",
                    entity.id, instance.status(), Long.valueOf(taskId));
            return;
        }

        NodeResult result;
        HumanTaskInfo humanTaskInfo = workflowEngine.getHumanTaskInfo(workflow, instance, task.nodeId);
        if (humanTaskInfo != null) {
            if ("Completed".equals(task.status)) {
                Map<String, Object> answers = WorkflowHumanTaskMapper.coerceAnswers(
                        humanTaskInfo.outputs(), parseOutputMap(task.output));
                result = new NodeResult(NodeResultStatus.COMPLETED, answers);
            } else {
                result = new NodeResult(NodeResultStatus.FAILED, Map.of());
            }
        } else if ("Completed".equals(task.status)) {
            Map<String, Object> outputMap = parseOutputMap(task.output);
            ActionTypeEntity at = ActionTypeEntity.find("name", task.actionType).firstResult();
            if (at != null && at.outputs != null && !at.outputs.isEmpty()) {
                List<String> outputErrors = ActionTypeIoValidator.validate(at.outputs, outputMap);
                if (!outputErrors.isEmpty()) {
                    String reason = "Output validation failed: " + String.join("; ", outputErrors);
                    LOG.warnf("Workflow task %d %s", task.id, reason);
                    task.status = "Failed";
                    task.executionLog = appendReason(task.executionLog, reason);
                    reconcileTaskTraceNodeFailed(task);
                    sseEvents.fire(SseEvent.taskUpdated(task.subjectId, task.id, "Failed"));
                    result = new NodeResult(NodeResultStatus.FAILED, Map.of("error", reason));
                } else {
                    result = new NodeResult(NodeResultStatus.COMPLETED, outputMap);
                }
            } else {
                result = new NodeResult(NodeResultStatus.COMPLETED, outputMap);
            }
        } else {
            result = failedNodeResult(task);
        }

        advanceWorkflow(entity, workflow, instance, task.nodeId, result);
    }

    /**
     * Called when a workflow-spawned Wait node's duration has elapsed,
     * advancing the workflow. The caller ({@link WorkflowWaitScheduler}) is
     * responsible for deleting the corresponding {@link WorkflowWaitEntity}
     * row in the same transaction, making resumption idempotent.
     */
    @Transactional
    public void onWaitElapsed(long runId, String nodeId) {
        onWaitElapsed(runId, nodeId, null);
    }

    /**
     * Called when a workflow-spawned Wait node's duration has elapsed (see
     * {@link #onWaitElapsed(long, String)}). The wait ID identifies the parked trace node to
     * complete, so with parallel waits only this wait's node is completed.
     *
     * @param runId  the id of the run to advance
     * @param nodeId the elapsed wait node's id
     * @param waitId the elapsed {@link WorkflowWaitEntity}'s id; null if unknown
     */
    @Transactional
    public void onWaitElapsed(long runId, String nodeId, Long waitId) {
        try (LogContext logCtx = LogContext.create().workflowRunId(runId)) {
            advanceAfterWait(runId, nodeId, waitId, logCtx);
        }
    }

    private void advanceAfterWait(long runId, String nodeId, Long waitId, LogContext logCtx) {
        WorkflowRunEntity entity = WorkflowRunEntity.findById(runId);
        if (entity == null) {
            LOG.warnf("Workflow run %d not found for elapsed wait node %s",
                    runId, nodeId);
            return;
        }
        logCtx.traceId(entity.traceId).subjectId(entity.subjectId);

        completeParkedTraceNode(entity, "workflow-wait", waitId);

        Workflow workflow = loadWorkflowContent(
                entity.definitionId, entity.definitionVersion);
        WorkflowInstance instance = deserializeInstance(entity.instanceState);

        NodeResult result = new NodeResult(NodeResultStatus.COMPLETED, Map.of());
        advanceWorkflow(entity, workflow, instance, nodeId, result);
    }

    /**
     * Called when an Axiom event has matched a workflow's parked receive-event
     * node, advancing the workflow. The event map is delivered to the engine
     * as the node's {@code event} result; only the node's declared
     * {@code outputs} (EL expressions over {@code event}, e.g.
     * {@code event.payload.number}) are written to the workflow context. A
     * node without outputs writes nothing to the context. The caller
     * (WorkflowEventDispatcher) is responsible for deleting the corresponding
     * {@link WorkflowEventSubscriptionEntity} row in the same transaction.
     *
     * @param runId    the id of the run to advance
     * @param nodeId   the parked receive-event node's id
     * @param eventMap the matched event, as built by WorkflowEventMapper
     */
    @Transactional
    public void onEventReceived(long runId, String nodeId, Map<String, Object> eventMap) {
        onEventReceived(runId, nodeId, eventMap, null, null);
    }

    /**
     * Called when a stream event has matched a workflow's parked receive-event node, advancing
     * the workflow (see {@link #onEventReceived(long, String, Map)}). When the event is known,
     * records which event resumed the run: a {@link WorkflowRunResumeEntity} row, and the event
     * ID on the receive-event trace node's summary.
     *
     * @param runId    the id of the run to advance
     * @param nodeId   the parked receive-event node's id
     * @param eventMap the matched event
     * @param origin   the stream event that resumed the run; null if unknown
     * @param subscriptionId the consumed {@link WorkflowEventSubscriptionEntity}'s id, which
     *                       identifies the parked trace node (parallel branches each have
     *                       their own); null if unknown
     * @return the run that was resumed, or null if the run was not found
     */
    @Transactional
    public ResumedRun onEventReceived(long runId, String nodeId, Map<String, Object> eventMap,
                                      EventOrigin origin, Long subscriptionId) {
        try (LogContext logCtx = LogContext.create()
                .workflowRunId(runId)
                .eventId(origin != null ? origin.eventId() : null)) {
            return advanceAfterEvent(runId, nodeId, eventMap, origin, subscriptionId, logCtx);
        }
    }

    private ResumedRun advanceAfterEvent(long runId, String nodeId, Map<String, Object> eventMap,
                                         EventOrigin origin, Long subscriptionId,
                                         LogContext logCtx) {
        WorkflowRunEntity entity = WorkflowRunEntity.findById(runId);
        if (entity == null) {
            LOG.warnf("Workflow run %d not found for received event at node %s",
                    runId, nodeId);
            return null;
        }
        logCtx.traceId(entity.traceId).subjectId(entity.subjectId);

        Long traceNodeId = completeParkedTraceNode(entity, "workflow-event-subscription",
                subscriptionId);
        if (origin != null && origin.eventId() != null) {
            recordResume(entity, nodeId, origin, traceNodeId);
        }

        Workflow workflow = loadWorkflowContent(
                entity.definitionId, entity.definitionVersion);
        WorkflowInstance instance = deserializeInstance(entity.instanceState);

        NodeResult result = new NodeResult(
                NodeResultStatus.COMPLETED, eventMap);
        advanceWorkflow(entity, workflow, instance, nodeId, result);
        return new ResumedRun(entity.id, entity.subjectId, nodeId, entity.traceId, traceNodeId);
    }

    /**
     * Records that a stream event resumed a run at a receive-event node: a resume row (the
     * consumed subscription row is deleted) and the event ID on the trace node's summary.
     */
    private void recordResume(WorkflowRunEntity entity, String nodeId, EventOrigin origin,
                              Long traceNodeId) {
        WorkflowRunResumeEntity resume = new WorkflowRunResumeEntity();
        resume.runId = entity.id;
        resume.nodeId = nodeId;
        resume.eventId = origin.eventId();
        resume.ledgerId = origin.ledgerId();
        resume.traceNodeId = traceNodeId;
        resume.resumedOn = Instant.now();
        resume.persist();

        if (traceNodeId == null) {
            return;
        }
        try {
            // Own transaction, like TraceService's node updates (this transaction never
            // modifies the trace node, so it cannot overwrite this change).
            QuarkusTransaction.requiringNew().run(() -> {
                TraceNodeEntity node =
                        TraceNodeEntity.findById(traceNodeId);
                if (node != null) {
                    String suffix = " \u2014 resumed by event " + origin.eventId();
                    String summary = node.summary != null ? node.summary : "";
                    int room = 1024 - suffix.length();
                    node.summary = (summary.length() > room ? summary.substring(0, room) : summary)
                            + suffix;
                }
            });
        } catch (Exception e) {
            LOG.warnf(e, "Failed to record resuming event on trace node %d", traceNodeId);
        }
    }

    /**
     * Applies a node result to a run's instance via the engine, persists the
     * advanced instance state, spawns follow-on tasks/waits for a WAITING
     * result, and handles terminal (COMPLETED/FAILED) transitions. Shared by
     * {@link #onTaskCompleted(long)}, {@link #onWaitElapsed(long, String)},
     * and {@link #onEventReceived(long, String, Map)}.
     */
    private void advanceWorkflow(WorkflowRunEntity entity, Workflow workflow,
            WorkflowInstance instance, String nodeId, NodeResult result) {
        try (LogContext ignored = LogContext.create()
                .traceId(entity.traceId)
                .subjectId(entity.subjectId)
                .workflowRunId(entity.id)) {
            doAdvanceWorkflow(entity, workflow, instance, nodeId, result);
        }
    }

    private void doAdvanceWorkflow(WorkflowRunEntity entity, Workflow workflow,
            WorkflowInstance instance, String nodeId, NodeResult result) {
        WorkflowInstance advanced = workflowEngine.completeNode(
                workflow, instance, nodeId, result);
        applyAdvancedInstance(entity, workflow, advanced);
    }

    /**
     * Persists an advanced instance, spawns follow-on tasks/waits/subscriptions for a WAITING
     * instance and handles terminal (COMPLETED/FAILED) transitions.
     */
    private void applyAdvancedInstance(WorkflowRunEntity entity, Workflow workflow,
            WorkflowInstance advanced) {
        persistInstanceState(entity, advanced);

        if (advanced.status() == InstanceStatus.WAITING) {
            createTasksForActiveBranches(workflow, advanced, entity);
        } else if (advanced.status() == InstanceStatus.COMPLETED) {
            entity.completedOn = Instant.now();
            completeRunTrace(entity, "completed");
            onRunTerminal(entity);
            logActivity(entity.subjectId, "workflow-completed",
                    "Workflow completed", entity.traceId);
        } else if (advanced.status() == InstanceStatus.FAILED) {
            // A failed run can never consume the human tasks of its other branches.
            orphanedHumanTaskCleanup.cancelPendingHumanTasks(entity.id, "failed");
            entity.completedOn = Instant.now();
            completeRunTrace(entity, "failed");
            onRunTerminal(entity);
            logActivity(entity.subjectId, "workflow-failed",
                    "Workflow failed: " + advanced.failureReason(), entity.traceId);
            sseEvents.fire(SseEvent.notification(
                    "Workflow failed for subject", "error"));
        }

        sseEvents.fire(SseEvent.workflowUpdated(
                entity.subjectId, entity.id, entity.status));
    }

    /**
     * Sets a run's title; a null or blank title clears it. Workflows set it through the
     * {@code axiom_set_workflow_run_title} SDK function.
     *
     * @param runId the workflow run id
     * @param title the new title, or null/blank to clear it
     * @return the stored title (trimmed), or null when cleared
     * @throws WebApplicationException 404 when the run does not exist, 400 when the title is too long
     */
    // Validation failures must not roll back the caller's transaction: an sdk: node reports them as a failed call.
    @Transactional(dontRollbackOn = WebApplicationException.class)
    public String setRunTitle(long runId, String title) {
        WorkflowRunEntity entity = WorkflowRunEntity.findById(runId);
        if (entity == null) {
            throw new WebApplicationException(Response.status(404)
                    .entity(Map.of("message", "Workflow run not found: " + runId)).build());
        }
        entity.title = resolveTitle(title);
        sseEvents.fire(SseEvent.workflowUpdated(entity.subjectId, entity.id, entity.status));
        return entity.title;
    }

    /**
     * Replaces a run's labels. Labels are trimmed, blank ones dropped and duplicates removed. Backs the REST
     * label update and the {@code axiom_add_run_label} / {@code axiom_remove_run_label} SDK functions.
     *
     * @param runId  the workflow run id
     * @param labels the new labels; null clears them
     * @return the stored labels
     * @throws WebApplicationException 404 when the run does not exist, 400 when a label is too long
     */
    // Validation failures must not roll back the caller's transaction: an sdk: node reports them as a failed call.
    @Transactional(dontRollbackOn = WebApplicationException.class)
    public List<String> setRunLabels(long runId, List<String> labels) {
        WorkflowRunEntity entity = WorkflowRunEntity.findById(runId);
        if (entity == null) {
            throw new WebApplicationException(Response.status(404)
                    .entity(Map.of("message", "Workflow run not found: " + runId)).build());
        }
        String tooLong = RunLabels.findTooLong(labels);
        if (tooLong != null) {
            throw new WebApplicationException(Response.status(400)
                    .entity(Map.of("message", "Labels must be at most " + RunLabels.MAX_LENGTH + " characters"))
                    .build());
        }
        List<String> normalized = RunLabels.normalize(labels);
        if (!normalized.equals(entity.labels)) {
            entity.labels.clear();
            entity.labels.addAll(normalized);
            sseEvents.fire(SseEvent.workflowUpdated(entity.subjectId, entity.id, entity.status));
        }
        return new ArrayList<>(entity.labels);
    }

    /**
     * Cancels a running or waiting workflow run.
     *
     * @param runId the workflow run id
     */
    @Transactional
    public void cancelWorkflowRun(long runId) {
        // Serializes with a concurrent Inbox completion, which locks the same row first.
        WorkflowRunEntity entity = WorkflowRunEntity.findById(runId, LockModeType.PESSIMISTIC_WRITE);
        if (entity == null) {
            throw new WebApplicationException("Workflow run not found", 404);
        }
        if (!"running".equals(entity.status) && !"waiting".equals(entity.status)) {
            throw new WebApplicationException(
                    "Workflow instance is already in a terminal state", 409);
        }

        Workflow workflow = loadWorkflowContent(
                entity.definitionId, entity.definitionVersion);
        WorkflowInstance instance = deserializeInstance(entity.instanceState);

        WorkflowInstance cancelled = workflowEngine.cancelWorkflow(
                workflow, instance);

        persistInstanceState(entity, cancelled);
        WorkflowWaitEntity.delete("runId", entity.id);
        WorkflowEventSubscriptionEntity.delete("runId", entity.id);
        orphanedHumanTaskCleanup.cancelPendingHumanTasks(entity.id, "cancelled");
        entity.completedOn = Instant.now();
        completeRunTrace(entity, "cancelled");
        onRunTerminal(entity);

        List<TaskEntity> activeTasks = TaskEntity
                .<TaskEntity>find("workflowRunId = ?1 and status in ?2",
                        entity.id,
                        List.of("Pending", "InProgress"))
                .list();
        Instant cancelledOn = Instant.now();
        activeTasks.forEach(activeTask -> {
            activeTask.status = "Failed";
            activeTask.output = "Cancelled: workflow was cancelled";
            activeTask.completedOn = cancelledOn;
        });
        activeTasks.forEach(activeTask -> taskExecutionService.cancelRunningTask(activeTask.id));

        logActivity(entity.subjectId, "workflow-cancelled", "Workflow cancelled", entity.traceId);
        sseEvents.fire(SseEvent.workflowUpdated(
                entity.subjectId, entity.id, entity.status));
    }

    // -- Private helpers --

    /**
     * Whether a run has reached a terminal state (completed, failed or cancelled).
     *
     * @param run the workflow run
     * @return true when the run can no longer advance
     */
    static boolean isTerminal(WorkflowRunEntity run) {
        return HistoryCleanup.FINISHED_WORKFLOW_RUN_STATUSES.contains(run.status);
    }

    /**
     * Rebuilds a {@link TraceContext} rooted at a run's trace root node, or
     * null if the run has no trace or the root cannot be found.
     */
    private TraceContext traceContextFor(WorkflowRunEntity run) {
        if (run.traceId == null) {
            return null;
        }
        TraceNodeEntity root =
                TraceNodeEntity.find(
                        "traceId = ?1 and parentNodeId is null", run.traceId)
                        .firstResult();
        if (root == null) {
            return null;
        }
        return new TraceContext(run.traceId, root.id);
    }

    /**
     * Completes the trace node for a parked workflow node (wait or receive-event)
     * when the node resumes. Looks up the trace node by entity type and marks it
     * completed.
     */
    /**
     * Completes the run's in-progress parked trace node of the given entity type and returns
     * its id. When the entity id (wait or subscription id) is known, only that entity's node
     * matches, so parallel parked branches never complete each other's nodes.
     */
    private Long completeParkedTraceNode(WorkflowRunEntity entity, String entityType,
                                         Long entityId) {
        if (entity.traceId == null) {
            return null;
        }
        try {
            TraceNodeEntity node = entityId != null
                    ? TraceNodeEntity.<TraceNodeEntity>find(
                            "traceId = ?1 and entityType = ?2 and entityId = ?3"
                                    + " and status = 'in-progress'",
                            entity.traceId, entityType, String.valueOf(entityId)).firstResult()
                    : TraceNodeEntity.<TraceNodeEntity>find(
                            "traceId = ?1 and entityType = ?2 and status = 'in-progress'",
                            entity.traceId, entityType).firstResult();
            if (node != null) {
                traceService.completeNode(node.id, "completed");
                return node.id;
            }
        } catch (Exception e) {
            LOG.warnf(e, "Failed to complete parked trace node for workflow run %d", entity.id);
        }
        return null;
    }

    /** Shared hook for every transition of a run into a terminal state. */
    private void onRunTerminal(WorkflowRunEntity entity) {
        try {
            runSummaryService.enqueueIfEnabled(entity);
        } catch (RuntimeException e) {
            LOG.warnf(e, "Failed to queue the AI summary of run %d", entity.id);
        }
    }

    /** Best-effort completion of a run's execution trace. */
    private void completeRunTrace(WorkflowRunEntity run, String status) {
        if (run.traceId == null) {
            return;
        }
        try {
            traceService.completeTrace(run.traceId, status);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to complete trace for workflow run %d", run.id);
        }
    }

    /** Task statuses that count as "open" for idempotency checks against a node. */
    private static final List<String> OPEN_TASK_STATUSES =
            List.of("Pending", "InProgress", "AwaitingInput");

    /**
     * Creates a task for every active branch node of a WAITING instance that
     * does not already have an open task, e.g. after a fork spawns several
     * concurrently-active branches. Idempotent: a branch node with an
     * existing open ({@code Pending}/{@code InProgress}/{@code AwaitingInput})
     * task for this run is skipped, so re-entrant calls (or branches whose
     * task already exists from a prior invocation) never create duplicates.
     */
    private void createTasksForActiveBranches(Workflow workflow,
            WorkflowInstance instance, WorkflowRunEntity entity) {
        for (ActiveBranch branch : instance.activeBranches()) {
            String nodeId = branch.nodeId();
            long openCount = TaskEntity.count(
                    "workflowRunId = ?1 and nodeId = ?2 and status in ?3",
                    entity.id, nodeId, OPEN_TASK_STATUSES);
            if (openCount > 0) {
                continue;
            }
            createTaskForNode(entity, workflow, instance, nodeId);
        }
    }

    /**
     * Creates the appropriate task (human-task or action) for a single node
     * of a WAITING instance, addressed explicitly by {@code nodeId} (rather
     * than relying on {@code instance.currentNodeId()}, which is only
     * meaningful for single-branch instances).
     */
    private void createTaskForNode(WorkflowRunEntity entity,
            Workflow workflow, WorkflowInstance instance, String nodeId) {
        HumanTaskInfo humanTaskInfo = workflowEngine.getHumanTaskInfo(workflow, instance, nodeId);
        if (humanTaskInfo != null) {
            createHumanTaskForNode(entity, nodeId, humanTaskInfo);
            return;
        }

        WaitInfo waitInfo = workflowEngine.getWaitInfo(workflow, instance, nodeId);
        if (waitInfo != null) {
            createWaitForNode(entity, waitInfo);
            return;
        }

        ReceiveEventInfo receiveEventInfo =
                workflowEngine.getReceiveEventInfo(workflow, instance, nodeId);
        if (receiveEventInfo != null) {
            createEventSubscriptionForNode(entity, receiveEventInfo);
            return;
        }

        ActionInfo actionInfo = workflowEngine.getActionInfo(workflow, instance, nodeId);
        if (actionInfo == null) {
            LOG.warnf("No action info for node %s in instance %d", nodeId, entity.id);
            return;
        }

        // Check for SDK call prefix — execute synchronously, no task created
        String actionTypeStr = actionInfo.actionType();
        if (actionTypeStr != null && actionTypeStr.startsWith("sdk:")) {
            executeSdkCallForNode(entity, workflow, instance, nodeId, actionInfo);
            return;
        }

        // Strip "action:" prefix if present (backward-compatible)
        if (actionTypeStr != null && actionTypeStr.startsWith("action:")) {
            actionTypeStr = actionTypeStr.substring("action:".length());
        }

        TaskEntity task = new TaskEntity();
        task.subjectId = entity.subjectId;
        task.actionType = actionTypeStr;
        task.createdBy = "workflow";
        task.status = "Pending";
        task.input = serializeInputs(actionInfo);
        task.workflowRunId = entity.id;
        task.nodeId = nodeId;
        task.traceId = entity.traceId;
        task.createdOn = Instant.now();
        task.persist();

        TraceContext traceCtx = traceContextFor(entity);
        if (traceCtx != null) {
            try {
                traceService.addNode(traceCtx, "task", "in-progress",
                        "Node: " + actionInfo.actionType(), "task", task.id);
            } catch (Exception e) {
                LOG.warnf(e, "Failed to add workflow task trace node");
            }
        }

        LOG.infof("Created task %d for workflow instance %d (action: %s)",
                task.id, entity.id, actionInfo.actionType());

        sseEvents.fire(SseEvent.taskUpdated(entity.subjectId, task.id, task.status));
    }

    /**
     * Executes an SDK function call directly for a workflow action node,
     * then advances the workflow with the result. No task entity is created.
     */
    private void executeSdkCallForNode(WorkflowRunEntity entity,
            Workflow workflow, WorkflowInstance instance, String nodeId,
            ActionInfo actionInfo) {
        String functionName = actionInfo.actionType().substring("sdk:".length());

        // Build parameters from the action info's resolved inputs
        Map<String, Object> params = new HashMap<>();
        if (actionInfo.resolvedInputs() != null) {
            params.putAll(actionInfo.resolvedInputs());
        }
        // Always inject subjectId from the workflow run
        params.putIfAbsent("subjectId", entity.subjectId);
        // The calling run is the default run for run-scoped SDK functions
        params.putIfAbsent("runId", entity.id);

        LOG.infof("Executing SDK call %s for workflow %d node %s", functionName, entity.id, nodeId);

        SdkCallService.SdkCallResult result = sdkCallService.execute(functionName, params);

        // Build node result and advance the workflow
        Map<String, Object> output = new HashMap<>(result.outputMap());
        output.put("success", result.success());
        output.put("output", result.output());

        NodeResult nodeResult = new NodeResult(
                result.success() ? NodeResultStatus.COMPLETED : NodeResultStatus.FAILED,
                output);

        advanceWorkflow(entity, workflow, instance, nodeId, nodeResult);

        LOG.infof("SDK call %s %s for workflow %d node %s: %s",
                functionName, result.success() ? "completed" : "failed",
                entity.id, nodeId, result.output());
    }

    /**
     * Creates an inbox task ({@code AwaitingInput}) for a workflow that has parked on a human-task
     * node, mapping the node's Flow config into human-facing context and a completion form.
     *
     * @param entity        the owning workflow run
     * @param nodeId        the parked human-task node's id
     * @param humanTaskInfo the engine's human-task introspection for {@code nodeId}
     */
    private void createHumanTaskForNode(WorkflowRunEntity entity,
            String nodeId, HumanTaskInfo humanTaskInfo) {
        TaskEntity task = new TaskEntity();
        task.subjectId = entity.subjectId;
        // The node's EL title (Flow falls back to the node name when it is absent or fails).
        String title = humanTaskInfo.title();
        if (title == null || title.isBlank()) {
            title = humanTaskInfo.nodeName();
        }
        title = title != null && !title.isBlank() ? title.strip() : "Human Task";
        task.actionType = title.length() > 255 ? title.substring(0, 252) + "..." : title;
        task.createdBy = "workflow";
        task.status = "Pending";
        task.workflowRunId = entity.id;
        task.nodeId = nodeId;
        task.traceId = entity.traceId;
        task.createdOn = Instant.now();

        try {
            task.humanContext = objectMapper.writeValueAsString(
                    WorkflowHumanTaskMapper.toHumanContext(humanTaskInfo));
            OutputSchema schema = WorkflowHumanTaskMapper.toOutputSchema(humanTaskInfo.outputs());
            task.outputSchema = schema != null ? objectMapper.writeValueAsString(schema) : null;
        } catch (JacksonException e) {
            throw new WebApplicationException(
                    "Failed to serialize human task context", 500);
        }
        task.persist();

        TraceContext traceCtx = traceContextFor(entity);
        if (traceCtx != null) {
            try {
                traceService.addNode(traceCtx, "task", "in-progress",
                        "Human task: " + task.actionType, "task", task.id);
            } catch (Exception e) {
                LOG.warnf(e, "Failed to add workflow human-task trace node");
            }
        }

        LOG.infof("Created human task %d for workflow instance %d (node: %s)",
                task.id, entity.id, task.nodeId);

        taskExecutionService.markTaskAwaitingInput(task.id);
    }

    /**
     * Parks a branch that has entered a Wait node: persists a
     * {@link WorkflowWaitEntity} so {@link WorkflowWaitScheduler} can resume
     * the branch once the node's duration elapses. No task is created — the
     * wait resolves automatically, without user action.
     *
     * @param entity   the owning workflow run
     * @param waitInfo the engine's wait introspection for the parked node
     */
    private void createWaitForNode(WorkflowRunEntity entity, WaitInfo waitInfo) {
        Instant now = Instant.now();
        WorkflowWaitEntity wait = new WorkflowWaitEntity();
        wait.runId = entity.id;
        wait.nodeId = waitInfo.nodeId();
        wait.resumeAt = now.plus(waitInfo.duration());
        wait.createdOn = now;
        wait.persist();

        TraceContext traceCtx = traceContextFor(entity);
        if (traceCtx != null) {
            try {
                String nodeName = waitInfo.nodeName();
                String label = (nodeName != null && !nodeName.isBlank() ? nodeName : "Wait")
                        + " (" + waitInfo.duration() + ")";
                traceService.addNode(traceCtx, "task", "in-progress", label,
                        "workflow-wait", wait.id);
            } catch (Exception e) {
                LOG.warnf(e, "Failed to add workflow wait trace node");
            }
        }

        LOG.infof("Parked workflow instance %d at wait node %s until %s",
                entity.id, wait.nodeId, wait.resumeAt);
    }

    /**
     * Parks a branch that has entered a receive-event node: persists a
     * {@link WorkflowEventSubscriptionEntity} so the event dispatcher can
     * resume the branch when a matching event arrives. No task is created —
     * the node resolves automatically, without user action.
     *
     * @param entity           the owning workflow run
     * @param receiveEventInfo the engine's receive-event introspection for the parked node
     */
    private void createEventSubscriptionForNode(WorkflowRunEntity entity,
            ReceiveEventInfo receiveEventInfo) {
        WorkflowEventSubscriptionEntity sub = new WorkflowEventSubscriptionEntity();
        sub.runId = entity.id;
        sub.nodeId = receiveEventInfo.nodeId();
        sub.eventType = receiveEventInfo.eventType();
        sub.subjectId = entity.subjectId;
        Instant now = Instant.now();
        sub.createdOn = now;
        sub.correlationKey = receiveEventInfo.subscriptionKey();
        if (receiveEventInfo.timeout() != null) {
            sub.timeoutAt = now.plus(receiveEventInfo.timeout());
        }
        sub.lookbackFrom = lookbackFrom(receiveEventInfo.lookback(), entity.startedOn, now);
        sub.persist();
        if (sub.lookbackFrom != null) {
            // Offered stored events after this transaction commits (see WorkflowEventDispatcher).
            lookbackRequests.fire(new EventLookbackRequested(sub.id));
        }

        TraceContext traceCtx = traceContextFor(entity);
        if (traceCtx != null) {
            try {
                String nodeName = receiveEventInfo.nodeName();
                String label = (nodeName != null && !nodeName.isBlank()
                        ? nodeName : "Receive event")
                        + " (awaiting: " + sub.eventType + ")";
                traceService.addNode(traceCtx, "task", "in-progress", label,
                        "workflow-event-subscription", sub.id);
            } catch (Exception e) {
                LOG.warnf(e, "Failed to add workflow event-subscription trace node");
            }
        }

        LOG.infof("Parked workflow instance %d at receive-event node %s (awaiting: %s)",
                entity.id, sub.nodeId, sub.eventType);
    }

    /**
     * The start of a receive-event node's look-back window: the run's start for {@code run-start}
     * (the default), {@code now - duration} but never before the run's start for a duration, and
     * null (no look-back) for {@code none}.
     *
     * @param lookback  the node's parsed lookback; null means {@code run-start}
     * @param runStart  when the run started; null if unknown
     * @param now       the current time
     * @return the window start, or null when no stored events should be offered
     */
    static Instant lookbackFrom(EventLookback lookback, Instant runStart, Instant now) {
        if (runStart == null) {
            return null;
        }
        if (lookback == null || lookback.mode() == EventLookback.Mode.RUN_START) {
            return runStart;
        }
        if (lookback.mode() == EventLookback.Mode.NONE || lookback.duration() == null) {
            return null;
        }
        Instant windowStart = now.minus(lookback.duration());
        return windowStart.isAfter(runStart) ? windowStart : runStart;
    }

    /**
     * Called when a parked receive-event branch's timeout has elapsed without a matching event:
     * the branch follows its timeout edge. The caller ({@link WorkflowWaitScheduler}) deletes the
     * {@link WorkflowEventSubscriptionEntity} row in the same transaction. Does nothing when the
     * branch is no longer parked (Flow returns the instance unchanged).
     *
     * @param runId          the id of the run to advance
     * @param nodeId         the timed-out receive-event node's id
     * @param subscriptionId the consumed subscription's id (identifies the parked trace node)
     */
    @Transactional
    public void onReceiveEventTimeout(long runId, String nodeId, Long subscriptionId) {
        try (LogContext logCtx = LogContext.create().workflowRunId(runId)) {
            WorkflowRunEntity entity = WorkflowRunEntity.findById(runId);
            if (entity == null || entity.completedOn != null) {
                return;
            }
            logCtx.traceId(entity.traceId).subjectId(entity.subjectId);
            Workflow workflow = loadWorkflowContent(entity.definitionId, entity.definitionVersion);
            WorkflowInstance instance = deserializeInstance(entity.instanceState);
            WorkflowInstance advanced = workflowEngine.onReceiveEventTimeout(workflow, instance, nodeId);
            if (advanced == instance) {
                return;
            }
            completeParkedTraceNode(entity, "workflow-event-subscription", subscriptionId);
            LOG.infof("Receive-event node %s of workflow run %d timed out", nodeId, runId);
            try (LogContext ignored = LogContext.create()
                    .traceId(entity.traceId)
                    .subjectId(entity.subjectId)
                    .workflowRunId(entity.id)) {
                applyAdvancedInstance(entity, workflow, advanced);
            }
        }
    }

    private void persistInstanceState(WorkflowRunEntity entity,
            WorkflowInstance instance) {
        try {
            entity.instanceState = objectMapper.writeValueAsString(instance);
        } catch (JacksonException e) {
            throw new WebApplicationException(
                    "Failed to serialize workflow instance state", 500);
        }
        entity.status = instance.status().name().toLowerCase();
        entity.currentNodeId = instance.currentNodeId();
        entity.failureReason = instance.failureReason();
    }

    private void validateNodeTypes(Workflow workflow) {
        List<String> unsupported = workflow.nodes().stream()
                .map(WorkflowNode::type)
                .filter(type -> !SUPPORTED_NODE_TYPES.contains(type))
                .map(NodeType::name)
                .distinct()
                .toList();
        if (!unsupported.isEmpty()) {
            throw new WebApplicationException(
                    "Workflow contains unsupported node types: "
                            + String.join(", ", unsupported)
                            + ". Supported: start, end, action, human-task, wait, receive-event.",
                    400);
        }
    }

    private Workflow deserializeWorkflow(String json) {
        try {
            return objectMapper.readValue(json, Workflow.class);
        } catch (JacksonException e) {
            throw new WebApplicationException(
                    "Invalid workflow JSON: " + e.getMessage(), 400);
        }
    }

    private WorkflowInstance deserializeInstance(String json) {
        try {
            return objectMapper.readValue(json, WorkflowInstance.class);
        } catch (JacksonException e) {
            throw new WebApplicationException(
                    "Invalid workflow instance state: " + e.getMessage(), 500);
        }
    }

    private Workflow loadWorkflowContent(long definitionId,
            int definitionVersion) {
        WorkflowDefinitionVersionEntity version =
                WorkflowDefinitionVersionEntity
                        .find("definitionId = ?1 and version = ?2",
                                definitionId, definitionVersion)
                        .firstResult();
        if (version == null) {
            throw new WebApplicationException(
                    "Workflow version not found", 500);
        }
        return deserializeWorkflow(version.content);
    }

    private Map<String, Object> parseOutputMap(String output) {
        if (output == null || output.isBlank()) {
            return Map.of();
        }
        String candidate = AgentOutputJsonExtractor.extract(output);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> map = objectMapper.readValue(
                    candidate, Map.class);
            return map;
        } catch (JacksonException e) {
            return Map.of("rawOutput", output);
        }
    }

    /**
     * Appends an output-validation failure reason to a task's execution log,
     * preserving whatever was already there (including the original output).
     *
     * @param existingLog the current execution log, may be null
     * @param reason      the failure reason to append
     * @return the combined log text
     */
    /**
     * Builds the FAILED node result for a failed task, carrying the task's failure detail as
     * {@code error} so the run's failure reason is not just {@code Node returned FAILED: {}}.
     *
     * @param task the failed task
     * @return a FAILED node result with an {@code error} output
     */
    static NodeResult failedNodeResult(TaskEntity task) {
        String reason = task.output;
        if (reason == null || reason.isBlank()) {
            reason = task.executionLog;
        }
        if (reason == null || reason.isBlank()) {
            reason = "Task " + task.id + " failed";
        }
        if (reason.length() > 2000) {
            reason = reason.substring(0, 1997) + "...";
        }
        return new NodeResult(NodeResultStatus.FAILED, Map.of("error", reason));
    }

    private String appendReason(String existingLog, String reason) {
        if (existingLog == null || existingLog.isBlank()) {
            return reason;
        }
        return existingLog + "\n\n" + reason;
    }

    /**
     * Re-completes the task's trace node as {@code failed}. The task path completes
     * it as {@code completed} before output validation runs here, so this corrects
     * the node to match the run's FAILED outcome. Best-effort — trace bookkeeping
     * never blocks workflow advancement.
     *
     * @param task the task whose trace node should be marked failed
     */
    private void reconcileTaskTraceNodeFailed(TaskEntity task) {
        if (task.traceId == null) {
            return;
        }
        try {
            TraceNodeEntity taskNode =
                    TraceNodeEntity.find(
                            "traceId = ?1 and nodeType = 'task' and entityType = 'task' and entityId = ?2",
                            task.traceId, String.valueOf(task.id)).firstResult();
            if (taskNode != null) {
                traceService.completeNode(taskNode.id, "failed");
            }
        } catch (Exception e) {
            LOG.warnf(e, "Failed to reconcile trace node for workflow task %d", task.id);
        }
    }

    private static String resolveTitle(String requested) {
        if (requested == null || requested.isBlank()) {
            // No generated title: lists show the workflow and subject, which is all a default title said.
            return null;
        }
        if (requested.length() > MAX_TITLE_LENGTH) {
            throw new WebApplicationException(Response.status(400)
                    .entity(Map.of("message", "Run title must be at most " + MAX_TITLE_LENGTH + " characters"))
                    .build());
        }
        return requested.trim();
    }

    private String toJsonOrNull(Map<String, ?> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(values);
        } catch (JacksonException e) {
            throw new WebApplicationException("Run metadata is not serializable: " + e.getMessage(), 400);
        }
    }

    private String serializeInputs(ActionInfo actionInfo) {
        if (actionInfo.resolvedInputs() == null
                || actionInfo.resolvedInputs().isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(
                    actionInfo.resolvedInputs());
        } catch (JacksonException e) {
            return null;
        }
    }

    private void logActivity(Long subjectId, String entryType,
            String summary, UUID traceId) {
        ActivityLogEntity log = new ActivityLogEntity();
        log.subjectId = subjectId;
        log.entryType = entryType;
        log.summary = ActivityLogEntity.truncateSummary(summary);
        log.createdOn = Instant.now();
        log.traceId = traceId;
        log.persist();

        sseEvents.fire(SseEvent.activity(entryType, summary));
    }
}
