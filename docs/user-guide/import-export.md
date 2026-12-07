# Importing and Exporting Configuration

Axiom moves configuration between instances as **configuration packs**: a single JSON file that bundles
selected tools, toolsets, MCP servers, action types, session templates, event sources, subscriptions,
workflow definitions and dashboards. Create a pack to share a setup or back it up, and import one to add
pre-configured functionality to another Axiom instance.

Packs contain configuration only. Runtime data (subjects, tasks, workflow runs, events, traces, usage) and
**secrets** are never exported.

## Opening the page

Open **Settings > Configuration Packs** in the sidebar (`/configuration-packs`). The page has two tabs:
**Create Pack** and **Import Pack**.

## What a pack can contain

| Pack array | Item type | Identified by (for conflicts and overwrite) |
|---|---|---|
| `tools` | Tools | `name` |
| `toolsets` | Toolsets | `name` |
| `mcpServers` | MCP servers | `name` |
| `actionTypes` | Action types | `name` |
| `sessionTemplates` | Assistant session templates | `templateId` |
| `workflowDefinitions` | Workflow definitions | `name` |
| `eventSources` | Event sources | `id` |
| `subscriptions` | Event subscriptions | `name` |
| `dashboards` | Dashboards | `name` (trimmed) |

Not included: secrets, the AI engine settings, data retention settings, workflow version history, schedule
triggers, and built-in session templates (the **Create Pack** tab lists only non-built-in templates, and
built-in template IDs are skipped on import).

## Creating (exporting) a pack

On the **Create Pack** tab:

1. Enter a **Pack Name** (required) and an optional **Description**.
2. Choose items. **Action Types**, **Tools** and **Toolsets** use an **Add** button that opens a filterable
   picker; **MCP Servers**, **Session Templates**, **Event Sources**, **Subscriptions**, **Workflow
   Definitions** and **Dashboards** are checkbox lists, hidden when there is nothing to choose.
3. Click **Export Pack (N items)**. The button is disabled until a name is set and at least one item is
   selected.

The browser downloads `<pack name>.json`, with every character other than letters, digits, `_` and `-`
replaced by `_`.

### Automatic selection of dependencies

The Create Pack tab adds some referenced items for you. This happens only in the UI, when you add an item;
the export API includes exactly the IDs it is given.

| When you add | The UI also selects |
|---|---|
| An action type | Custom tools (`mcp__axiom-tools__<name>`) and toolsets (`@<name>`) in its allowed tools, plus the tools in those toolsets |
| A toolset | The custom tools it contains |
| A session template | The MCP servers it lists, and the tools and toolsets in its allowed tools |

Everything else you must add yourself, including:

- MCP servers listed on an action type.
- Action types used by a workflow.
- Workflows routed to by a subscription, and the event source a subscription reads from.
- Secrets referenced by any item (secrets are never exported; see below).

Removing an item does not deselect the items that were selected with it.

## Pack file format

A pack is a JSON object with a `metadata` object and one array per item type. Arrays for types with no
selected items are omitted. A trimmed example:

```json
{
  "metadata": {
    "name": "GitHub Triage",
    "description": "Triage new GitHub issues",
    "version": "3.0",
    "exportedAt": "2026-12-07T14:03:11.512Z"
  },
  "tools": [
    {
      "name": "post-comment",
      "description": "Post a comment on an issue",
      "parameters": [ { "name": "body", "type": "string", "required": true } ],
      "scriptTemplate": "gh issue comment ...",
      "labels": ["github"]
    }
  ],
  "toolsets": [
    { "name": "github", "tools": "mcp__axiom-tools__post-comment" }
  ],
  "mcpServers": [
    {
      "name": "github",
      "serverUrl": "https://api.githubcopilot.com/mcp/",
      "transport": "http",
      "headers": { "Authorization": "Bearer ${secret:GITHUB_TOKEN}" },
      "enabled": true
    }
  ],
  "actionTypes": [
    {
      "name": "triage-issue",
      "executionMode": "agent",
      "inputs": [ { "name": "issueUrl", "type": "string", "required": true } ],
      "outputs": [ { "name": "priority", "type": "string", "required": false } ],
      "allowedTools": ["@github"],
      "promptTemplate": "Triage {{inputs.issueUrl}} ...",
      "mcpServers": ["github"]
    }
  ],
  "workflowDefinitions": [
    { "name": "Triage new issue", "content": { "...": "published workflow definition" } }
  ],
  "eventSources": [
    {
      "id": "my-github",
      "name": "My GitHub",
      "sourceType": "github",
      "enabled": true,
      "baseUrl": "https://api.github.com",
      "secretName": "GITHUB_TOKEN",
      "pollInterval": 60,
      "configuration": { "...": "source-specific settings" }
    }
  ],
  "subscriptions": [
    {
      "name": "New issues",
      "enabled": true,
      "filterExpression": "...",
      "routing": [ { "type": "create-workflow", "workflowDefinitionName": "Triage new issue" } ],
      "processEventsFrom": "2026-11-01T00:00:00Z"
    }
  ],
  "dashboards": [
    { "name": "Operations", "isDefault": false, "labels": [], "tabs": [ { "...": "tab and widgets" } ] }
  ]
}
```

