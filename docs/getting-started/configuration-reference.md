# Configuration Reference

This page lists every Axiom-specific configuration property (`axiom.*`) and the Quarkus properties you are
most likely to change. It is an exhaustive lookup table; for an introduction to how configuration works,
worked examples and background on each area, see [Configuring Axiom](configuring-axiom.md).

## How to Read This Page

- **Default** is the value in effect when you set nothing. When the default in the Java code differs from
  the value shipped in `application.properties`, both are shown: the `application.properties` value wins.
- **Profile values** (`%dev`, `%test`, `%prod`, `%persist`) apply only when that Quarkus profile is active.
  The release JAR runs with `prod`; `mvn quarkus:dev` and `dev.sh` run with `dev`; tests run with `test`.
- **Env var** is the environment variable form, following the Quarkus rule: uppercase the name and replace
  every character that is not a letter or digit with `_`. Any property can also be set as a Java system
  property, for example `-Daxiom.agent.default-type=opencode`.
- **Durations** use the Quarkus duration format: `30s`, `5m`, `1h`, or ISO-8601 such as `PT30S`. Scheduler
  intervals (marked *interval*) also accept `off` or `disabled` to turn the background job off.
- **Lists** are comma-separated strings.

## Home and Storage

| Property | Type | Default | Env var | Description |
|----------|------|---------|---------|-------------|
| `axiom.home` | path | `~/.axiom` (code); `${user.home}/.axiom` (properties) | `AXIOM_HOME` | Axiom home: database (`data/`), assistant sessions, task files, installed MCP servers, workspaces and the encryption key (`secret.key`). A relative path is resolved against the working directory. A `-Daxiom.home` system property is checked before other config sources. |
| `axiom.data-url` | string | `jdbc:h2:file:<axiom.home>/data/axiom;AUTO_SERVER=TRUE` | `AXIOM_DATA_URL` | JDBC URL of the file-based H2 database, computed from `axiom.home` by `AxiomDataUrlConfigSourceFactory` (ordinal 50, so an explicit value wins). Used as `quarkus.datasource.jdbc.url` by the `prod` and `persist` profiles. Normally not set by hand. |
| `axiom.workspace.root` | path | `${axiom.home}/workspaces` | `AXIOM_WORKSPACE_ROOT` | Root directory for subject workspaces (one `subject-<id>` directory per subject). |

## Agents (General)

| Property | Type | Default | Env var | Description |
|----------|------|---------|---------|-------------|
| `axiom.agent.default-type` | string | `claude-code` | `AXIOM_AGENT_DEFAULT_TYPE` | Default agent for tasks: `claude-code`, `opencode` or `copilot`. Overridden by **Settings > AI Engine** once that is set in the UI. |
| `axiom.agent.env.passthrough` | list | `PATH,HOME,TMPDIR,LANG,NODE_EXTRA_CA_CERTS` | `AXIOM_AGENT_ENV_PASSTHROUGH` | Variables of Axiom's own environment passed through to script tools and stdio MCP servers. Nothing else is inherited. |

## Claude Code Agent

| Property | Type | Default | Env var | Description |
|----------|------|---------|---------|-------------|
| `axiom.agent.claude-code.executable` | string | `claude` | `AXIOM_AGENT_CLAUDE_CODE_EXECUTABLE` | Path to the Claude Code CLI. Also used for Claude-based assistant sessions. |
| `axiom.agent.claude-code.plugin-dirs` | list | *(unset)* | `AXIOM_AGENT_CLAUDE_CODE_PLUGIN_DIRS` | Absolute paths passed as repeated `--plugin-dir` flags (paths cannot contain commas). |
| `axiom.agent.claude-code.model` | string | *(unset: CLI default)* | `AXIOM_AGENT_CLAUDE_CODE_MODEL` | Model override. |
| `axiom.agent.claude-code.available-models` | list | `""` (code); `claude-opus-4-7,claude-sonnet-4-6,claude-opus-4-6,claude-haiku-4-5-20251001,opus,sonnet,haiku` (properties) | `AXIOM_AGENT_CLAUDE_CODE_AVAILABLE_MODELS` | Models offered in the UI model picker. |
| `axiom.agent.claude-code.max-steps` | int | `50` | `AXIOM_AGENT_CLAUDE_CODE_MAX_STEPS` | Maximum agentic turns per task (`--max-turns`). |
| `axiom.agent.claude-code.max-budget-usd` | double | `5.0` | `AXIOM_AGENT_CLAUDE_CODE_MAX_BUDGET_USD` | Maximum cost per task in USD. |
| `axiom.agent.claude-code.timeout-seconds` | int | `600` | `AXIOM_AGENT_CLAUDE_CODE_TIMEOUT_SECONDS` | Subprocess timeout. |

