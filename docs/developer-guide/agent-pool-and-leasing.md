# Agent Pool & Leasing

This guide explains how Axiom assigns configured agents to work: how a lease is acquired and released, what
bounds concurrency, what happens when no agent is free, and how leases are cleaned up after a crash. For the
`Agent` SPI itself see [Extending Axiom](extending-axiom.md#adding-an-ai-agent); for where task execution
sits in the overall runtime see [Stack & Architecture](stack-and-architecture.md#task-execution).

---

## Key Types

| Type | Module | Role |
|------|--------|------|
| `AgentPool` | `app` | `@ApplicationScoped` service that grants and releases leases |
| `AgentLease` | `app` | Value record `(agentEntityId, agentEntityName, agent, leaseId)` returned to the caller |
| `AgentLeaseEntity` | `core` | Panache entity for the `agent_lease` table — the busy marker |
| `AgentEntity` | `core` | A configured agent slot (`enabled`, `agentType`, `name`) |
| `AgentCapabilityEntity` | `core` | Capability glob patterns of an agent slot |
| `TaskQueuePoller` | `app` | Scheduled poller that dispatches pending tasks |
| `TaskExecutionService` | `app` | Leases an agent per task, launches it, releases the lease |

An `AgentEntity` is a *slot*; the `Agent` implementation it runs is resolved from `AgentRegistry` by the
slot's `agentType` when the lease is created. Several slots may share one `Agent` implementation.

---

## The `agent_lease` Table

Defined in `V1__baseline.sql` (unique `agent_id` added by `V14__agent_lease_unique_agent.sql`) and mapped by
`AgentLeaseEntity`:

| Column | Type | Notes |
|--------|------|-------|
| `id` | `bigint` | Primary key, from `agent_lease_SEQ` (Panache default) |
| `agent_id` | `bigint not null` | Foreign key to `agent (id)`; unique (`uk_agent_lease_agent_id`) |
| `work_type` | `varchar(32) not null` | Workload kind: `task`, `run-summary`, or `general` when the caller passes null |
| `work_id` | `bigint not null` | ID of the workload (task ID, run ID); `0` when the caller passes null |
| `leased_at` | `timestamp(6) not null` | When the lease was granted |

A row's existence means "this agent slot is busy". There is no status column and no expiry: a lease lives
until its row is deleted.

---

## Acquiring a Lease

`AgentPool.tryLease(capability, engine, agentEntityId, workloadType, workloadId)` is `@Transactional` and
returns `Optional<AgentLease>`. It never blocks. Resolution has two tiers and no fallback:

1. **Explicit assignment** — if `agentEntityId` is non-null and that agent exists, is `enabled`, and matches
   `engine`, it is leased if idle; if it is busy the call returns empty (it does *not* fall through to
   tier 2). If the agent is missing, disabled, or of another engine, the assignment is ignored and tier 2
   runs.
2. **Capability match** — enabled agents are scanned in `id` order (`enabled = true ORDER BY id ASC`).
   Agents of another engine or already leased (`isLeased`) are skipped. The first agent whose capabilities
   match `capability` through `GlobMatcher.anyMatches` wins; a null `capability` matches any agent.

`engine` restricts candidates to `agentType == engine`; a null or blank engine allows any type. On success
`createLease` inserts an `AgentLeaseEntity` in its own `requiringNew` transaction and returns an `AgentLease`
carrying the resolved `Agent` and the lease row's `leaseId`. If the insert violates the unique `agent_id`
constraint (another caller leased the agent concurrently), the agent is treated as busy: tier 1 returns empty
and tier 2 moves on to the next candidate.

Current callers:

| Caller | `capability` | `engine` | `workloadType` |
|--------|--------------|----------|----------------|
| `TaskExecutionService.doExecuteTask` | `action:<actionType>` | action type's `engine` | `task` |
| `RunSummaryService` | `null` | the summary's engine | `run-summary` |

AI Assistant sessions (`AssistantSessionManager`) do not go through the pool.

## Concurrency Limits

Each agent slot runs **at most one** work item at a time. This is the only limit, and it is not
configurable: there is no per-agent `maxConcurrent` setting. To run more work in parallel on the same
engine, configure more agent slots of that `agentType`.

Two further rules shape throughput:

- **Per-subject serialization** — `TaskExecutionService.executeNextTask` does nothing while the subject has a
  task `InProgress` or `AwaitingInput`, so one subject never uses more than one agent at a time for tasks.
- **Script and node action types never lease** — `doExecuteTask` hands `executionMode` `script` and `node`
  tasks to `ScriptExecutionService` and `NodeExecutionService` before the pool is consulted.

The one-slot rule is enforced atomically by the unique constraint on `agent_lease.agent_id`; `isLeased` is
only a fast pre-check. Leases are requested concurrently by `TaskQueuePoller`, `afterTaskFinished` callbacks
and `RunSummaryService`, so the check alone is not enough.

---

## When No Agent Is Available

When `tryLease` returns empty for a task, `doExecuteTask` asks
`AgentPool.hasEligibleAgent(capability, engine, assignedAgent)`. It applies the same matching rules as
`tryLease` but ignores leases: the explicitly assigned agent counts if it is enabled and of the required
engine; otherwise any enabled agent of the required engine whose capabilities glob-match `action:<name>`
counts.

- **An eligible agent exists but is busy** — the task is left `Pending` and nothing else happens (logged at
  debug: `All <engine> agents busy, task <id> stays pending`). There is no in-memory queue; the `task` table
  *is* the queue.
- **No enabled agent could ever serve the task** (wrong engine, or no capability match) — the task is failed
  with `noAgentMessage(...)`, e.g. `No enabled agent of type 'opencode' with a capability matching
  'action:<name>' is configured for action type '<name>'. Add one under Components → Agents.`

`RunSummaryService` handles an empty lease on its own (it does not retry through the poller).

### Retrying: `TaskQueuePoller`

`TaskQueuePoller.pollTaskQueue` is `@Scheduled(every = "${axiom.task-queue.poll-interval:5s}",
concurrentExecution = SKIP)`. Each tick selects the distinct `subjectId`s with `Pending` tasks and calls
`executeNextTask` for each, which retries the lease. It returns immediately once `@PreDestroy` has set its
`shuttingDown` flag.

| Property | Default | Notes |
|----------|---------|-------|
| `axiom.task-queue.poll-interval` | `5s` | `off` disables polling (used by the `%test` profile) |

A waiting task is also retried sooner than the next tick when another task of the *same subject* finishes:
`afterTaskFinished` calls `executeNextTask` if the subject has pending tasks and none active. A lease released
by a different subject does not wake waiting tasks; they wait for the poller.

---

## Releasing a Lease

`AgentPool.release(lease)` is `@Transactional`, ignores null, and deletes only the lease's own row
(`delete("id", lease.leaseId())`), so releasing a stale lease never frees an agent that has been leased
again. A lease without a `leaseId` (constructed by tests or mocks) falls back to deleting by `agentId`.

In `TaskExecutionService` the lease is wrapped in a `releaseLease` `Runnable` guarded by an `AtomicBoolean`,
so it is released exactly once on whichever path ends the task:

- `Agent.execute(request)` completes — released in the `thenAccept` callback before `onTaskCompleted`.
- `Agent.execute(request)` fails — released in `exceptionally` before `failTask`.
- Setup fails after leasing (workspace preparation, missing secret in the environment or MCP config, or any
  unexpected exception thrown by `launchAgentTask`) — released before the task is failed.

`RunSummaryService` releases in a `finally` block after waiting on the future with a deadline; on timeout or
interruption it first calls `Agent.cancel(executionId)` and `future.cancel(true)`.

### Task Cancellation

Cancelling a task stops its agent and releases its lease:

- `SubjectsResourceImpl.cancelTask` marks the task `Failed` with output `Cancelled by user` and completes its
  trace.
- `WorkflowExecutionService.cancelWorkflowRun` marks the run's `Pending`/`InProgress` tasks `Failed` with
  output `Cancelled: workflow was cancelled`.

Both then call `TaskExecutionService.cancelRunningTask(taskId)`. Agent tasks are launched with execution ID
`task-<taskId>` and tracked in an in-memory map until `execute` completes. Once the cancelling transaction
commits (nothing happens on rollback), `cancelRunningTask` removes the entry, calls
`Agent.cancel(executionId)` to kill the agent process, and runs the task's `releaseLease`. It does nothing for tasks with no agent in flight (pending, script or node tasks). Because `releaseLease` is
guarded by the same `AtomicBoolean`, the completion callback that fires when the killed process exits does
not release a second time; `onTaskCompleted` then sees via `TaskFinishGuard.lockRunAndCheckUnfinished` that
the task is already finished, discards the result, and calls `releaseFinishedTaskResources` (temp file
cleanup and next-task dispatch).

---

## Crash Recovery: `releaseOrphanedLeases`

Lease rows are not tied to the process, so a crash or restart leaves every in-flight agent marked busy.
`TaskExecutionService.onStartup` observes `StartupEvent` at `PLATFORM_BEFORE - 1` (before the scheduler
starts, so no poller can dispatch first) and calls `failInterruptedTasks`, which:

1. Calls `AgentPool.releaseOrphanedLeases()` — `AgentLeaseEntity.deleteAll()`, logging the count.
2. Fails each `InProgress` task in its own transaction with the interrupted-by-restart reason, without
   dispatching follow-on work.
3. Calls `executeNextTask` for each affected subject, which may lease the now-free agents.

Leases are deleted first because step 3 acquires new ones. `AwaitingInput` human tasks are left untouched.
`InterruptedTaskRecoveryTest` and `AgentPoolTest` cover this behavior.

---

## Sequence

```
TaskQueuePoller          TaskExecutionService          AgentPool              Agent
     │ pollTaskQueue()            │                         │                    │
     │──executeNextTask(subj)────▶│                         │                    │
     │                            │ subject has active task?│                    │
     │                            │  yes → return           │                    │
     │                            │──tryLease("action:X",──▶│                    │
     │                            │   engine, assigned,     │ isLeased? match?   │
     │                            │   "task", taskId)       │ insert agent_lease │
     │                            │◀──Optional<AgentLease>──│                    │
     │                            │                         │                    │
     │                            │ empty:                  │                    │
     │                            │  hasEligibleAgent(...)  │                    │
     │                            │   true  → stay Pending ─┼─ retried next tick │
     │                            │   false → failTask      │                    │
     │                            │                         │                    │
     │                            │ leased:                 │                    │
     │                            │  markTaskInProgress     │                    │
     │                            │  workspace, env, MCP    │                    │
     │                            │   (failure → release)   │                    │
     │                            │──execute(request)──────────────────────────▶│
     │                            │                         │                    │ subprocess /
     │                            │                         │                    │ HTTP call
     │                            │◀─────────────CompletableFuture<AgentResult>─│
     │                            │ thenAccept/exceptionally│                    │
     │                            │──release(lease)────────▶│ delete agent_lease │
     │                            │ onTaskCompleted/failTask│                    │
     │                            │ afterTaskFinished →     │                    │
     │                            │  executeNextTask(subj)  │                    │
```

---

## Process Helpers: `agents/spi/.../process`

The `io.apitomy.axiom.agents.spi.process` package holds the subprocess utilities agents use. They do not touch
leases, but they bound how long an agent (and therefore its lease) can be held by a misbehaving process.

### `BoundedProcessRunner`

A final utility class for running a subprocess with a hard deadline and bounded output capture:

- `start(ProcessBuilder)` — starts the process and closes a piped stdin at once.
- `run(ProcessBuilder, Duration)` / `run(..., int maxOutputBytes)` — start and supervise.
- `await(Process, Duration, int)` — supervise an already started process.
- `killTree(Process)` — terminate the process and its descendants (deepest first), then force-kill after a
  grace period.

Stdout and stderr are drained concurrently, so a full pipe cannot block. Each stream keeps at most
`maxOutputBytes` (`DEFAULT_MAX_OUTPUT_BYTES` = 1 MiB) as the first quarter plus the last three quarters,
joined by `TRUNCATION_MARKER`. On timeout or interruption the process tree is killed; `Result.exitCode()` is
`NO_EXIT_CODE` (`-1`) after a timeout, and callers report `TIMEOUT_EXIT_CODE` (`1`).

Users: `ClaudeCodeSubprocess` and `CopilotSubprocess` (`start`, `killTree`), `OpenCodeServerManager`,
`OpenCodeModelDiscovery`, and in `app` `ScriptExecutionService`, `StartupCheckService`, and others.

### `CliRun`

A record `(Outcome outcome, int exitCode, String output, String failure)` for one short, bounded CLI run, used
by agent health and startup checks. `CliRun.run(List<String>, Duration)` never throws; it runs through
`BoundedProcessRunner` with stdout and stderr combined and `MAX_OUTPUT_BYTES` = 64 KiB. `Outcome` is
`COMPLETED`, `TIMED_OUT`, `INTERRUPTED`, or `NOT_STARTED`. Helpers: `succeededWith(token)` and
`excerptSuffix(...)` for check messages.

---

## Adding a New Leasing Caller

1. Call `agentPool.tryLease(...)` with a short, distinct `workloadType` (it must fit `varchar(32)`).
2. Handle `Optional.empty()` — decide whether to wait, retry, or fail.
3. Release in every exit path, ideally exactly once (`finally`, or an `AtomicBoolean`-guarded `Runnable` as in
   `TaskExecutionService`).
4. If the work can be abandoned, call `lease.agent().cancel(executionId)` before releasing, as
   `RunSummaryService` does; releasing alone frees the slot while the agent may still be running.