Format notes:

- Fields that are empty on the item are omitted (for example `description`, `labels`, `timeout`).
- Toolset `tools` is exported as a comma-separated string. Import also accepts an array of strings.
- Action type `allowedTools` is exported as an array. Import also accepts a comma-separated string (older
  packs).
- A workflow definition exports the content of its **published** version only. A workflow that has never
  been published is exported without `content`, and such a pack fails validation on import.
- Workflow `content` may also be a JSON string (older packs); it is parsed on import.
- `metadata` is informational. Import reads only `metadata.name`, for logging; `version` is not checked.

## How secrets are handled

Secrets are never written to a pack, and the import does not create them. Items refer to secrets by name:

- Event sources keep `secretName` (and source configuration may name secrets).
- Tools, action types and MCP servers can use `${secret:NAME}` references in their environment, headers and
  templates. These references are exported unchanged.

Before importing, create the referenced secrets on the target instance. Validation checks references
against existing secrets: an unknown or expired `${secret:...}` reference in a tool's or session template's
`environment` is an error and blocks the import, while an unknown `secretName` on an event source is only a
warning.

**Plain-text values are exported as-is.** If an MCP server has an environment variable or header whose name
looks like a credential (`token`, `secret`, `password`, `api_key`, `authorization`, `credential`,
`private_key`, and similar) and whose value is not a `${secret:...}` reference, the Create Pack tab shows
the warning **Selected MCP servers contain plain-text credentials**. The export still proceeds. Replace such
values with `${secret:NAME}` references to keep them out of pack files. Other fields (for example a tool's
`scriptTemplate`) are not checked.

## Importing a pack

On the **Import Pack** tab:

1. Click **Choose file** (or drop a `.json` file). Axiom shows the pack name and a count of items per type.
   A file that is not valid JSON shows **Invalid JSON file**.
2. Under **If an item already exists**, choose one of:
   - **Cancel the import** (default)
   - **Keep the existing item (skip)**
   - **Overwrite existing items**
3. Click **Import**.

On success, **Pack imported successfully** lists the number of items imported per type (or **Nothing new
was imported.**). With skip, it also lists **Skipped N existing item(s)**.

### Validation

Every item is validated before anything is written. Validation uses the same rules as creating the item in
the UI, and references are resolved against both the database and the other items in the pack, so a pack
can contain an action type together with the tools it uses. If any item has an error, nothing is imported
and **Import failed** lists each problem by item (for example `action-type/triage-issue`). Warnings do not
block the import.

Validation includes: unknown tools, toolsets, MCP servers and workflow definitions;
unknown or expired secrets (see above); invalid action type field names; invalid workflow content; invalid
filter expressions; invalid dashboard layouts; and duplicate dashboard names within the pack.

### Conflict handling

An item conflicts when an item with the same identifier (see the table above) already exists.

| Option | `onConflict` | Behavior |
|---|---|---|
| **Cancel the import** | `fail` | If any item conflicts, nothing is imported. The UI shows **Import failed — name conflicts detected** with every conflicting item. |
| **Keep the existing item (skip)** | `skip` | Conflicting items are removed from the pack and left unchanged; the rest are imported. |
| **Overwrite existing items** | `overwrite` | Existing items are updated in place from the pack; new items are created. |