## OpenCode Agent

| Property | Type | Default | Env var | Description |
|----------|------|---------|---------|-------------|
| `axiom.agent.opencode.executable` | string | `opencode` | `AXIOM_AGENT_OPENCODE_EXECUTABLE` | Path to the OpenCode CLI. Also the fallback for `axiom.assistant.opencode.executable`. |
| `axiom.agent.opencode.server.hostname` | string | `127.0.0.1` | `AXIOM_AGENT_OPENCODE_SERVER_HOSTNAME` | Hostname of the `opencode serve` server; also used by interactive assistant sessions. |
| `axiom.agent.opencode.server.port` | int | `4096` | `AXIOM_AGENT_OPENCODE_SERVER_PORT` | Port of the `opencode serve` server used for tasks. Not used by assistant sessions (see `axiom.assistant.opencode.server.port`). |
| `axiom.agent.opencode.model` | string | *(unset)* (code); `github-copilot/claude-sonnet-5` (properties) | `AXIOM_AGENT_OPENCODE_MODEL` | Default model in `provider/model` format; also the fallback model for OpenCode assistant sessions. |
| `axiom.agent.opencode.available-models` | list | `""` (code); `github-copilot/kimi-k3,github-copilot/claude-sonnet-5` (properties) | `AXIOM_AGENT_OPENCODE_AVAILABLE_MODELS` | Models offered in the UI model picker. |
| `axiom.agent.opencode.max-steps` | int | `50` | `AXIOM_AGENT_OPENCODE_MAX_STEPS` | Maximum agent steps per task. |
| `axiom.agent.opencode.timeout-seconds` | int | `600` | `AXIOM_AGENT_OPENCODE_TIMEOUT_SECONDS` | HTTP request timeout. |
| `axiom.agent.opencode.model-discovery.enabled` | boolean | `true` | `AXIOM_AGENT_OPENCODE_MODEL_DISCOVERY_ENABLED` | Discover available models from the OpenCode server. |
| `axiom.agent.opencode.model-discovery.timeout-seconds` | int | `8` | `AXIOM_AGENT_OPENCODE_MODEL_DISCOVERY_TIMEOUT_SECONDS` | Timeout of one discovery request. |
| `axiom.agent.opencode.model-discovery.cache-seconds` | int | `86400` | `AXIOM_AGENT_OPENCODE_MODEL_DISCOVERY_CACHE_SECONDS` | How long discovered models are cached. |
| `axiom.agent.opencode.model-discovery.refresh-interval` | interval | `24h` | `AXIOM_AGENT_OPENCODE_MODEL_DISCOVERY_REFRESH_INTERVAL` | How often the model cache is refreshed in the background (first run 5 minutes after startup; a refresh also runs at startup). |

## GitHub Copilot CLI Agent

| Property | Type | Default | Env var | Description |
|----------|------|---------|---------|-------------|
| `axiom.agent.copilot.executable` | string | `copilot` | `AXIOM_AGENT_COPILOT_EXECUTABLE` | Path to the Copilot CLI. |
| `axiom.agent.copilot.model` | string | *(unset: CLI default)* | `AXIOM_AGENT_COPILOT_MODEL` | Model override. |
| `axiom.agent.copilot.available-models` | list | `""` (code); `claude-sonnet-5,claude-opus-5,claude-haiku-4.5,gpt-5.4,gpt-5-mini,auto` (properties) | `AXIOM_AGENT_COPILOT_AVAILABLE_MODELS` | Models offered in the UI model picker. |
| `axiom.agent.copilot.timeout-seconds` | int | `600` | `AXIOM_AGENT_COPILOT_TIMEOUT_SECONDS` | Subprocess timeout. |

## AI Assistant and Workbench

