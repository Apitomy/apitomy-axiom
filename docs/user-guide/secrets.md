# Secrets

Secrets hold credentials such as API tokens and passwords. Axiom stores them encrypted and gives them to
agents, tools, MCP servers and event sources only where you reference them by name. Secret values are never
returned by the API or shown in the UI.

This page covers how secrets are stored, managing them in the UI, referencing them, expiration, and the
REST API. Open **Components → Secrets** in the UI to follow along.

## Concepts

- **Name.** A unique name, used in references. By convention it is the environment variable name the
  secret is usually given as (for example `GH_TOKEN` or `JIRA_API_TOKEN`), but a secret is only ever
  available under the variable names you choose when you reference it.
- **Description.** Optional text describing what the secret is used for.
- **Value.** The secret itself. It is write-only: you can replace it, but never read it back.
- **Expiration.** Optional date and time after which Axiom stops handing out the secret (see
  [Expiration](#expiration)).

## Storage and encryption

Secret values are encrypted with AES-256-GCM before they are written to the database. Each value is
encrypted with a fresh random IV.

The encryption key is the file `secret.key` in the Axiom home directory (`axiom.home`, default `~/.axiom`).
Axiom generates it on first startup and, where the file system supports it, restricts it to owner read and
write. On every startup the key is loaded; if it cannot be read or created, or is not a 256-bit key, Axiom
logs the problem and refuses to start.

!!! warning
    Back up `secret.key` together with the database. Without the key, stored secrets cannot be decrypted;
    a regenerated key does not recover them.

## Managing secrets in the UI

The **Secrets** page lists every secret with its **Name**, **Description**, **Expires** and **Value**
columns. The value is always shown as `••••••••`. Expired secrets are listed first, then expiring ones, then
the rest.

### Creating a secret

Click **Add Secret** and fill in:

| Field | Required | Notes |
|-------|----------|-------|
| **Name** | Yes | The name used in `${secret:NAME}` references. Cannot be changed later. |
| **Description** | No | What this secret is used for. |
| **Value** | Yes | Entered in a password field; encrypted at rest. |
| **Expires on** | No | Local date and time. Must be in the future. **Clear** removes it. |
| **Warn days before** | No | Enabled only when **Expires on** is set. Must be 0 or more. Empty means the default (shown as the placeholder, for example `Default: 7`). |

Click **Create**.

### Updating a secret

Click the pencil (**Edit**) icon on a row. The **Update Secret** dialog opens with the name locked and the
value empty: the previous value cannot be displayed, so you must enter the value again every time you
update a secret, even to change only the description or expiration. Click **Update**.

Every update is treated as a rotation: it resets the expiry notifications, so new `secret.expiring` and
`secret.expired` events are sent for the new expiration.

### Deleting a secret

Click the trash (**Delete**) icon and confirm in the **Delete Secret** dialog. Deletion cannot be undone.
Anything that still references the secret fails the next time it resolves it (see
[Missing secrets](#missing-expired-and-undecryptable-secrets)).

## Referencing secrets

Reference a secret with `${secret:NAME}` inside a value. The reference is replaced by the decrypted value
when the value is used. A value may mix text and several references, for example
`Bearer ${secret:API_TOKEN}`.

Secrets are **never injected automatically**. A process gets exactly the variables its configuration
declares; creating a secret named `GH_TOKEN` does not put `GH_TOKEN` into any environment. To give an agent
your GitHub token, declare an environment variable such as `GH_TOKEN` = `${secret:GH_TOKEN}`.

References are resolved in:

| Where | What is resolved |
|-------|------------------|
| Action types | The **environment** of the agent process started for a task. |
| Script action types | The **environment** of the script process. |
| AI Assistant session templates | The session **environment**. |
| Tools | The tool's own **environment** (a tool never inherits the environment of the agent calling it), including the extra environment given when testing a tool. |
| MCP servers | **Environment** values (stdio) and **headers** (HTTP/SSE). |
| Jira event sources | The Jira **email** setting, which may be plain text or a reference. |

GitHub and Jira event sources also take their token from a secret, by name rather than by reference. If the
event source selects a secret (**secretName**), that secret is used and must exist. Only when none is
selected does Axiom fall back to a default secret (`GH_TOKEN` then `GITHUB_TOKEN` for GitHub,
`JIRA_API_TOKEN` for Jira), then the environment variable of the same name in the Axiom process. An expired
secret is never used, whether selected or a default.

### Missing, expired and undecryptable secrets

If a reference names a secret that does not exist, has expired, or cannot be decrypted (for example after
the key was replaced), resolution fails instead of passing on an empty or wrong value:

- A task fails before its agent starts, with a message such as `Secret 'GH_TOKEN' does not exist`.
- For MCP servers and tools, the message names the server or tool, for example
  `MCP server 'github': Secret 'GH_TOKEN' does not exist`.
- An AI Assistant session or tool test reports the error and does not start.
- A GitHub or Jira event source poll fails and the error appears in its poll log (`Invalid GitHub
  credentials` or `Invalid Jira credentials`), for example when its selected token secret has been deleted
  or has expired.

## Expiration

Set **Expires on** to have Axiom track when a credential runs out. Each secret has an expiry status:

| Status | Meaning |
|--------|---------|
| `NONE` | No expiration set. |
| `VALID` | Expires later than its warning window. |
| `EXPIRING` | Inside its warning window, not yet expired. |
| `EXPIRED` | At or past its expiration. |

The warning window is the secret's **Warn days before** value, or `axiom.secrets.expiry-warning-days`
(default 7) when that is empty.

Once a secret has expired, `${secret:NAME}` references to it fail, so agents, tools and MCP servers no longer
receive it. Update the secret with a new value and expiration to restore it.

### Where expiry is shown

- **Secrets page.** The **Expires** column shows the expiration and, for expiring or expired secrets, a
  label such as `Expires in 5d`, `Expires in 3h` (orange) or `Expired` (red).
- **Sidebar.** The **Secrets** item shows a badge with the number of expiring plus expired secrets.
- **Banner.** While any secret is expiring or expired, a banner appears at the top of the app, for example
  "1 secret has expired; 2 secrets are expiring soon.". It is red when any secret has expired and yellow
  otherwise. **View secrets** opens the Secrets page. Closing the banner hides it in this browser until the
  counts change.

These views refresh live when a secret is created, updated or deleted, or when its status changes.

### Expiry events

A background checker runs every `axiom.secrets.expiry-check-interval` (default `15m`, first run one minute
after startup). For each secret with an expiration it publishes a system event, at most once per
expiration:

- `secret.expiring` when the secret enters its warning window.
- `secret.expired` when the secret expires. If the warning was never sent (for example the secret expired
  while Axiom was stopped), only `secret.expired` is sent.

The events have source `system`, provider `axiom`, the secret name as subject, and this payload:

```json
{
  "secretId": 12,
  "secretName": "GH_TOKEN",
  "expiresOn": "2026-12-14T09:00:00Z",
  "daysRemaining": 6
}
```

`daysRemaining` is whole days until expiry, rounded toward zero, and negative once expired.

## Configuration

| Property | Default | Description |
|----------|---------|-------------|
| `axiom.home` | `~/.axiom` | Home directory containing `secret.key`. |
| `axiom.secrets.expiry-warning-days` | `7` | Warning window, in days, for secrets without **Warn days before**. |
| `axiom.secrets.expiry-check-interval` | `15m` | How often expirations are checked. `off` disables the checker. |

## REST API

| Method | Path | Description |
|--------|------|-------------|
| `GET` | `/secrets` | List secrets (without values), including `expiryStatus`. |
| `POST` | `/secrets` | Create a secret. |
| `PUT` | `/secrets/{secretId}` | Update a secret. The value is required and replaces the old one. |
| `DELETE` | `/secrets/{secretId}` | Delete a secret. |

Paths are relative to the API base path. Create and update take `name`, `description`, `value`,
`expiresOn` (an instant, for example `2026-12-31T17:00:00Z`) and `warnDaysBefore`. An `expiresOn` that is not
in the future, or a negative `warnDaysBefore`, is rejected with `400 Bad Request` and a body such as
`{"message": "expiresOn must be in the future"}`. Unknown ids return `404`.

Responses contain `id`, `name`, `description`, `expiresOn`, `warnDaysBefore` and `expiryStatus`; the value
is never returned. The default warning window is also exposed as `secretExpiryWarningDays` in the system
configuration.