Items are never renamed, and the import never deletes items that are not in the pack.

Notes on overwrite:

- The existing item keeps its database ID, so references to it keep working.
- Fields are replaced from the pack. Fields missing from the pack item are cleared, with these exceptions:
  a subscription keeps its `processEventsFrom` when the pack item has none, and an MCP server is enabled
  when `enabled` is absent.
- A workflow is published again only when its content differs from the currently published version.
- The result counts created and updated items together.

### Import order and transactions

Items are written in this order, in a single transaction: tools, toolsets, MCP servers, action types,
session templates, workflow definitions, event sources, subscriptions, dashboards. If anything fails, the
whole import is rolled back.

Other import behavior:

- Every imported workflow definition is published, creating its first version.
- Export writes subscription routing rules with `workflowDefinitionName`, so packs are portable between
  instances. The name is resolved to the target instance's ID during import. A rule must set either the
  name or the ID, not both. Older packs that use only `workflowDefinitionId` still import, but the ID must
  exist on the target instance.
- A new subscription with no `processEventsFrom` processes events from the time of import.
- A dashboard with `isDefault: true` becomes the default only if no other dashboard is already the default.
- A session template with no `templateId` gets a generated one.
- An action type input or output with an unknown `type` is imported as `string`.

## REST API

Both endpoints are under the `System` tag in the OpenAPI document.

### Export

`POST /api/v1/system/packs/export`

```json
{
  "name": "GitHub Triage",
  "description": "Triage new GitHub issues",
  "toolIds": [3],
  "toolsetIds": [1],
  "mcpServerIds": [2],
  "actionTypeIds": [5],
  "sessionTemplateIds": ["my-template"],
  "workflowDefinitionIds": [12],
  "eventSourceIds": ["my-github"],
  "subscriptionIds": [7],
  "dashboardIds": [4]
}
```

`name` is required (400 if missing or blank). All ID lists are optional. Session templates and event
sources are selected by their string IDs; the others by numeric ID. IDs that do not exist are silently
ignored. The response is the pack JSON with a `Content-Disposition: attachment` header.

### Import

`POST /api/v1/system/packs/import?onConflict=fail|skip|overwrite`

The body is the pack JSON. `onConflict` defaults to `fail`.

| Status | Meaning |
|---|---|
| `200` | Imported. Body: counts per type (`tools`, `toolsets`, `mcpServers`, `actionTypes`, `sessionTemplates`, `eventSources`, `subscriptions`, `workflowDefinitions`, `dashboards`), and `skipped` (`type`, `name`) with `skip`. |
| `400` | Unparseable JSON, an invalid `onConflict` value, or validation errors. Validation errors return `message` and `problems` (item key to a list of `severity`, `path`, `code`, `message`). |
| `409` | `onConflict=fail` and items already exist. Body: `conflicts`, a list of `type` and `name`. |

Example:

```bash
curl -X POST -H "Content-Type: application/json" --data @GitHub_Triage.json \
  "http://localhost:9090/api/v1/system/packs/import?onConflict=skip"
```

## Limitations

- **Older packs that route by `workflowDefinitionId` are not portable.** On another instance that ID usually
  does not exist (the import fails with `UNKNOWN_WORKFLOW_DEFINITION`) or points at a different workflow.
  Re-export them, or replace `workflowDefinitionId` with `workflowDefinitionName`.
- **Subscriptions keep their `processEventsFrom` timestamp**, so an imported subscription may process events
  from that point in time on the target instance.
- Event sources keep their `enabled` flag, so an enabled source starts polling on the target instance once
  imported, even if its secret does not exist yet.
- Only the published version of a workflow is exported; drafts and version history are not.
- The Create Pack tab loads at most 100 event sources, 100 subscriptions and 1000 action types, tools and
  workflow definitions. Use the REST API to export items beyond those limits.
- Dependency selection is partial and UI-only (see [Automatic selection of
  dependencies](#automatic-selection-of-dependencies)).
- Built-in session templates cannot be exported or overwritten.