| Property | Type | Default | Env var | Description |
|----------|------|---------|---------|-------------|
| `axiom.assistant.max-sessions` | int | `3` (code); `12` (properties) | `AXIOM_ASSISTANT_MAX_SESSIONS` | Maximum concurrent interactive assistant sessions. |
| `axiom.assistant.opencode.executable` | string | `opencode` (properties); falls back to `axiom.agent.opencode.executable` when unset or blank | `AXIOM_ASSISTANT_OPENCODE_EXECUTABLE` | OpenCode CLI used for interactive sessions. |
| `axiom.assistant.opencode.startup-timeout-seconds` | int | `30` | `AXIOM_ASSISTANT_OPENCODE_STARTUP_TIMEOUT_SECONDS` | Per-session OpenCode server startup timeout. |
| `axiom.assistant.opencode.server.startup-timeout-seconds` | int | *(unset)* | `AXIOM_ASSISTANT_OPENCODE_SERVER_STARTUP_TIMEOUT_SECONDS` | **Deprecated** alias of `axiom.assistant.opencode.startup-timeout-seconds`, used only when the new key is not set. Because `application.properties` sets the new key, the alias currently has no effect; use the new key. |
| `axiom.assistant.opencode.server.port` | int | *(unset: `0`, a free port)* | `AXIOM_ASSISTANT_OPENCODE_SERVER_PORT` | Port of each interactive OpenCode server. |
| `axiom.workbench.interrupt-timeout-seconds` | long | `30` | `AXIOM_WORKBENCH_INTERRUPT_TIMEOUT_SECONDS` | After the user stops an AI turn in the workflow workbench, the turn is finished as failed if the session has not ended it within this time. |

## Task Queue and Workflows

| Property | Type | Default | Profile values | Env var | Description |
|----------|------|---------|----------------|---------|-------------|
| `axiom.task-queue.poll-interval` | interval | `5s` | `%test`: `off` | `AXIOM_TASK_QUEUE_POLL_INTERVAL` | How often pending tasks are dispatched. |
| `axiom.workflow.schedule-poll-interval` | interval | `30s` | `%test`: `off` | `AXIOM_WORKFLOW_SCHEDULE_POLL_INTERVAL` | How often due schedule triggers are checked. Single node only. |
| `axiom.workflow.wait-poll-interval` | interval | `10s` | `%test`: `off` | `AXIOM_WORKFLOW_WAIT_POLL_INTERVAL` | How often runs whose `wait` node has elapsed are resumed. |
| `axiom.script.timeout-seconds` | int | `60` | | `AXIOM_SCRIPT_TIMEOUT_SECONDS` | Maximum run time of a Script or Node.js action type. Tools use a fixed 30 seconds. |

## Run Summaries

| Property | Type | Default | Profile values | Env var | Description |
|----------|------|---------|----------------|---------|-------------|
| `axiom.run-summary.enabled` | boolean | `true` | | `AXIOM_RUN_SUMMARY_ENABLED` | Global switch for AI run summaries (automatic and on demand). |
| `axiom.run-summary.poll-interval` | interval | `5s` | `%test`: `off` | `AXIOM_RUN_SUMMARY_POLL_INTERVAL` | How often pending summaries are picked up. |
| `axiom.run-summary.batch-size` | int | `2` | | `AXIOM_RUN_SUMMARY_BATCH_SIZE` | Maximum summaries generated concurrently. |
| `axiom.run-summary.max-steps` | int | `10` | | `AXIOM_RUN_SUMMARY_MAX_STEPS` | Maximum agent steps for one summary. |
| `axiom.run-summary.timeout-seconds` | int | `300` | | `AXIOM_RUN_SUMMARY_TIMEOUT_SECONDS` | Time limit for one summary; exceeding it counts as a failed attempt. |

## Event Stream Pipeline

