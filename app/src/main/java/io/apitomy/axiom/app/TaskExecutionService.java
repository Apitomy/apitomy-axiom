package io.apitomy.axiom.app;

import tools.jackson.databind.ObjectMapper;
import io.apitomy.axiom.agents.spi.AgentRegistry;
import io.apitomy.axiom.agents.spi.AgentRequest;
import io.apitomy.axiom.agents.spi.AgentResult;
import io.apitomy.axiom.core.entities.ActionTypeEntity;
import io.apitomy.axiom.core.entities.ActionTypeField;
import io.apitomy.axiom.core.entities.ActivityLogEntity;
import io.apitomy.axiom.core.entities.AgentEntity;
import io.apitomy.axiom.core.entities.AiUsageEntity;
import io.apitomy.axiom.core.entities.SubjectEntity;
import io.apitomy.axiom.core.entities.TaskEntity;
import io.apitomy.axiom.core.entities.ThreadEntryEntity;
import io.apitomy.axiom.core.entities.WorkflowRunEntity;
import io.apitomy.axiom.core.entities.TraceNodeEntity;
import io.apitomy.axiom.core.events.SseEvent;
import io.apitomy.axiom.core.logging.LogContext;
import io.apitomy.axiom.core.services.ActionTypeIoValidator;
import io.apitomy.axiom.core.services.EnvironmentResolver;
import io.apitomy.axiom.core.services.InputBindingResolver;
import io.apitomy.axiom.core.services.MissingSecretException;
import io.apitomy.axiom.core.services.ToolsetResolver;
import io.apitomy.axiom.core.services.WorkspaceService;
import io.apitomy.axiom.core.tracing.TraceService;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.event.Observes;
import jakarta.interceptor.Interceptor;
import jakarta.inject.Inject;
import jakarta.persistence.LockModeType;
import jakarta.transaction.Status;
import jakarta.transaction.Synchronization;
import jakarta.transaction.TransactionSynchronizationRegistry;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Orchestrates task execution. Resolves the appropriate Agent implementation
 * via the AgentPool, enforces subject-level task serialization, manages the
 * task lifecycle, and records results.
 */
@ApplicationScoped
public class TaskExecutionService {

    private static final Logger LOG = Logger.getLogger(TaskExecutionService.class);

    /** Agent executions in flight, by task ID, so cancellation can stop the agent and free its lease. */
    private final Map<Long, RunningAgentTask> runningAgentTasks = new ConcurrentHashMap<>();

    /**
     * An agent execution in flight.
     *
     * @param lease        the lease held by the execution
     * @param executionId  the execution ID passed to the agent
     * @param releaseLease releases the lease at most once
     */
    private record RunningAgentTask(AgentLease lease, String executionId, Runnable releaseLease) { }

    @Inject
    AgentPool agentPool;

    @Inject
    TransactionSynchronizationRegistry txRegistry;

    @Inject
    AgentRegistry agentRegistry;

    @Inject
    WorkspaceService workspaceService;

    @Inject
    ToolsetResolver toolsetResolver;

    @Inject
    Event<SseEvent> sseEvents;

    @Inject
    McpConfigGenerator mcpConfigGenerator;

    @Inject
    ScriptExecutionService scriptExecutionService;

    @Inject
    NodeExecutionService nodeExecutionService;


    @Inject
    EnvironmentResolver environmentResolver;

    @Inject
    TraceService traceService;

    @Inject
    TaskTraceFinalizer taskTraceFinalizer;

    @Inject
    WorkflowExecutionService workflowExecutionService;

    @Inject
    ObjectMapper objectMapper;

    /** The failure reason recorded on tasks that were running when the previous process stopped. */
    static final String INTERRUPTED_REASON = "Interrupted by a server restart; the task was not resumed.";

