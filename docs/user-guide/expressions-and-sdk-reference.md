# Expressions and SDK Reference

This page is the reference for two things you use while authoring workflows and subscriptions:

- the **expression language** used by edge conditions, node inputs, human-task titles, `receive-event`
  settings and subscription filters, and
- the **Axiom SDK functions** that workflows (`sdk:` action nodes) and AI agents (`axiom-sdk` MCP server)
  can call.

For how workflows, nodes and edges fit together, see [Workflows](workflows.md). For the standard inputs
`subject` and `event` that a run's context starts with, see the
[Workflow Input Contract](../developer-guide/workflow-input-contract.md).

---

## Expression Language

### Engine

Expressions are [Jakarta Expression Language](https://jakarta.ee/specifications/expression-language/)
(EL) expressions, evaluated by the Apitomy Flow engine's `ConditionEvaluator` (Jakarta EL with the
Eclipse Expressly implementation, plus a resolver for JSON values). Axiom's
`io.apitomy.axiom.app.expressions.ExpressionService` evaluates expressions the same way the workflow engine
does, per authoring **scope**, and backs the [`POST /api/v1/expressions/evaluate`](#testing-an-expression)
endpoint.

### Syntax

Write expressions **without** the `${ }` wrapper; the engine adds it. Common constructs:

| Construct | Example |
|-----------|---------|
| Property access | `context.subject.ref`, `event.payload.issue.number` |
| Map access by key | `context['my-key']`, `event.payload.labels[0].name` |
| Comparison | `==`/`eq`, `!=`/`ne`, `<`/`lt`, `>`/`gt`, `<=`/`le`, `>=`/`ge` |
| Logic | `and`/`&&`, `or`/`\|\|`, `not`/`!` |
| Emptiness | `empty context.assignee` (true for null, empty string, empty list or map) |
| Conditional | `context.priority eq 'high' ? 'urgent' : 'normal'` |
| String concatenation | `'Review ' += context.subject.ref` |
| String literals | single or double quotes: `'triage'` |

As noted in [Workflows](workflows.md#expressions), EL has no fallback operator: `a || b` is a boolean OR and
`??` is a syntax error. Use `empty context.label ? 'triage' : context.label` instead.

### Variables

Expressions see at most two variables:

- **`context`** — the run context: the standard inputs the Start node declares (`context.subject`,
  `context.event`; see the [Workflow Input Contract](../developer-guide/workflow-input-contract.md)) plus
  every output merged in by earlier nodes (action task outputs, `sdk:` call results, human-task answers,
  `receive-event` output mappings), each under its context key.
- **`event`** — a stream event, as a map with `type`, `source`, `eventSourceId`, `ref`, `timestamp`,
  `actor` and `payload` (the parsed JSON payload). In subscription filters the map also has `id`.

Which variables an expression sees depends on where it is used.

### Where Expressions Are Evaluated

| Scope (API name) | Where it is used | Result | Variables |
|------------------|------------------|--------|-----------|
| `edge-condition` | An edge's `condition` | boolean | `context` |
| `action-input` | An `action` node's `inputs` map (also `sdk:` nodes) | value | `context` |
| `human-task-title` | A `human-task` node's `title` | value | `context` |
| `correlation-subscription-key` | A `receive-event` node's `correlationKey.subscriptionKey` | value | `context` |
| `correlation-event-key` | A `receive-event` node's `correlationKey.eventKey` | value | `event` only |
| `receive-event-match` | Each of a `receive-event` node's `match` conditions | boolean | `context`, `event` |
| `receive-event-output` | A `receive-event` node's `outputs[].expression` | value | `context`, `event` |
| `subscription-filter` | A subscription's `filterExpression` | boolean | `event` only |

How results and failures are handled:

- **Boolean scopes** — only the boolean `true` counts as true; any other result (including a string
  `"true"` or `null`) is false. A blank condition counts as true; a blank subscription filter matches every
  event.
- **Action inputs** — each string value in a node's `inputs` map is an expression; non-string values are
  passed through unchanged. To pass a literal string, quote it: `'triage'`. An expression that fails to
  evaluate fails the node's input resolution.
- **Human-task title** — a blank title, a failing expression or a `null` result falls back to the node name.
  A human-task's `description` is plain text and is not evaluated.
- **`receive-event` match** — a failing match expression means the event does not match.
- **Subscription filter** — during live matching a failing filter does not match (fail-closed).

### Examples

| Scope | Expression |
|-------|-----------|
| `edge-condition` | `context.needsInfo == true` |
| `edge-condition` | `context.priority eq 'high' and not empty context.assignee` |
| `action-input` | `context.subject.repository` |
| `action-input` | `context.event.payload.pull_request.number` |
| `human-task-title` | `'Review ' += context.subject.ref` |
| `correlation-subscription-key` | `context.subject.ref` |
| `correlation-event-key` | `event.ref` |
| `receive-event-match` | `event.payload.action eq 'approved'` |
| `receive-event-output` | `event.payload.review.body` |
| `subscription-filter` | `event.type eq 'issue-created' and event.source eq 'github'` |

Action inputs see only `context`, so the triggering event is `context.event` there, not `event`.

### Testing an Expression

`POST /api/v1/expressions/evaluate` evaluates an expression the way the workflow engine would in a given
scope, without starting a run.

Request (`ExpressionEvaluateRequest`):

| Field | Required | Description |
|-------|----------|-------------|
| `expression` | yes | The EL expression |
| `scope` | yes | One of the scope names in the table above |
| `eventId` | for scopes that see `event` | ID of a stored stream event, used as `event` |
| `context` | no | A JSON object used as `context` |

For scopes that see `context`, an `eventId` also adds the standard inputs a run started from that event
would receive, `context.event` and `context.subject`, unless the supplied `context` already has them.

Response (`ExpressionEvaluateResult`, HTTP 200): `ok`; on success `valueJson` (the value as a JSON string)
and `valueType` (`null`, `boolean`, `number`, `string`, `object` or `array`); on failure `error`. EL errors,
an invalid or unknown `eventId`, a `context` that is not an object, and a missing `eventId` for an
event scope are all returned as `ok: false`. A blank expression or an unknown scope returns HTTP 400.

```json
POST /api/v1/expressions/evaluate
{
  "expression": "'Review ' += context.subject.ref",
  "scope": "human-task-title",
  "context": { "subject": { "ref": "owner/repo#12" } }
}
```

```json
{ "ok": true, "valueJson": "\"Review owner/repo#12\"", "valueType": "string" }
```

---

## Axiom SDK Functions

### Where SDK Functions Can Be Called

The function catalog is `core/src/main/resources/axiom-sdk-functions.json`, loaded by
`io.apitomy.axiom.core.SdkFunctionRegistry`. Each function has a `name`, `description`, `parameters`
(`name`, `type`, `description`, `required`) and a `sdkCallSupported` flag. There are **22** functions.

- **Workflow `sdk:` action nodes** — only the 14 functions with `sdkCallSupported: true`. They are executed
  in-process by `io.apitomy.axiom.app.SdkCallService`, without an AI agent and without creating a task.
  Workflow validation rejects an `sdk:` node naming any other function (`UNKNOWN_SDK_FUNCTION`).
- **AI agents** — all 22 functions, through the `axiom-sdk` MCP server (`sdk-server.js`), which calls the
  Axiom REST API. An action type or session template enables a function by listing
  `mcp__axiom-sdk__<function>` in its Allowed Tools; with no Allowed Tools restriction, the server is
  configured for the agent. AI Assistant sessions can add the server as `@axiom-sdk`.
- **Scripts** — SDK functions are not available to scripts or script tools directly.

### Calling a Function From an `sdk:` Node

Set the node's `actionType` to `sdk:<function>` and map the function's parameters in `inputs` (as
`action-input` expressions). Then:

- `subjectId` defaults to the run's subject and `runId` to the run itself when they are not mapped (the
  engine fills them in for every `sdk:` call).
- The call's result fields, plus `success` (boolean) and `output` (a message), are merged into the run
  context, for example `context.subjectId` after `axiom_create_subject`.
- A failed call (`success: false`) fails the node, and so the run.

Example: a node with `actionType` `sdk:axiom_add_subject_label` and inputs `{ "label": "'triaged'" }` adds
the label `triaged` to the run's subject.

### Function Reference

"Direct" means callable from an `sdk:` node; "Agent" means callable through the `axiom-sdk` MCP server.
Parameters marked `*` are required in the catalog. "Direct result" lists the fields merged into the run
context besides `success` and `output`; agents receive the JSON returned by the underlying REST call.

| Function | Parameters | Direct result | Direct | Agent | Description |
|----------|------------|---------------|--------|-------|-------------|
| `axiom_fire_event` | `source`* (string), `eventType`* (string), `issueRef` (string), `payload`* (string, JSON) | `eventId` | yes | yes | Fire a new event into Axiom for processing by subscriptions and workflows. `issueRef` becomes the event's `ref`. |
| `axiom_list_subjects` | `filterName` (string), `filterLabels` (string, comma-separated, AND), `filterRef` (string, exact) | `subjects` (list of `id`, `name`, `active`, `ref`, `type`), `count` | yes | yes | List subjects, newest first, at most 50. Each includes `active` (has a running or waiting run). |
| `axiom_get_subject` | `subjectId`* (number) | `id`, `name`, `active`, `ref`, `type` | yes | yes | Get a subject, including its ref and whether it is active. |
| `axiom_get_task_status` | `subjectId`* (number), `taskId`* (number) | — | no | yes | Get the status and details of a task on a subject. |
| `axiom_add_thread_entry` | `subjectId`* (number), `content`* (string) | none | yes | yes | Post a message to a subject's thread. |
| `axiom_add_subject_label` | `subjectId`* (number), `label`* (string) | none | yes | yes | Add a label to a subject (no-op if present). |
| `axiom_remove_subject_label` | `subjectId`* (number), `label`* (string) | none | yes | yes | Remove a label from a subject. |
| `axiom_list_tools` | `filterName` (string), `filterLabels` (string) | — | no | yes | List configured tool definitions (at most 100). |
| `axiom_get_subject_thread` | `subjectId`* (number) | — | no | yes | Read a subject's thread. |
| `axiom_list_action_types` | `filterName` (string) | — | no | yes | List configured action types (at most 100). |
| `axiom_list_agents` | none | — | no | yes | List configured agents. |
| `axiom_update_subject` | `subjectId`* (number), `name` (string), `body` (string), `labels` (string, comma-separated) | none | yes | yes | Update a subject's name, body or labels. See the note below for direct calls. |
| `axiom_update_subject_body` | `subjectId`* (number), `body`* (string, Markdown) | none | yes | yes | Replace a subject's Markdown body. |
| `axiom_list_events` | `subjectId`* (number) | — | no | yes | List events related to a subject. |
| `axiom_respond_to_task` | `subjectId`* (number), `taskId`* (number), `response`* (string) | — | no | yes | Submit a response to a task awaiting human input. |
| `axiom_create_subject` | `name`* (string), `type`* (string), `ref`* (string), `refSource` (string), `repository` (string), `body` (string), `metadata` (string, JSON object) | `subjectId` | yes | yes | Create a subject. |
| `axiom_get_activity_log` | `subjectId` (number), `limit` (number, default 50) | — | no | yes | Read the activity log, optionally for one subject. |
| `axiom_get_workflow_run` | `runId`* (number) | `id`, `title`, `status`, `definitionId`, `definitionVersion`, `subjectId`, `labels`, `inputs`, `currentNodeId`, `startedOn`, `completedOn` | yes | yes | Get a workflow run. |
| `axiom_set_workflow_run_title` | `runId`* (number), `title`* (string) | `runId`, `title` | yes | yes | Set a run's title; blank clears it; at most 500 characters. |
| `axiom_add_run_label` | `runId`* (number), `label`* (string) | `runId`, `labels` | yes | yes | Add a label to a workflow run. |
| `axiom_remove_run_label` | `runId`* (number), `label`* (string) | `runId`, `labels` | yes | yes | Remove a label from a workflow run. |
| `axiom_list_subject_runs` | `subjectId`* (number), `status` (string) | `runs` (list of `id`, `title`, `status`, `definitionId`, `startedOn`, `completedOn`), `count` | yes | yes | List a subject's runs, newest first, at most 50. |

Differences between direct (`sdk:` node) calls and agent calls:

- `axiom_update_subject` — a direct call only updates `name`; `body` and `labels` are ignored. Use
  `axiom_update_subject_body` and the label functions instead. Agent calls honor all three.
- `axiom_list_subjects` — a direct call ignores `filterLabels`; `filterName` matches the subject name or ref
  (case-insensitive substring).
- `axiom_create_subject` — a direct call ignores `metadata`.
- `axiom_get_subject` — a direct call returns only the fields listed above; agents get the full subject.
- `axiom_fire_event` — in a direct call a missing or blank `payload` becomes `{}`, and `ref` is accepted as
  an alias for `issueRef`. A `payload` string that is not valid JSON fails the call.
- `axiom_add_thread_entry` — a direct call also accepts `authorType` (default `system`) and `entryType`
  (default `message`), which are not in the catalog.
- `axiom_add_run_label` / `axiom_remove_run_label` — a direct call trims the label and rejects a blank one.

### Listing Functions

`GET /api/v1/sdk/functions` returns the catalog as a list of `SdkFunctionDescriptor` (`name`, `description`,
`parameters`, `sdkCallSupported`). With `?sdkCallOnly=true` it returns only the functions callable from
`sdk:` nodes. The `axiom-sdk` MCP server reads this endpoint at startup to describe its tools.