| Property | Type | Default | Profile values | Env var | Description |
|----------|------|---------|----------------|---------|-------------|
| `axiom.stream-pipeline.poll-interval` | interval | `60s` | `%test`: `off` | `AXIOM_STREAM_PIPELINE_POLL_INTERVAL` | Scheduled tick: safety net for wake-ups and cadence of automatic retries. |
| `axiom.stream-pipeline.wake-on-ingest` | boolean | `true` | `%test`: `false` | `AXIOM_STREAM_PIPELINE_WAKE_ON_INGEST` | Process new events, manual retries and subscription changes immediately. |
| `axiom.stream-pipeline.ingest-grace` | duration | `5m` | | `AXIOM_STREAM_PIPELINE_INGEST_GRACE` | Look-back of incremental scans to catch late-committed events. |
| `axiom.stream-pipeline.full-scan-interval` | duration | `1h` | | `AXIOM_STREAM_PIPELINE_FULL_SCAN_INTERVAL` | How often each subscription is fully rescanned. |
| `axiom.stream-pipeline.max-attempts` | int | `3` | | `AXIOM_STREAM_PIPELINE_MAX_ATTEMPTS` | Maximum routing attempts per (event, subscription) entry; must be at least 1. |
| `axiom.stream-pipeline.retry-initial-delay` | duration | `30s` | | `AXIOM_STREAM_PIPELINE_RETRY_INITIAL_DELAY` | First retry delay, doubled per retry; must be greater than zero. |
| `axiom.stream-pipeline.retry-max-delay` | duration | `1h` | | `AXIOM_STREAM_PIPELINE_RETRY_MAX_DELAY` | Upper bound of the retry delay; must not be less than `retry-initial-delay`. |

Invalid `max-attempts`, `retry-initial-delay` or `retry-max-delay` values stop Axiom at startup.

## Event Sources

| Property | Type | Default | Env var | Description |
|----------|------|---------|---------|-------------|
| `axiom.github-v2.tick-interval` | interval | `10s` | `AXIOM_GITHUB_V2_TICK_INTERVAL` | How often the GitHub event source poller checks whether any GitHub source is due. Each source's own poll interval is configured on the source. |
| `axiom.jira-v2.tick-interval` | interval | `10s` | `AXIOM_JIRA_V2_TICK_INTERVAL` | Same, for Jira event sources. |
| `axiom.events.jira.max-search-pages` | int | `200` | `AXIOM_EVENTS_JIRA_MAX_SEARCH_PAGES` | Safety cap on Jira search pages fetched in one poll window; when reached, the checkpoint is not advanced. |

## Secrets

| Property | Type | Default | Profile values | Env var | Description |
|----------|------|---------|----------------|---------|-------------|
| `axiom.secrets.expiry-warning-days` | int | `7` | | `AXIOM_SECRETS_EXPIRY_WARNING_DAYS` | Warning window (days before expiry) for secrets without a per-secret override. |
| `axiom.secrets.expiry-check-interval` | interval | `15m` | `%test`: `off` | `AXIOM_SECRETS_EXPIRY_CHECK_INTERVAL` | How often secret expirations are checked (first check 1 minute after startup). |

## Local API Protection

