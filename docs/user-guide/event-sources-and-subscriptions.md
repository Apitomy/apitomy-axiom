# Event Sources and Subscriptions

Event sources bring activity from GitHub and Jira into Axiom. Subscriptions choose which of those events
matter and what to do with them, usually by starting or resuming a workflow. This page covers setting up
both, checking that they work, and dealing with events that fail to process. Open **Events** in the sidebar
to follow along: it has **Event Sources**, **Subscriptions** and **Event Stream**.

For how the pipeline works internally (polling checkpoints, the ledger tables, retry scheduling), see the
[Event Sourcing Design](../developer-guide/event-sourcing-design.md). For the concepts, see
[Events and Subscriptions](concepts.md#events-and-subscriptions).

## Event sources

An event source polls one external system and adds what it finds to the event stream. Axiom ships two
source types: **GitHub** (`github`) and **Jira** (`jira`). You can create several sources of the same type,
for example one for `github.com` and one for a GitHub Enterprise server. Events can also be published
without an event source, see [Custom events](#custom-events-from-the-sdk-or-the-api).

### Adding an event source

Open **Events → Event Sources** and click **Add Event Source**. The dialog has these fields:

| Field | Notes |
|-------|-------|
| **ID (Slug)** | Required. Lowercase letters, numbers and dashes, at most 63 characters. Cannot be changed later. Subscription filters refer to it as `event.eventSourceId`. |
| **Name** | Required. Display name. |
| **Source Type** | **GitHub** or **Jira**. Changing it clears the base URL and the type-specific fields. |
| **Base URL** | Required. See the source type sections below. |
| **Repositories** | GitHub only. One `owner/repo` per line. |
| **Projects** | Jira only. One project key per line. |
| **Jira Email** | Jira only. See [Jira](#jira). |
| **Authentication Secret** | A secret from **Secrets**, or **None** to use the default (see below). |
| **Enabled** | On by default. Only enabled sources are polled. |
| **Poll Interval (seconds)** | How often to poll. Empty means 60 seconds. |

Click **Save**. The new source appears in the list; click its row to open it.

The detail page has three tabs, **Info**, **Status** and **Poll Logs**, and a **Save Changes** button. The
**Info** tab has the same fields as the dialog (the ID is read-only and the source type cannot be changed),
and the **Enabled** switch reads **Enabled — actively poll for events**. In the **Authentication Secret**
list, the empty choice is called **Default (auto-detect)** on the detail page and **None** in the
**Add Event Source** dialog; both mean the same thing: no secret is set and Axiom looks for a default.

The list can be filtered by **Name** and **Type**; clicking a type label in the table adds a type filter.
The trash icon deletes a source after confirmation.

### Poll intervals

Axiom checks every 10 seconds which sources are due, and polls a source once its **Poll Interval** has
passed since the last poll. In practice the interval is rounded up to the next 10-second check, so values
below 10 seconds behave like 10 seconds.

### GitHub

- **Base URL.** The GitHub server, for example `https://github.com` or `https://github.example.com`. Axiom
  also accepts the REST API URL (`https://api.github.com`, `https://github.example.com/api/v3`), a page on
  the server such as a repository URL, a `www.` host, or a value without a scheme, and works out the web and
  API URLs from it. The path of a repository URL is ignored: repositories come only from **Repositories**.
- **Repositories.** One `owner/repo` per line. A line not in that form is reported in the poll log
  (`Invalid repo format: ...`) and the other repositories are still polled. A source with no repositories
  logs `No repositories configured` and polls nothing.
- **Authentication.** The token comes from the selected secret. With **Default (auto-detect)**, Axiom uses
  the secret named `GH_TOKEN`, then `GITHUB_TOKEN`, then the `GH_TOKEN` and `GITHUB_TOKEN` environment
  variables of the Axiom process. If the selected secret does not exist, or the secret found has expired,
  the poll fails with `Invalid GitHub credentials` in the poll log; there is no fallback.

Each poll reads the repository's recent activity from the GitHub events API. Events that are already in the
stream are skipped, so a restart does not create duplicates.

### Jira

- **Base URL.** Your Jira site, for example `https://your-org.atlassian.net`.
- **Projects.** One project key per line. A source with no projects logs `No projects configured`.
- **Jira Email.** The Atlassian account email that goes with the API token. Choose **Plain text** and type
  the address, or choose **Secret** and pick an existing secret that holds it (it is stored as
  `${secret:NAME}`; a secret that no longer exists is shown as **NAME (does not exist)**). The form cannot be
  saved while the field holds an invalid address.
- **Authentication Secret.** The secret holding the Jira API token. With **Default (auto-detect)**, Axiom
  uses the secret named `JIRA_API_TOKEN`, then the `JIRA_API_TOKEN` environment variable. If the selected
  secret does not exist, or the secret found has expired, the poll fails with `Invalid Jira credentials` in
  the poll log; there is no fallback.

Older Jira sources that keep `email:api_token` in the authentication secret and have no **Jira Email**
still work.

The first poll of a new Jira source does not import history: it records the current time as its starting
point (poll log message `Baseline set (first poll)`) and later polls pick up changes from there. Before
each poll Axiom checks the credentials; if Jira rejects them the poll log shows **Jira authentication
failed** (or **Invalid Jira credentials** when they are missing or malformed) and nothing is lost: the next
successful poll continues from the last checkpoint.

**Large backlogs.** A Jira poll searches in pages of 100 issues and stops after
`axiom.events.jira.max-search-pages` pages (default `200`). If a poll reaches that cap, the checkpoint is
not advanced and the poll log reports `Search page cap of N reached (axiom.events.jira.max-search-pages);
checkpoint not advanced`. Raise the property in the Axiom configuration and restart if you see this.

### Event source filters

The REST API defines `EventSourceFilters` (`include` and `exclude` lists of rules) and
`EventSourceFilterRule`, with two rule types: `event-type`, which matches the event type, and `payload`,
which matches the value at a JSON Pointer (`pointer`) in the payload. Patterns are globs with `*` and `?`.

These rules are **not currently configurable or applied**: event sources have no filter field in the UI or
in their stored configuration, and every event a source detects is added to the stream. To ignore events,
use a [subscription filter](#writing-a-filter-expression) instead.

### Checking that a source works

**Status tab.** Shows **Enabled**, **Last Polled At** (**Never** before the first poll), **Total Events
Produced**, **Last Error** (**None** when there is none) and **Last Error At**, followed by **Recent
Events**: the 10 newest events of this source with **Time**, **Type** and **Ref**. The tab loads when you
first open it; use the refresh button to reload it.

**Poll Logs tab.** One row per poll, newest first, with **Status** (`success` or `error`), **Time**,
**Message**, **Events** (the number ingested) and **Duration**. Rows that have more detail, such as the
per-repository errors of a GitHub poll, are clickable and open **Poll Log Detail**. Typical messages:

| Message | Meaning |
|---------|---------|
| `Polled N repositories` | GitHub poll succeeded |
| `Polled N repositories with errors` | Some GitHub repositories failed; the detail lists them |
| `Baseline set (first poll)` | First Jira poll; no events imported |
| `Jira authentication failed`, `Invalid Jira credentials` | Fix the email or token |
| `No repositories configured`, `No projects configured`, `Configuration error` | Fix the source settings |
| `Poll incomplete` | A Jira poll could not finish; the checkpoint was not advanced |

**Health.** The **Event Source Health** dashboard widget (category **Events**) lists every source with its
**State**, **Last success**, latest error and **Events (24h)**. The same data is available from
`GET /event-sources/health`. The states are, checked in this order:

| State | Meaning |
|-------|---------|
| `disabled` | The source is disabled |
| `never-polled` | Enabled, but no poll has been recorded yet |
| `failing` | The latest failed poll is newer than the latest successful one |
| `baseline` | The latest successful poll only set the baseline (Jira's first poll) |
| `healthy` | Otherwise |

## Subscriptions

A subscription decides which events from the stream to act on and what to do with them. Every enabled
subscription sees every event, whichever source it came from.

### Creating a subscription

Open **Events → Subscriptions** and click **Add Subscription**. The dialog asks only for a **Name**
(required) and a **Description**. New subscriptions are created **disabled**, so nothing happens until you
have configured and enabled them. Click the new row to open it.

The detail page has three tabs, **Info**, **Filter** and **Routing**. Changes on all three are saved
together with **Save Changes**.

### Info tab

| Field | Notes |
|-------|-------|
| **Name** | Required |
| **Description** | Optional |
| **Enabled** | Only enabled subscriptions process events |
| **Process Events From** | Events that occurred before this time are ignored. Defaults to the moment the subscription was created. Set an earlier date to process historical events already in the stream. |
| **Labels** | Copied onto the workflow runs (and newly created subjects) that this subscription starts |

### Writing a filter expression

The **Filter** tab holds the **Filter Expression**: an EL expression that evaluates to true or false for an
event. Leave it empty to match all events. The editor completes field names as you type a `.`, and the
**Event fields** panel below it lists the fields of each event type; clicking a path inserts it. The help
button (**?**) opens the **Filter Expression Reference**.

Fields available on every event include `event.type`, `event.source` (`github`, `jira`, ...),
`event.eventSourceId`, `event.ref` (the URL of the issue or pull request), `event.timestamp`, `event.actor`
and `event.payload`. Some examples from the reference:

| Expression | Matches |
|------------|---------|
| `event.type == 'issue.created'` | A specific event type |
| `event.type.startsWith('pr.')` | All pull request events |
| `event.eventSourceId == 'github-com' && event.type.startsWith('issue.')` | Issue events from one source |
| `event.eventSourceId != 'jira-staging'` | Everything except one source |
| `event.payload.pullRequest.baseBranch == 'main'` | PR events targeting `main` |
| `event.type == 'pr.review.submitted' && event.payload.review.state == 'approved'` | Approved PR reviews |

### Previewing a filter

Below the editor, **Preview** evaluates the expression against events already in the stream (from the
**Process Events From** time, if set) and refreshes shortly after you stop typing. It shows **Total**,
**Matched** and **Excluded** counts and a table with **Match**, **Time**, **Source**, **Event Source**,
**Event Type**, **Ref** and **Actor**. Matching rows are highlighted; turn on **Show matched only** to hide
the rest. Click a row to see the full event, and click a field there to add its path to the expression.

The preview does not save anything and does not process events: use it to check a filter before you
enable the subscription.

### Routing rules

The **Routing** tab lists what happens to matching events. Click **Add Routing Rule** and choose a
**Destination Type**:

- **Create Workflow** (`create-workflow`): finds or creates the subject from the event's `ref` and starts a
  run of the chosen workflow definition (**Select a workflow definition...**) on it. If the subject already
  has an active run of that workflow, the run is skipped and the skip is recorded.
- **Dispatch to Workflows** (`workflow-dispatch`): offers the event to workflow runs waiting at a
  `receive-event` node. No configuration is needed. See
  [Dispatching Events to a Waiting Workflow](workflows.md#dispatching-events-to-a-waiting-workflow).

Rules run in order. A subscription with no rules matches events but sends them nowhere ("No routing rules
configured. Matched events will not be sent anywhere until at least one routing rule is added."), which is
useful while you tune a filter.

## Following what happened to an event

Open **Events → Event Stream** and click an event. Its **Processing** tab lists one entry per subscription
that evaluated the event, with its status, the subscription, the number of routing rules and the time.
Expand an entry to see its attempts, any error, and the outcome of each routing rule, with links to the
workflow runs it started or resumed.

| Status | Meaning |
|--------|---------|
| `pending` | An attempt is in progress |
| `completed` | All routing rules ran successfully |
| `skipped` | The filter did not match |
| `failed` | The last attempt failed; Axiom retries automatically (see **Next retry**) |
| `exhausted` | The last allowed attempt failed; no more automatic retries |
| `filter error` | The filter could not be evaluated for this event; no rules ran |

A subscription only evaluates events that occurred at or after its **Process Events From** time. "No
subscriptions have processed this event yet." means no enabled subscription has evaluated the event, either
because none applies or because processing has not reached it yet.

### Automatic retries

A failed entry is retried with growing delays: 30 seconds, then 1 minute, 2 minutes and so on, up to 1 hour
between attempts. After 3 attempts in total the entry becomes `exhausted` and its error ends with
"(giving up after 3 attempts)". A retry does not repeat routing rules that already completed. These limits
are set by `axiom.stream-pipeline.max-attempts`, `axiom.stream-pipeline.retry-initial-delay` and
`axiom.stream-pipeline.retry-max-delay`.

### Filter errors

If a filter expression fails for an event (rather than returning false), the entry gets the status
`filter error` and its error starts with `Filter evaluation failed:`. No routing rule runs for it, and it is
not retried automatically, since the same filter would fail the same way: **Next retry** reads "Not retried
automatically (fix the filter)". Fix the expression on the subscription's **Filter** tab and save: when the
filter changes, all `filter error` entries of an enabled subscription are evaluated again.

### Retrying by hand

Expand a `failed`, `exhausted` or `filter error` entry and click **Retry now** (**Retry once more** for an
exhausted entry). The entry is processed again right away:

- An exhausted entry gets exactly one more attempt; if it fails it is exhausted again.
- A filter error entry re-evaluates the filter and starts counting attempts again.
- Any other status cannot be retried; the API answers `409`.

The same action is available as `POST /stream/events/{eventId}/processing/{ledgerId}/retry`.

### Processing failures list

The **Processing Failures** dashboard widget (category **Events**) lists the newest `failed`, `exhausted`
and `filter error` entries across all subscriptions, with **Event** (a link to the event), **Subscription**,
**Status**, **When** and a **Retry** button. **Max Rows** sets how many are shown (default 10). The API
equivalent is `GET /stream/processing/failures`. The **Subscription Processing** widget shows outcome counts
per subscription over the dashboard's time window. See [Dashboards](dashboards.md).

## Custom events from the SDK or the API

Workflows, scripts and agents can publish their own events into the stream. Inside Axiom, use the
`axiom_fire_event` SDK function (see [Axiom SDK Functions](workflows.md#axiom-sdk-functions)). From outside,
call `POST /stream/events`:

```json
{
  "source": "internal",
  "eventType": "maven.dependency.upgraded",
  "ref": "https://github.com/acme/app/issues/42",
  "payload": { "dependency": "jackson-databind", "version": "2.18.0" }
}
```

`source` and `eventType` are required; `ref` defaults to empty and `payload` to `{}`. The event is stored
with the event source ID `sdk`, actor `sdk` and the current time, and the response (`201`) is the stored
event. Custom events are processed by subscriptions like any other, so match them with, for example,
`event.eventSourceId == 'sdk' && event.type == 'maven.dependency.upgraded'`. Set `ref` to an issue or pull
request URL if a `create-workflow` rule should attach the run to that subject.