    /**
     * Startup reconciliation (#343). Runs before the scheduler starts (which observes {@link StartupEvent}
     * at {@link Interceptor.Priority#PLATFORM_BEFORE}) so no task can be dispatched by this process first.
     * Flyway migration and ORM start during runtime init, before any {@link StartupEvent} observer.
     * <p>
     * Ordering note: quarkus-scheduler's {@code SimpleScheduler.start} observes {@link StartupEvent} at
     * {@code @Priority(0)}, which equals {@link Interceptor.Priority#PLATFORM_BEFORE}; observers with a
     * lower priority value run first, so {@code PLATFORM_BEFORE - 1} runs before the scheduler starts.
     *
     * @param event the Quarkus startup event
     */
    void onStartup(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE - 1) StartupEvent event) {
        failInterruptedTasks();
    }

    /**
     * Releases agent leases left by a previous process, then fails every task it left {@code InProgress}
     * (no execution callback exists for them any more) and notifies their workflow runs through the
     * normal task-failure path. {@code AwaitingInput} human tasks are left untouched: they legitimately
     * survive restarts.
     */
    public void failInterruptedTasks() {
        // Leases first: failing a task may dispatch the subject's next task, which acquires a new lease.
        agentPool.releaseOrphanedLeases();
        List<Long> interrupted = QuarkusTransaction.requiringNew().call(() ->
                TaskEntity.find("select t.id from TaskEntity t where t.status = 'InProgress' order by t.id")
                        .project(Long.class).list());
        if (!interrupted.isEmpty()) {
            LOG.warnf("Failing %d task(s) interrupted by a server restart", interrupted.size());
        }
        // Each task fails in its own transaction, without dispatching follow-on work inside it, so a
        // failure elsewhere can never roll back an interrupted task's failure.
        Set<Long> subjectIds = new LinkedHashSet<>();
        for (Long taskId : interrupted) {
            try {
                Long subjectId = QuarkusTransaction.requiringNew().call(
                        () -> failTaskWithoutDispatch(taskId, INTERRUPTED_REASON));
                if (subjectId != null) {
                    subjectIds.add(subjectId);
                }
            } catch (Exception e) {
                LOG.errorf(e, "Failed to mark interrupted task %d as failed", taskId);
            }
        }
        for (Long subjectId : subjectIds) {
            try {
                dispatchNextTask(subjectId);
            } catch (Exception e) {
                LOG.errorf(e, "Failed to dispatch the next task for subject %d after restart", subjectId);
            }
        }
    }

    /**
     * Attempts to execute the next pending task for the given subject.
     * Does nothing if there is already an active task for the subject.
     *
     * @param subjectId the subject to check for pending tasks
     */
    public void executeNextTask(Long subjectId) {
        // Lock the subject row so concurrent dispatchers (poller, completion, startup) for the same
        // subject serialize here: the second one sees the task the first one started as active.
        SubjectEntity subject = SubjectEntity.findById(subjectId, LockModeType.PESSIMISTIC_WRITE);
        if (subject == null) {
            return;
        }

        // Check for active tasks (serialization enforcement)
        long activeTasks = TaskEntity.count(
                "subjectId = ?1 and (status = 'InProgress' or status = 'AwaitingInput')",
                subjectId);
        if (activeTasks > 0) {
            LOG.debugf("Subject %d has an active task, skipping", subjectId);
            return;
        }

        // Find the next pending task
        TaskEntity task = TaskEntity.find(
                "subjectId = ?1 and status = 'Pending' order by createdOn asc",
                subjectId).firstResult();
        if (task == null) {
            return;
        }

        executeTask(task);
    }

    /**
     * Dispatches the next pending task of the given subject in a new transaction, so the subject lock
     * taken by {@link #executeNextTask(Long)} is held until the dispatch commits.
     *
     * @param subjectId the subject to check for pending tasks
     */
    public void dispatchNextTask(Long subjectId) {
        QuarkusTransaction.requiringNew().run(() -> executeNextTask(subjectId));
    }

    /**
     * Atomically moves a task from {@code Pending} to {@code InProgress}. Only the caller that gets
     * {@code true} may launch the task; any other concurrent dispatcher lost the claim.
     *
     * @param taskId the task to claim
     * @return {@code true} when this caller claimed the task
     */
    static boolean claimTask(Long taskId) {
        return TaskEntity.update("status = 'InProgress' where id = ?1 and status = 'Pending'", taskId) == 1;
    }

    /**
     * Executes a specific task.
     *
     * @param task the task to execute
     */
    public void executeTask(TaskEntity task) {
        try (LogContext ignored = taskLogContext(task)) {
            doExecuteTask(task);
        }
    }

    /**
     * Opens a logging context carrying the task's correlation IDs (trace, event, subject, task and
     * workflow run). The caller must close it, normally with try-with-resources.
     *
     * @param task the task whose IDs are put into the MDC
     * @return the opened context
     */
    static LogContext taskLogContext(TaskEntity task) {
        return LogContext.create()
                .traceId(task.traceId)
                .eventId(task.eventId)
                .subjectId(task.subjectId)
                .taskId(task.id)
                .workflowRunId(task.workflowRunId);
    }

    private void doExecuteTask(TaskEntity task) {
        // Check if this is a script action type
        ActionTypeEntity actionTypeEntity = ActionTypeEntity.find("name", task.actionType).firstResult();

        // Fail fast when a required declared input has no value (e.g. it is not mapped on the node),
        // then on type mismatches. Inputs are parsed once for both checks.
        if (actionTypeEntity != null) {
            Map<String, Object> resolvedInputs = parseResolvedInputs(task);
            List<String> missing = InputBindingResolver.missingRequiredInputs(
                    actionTypeEntity.inputs, resolvedInputs);
            if (!missing.isEmpty()) {
                failTask(task.id, "Missing required input(s): " + String.join(", ", missing)
                        + ". Map them on the workflow node.");
                return;
            }
            if (task.workflowRunId != null && actionTypeEntity.inputs != null
                    && !actionTypeEntity.inputs.isEmpty()) {
                List<String> inputErrors = ActionTypeIoValidator.validate(actionTypeEntity.inputs, resolvedInputs);
                if (!inputErrors.isEmpty()) {
                    failTask(task.id, "Input validation failed: " + String.join("; ", inputErrors));
                    return;
                }
            }
        }

        if (actionTypeEntity != null && "script".equals(actionTypeEntity.executionMode)) {
            scriptExecutionService.executeScript(task);
            return;
        }
        if (actionTypeEntity != null && "node".equals(actionTypeEntity.executionMode)) {
            nodeExecutionService.executeNode(task);
            return;
        }

        // Resolve the agent type for this action type (may differ from global default)
        String agentType = actionTypeEntity != null ? actionTypeEntity.engine : null;

        // Acquire an agent lease from the pool
        String capability = "action:" + task.actionType;
        AgentLease lease = agentPool.tryLease(capability, agentType, task.assignedAgent, "task", task.id)
                .orElse(null);
        if (lease == null) {
            // No agent available — wait if a suitable agent exists but is busy, otherwise fail clearly
            if (agentPool.hasEligibleAgent(capability, agentType, task.assignedAgent)) {
                LOG.debugf("All %sagents busy, task %d stays pending",
                        agentType == null || agentType.isBlank() ? "" : agentType + " ", task.id);
                return;
            }
            failTask(task.id, noAgentMessage(agentType, task.actionType));
            return;
        }

        // From here on the lease is held: any failure must release it (exactly once) and fail the task.
        AtomicBoolean released = new AtomicBoolean(false);
        Runnable releaseLease = () -> {
            if (released.compareAndSet(false, true)) {
                agentPool.release(lease);
            }
        };
        try {
            launchAgentTask(task, actionTypeEntity, lease, releaseLease);
        } catch (Exception e) {
            releaseLease.run();
            LOG.errorf(e, "Task %d setup failed", task.id);
            try {
                failTask(task.id, "Task setup failed: " + FailureDiagnostics.rootCauseMessage(e), e);
            } catch (Exception failError) {
                LOG.errorf(failError, "Failed to mark task %d as failed after setup failure", task.id);
            }
        }
    }

    /**
     * Marks the task in progress, prepares its workspace, environment and MCP config, and launches the
     * agent. Expected setup problems fail the task here; unexpected exceptions propagate to the caller,
     * which releases the lease and fails the task.
     */
    private void launchAgentTask(TaskEntity task, ActionTypeEntity actionTypeEntity, AgentLease lease,
                                 Runnable releaseLease) {
        String agentName = lease.agentEntityName();
        Long agentEntityId = lease.agentEntityId();

        // Claim the task; if another dispatcher already started it, give the lease back and stop.
        if (!markTaskInProgress(task.id, agentEntityId, agentName)) {
            releaseLease.run();
            LOG.debugf("Task %d was already claimed by another dispatcher", task.id);
            return;
        }

        // Build the agent request
        SubjectEntity subject = SubjectEntity.findById(task.subjectId);

        // Ensure the workspace directory exists before launching the agent workload;
        // otherwise the subprocess fails to start with "No such file or directory".
        Path workspace;
        try {
            workspace = workspaceService.ensureWorkspace(subject);
        } catch (WorkspaceService.WorkspaceException e) {
            releaseLease.run();
            LOG.errorf(e, "Failed to prepare workspace for task %d", task.id);
            failTask(task.id, "Failed to prepare workspace: " + FailureDiagnostics.rootCauseMessage(e), e);
            return;
        }
        Map<String, String> env;
        try {
            env = buildEnvironment(actionTypeEntity != null ? actionTypeEntity.environment : null);
        } catch (MissingSecretException e) {
            releaseLease.run();
            LOG.errorf("Task %d cannot start: %s", task.id, e.getMessage());
            failTask(task.id, e.getMessage());
            return;
        }

        // Inject trace env vars for MCP tool callbacks (tool calls become children of the task node)
        if (task.traceId != null) {
            try {
                TraceNodeEntity taskNode = TraceNodeEntity.find(
                        "traceId = ?1 and nodeType = 'task' and entityType = 'task' and entityId = ?2",
                        task.traceId, String.valueOf(task.id)).firstResult();
                if (taskNode != null) {
                    env.put("AXIOM_TRACE_ID", task.traceId.toString());
                    env.put("AXIOM_PARENT_NODE_ID", String.valueOf(taskNode.id));
                }
            } catch (Exception e) {
                LOG.warnf(e, "Failed to look up task trace node for task %d", task.id);
            }
        }

        // Generate MCP config filtered to only the tools allowed by this action type
        List<String> allowedTools = effectiveAllowedTools(task.actionType);
        Path mcpConfig;
        try {
            mcpConfig = mcpConfigGenerator.generateMcpConfig(task.id, env, allowedTools);
        } catch (MissingSecretException e) {
            releaseLease.run();
            LOG.errorf("Task %d cannot start: %s", task.id, e.getMessage());
            failTask(task.id, e.getMessage());
            return;
        }
        // Also let the agent's MCP manager configure its own MCP servers
        // (required for OpenCode, which registers servers dynamically
        // via HTTP rather than consuming the config file above).
        try {
            agentRegistry.getMcpManager(lease.agent().getType()).configureMcpServers(task.id, env, allowedTools);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to configure agent MCP servers for task %d", task.id);
        }

        String prompt = resolvePromptTemplate(actionTypeEntity, task);
        String executionId = "task-" + task.id;
        AgentRequest request = AgentRequest.builder()
                .taskId(task.id)
                .executionId(executionId)
                .actionType(task.actionType)
                .prompt(prompt != null ? prompt : task.input)
                .workingDirectory(workspace)
                .systemPrompt(buildSystemPrompt(actionTypeEntity))
                .allowedTools(allowedTools)
                .mcpConfigFile(mcpConfig)
                .environment(env)
                .model(actionTypeEntity != null ? actionTypeEntity.model : null)
                .maxSteps(actionTypeEntity != null && actionTypeEntity.maxSteps != null
                        ? actionTypeEntity.maxSteps : 50)
                .maxBudgetUsd(actionTypeEntity != null ? actionTypeEntity.maxBudgetUsd : null)
                .timeoutSeconds(actionTypeEntity != null && actionTypeEntity.timeoutSeconds != null
                        ? actionTypeEntity.timeoutSeconds : 120)
                .build();

        // Execute asynchronously. The callbacks run on the agent's thread (typically a common
        // ForkJoinPool worker), so the logging context is captured here and re-applied there.
        RunningAgentTask running = new RunningAgentTask(lease, executionId, releaseLease);
        runningAgentTasks.put(task.id, running);
        CompletableFuture<AgentResult> execution;
        try {
            execution = lease.agent().execute(request);
        } catch (RuntimeException e) {
            runningAgentTasks.remove(task.id, running);
            throw e;
        }
        execution
                .thenAccept(LogContext.wrap((AgentResult result) -> {
                    runningAgentTasks.remove(task.id, running);
                    releaseLease.run();
                    onTaskCompleted(task.id, result);
                }))
                .exceptionally(LogContext.wrap((Throwable throwable) -> {
                    runningAgentTasks.remove(task.id, running);
                    releaseLease.run();
                    LOG.errorf(throwable, "Task %d execution failed unexpectedly", task.id);
                    failTask(task.id, "Unexpected error: " + FailureDiagnostics.rootCauseMessage(throwable), throwable);
                    return null;
                }));
    }

    /**
     * Stops the agent running a cancelled task and releases its lease. When called inside an active
     * transaction, the agent is stopped only after that transaction commits, so the cancellation is
     * visible before the killed agent's completion callback runs (and nothing is stopped on rollback).
     * Best-effort and idempotent: does nothing when the task has no agent execution in flight (pending,
     * script or node tasks, or already finished). The lease is released at most once; the agent's
     * completion callback, which still fires when the killed process exits, finds it already released
     * and discards the result.
     *
     * @param taskId the cancelled task
     */
    public void cancelRunningTask(Long taskId) {
        if (txRegistry.getTransactionStatus() != Status.STATUS_ACTIVE) {
            stopRunningTask(taskId);
            return;
        }
        txRegistry.registerInterposedSynchronization(new Synchronization() {
            @Override
            public void beforeCompletion() {
            }

            @Override
            public void afterCompletion(int status) {
                if (status == Status.STATUS_COMMITTED) {
                    stopRunningTask(taskId);
                }
            }
        });
    }

    private void stopRunningTask(Long taskId) {
        RunningAgentTask running = runningAgentTasks.remove(taskId);
        if (running == null) {
            return;
        }
        try {
            running.lease().agent().cancel(running.executionId());
        } catch (RuntimeException e) {
            LOG.warnf(e, "Failed to stop the agent of cancelled task %d", taskId);
        }
        running.releaseLease().run();
        LOG.infof("Stopped the agent of cancelled task %d and released its lease", taskId);
    }

    /**
     * Returns the tools a task of the given action type may use: the action type's allowed tools (or a
     * minimal read-only set if none are configured), plus {@code mcp__<name>__*} for each MCP server the
     * action type selects, which also causes those servers to be loaded.
     *
     * @param actionType the action type name
     * @return the effective allowed tools
     */
    public List<String> effectiveAllowedTools(String actionType) {
        ActionTypeEntity actionTypeEntity = ActionTypeEntity.find("name", actionType).firstResult();
        List<String> tools = new java.util.ArrayList<>();
        if (actionTypeEntity != null
                && actionTypeEntity.allowedTools != null
                && !actionTypeEntity.allowedTools.isBlank()) {
            tools.addAll(toolsetResolver.resolve(actionTypeEntity.allowedTools));
        } else {
            // Fallback: minimal read-only tools. Recent Claude Code builds dropped the Glob and Grep
            // tools (2.1.117, native macOS and Linux builds); file search goes through Bash instead.
            LOG.warnf("No allowed tools configured for action type '%s', using minimal read-only defaults",
                    actionType);
            tools.addAll(List.of("Read", "Bash(grep *)", "Bash(find *)"));
        }
        if (actionTypeEntity != null) {
            for (String server : actionTypeEntity.mcpServers) {
                String wildcard = "mcp__" + server + "__*";
                if (!tools.contains(wildcard)) {
                    tools.add(wildcard);
                }
            }
        }
        return tools;
    }

    /**
     * Builds the environment variables for an agent subprocess: exactly the action type's declared
     * environment, with {@code ${secret:NAME}} references resolved. Secrets are never injected automatically.
     *
     * @param customEnvironmentJson the action type's environment JSON, or null
     * @return a mutable map of the declared variables
     * @throws io.apitomy.axiom.core.services.MissingSecretException when a referenced secret does not exist
     */
    Map<String, String> buildEnvironment(String customEnvironmentJson) {
        return new HashMap<>(environmentResolver.resolve(customEnvironmentJson));
    }

    /**
     * The failure message when no enabled agent can run an action type.
     *
     * @param engine     the action type's engine, or null/blank for any
     * @param actionType the action type name
     * @return the message
     */
    static String noAgentMessage(String engine, String actionType) {
        if (engine == null || engine.isBlank()) {
            return "No agent available for task type: " + actionType;
        }
        return "No enabled agent of type '" + engine + "' with a capability matching 'action:" + actionType
                + "' is configured for action type '" + actionType + "'. Add one under Components → Agents.";
    }

    /**
     * Resolves the prompt template for the action type: binds declared inputs into
     * {@code {{inputs.NAME}}} placeholders (absent inputs render empty), then appends the
     * "## Inputs" section and, for workflow tasks with declared outputs, the output contract.
     * Returns null if no template is configured.
     *
     * @param actionType the action type, may be {@code null}
     * @param task       the task whose resolved inputs supply the values
     * @return the assembled prompt, or {@code null} when no template is configured
     */
    String resolvePromptTemplate(ActionTypeEntity actionType, TaskEntity task) {
        if (actionType == null || actionType.promptTemplate == null
                || actionType.promptTemplate.isBlank()) {
            return null;
        }

        Map<String, Object> values = parseResolvedInputs(task);
        Map<String, Object> bindings = new HashMap<>();
        if (actionType.inputs != null) {
            for (ActionTypeField input : actionType.inputs) {
                bindings.put(input.name, values.get(input.name));
            }
        }
        String resolved = InputBindingResolver.bindInputs(actionType.promptTemplate, bindings, objectMapper);

        String inputsSection = InputBindingResolver.buildInputsSection(actionType.inputs, values, objectMapper);
        if (!inputsSection.isEmpty()) {
            resolved = resolved + "\n\n" + inputsSection;
        }

        // Auto-append the output contract for workflow tasks that declare outputs.
        if (task.workflowRunId != null && actionType.outputs != null && !actionType.outputs.isEmpty()) {
            resolved = resolved + "\n\n" + InputBindingResolver.buildOutputContract(actionType.outputs);
        }
        return resolved;
    }

    /**
     * Parses a workflow task's resolved inputs (a JSON object) into a map.
     * Returns an empty map for non-workflow tasks or unparseable input.
     */
    private Map<String, Object> parseResolvedInputs(TaskEntity task) {
        if (task.workflowRunId == null) {
            return Map.of();
        }
        return InputBindingResolver.parseInputs(task.input, objectMapper);
    }

    /**
     * Builds the agent system prompt: the action being performed, its description (if any) and the
     * working-directory note. Contains no subject data — agents receive data only through inputs.
     *
     * @param actionType the action type, may be {@code null}
     * @return the system prompt
     */
    String buildSystemPrompt(ActionTypeEntity actionType) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are performing the action '")
                .append(actionType != null ? actionType.name : "").append("'.\n");
        if (actionType != null && actionType.description != null && !actionType.description.isBlank()) {
            sb.append(actionType.description).append("\n");
        }
        sb.append("Your current working directory is the task's workspace.\n");
        return sb.toString();
    }

    @Transactional
    boolean markTaskInProgress(Long taskId, Long agentEntityId, String agentName) {
        if (!claimTask(taskId)) {
            return false;
        }
        TaskEntity task = TaskEntity.findById(taskId);
        if (task != null) {
            task.status = "InProgress";
            task.assignedAgent = agentEntityId;

            // Log to activity
            logActivity(task.subjectId, taskId, task.eventId, "task-started",
                    "Task started: " + task.actionType + " (agent: " + agentName + ")", task.traceId);

            // Log to thread
            addThreadEntry(task.subjectId, "system", "update",
                    "Task started: " + task.actionType + "\nAssigned to: " + agentName);

            // Fire SSE events
            sseEvents.fire(SseEvent.taskUpdated(task.subjectId, taskId, "InProgress"));
            sseEvents.fire(SseEvent.subjectUpdated(task.subjectId));
            sseEvents.fire(SseEvent.threadEntry(task.subjectId));
        }
        return true;
    }

    /**
     * Marks a task as awaiting human input. Used for direct human tasks
     * created via the inbox.
     *
     * @param taskId the task ID
     */
    @Transactional
    public void markTaskAwaitingInput(Long taskId) {
        TaskEntity task = TaskEntity.findById(taskId);
        if (task != null) {
            task.status = "AwaitingInput";

            // Log to activity
            logActivity(task.subjectId, taskId, task.eventId, "task-awaiting-input",
                    "Task awaiting human input: " + task.actionType, task.traceId);

            // Log to thread
            addThreadEntry(task.subjectId, "system", "update",
                    "Task awaiting human input: " + task.actionType
                            + (task.input != null ? "\n\n" + task.input : ""));

            // Fire SSE events
            sseEvents.fire(SseEvent.taskUpdated(task.subjectId, taskId, "AwaitingInput"));
            sseEvents.fire(SseEvent.subjectUpdated(task.subjectId));
            sseEvents.fire(SseEvent.threadEntry(task.subjectId));

            // Notify inbox subscribers
            long inboxCount = TaskEntity.count("status", "AwaitingInput");
            sseEvents.fire(SseEvent.inboxUpdated(taskId, "added", inboxCount));
        }
    }

    /**
     * Completes a task and records its result. The database is the source of
     * truth for task state, so this can be called directly (e.g. from
     * {@code InboxResourceImpl}) even when no in-memory future is tracking the
     * task — this happens for human tasks left in {@code AwaitingInput} across
     * an application restart.
     *
     * @param taskId the task ID
     * @param result the agent result
     */
    @Transactional
    public void onTaskCompleted(Long taskId, AgentResult result) {
        TaskEntity task = TaskEntity.findById(taskId);
        if (task == null) {
            return;
        }
        try (LogContext ignored = taskLogContext(task)) {
            if (!TaskFinishGuard.lockRunAndCheckUnfinished(task)) {
                releaseFinishedTaskResources(task, true);
                return;
            }
            recordTaskCompletion(task, result);
        }
    }

    /**
     * Completes a human (Inbox) task with a person's response, guarding against a concurrent
     * cancellation or failure of its workflow run. The run row is locked first (the same order
     * as {@code WorkflowExecutionService.cancelWorkflowRun}), then the task status and run
     * state are re-checked under the lock.
     *
     * @param taskId the task ID
     * @param result the response, as an agent result
     * @throws WebApplicationException 404 when the task is missing or no longer awaiting input,
     *         409 when its workflow run has ended (e.g. was cancelled)
     */
    @Transactional
    public void completeHumanTask(Long taskId, AgentResult result) {
        TaskEntity task = TaskEntity.findById(taskId);
        if (task == null) {
            throw new WebApplicationException("Inbox item not found: " + taskId, 404);
        }
        if (task.workflowRunId != null) {
            WorkflowRunEntity run = WorkflowRunEntity.findById(task.workflowRunId,
                    LockModeType.PESSIMISTIC_WRITE);
            // Re-read the task now that a racing cancel (which holds the same lock) has committed.
            TaskEntity.getEntityManager().refresh(task);
            if (run == null || WorkflowExecutionService.isTerminal(run)
                    || HumanTaskStatuses.CANCELLED.equals(task.status)) {
                String outcome = run != null ? run.status : "removed";
                throw new WebApplicationException(Response.status(409)
                        .entity(Map.of("message", "Cannot complete Inbox item " + taskId
                                + ": its workflow run was " + outcome))
                        .build());
            }
        }
        if (!HumanTaskStatuses.AWAITING_INPUT.equals(task.status)) {
            throw new WebApplicationException(
                    "Inbox item not found or not awaiting input: " + taskId, 404);
        }
        try (LogContext ignored = taskLogContext(task)) {
            recordTaskCompletion(task, result);
        }
    }

    /**
     * Appends a model section to an execution log recording the requested model and the model the
     * engine reported it actually ran. When they differ, a note explains that the reported model is
     * authoritative, so that engine stderr warnings mentioning other models are not mistaken for it.
     *
     * @param executionLog   the existing execution log, may be {@code null}
     * @param requestedModel the model requested by the action type, may be {@code null}
     * @param actualModel    the model the engine reported it actually ran
     * @return the execution log with the model section appended
     */
    static String appendModelSection(String executionLog, String requestedModel, String actualModel) {
        StringBuilder section = new StringBuilder();
        if (executionLog != null && !executionLog.isEmpty()) {
            section.append(executionLog);
            if (!executionLog.endsWith("\n")) {
                section.append('\n');
            }
            section.append('\n');
        }
        section.append("=== Model ===\n");
        section.append("Requested: ")
                .append(requestedModel != null && !requestedModel.isBlank() ? requestedModel : "(engine default)")
                .append('\n');
        section.append("Actual: ").append(actualModel).append('\n');
        if (isModelMismatch(requestedModel, actualModel)) {
            section.append("Note: the engine ran a different model than requested. The actual model above is ")
                    .append("reported by the engine; stderr warnings naming other models are not authoritative.\n");
        }
        return section.toString();
    }

    /**
     * Returns true when a requested model (which may be a short alias such as {@code haiku} or a
     * {@code provider/model} reference) clearly does not match the model that actually ran.
     *
     * @param requestedModel the requested model, may be {@code null}
     * @param actualModel    the actual model, may be {@code null}
     * @return true if both are known and the actual model does not match the request
     */
    static boolean isModelMismatch(String requestedModel, String actualModel) {
        if (requestedModel == null || requestedModel.isBlank() || actualModel == null || actualModel.isBlank()) {
            return false;
        }
        String requested = requestedModel.trim().toLowerCase(java.util.Locale.ROOT);
        String actual = actualModel.trim().toLowerCase(java.util.Locale.ROOT);
        String requestedName = requested.substring(requested.lastIndexOf('/') + 1);
        String actualName = actual.substring(actual.lastIndexOf('/') + 1);
        return !actualName.contains(requestedName) && !requestedName.contains(actualName);
    }

    /**
     * Returns true for a human (Inbox) task: a workflow human task carries its human context, and any task
     * answered from {@code AwaitingInput} without an assigned agent was answered by a person.
     *
     * @param task           the task
     * @param previousStatus the task's status before completion
     * @return whether the task was completed by a person rather than an AI engine
     */
    static boolean isHumanTask(TaskEntity task, String previousStatus) {
        return task.humanContext != null
                || (HumanTaskStatuses.AWAITING_INPUT.equals(previousStatus) && task.assignedAgent == null);
    }

    private void recordTaskCompletion(TaskEntity task, AgentResult result) {
        Long taskId = task.id;
        String previousStatus = task.status;
        task.status = result.success() ? "Completed" : "Failed";
        task.output = result.output();
        task.completedOn = Instant.now();
        task.sessionId = result.sessionId();
        task.executionLog = result.executionLog();
        if (!result.success()) {
            applyFailureDetail(task, result.errorMessage());
        }

        ActionTypeEntity actionTypeEntity = ActionTypeEntity.find("name", task.actionType).firstResult();
        String requestedModel = actionTypeEntity != null ? actionTypeEntity.model : null;
        if (result.model() != null && !result.model().isBlank()) {
            task.actualModel = result.model();
            task.executionLog = appendModelSection(task.executionLog, requestedModel, task.actualModel);
        }

        String statusText = result.success() ? "completed" : "failed";
        LOG.infof("Task %d %s (cost: $%s, tokens: %d/%d)",
                taskId, statusText,
                result.costUsd() != null ? String.format("%.4f", result.costUsd()) : "n/a",
                result.inputTokens() != null ? result.inputTokens() : 0,
                result.outputTokens() != null ? result.outputTokens() : 0);

        // Record AI usage (prefer engine/model from the agent result, fall back to action type config).
        // Human tasks are answered by a person, not an engine, so they have no AI usage.
        if (!isHumanTask(task, previousStatus)) {
            String engine = result.engine();
            if (engine == null || engine.isBlank()) {
                engine = actionTypeEntity != null ? actionTypeEntity.engine : null;
            }
            if (engine == null || engine.isBlank()) {
                engine = agentRegistry.getDefaultAgentType();
            }
            String model = result.model();
            if (model == null || model.isBlank()) {
                model = actionTypeEntity != null ? actionTypeEntity.model : null;
            }
            recordAiUsage("task", taskId, task.eventId, task.subjectId,
                    task.assignedAgent, task.actionType, engine, model,
                    result.costUsd(), result.inputTokens(), result.outputTokens(),
                    task.traceId, task.workflowRunId);
        }

        // Log to activity
        logActivity(task.subjectId, taskId, task.eventId, "task-" + statusText,
                "Task " + statusText + ": " + task.actionType, task.traceId);

        // Log to thread
        String threadContent = "Task " + statusText + ": " + task.actionType;
        if (result.output() != null && !result.output().isEmpty()) {
            threadContent += "\n\nResult:\n" + result.output();
        }
        if (result.errorMessage() != null) {
            threadContent += "\n\nError: " + result.errorMessage();
        }
        addThreadEntry(task.subjectId, "system", "result", threadContent);

        // Fire SSE events
        sseEvents.fire(SseEvent.taskUpdated(task.subjectId, taskId, task.status));
        sseEvents.fire(SseEvent.threadEntry(task.subjectId));
        sseEvents.fire(SseEvent.activity("task-" + statusText,
                "Task " + statusText + ": " + task.actionType));
        if (!result.success()) {
            sseEvents.fire(SseEvent.notification(
                    "Task failed: " + task.actionType, "error"));
        }

        // Notify inbox subscribers if this task was awaiting human input
        if ("AwaitingInput".equals(previousStatus)) {
            long inboxCount = TaskEntity.count("status", "AwaitingInput");
            sseEvents.fire(SseEvent.inboxUpdated(taskId, "removed", inboxCount));
        }

        // Complete the task node and (when it was the last open task) the trace
        taskTraceFinalizer.finalizeTaskTrace(task, statusText);

        // Clean up temporary MCP config files
        mcpConfigGenerator.cleanupTempFiles(task.id);

        // Refresh disk usage and start the next pending task, if any
        afterTaskFinished(task.subjectId);

        // Advance workflow if this task is part of one. This runs output-contract
        // validation and may transition the task to Failed. It shares this
        // transaction's persistence context, so any status change is reflected in
        // the managed `task` entity below.
        if (task.workflowRunId != null) {
            workflowExecutionService.onTaskCompleted(task.id);
        }

    }

    /**
     * Makes an agent failure visible on the task: when the agent produced no output the error
     * message becomes the task output, and the error is appended to the execution log unless the
     * log already contains it. Without this a failed agent call left both empty, so the workflow
     * run reported only {@code Node returned FAILED: {}}.
     *
     * @param task         the failed task
     * @param errorMessage the agent's error message, possibly null
     */
    static void applyFailureDetail(TaskEntity task, String errorMessage) {
        String reason = errorMessage == null || errorMessage.isBlank()
                ? "Agent reported failure without an error message" : errorMessage;
        if (task.output == null || task.output.isBlank()) {
            task.output = reason;
        }
        if (task.executionLog == null || !task.executionLog.contains(reason)) {
            task.executionLog = FailureDiagnostics.appendFailure(task.executionLog, "Error: " + reason, null);
        }
    }

    @Transactional
    void failTask(Long taskId, String reason) {
        doFailTask(taskId, reason, null, true);
    }

    /**
     * Fails a task, recording the stack trace of the error behind the failure in its execution log.
     *
     * @param taskId the task to fail
     * @param reason the failure reason recorded as the task output
     * @param error  the exception that caused the failure, may be {@code null}
     */
    @Transactional
    void failTask(Long taskId, String reason, Throwable error) {
        doFailTask(taskId, reason, error, true);
    }

    /**
     * Fails a task like {@link #failTask(Long, String)} but does not dispatch the subject's next pending
     * task; the caller is responsible for that. Must run inside a transaction.
     *
     * @param taskId the task to fail
     * @param reason the failure reason recorded as the task output
     * @return the task's subject id, or {@code null} when the task does not exist
     */
    Long failTaskWithoutDispatch(Long taskId, String reason) {
        return doFailTask(taskId, reason, null, false);
    }

    private Long doFailTask(Long taskId, String reason, Throwable error, boolean dispatchNext) {
        TaskEntity task = TaskEntity.findById(taskId);
        if (task == null) {
            return null;
        }
        try (LogContext ignored = taskLogContext(task)) {
            if (!TaskFinishGuard.lockRunAndCheckUnfinished(task)) {
                releaseFinishedTaskResources(task, dispatchNext);
                return task.subjectId;
            }
            task.status = "Failed";
            task.output = reason;
            task.executionLog = FailureDiagnostics.appendFailure(task.executionLog, reason, error);
            task.completedOn = Instant.now();

            logActivity(task.subjectId, taskId, task.eventId, "task-failed",
                    "Task failed: " + task.actionType + " — " + reason, task.traceId);
            addThreadEntry(task.subjectId, "system", "result",
                    "Task failed: " + task.actionType + "\n\nError: " + reason);

            sseEvents.fire(SseEvent.taskUpdated(task.subjectId, taskId, task.status));

            // Close the task's trace node (and the trace, for non-workflow tasks)
            taskTraceFinalizer.finalizeTaskTrace(task, "failed");

            mcpConfigGenerator.cleanupTempFiles(taskId);
            afterTaskFinished(task.subjectId, dispatchNext);

            // Advance workflow if this task is part of one
            if (task.workflowRunId != null) {
                workflowExecutionService.onTaskCompleted(task.id);
            }
            return task.subjectId;
        }
    }

    /**
     * Cleans up after a task whose late result was discarded because it had already finished (e.g. its
     * run was cancelled): removes its temporary files and lets the subject's next pending task start.
     */
    private void releaseFinishedTaskResources(TaskEntity task, boolean dispatchNext) {
        mcpConfigGenerator.cleanupTempFiles(task.id);
        afterTaskFinished(task.subjectId, dispatchNext);
    }

    private void afterTaskFinished(Long subjectId) {
        afterTaskFinished(subjectId, true);
    }

    private void afterTaskFinished(Long subjectId, boolean dispatchNext) {
        long activeTasks = TaskEntity.count(
                "subjectId = ?1 and (status = 'InProgress' or status = 'AwaitingInput')",
                subjectId);
        long pendingTasks = TaskEntity.count(
                "subjectId = ?1 and status = 'Pending'", subjectId);

        // Update disk usage for the subject workspace
        SubjectEntity subject = SubjectEntity.findById(subjectId);
        if (subject != null) {
            subject.diskUsageBytes = workspaceService.computeDiskUsage(subject);
        }

        // If there are pending tasks, trigger the next one — only once this transaction has committed,
        // so a rollback can never leave a launched agent/script behind a task that is still Pending.
        if (dispatchNext && activeTasks == 0 && pendingTasks > 0) {
            dispatchNextTaskAfterCommit(subjectId);
        }
    }

    private void dispatchNextTaskAfterCommit(Long subjectId) {
        if (txRegistry.getTransactionStatus() != Status.STATUS_ACTIVE) {
            dispatchNextTaskSafely(subjectId);
            return;
        }
        txRegistry.registerInterposedSynchronization(new Synchronization() {
            @Override
            public void beforeCompletion() {
            }

            @Override
            public void afterCompletion(int status) {
                if (status == Status.STATUS_COMMITTED) {
                    dispatchNextTaskSafely(subjectId);
                }
            }
        });
    }

    private void dispatchNextTaskSafely(Long subjectId) {
        try {
            dispatchNextTask(subjectId);
        } catch (Exception e) {
            LOG.errorf(e, "Failed to dispatch the next task for subject %d", subjectId);
        }
    }

    private void logActivity(Long subjectId, Long taskId, UUID eventId,
                              String entryType, String summary, UUID traceId) {
        ActivityLogEntity log = new ActivityLogEntity();
        log.subjectId = subjectId;
        log.taskId = taskId;
        log.eventId = eventId;
        log.entryType = entryType;
        log.summary = ActivityLogEntity.truncateSummary(summary);
        log.createdOn = Instant.now();
        log.traceId = traceId;
        log.persist();
    }

    private void addThreadEntry(Long subjectId, String authorType, String entryType,
                                String content) {
        ThreadEntryEntity entry = new ThreadEntryEntity();
        entry.subjectId = subjectId;
        entry.authorType = authorType;
        entry.entryType = entryType;
        entry.content = content;
        entry.createdOn = Instant.now();
        entry.persist();
    }

    private void recordAiUsage(String invocationType, Long taskId, UUID eventId,
                                Long subjectId, Long agentId, String actionType,
                                String engine, String model,
                                Double costUsd, Long inputTokens, Long outputTokens,
                                UUID traceId, Long workflowRunId) {
        AiUsageEntity usage = new AiUsageEntity();
        usage.workflowRunId = workflowRunId;
        if (workflowRunId != null) {
            WorkflowRunEntity run = WorkflowRunEntity.findById(workflowRunId);
            usage.workflowDefinitionId = run != null ? run.definitionId : null;
        }
        usage.invocationType = invocationType;
        usage.taskId = taskId;
        usage.eventId = eventId;
        usage.subjectId = subjectId;
        usage.agentId = agentId;
        usage.actionType = actionType;
        usage.engine = engine;
        usage.model = model;
        usage.costUsd = costUsd;
        usage.inputTokens = inputTokens;
        usage.outputTokens = outputTokens;
        usage.createdOn = Instant.now();
        usage.traceId = traceId;
        usage.persist();
    }
}