Axiom rejects requests with `403` to protect its unauthenticated API from malicious web pages in your
browser (DNS rebinding and cross-site request forgery). See
[Protection Against Malicious Web Pages](configuring-axiom.md#protection-against-malicious-web-pages).

| Property | Type | Default | Env var | Description |
|----------|------|---------|---------|-------------|
| `axiom.security.host-check.enabled` | boolean | `true` | `AXIOM_SECURITY_HOST_CHECK_ENABLED` | Reject requests whose `Host` header is not `localhost`, `127.0.0.1`, `[::1]` or listed in `axiom.security.allowed-hosts`. |
| `axiom.security.allowed-hosts` | list | empty | `AXIOM_SECURITY_ALLOWED_HOSTS` | Extra host names (comma-separated, no port) accepted in the `Host` header, e.g. `axiom.example.com`. |
| `axiom.security.allowed-origins` | list | empty | `AXIOM_SECURITY_ALLOWED_ORIGINS` | Extra origins (comma-separated, e.g. `https://tools.example.com`) allowed to send state-changing requests. |

## MCP

| Property | Type | Default | Env var | Description |
|----------|------|---------|---------|-------------|
| `axiom.mcp.registry.url` | URL | `https://registry.modelcontextprotocol.io` | `AXIOM_MCP_REGISTRY_URL` | MCP registry used by the MCP server catalog. |

## Documented but Not Read

`application.properties` contains commented-out examples for the following keys, but no code reads them.
Setting them has no effect; the helper-services engine and model are chosen in **Settings > AI Engine**.

| Property | Env var |
|----------|---------|
| `axiom.helper-services.engine` | `AXIOM_HELPER_SERVICES_ENGINE` |
| `axiom.helper-services.model` | `AXIOM_HELPER_SERVICES_MODEL` |

## Quarkus Properties

These are standard Quarkus properties; see the
[Quarkus Configuration Reference](https://quarkus.io/guides/config-reference) for the full list.

### HTTP

| Property | Type | Default | Profile values | Env var | Description |
|----------|------|---------|----------------|---------|-------------|
| `quarkus.http.port` | int | `9090` | `%prod`: `9191` | `QUARKUS_HTTP_PORT` | Port of the UI and REST API. Axiom also uses it to build the local API URL given to agents, scripts and MCP configs. |
| `quarkus.http.host` | string | Quarkus default (`localhost` in dev and test, `0.0.0.0` otherwise) | `%prod`: `127.0.0.1` | `QUARKUS_HTTP_HOST` | Listen address. Axiom has no authentication; set `0.0.0.0` only if you protect access yourself. |

### Datasource, Hibernate and Flyway

| Property | Type | Default | Profile values | Env var | Description |
|----------|------|---------|----------------|---------|-------------|
| `quarkus.profile` | string | `prod` (JAR), `dev` (dev mode) | | `QUARKUS_PROFILE` | Active profile; use `persist` for a file database in dev mode. |
| `quarkus.datasource.db-kind` | string | `h2` | | `QUARKUS_DATASOURCE_DB_KIND` | Database kind. Only H2 is supported. |
| `quarkus.datasource.jdbc.url` | string | `jdbc:h2:mem:axiom;DB_CLOSE_DELAY=-1` | `%prod`, `%persist`: `${axiom.data-url}` | `QUARKUS_DATASOURCE_JDBC_URL` | JDBC URL. Prefer changing `axiom.home` over setting this. |
| `quarkus.hibernate-orm.schema-management.strategy` | string | `drop-and-create` | `%prod`, `%persist`: `none` | `QUARKUS_HIBERNATE_ORM_SCHEMA_MANAGEMENT_STRATEGY` | Schema handling; persistent databases are managed by Flyway. |
| `quarkus.hibernate-orm.statistics` | boolean | `false` | `%test`: `true` | `QUARKUS_HIBERNATE_ORM_STATISTICS` | Hibernate statistics (used by tests to detect N+1 queries). |
| `quarkus.flyway.migrate-at-start` | boolean | `false` | `%prod`, `%persist`: `true` | `QUARKUS_FLYWAY_MIGRATE_AT_START` | Run schema migrations on startup. Databases from Axiom 2.x or older are refused. |

### Logging

| Property | Type | Default | Env var | Description |
|----------|------|---------|---------|-------------|
| `quarkus.log.level` | level | `INFO` | `QUARKUS_LOG_LEVEL` | Root log level. |
| `quarkus.log.category."io.apitomy.axiom".level` | level | `DEBUG` | `QUARKUS_LOG_CATEGORY__IO_APITOMY_AXIOM__LEVEL` | Log level of Axiom's own classes. |
| `quarkus.log.console.format` | string | `%d{yyyy-MM-dd HH:mm:ss} %-5p [%c{2.}] (%t) %X{axiomCtx}%s%e%n` | `QUARKUS_LOG_CONSOLE_FORMAT` | Console format; `%X{axiomCtx}` renders correlation IDs (trace, event, subject, task, workflow run). |
| `quarkus.log.file.enable` | boolean | `false` | `QUARKUS_LOG_FILE_ENABLE` | Also write logs to a file. |
| `quarkus.log.file.path` | path | `quarkus.log` | `QUARKUS_LOG_FILE_PATH` | Log file location when file logging is enabled. |
| `quarkus.log.file.format` | string | `%d{yyyy-MM-dd HH:mm:ss,SSS} %h %N[%i] %-5p [%c{3.}] (%t) %X{axiomCtx}%s%e%n` | `QUARKUS_LOG_FILE_FORMAT` | File log format. |

Quoted segments in a property name become double underscores in the environment variable form, as in the
`quarkus.log.category` entry above.
