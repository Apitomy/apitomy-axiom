# Monitoring and Metrics

Axiom records how much disk its subjects use, what AI invocations cost, how events flow in from event sources,
and which event-processing entries failed. This guide explains where to find each of these in the UI and which
REST endpoint provides the data, so you can script your own checks.

All REST paths below are relative to the API base path `/api/v1` (for example,
`http://localhost:9090/api/v1/usage/disk`).

For at-a-glance views, most of this data is also available as dashboard widgets. This page does not repeat
the widget reference; see [Dashboards](dashboards.md) for the **Event Operations** and **AI Usage** templates
and the **Events**, **AI & Cost** and **System** widget lists.

---

## Overview

| What | Where in the UI | REST endpoint |
|---|---|---|
| Disk usage per subject | **Metrics → Disk Usage** (`/metrics/disk-usage`) | `GET /usage/disk` |
| AI usage records | **Metrics → AI Usage** (`/metrics/ai-usage`) | `GET /usage/ai` |
| AI usage grouped by a dimension | AI dashboard widgets only | `GET /usage/ai/summary` |
| Metrics for one subject | Subject page, **Metrics** tab | `GET /subjects/{subjectId}/metrics` |
| Items that reference an MCP server | MCP server page, **Used by** tab | `GET /mcp-servers/{mcpServerId}/usage` |
| Event volume over time | **Event Volume** dashboard widget | `GET /stream/events/histogram` |
| Recent processing failures | **Processing Failures** dashboard widget | `GET /stream/processing/failures` |
| Health of all event sources | **Event Source Health** dashboard widget | `GET /event-sources/health` |
| Status of one event source | Event source page, **Status** tab | `GET /event-sources/{eventSourceId}/status` |
| Application health | **Application Health** dashboard widget | `GET /system/health` |

---

## Disk Usage

Open **Metrics → Disk Usage** in the sidebar (`/metrics/disk-usage`). The page shows two summary cards:

- **Total Disk Usage** — the sum of the workspace size of every matching subject.
- **Subjects** — the number of matching subjects.

Below them, the **Disk Usage by Subject** table lists each subject with its **Disk Usage**. Click the
**Subject** or **Disk Usage** column header to sort, use the **Subject Name** filter to narrow the list
(substring match), and click **Refresh** to reload.

The size of a subject's workspace is recalculated each time one of its tasks finishes, so the figure reflects
the workspace as of the last completed task rather than the current moment.

**REST:** `GET /usage/disk`

| Parameter | Description |
|---|---|
| `page`, `limit` | Paging (defaults 1 and 20) |
| `filterName` | Subject name substring |
| `sortBy` | `name` (default) or `diskUsageBytes` |
| `sortOrder` | `asc` (default) or `desc` |

The response contains `items` (`subjectId`, `subjectName`, `diskUsageBytes`), the paging fields, and the
aggregates `totalDiskUsageBytes` and `subjectCount` across all matching subjects.

---

## AI usage

### What is recorded

Axiom stores one AI usage record for each AI invocation it makes. Records are written for:

| Invocation type | Produced by |
|---|---|
| `task` | An agent task executed as part of a workflow run |
| `assistant-session` | An AI Assistant session |
| `run-summary` | Generation of a workflow run summary |

Each record holds:

- **Cost** (`costUsd`) and **input / output tokens** (`inputTokens`, `outputTokens`).
- **Engine** (for example `claude-code`, `opencode`, `copilot`) and **model**.
- **Action type**, **agent**, **subject**, **task** and **event**, where applicable.
- **Workflow run** and **workflow definition** (`workflowRunId`, `workflowDefinitionId`) when the usage came
  from a task in a workflow run, which is what makes per-workflow cost reporting possible.
- **Trace ID**, linking the record to the trace of the unit of work that produced it.
- The creation time.

### The AI Usage page

Open **Metrics → AI Usage** in the sidebar (`/metrics/ai-usage`). Summary cards show the number of
**Invocations**, the total **Cost**, and the **Input Tokens** and **Output Tokens** for the records that match
the current filters.

The toolbar provides:

- Filters for **Type**, **Action Type**, **Engine**, **Model** and **Trace ID**.
- **From** and **To** date inputs, plus a **This Month** button.
- **Refresh**.

The **AI Usage** table lists each record with **Time**, **Type**, **Action**, **Engine**, **Model**,
**Subject**, **Trace**, **Cost**, **Input Tokens** and **Output Tokens**. The trace ID links to the trace
view (`/logs/traces/{traceId}`); see [Logging and Debugging](logging-and-debugging.md).

**REST:** `GET /usage/ai`

| Parameter | Description |
|---|---|
| `page`, `limit` | Paging |
| `filterInvocationType` | For example `task` |
| `filterSubjectId`, `filterAgentId`, `filterActionType` | Scope to a subject, agent or action type |
| `filterEngine`, `filterModel`, `filterTraceId` | Scope to an engine, model or trace |
| `filterDateFrom`, `filterDateTo` | Inclusive ISO-8601 dates, e.g. `2026-01-15` |
| `filterLabels` | Subject labels |

The response contains the matching `items` plus `totalCostUsd`, `totalInputTokens` and `totalOutputTokens`.

### AI usage summary

`GET /usage/ai/summary` aggregates cost, tokens and invocation counts grouped by one dimension. There is no
dedicated page for it; the **AI Cost Summary**, **AI Usage Breakdown** and **AI Cost by Subject** dashboard
widgets use it (see [Dashboards](dashboards.md)).

| Parameter | Description |
|---|---|
| `groupBy` | `subject`, `workflow` (workflow definition), `engine`, `model` or `actionType` |
| `since` | ISO-8601 date-time; only usage recorded at or after this time |
| `filterLabels` | Comma-separated subject labels (AND). Usage without a subject is excluded |
| `limit` | Maximum rows, 1-100 (default 10) |

The response contains `rows` ordered by cost descending (`key`, `label`, `costUsd`, `inputTokens`,
`outputTokens`, `invocations`), `totalCostUsd` across all matching records (not only the returned rows), and,
when `filterLabels` is given, `excludedUnscopedCostUsd`: the cost of records that have no subject and so were
left out. Records with no value for the grouping dimension form one row labelled `(none)`. An invalid
`groupBy` or `since` returns `400`.

---

## Subject metrics

Open a subject and select the **Metrics** tab. It shows five values for that subject:

- **Disk Usage**
- **AI Cost**
- **AI Invocations**
- **Input Tokens**
- **Output Tokens**

**REST:** `GET /subjects/{subjectId}/metrics` returns `subjectId`, `diskUsageBytes`, `totalCostUsd`,
`totalInputTokens`, `totalOutputTokens` and `invocationCount`, or `404` if the subject does not exist.

---

## MCP server usage

Despite its name, MCP server "usage" is not a usage statistic: it lists the configuration items that
**reference** the server. Open an MCP server and select the **Used by** tab. The table shows:

- **Type** — **Action type**, **Session template** or **Toolset**.
- **Name** — a link to the referencing item.
- **How** — **selects the server**, **allows its tools** or **includes its tools**.

When nothing references the server, the tab reads "Not used by any action type, session template or toolset."
A server cannot be deleted while it is referenced; see [MCP Servers](mcp-servers.md).

**REST:** `GET /mcp-servers/{mcpServerId}/usage` returns an array of `type` (`actionType`,
`sessionTemplate`, `toolset`), `id`, `name`, `field` (`mcpServers`, `allowedTools`, `tools`) and, for session
templates, `templateId`.

---

## Events

### Event volume histogram

`GET /stream/events/histogram` counts ingested stream events (by ingestion time) per UTC hour or day, from
`since` until now, including empty buckets, in ascending order.

| Parameter | Description |
|---|---|
| `since` | ISO-8601 date-time (default: 24 hours ago) |
| `bucket` | `hour` (default) or `day` |
| `eventSourceId` | Only count events from this event source |

Each bucket has `bucketStart` (UTC) and `count`. At most 400 buckets may be requested; a larger range or an
invalid bucket returns `400`. In the UI, this powers the **Event Volume** dashboard widget.

### Processing failures

`GET /stream/processing/failures` returns processing ledger entries whose status is `failed`, `exhausted` or
`filter_error`, newest first.

| Parameter | Description |
|---|---|
| `limit` | 1-200 (default 20) |
| `since` | ISO-8601 date-time; only failures updated at or after this time |

Each entry includes `ledgerId`, `eventId`, `eventType`, `subscriptionId`, `subscriptionName` (absent if the
subscription was deleted), `status`, `errorMessage`, `attemptCount`, `nextAttemptAt` and `updatedAt`. Retry an
entry with `POST /stream/events/{eventId}/processing/{ledgerId}/retry`. In the UI, these appear in the
**Processing Failures** dashboard widget, which has a **Retry** button.

---

## Event source health and status

### Health of all event sources

`GET /event-sources/health` returns one entry per event source, ordered by name, derived from its poll logs.
The `state` is:

| State | Meaning |
|---|---|
| `disabled` | The event source is disabled |
| `never-polled` | No poll has been recorded |
| `failing` | The latest failed poll is more recent than the latest successful poll |
| `baseline` | The latest successful poll only established the baseline |
| `healthy` | Otherwise |

Entries also include `lastAttemptAt`, `lastSuccessAt`, `lastErrorAt`, `lastError` (only when more recent than
the latest success), `consecutiveFailures` and `eventsLast24h`. In the UI, this powers the **Event Source
Health** dashboard widget.

### Status of one event source

Open **Event Sources** in the sidebar, select an event source, and choose the **Status** tab. It shows
**Enabled**, **Last Polled At**, **Total Events Produced**, **Last Error** and **Last Error At**,
followed by a **Recent Events** table. The **Poll Logs** tab lists the individual polls.

**REST:** `GET /event-sources/{eventSourceId}/status` returns `eventSourceId`, `enabled`, `lastPolledAt`,
`totalEventsProduced`, `lastSuccessAt`, `lastError` and `lastErrorAt`.
`totalEventsProduced` counts only events still retained in the event stream, so it can go down when old
events are cleaned up.

> An event source whose ID is `health` cannot be fetched via `/event-sources/{eventSourceId}`, because that
> path is taken by the health endpoint.

---

## Application health

`GET /system/health` returns an overall `status` of `UP`, `DEGRADED` or `DOWN` (the worst of the individual
checks), the `version`, a `timestamp`, and a list of `checks`, each with `name`, `status` and `message`. The
checks are `database`, `eventSources`, `engines` and `scheduler`. In the UI, this powers the **Application
Health** dashboard widget.

### Standard Quarkus health and metrics endpoints

Axiom does not include the Quarkus SmallRye Health or Micrometer extensions, so the standard `/q/health` and
`/q/metrics` endpoints are not available. Use `GET /system/health` for liveness checks and the endpoints above
for metrics.
