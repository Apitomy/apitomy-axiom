package io.apitomy.axiom.app.assistant;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;
import io.apitomy.axiom.app.assistant.AssistantEventParser.SseEvent;
import io.apitomy.axiom.app.assistant.runtime.ClaudeInteractiveSessionDriver;
import io.apitomy.axiom.app.assistant.runtime.InteractiveSessionDriver;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Manages an interactive Assistant session runtime and replayable event history.
 *
 * <p>The session can run either with a direct runtime implementation (legacy Claude subprocess mode)
 * or by delegating runtime operations to an injected {@link InteractiveSessionDriver}. All emitted
 * events are buffered so reconnecting SSE clients can replay full history.</p>
 */
public class AssistantSession {

    private static final Logger LOG = Logger.getLogger(AssistantSession.class);
    private static final ObjectMapper MAPPER = new JsonMapper();
    private static final String RAW_EVENTS_FILE = "raw-events.jsonl";

    private static final SecureRandom RANDOM = new SecureRandom();

    private volatile String mcpToken = newToken();

    /**
     * Generates a new random session token (32 bytes, URL-safe Base64 without padding).
     *
     * @return the token
     */
    static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Sets this session's MCP token. Called once by the session manager, which generates the token before the
     * session is constructed so it can be written into the MCP configuration.
     *
     * @param token the token
     */
    void setMcpToken(String token) {
        this.mcpToken = token;
    }

    /**
     * Returns the secret token this session's MCP servers present to Axiom REST.
     *
     * @return the token
     */
    public String getMcpToken() {
        return mcpToken;
    }

    /**
     * Checks a presented token against this session's token in constant time.
     *
     * @param presented the value of the {@code X-Axiom-Session-Token} header, possibly null
     * @return true if it matches
     */
    public boolean verifyMcpToken(String presented) {
        return presented != null && MessageDigest.isEqual(
                mcpToken.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8));
    }

    /** Possible session states. */
    public enum Status { STARTING, RUNNING, STOPPED, ERROR }

    private final String id;
    private volatile String name;
    private final String templateId;
    private final Path sessionDirectory;
    private final Path workingDirectory;
    private final List<String> command;
    private final Map<String, String> environment;
    private final String engineType;
    private final InteractiveSessionDriver driver;

    private volatile Instant lastActivityAt;
    private final Instant createdAt;

    private final Object costLock = new Object();
    private double costBaselineUsd;
    private double costSegmentMaxUsd;
    private final AtomicLong totalInputTokens = new AtomicLong();
    private final AtomicLong totalOutputTokens = new AtomicLong();
    private final AtomicLong totalDurationMs = new AtomicLong();
    private final AtomicInteger turnCount = new AtomicInteger();

    private final CopyOnWriteArrayList<SseEvent> eventHistory = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Consumer<SseEvent>> listeners = new CopyOnWriteArrayList<>();
    private final Object eventLock = new Object();
    private final CopyOnWriteArrayList<AutoApprovalRule> autoApprovalRules = new CopyOnWriteArrayList<>();
    private volatile boolean allowAll;
    private final Set<String> subagentAllowAll = ConcurrentHashMap.newKeySet();
    private final Map<String, String> subagentTaskToToolUseId = new ConcurrentHashMap<>();
    private final Long subjectId;
    private final String subjectName;

    /**
     * A session-scoped rule for automatically approving tool permissions.
     *
     * @param id unique identifier for management
     * @param toolName the tool this rule applies to
     * @param fieldName the input field to match against (e.g., "command", "file_path"), or null for tool-name-only matching
     * @param pattern regex pattern string to match against the field value
     * @param compiledPattern the compiled regex
     * @param createdAt when the rule was created
     */
    public record AutoApprovalRule(String id, String toolName, String fieldName,
                                    String pattern, Pattern compiledPattern,
                                    Instant createdAt) {
    }

    /**
     * Creates a new assistant session.
     *
     * @param name the user-visible session name
     * @param templateId the template this session was created from
     * @param sessionDirectory the Axiom-managed session directory (always deleted on end)
     * @param workingDirectory the assistant runtime working directory
     * @param command the legacy command line for direct subprocess mode
     * @param environment resolved environment variables for direct subprocess mode
     * @param engineType the interactive engine type resolved for this session
     * @param subjectId optional subject ID if session is scoped to a subject
     * @param subjectName optional subject name if session is scoped to a subject
     */
    public AssistantSession(String name, String templateId, Path sessionDirectory,
                              Path workingDirectory, List<String> command,
                              Map<String, String> environment, String engineType, Long subjectId,
                              String subjectName) {
        this(name, templateId, sessionDirectory, workingDirectory, command,
                environment, engineType, subjectId, subjectName, null);
    }

    /**
     * Creates a new assistant session with an injected runtime driver.
     *
     * @param name the user-visible session name
     * @param templateId the template this session was created from
     * @param sessionDirectory the Axiom-managed session directory (always deleted on end)
     * @param workingDirectory the assistant working directory
     * @param command the legacy command line used by Claude runtime mode
     * @param environment resolved environment variables used by Claude runtime mode
     * @param engineType the interactive engine type resolved for this session
     * @param subjectId optional subject ID if session is scoped to a subject
     * @param subjectName optional subject name if session is scoped to a subject
     * @param driver runtime driver used for interactive session I/O
     */
    public AssistantSession(String name, String templateId, Path sessionDirectory,
                              Path workingDirectory, List<String> command,
                              Map<String, String> environment, String engineType, Long subjectId,
                              String subjectName, InteractiveSessionDriver driver) {
        this(UUID.randomUUID().toString(), name, templateId, sessionDirectory, workingDirectory, command,
                environment, engineType, subjectId, subjectName, driver);
    }

    /**
     * Creates a new assistant session with an explicit id and an injected runtime driver. The id must be the
     * same one used for the session directory and handed to the session's MCP servers.
     *
     * @param id the session id
     * @param name the user-visible session name
     * @param templateId the template this session was created from
     * @param sessionDirectory the Axiom-managed session directory (always deleted on end)
     * @param workingDirectory the assistant working directory
     * @param command the legacy command line used by Claude runtime mode
     * @param environment resolved environment variables used by Claude runtime mode
     * @param engineType the interactive engine type resolved for this session
     * @param subjectId optional subject ID if session is scoped to a subject
     * @param subjectName optional subject name if session is scoped to a subject
     * @param driver runtime driver used for interactive session I/O
     */
    public AssistantSession(String id, String name, String templateId, Path sessionDirectory,
                              Path workingDirectory, List<String> command,
                              Map<String, String> environment, String engineType, Long subjectId,
                              String subjectName, InteractiveSessionDriver driver) {
        this.id = id;
        this.name = name;
        this.templateId = templateId;
        this.sessionDirectory = sessionDirectory;
        this.workingDirectory = workingDirectory;
        this.command = command;
        this.environment = environment;
        this.engineType = engineType;
        this.createdAt = Instant.now();
        this.lastActivityAt = this.createdAt;
        this.subjectId = subjectId;
        this.subjectName = subjectName;
        AssistantEventParser eventParser = new AssistantEventParser();
        this.driver = driver != null
                ? driver
                : new ClaudeInteractiveSessionDriver(
                        workingDirectory,
                        sessionDirectory,
                        command,
                        environment,
                        eventParser,
                        this::handleDriverEvent,
                        this::handlePermissionEvent
                );
    }

    /**
     * Starts the session runtime.
     *
     * @throws IOException if runtime startup fails
     */
    public void start() throws IOException {
        driver.start();
        lastActivityAt = Instant.now();
    }

    /**
     * Sends a user message to the runtime. The message is recorded in event history (so it can be replayed on
     * reconnect) before it is handed to the driver. If the driver cannot deliver it, a {@code session_error}
     * event named {@code MessageNotDelivered} is recorded after it and the driver's exception is rethrown.
     *
     * @param message the user's message text
     * @throws IOException if the message cannot be written
     */
    public void sendMessage(String message) throws IOException {
        sendMessage(message, message);
    }

    /**
     * Sends a message to the agent while recording a different text in the conversation. The
     * {@code user_message} event carries {@code displayText}; the driver receives {@code agentText} (for
     * example the display text prefixed with context the user should not see). Failure handling is the same
     * as {@link #sendMessage(String)}.
     *
     * @param displayText the text shown in the conversation
     * @param agentText the text sent to the agent
     * @throws IOException if the message cannot be written
     */
    public void sendMessage(String displayText, String agentText) throws IOException {
        ObjectNode userData = MAPPER.createObjectNode();
        userData.put("content", displayText);
        addEvent(new SseEvent("user_message", userData));

        try {
            driver.sendUserMessage(agentText);
        } catch (IOException | RuntimeException e) {
            recordUndeliveredMessage(e);
            throw e;
        }
        lastActivityAt = Instant.now();
    }

    private void recordUndeliveredMessage(Exception failure) {
        String reason = failure.getMessage() == null || failure.getMessage().isBlank()
                ? failure.getClass().getSimpleName()
                : failure.getMessage();
        ObjectNode errorData = MAPPER.createObjectNode();
        errorData.put("name", "MessageNotDelivered");
        errorData.put("message", "Message was not delivered: " + reason);
        addEvent(new SseEvent("session_error", errorData));
    }

    /**
     * Restores earlier events into the history without notifying listeners. Must be called before any
     * listener is attached and before {@link #start()}.
     *
     * @param events the events, oldest first
     */
    void seedHistory(List<SseEvent> events) {
        synchronized (eventLock) {
            eventHistory.addAll(events);
        }
    }

    /**
     * Adds a synthetic event to the event history and dispatches it to listeners.
     * Used for events not produced by the Claude Code subprocess (e.g., user
     * messages, welcome messages).
     *
     * @param event the event to add
     */
    public void addEvent(SseEvent event) {
        synchronized (eventLock) {
            eventHistory.add(event);
            lastActivityAt = Instant.now();
            for (Consumer<SseEvent> listener : listeners) {
                try {
                    listener.accept(event);
                } catch (Exception e) {
                    LOG.warnf(e, "SSE listener error in session %s", id);
                }
            }
        }
    }

    /**
     * Responds to a runtime permission prompt.
     *
     * @param permissionId the permission request ID
     * @param allow whether to allow (true) or deny (false) the tool call
     * @param toolInput runtime tool input payload associated with the permission request
     * @throws IOException if the response cannot be written
     */
    public void respondToPermission(String permissionId, boolean allow,
                                      tools.jackson.databind.JsonNode toolInput)
            throws IOException {
        respondToPermission(permissionId, allow, false, toolInput);
    }

    /**
     * Responds to a runtime permission prompt, optionally approving matching future
     * requests for the remainder of the session (where the runtime supports it).
     *
     * @param permissionId the permission request ID
     * @param allow whether to allow (true) or deny (false) the tool call
     * @param always when allowing, also approve matching future requests in this session
     * @param toolInput runtime tool input payload associated with the permission request
     * @throws IOException if the response cannot be written
     */
    public void respondToPermission(String permissionId, boolean allow, boolean always,
                                      tools.jackson.databind.JsonNode toolInput)
            throws IOException {
        boolean alwaysAllow = allow && always;
        // Record the resolution in event history for replay
        ObjectNode resolvedData = MAPPER.createObjectNode();
        resolvedData.put("permissionId", permissionId);
        resolvedData.put("allow", allow);
        if (alwaysAllow) {
            resolvedData.put("always", true);
        }
        addEvent(new SseEvent("permission_resolved", resolvedData));

        driver.respondToPermission(permissionId, allow, alwaysAllow, toolInput);
        lastActivityAt = Instant.now();
    }

    /**
     * Registers a listener that will receive all new SSE events.
     *
     * @param listener the event consumer
     */
    public void addListener(Consumer<SseEvent> listener) {
        listeners.add(listener);
    }

    /**
     * Atomically snapshots the event history and registers a listener so that
     * no events are lost between replay and live streaming.
     *
     * @param listener the event consumer to register
     * @return the event history snapshot to replay
     */
    public List<SseEvent> addListenerWithHistory(Consumer<SseEvent> listener) {
        return addListenerWithHistory(listener, -1);
    }

    /**
     * Atomically snapshots the event history since a given event index and
     * registers a listener. Used for SSE reconnect with {@code Last-Event-Id}.
     *
     * <p>If {@code sinceId} exceeds the current history size (e.g., because the
     * history was cleared by a {@code conversation_reset}), the full current
     * history is returned so the client can catch up from the reset.</p>
     *
     * @param listener the event consumer to register
     * @param sinceId the last event index the client received, or -1 to replay all
     * @return the event history snapshot to replay (events after sinceId)
     */
    public List<SseEvent> addListenerWithHistory(Consumer<SseEvent> listener, long sinceId) {
        synchronized (eventLock) {
            int fromIndex = (sinceId + 1 > eventHistory.size())
                    ? 0
                    : (int) (sinceId + 1);
            if (fromIndex < 0) {
                fromIndex = 0;
            }
            List<SseEvent> snapshot = List.copyOf(
                    eventHistory.subList(fromIndex, eventHistory.size()));
            listeners.add(listener);
            return snapshot;
        }
    }

    /**
     * Removes a previously registered listener.
     *
     * @param listener the event consumer to remove
     */
    public void removeListener(Consumer<SseEvent> listener) {
        listeners.remove(listener);
    }

    /**
     * Returns the buffered event history for replay on SSE reconnect.
     *
     * @return an unmodifiable snapshot of all events emitted so far
     */
    public List<SseEvent> getEventHistory() {
        return List.copyOf(eventHistory);
    }

    /**
     * Interrupts the current runtime turn while keeping the session alive for further interaction.
     */
    public void interrupt() {
        driver.interrupt();
    }

    /**
     * Destroys the session runtime and marks the session as stopped.
     */
    public void destroy() {
        driver.destroy();
    }

    /**
     * Returns whether the session runtime is still alive.
     *
     * @return true if the runtime is running
     */
    public boolean isAlive() {
        return driver.isAlive();
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    /**
     * Renames this session.
     *
     * @param name the new session name
     */
    public void setName(String name) {
        this.name = name;
    }

    /**
     * Returns the template ID this session was created from.
     *
     * @return the template identifier
     */
    public String getTemplateId() {
        return templateId;
    }

    /**
     * Returns the Axiom-managed session directory. This directory is always
     * deleted when the session ends.
     *
     * @return the session directory path
     */
    public Path getSessionDirectory() {
        return sessionDirectory;
    }

    /**
     * Returns the path to the raw NDJSON event log file.
     *
     * @return the raw events log file path
     */
    public Path getRawEventsFile() {
        return sessionDirectory.resolve(RAW_EVENTS_FILE);
    }

    public Path getWorkingDirectory() {
        return workingDirectory;
    }

    public Status getStatus() {
        return driver.getStatus();
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getLastActivityAt() {
        return lastActivityAt;
    }

    public String getErrorMessage() {
        return driver.getErrorMessage();
    }

    /** Returns the interactive engine type used by this session. */
    public String getEngineType() {
        return engineType;
    }

    private volatile String engineLabel;
    private volatile String model;

    /**
     * Returns the human-readable name of the engine, or null when unknown.
     *
     * @return the engine label
     */
    public String getEngineLabel() {
        return engineLabel;
    }

    /**
     * Sets the human-readable name of the engine.
     *
     * @param engineLabel the engine label
     */
    public void setEngineLabel(String engineLabel) {
        this.engineLabel = engineLabel;
    }

    /**
     * Returns the model passed to the engine, or null when the engine uses its default model.
     *
     * @return the model
     */
    public String getModel() {
        return model;
    }

    /**
     * Sets the model passed to the engine.
     *
     * @param model the model, or null for the engine's default
     */
    public void setModel(String model) {
        this.model = model;
    }

    private volatile Set<SessionCapability> capabilities = Collections.emptySet();

    /**
     * Returns the capabilities of the template this session was created from.
     *
     * @return an unmodifiable set, empty if none
     */
    public Set<SessionCapability> getCapabilities() {
        return capabilities;
    }

    /**
     * Sets the capabilities of this session. Called once by the session manager before the session starts.
     *
     * @param capabilities the template's capabilities
     */
    public void setCapabilities(Set<SessionCapability> capabilities) {
        this.capabilities = capabilities.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(EnumSet.copyOf(capabilities));
    }

    /**
     * Returns whether this session has a capability.
     *
     * @param capability the capability
     * @return true if the session's template declares it
     */
    public boolean hasCapability(SessionCapability capability) {
        return capabilities.contains(capability);
    }

    /**
     * Returns the session's total cost in USD, derived from the cumulative per-turn {@code costUsd} and
     * carried across conversation resets (which restart the engine's cumulative counter).
     *
     * @return the total session cost in USD
     */
    public double getTotalCostUsd() {
        synchronized (costLock) {
            return costBaselineUsd + costSegmentMaxUsd;
        }
    }

    /** Returns the accumulated input token count across all turns. */
    public long getTotalInputTokens() {
        return totalInputTokens.get();
    }

    /** Returns the accumulated output token count across all turns. */
    public long getTotalOutputTokens() {
        return totalOutputTokens.get();
    }

    /** Returns the accumulated duration in milliseconds across all turns. */
    public long getTotalDurationMs() {
        return totalDurationMs.get();
    }

    /** Returns the number of completed turns. */
    public int getTurnCount() {
        return turnCount.get();
    }

    /**
     * @return the subject ID if this session is scoped to a subject, null otherwise
     */
    public Long getSubjectId() {
        return subjectId;
    }

    /**
     * @return the subject name if this session is scoped to a subject, null otherwise
     */
    public String getSubjectName() {
        return subjectName;
    }

    /**
     * @return the number of events in the session's event history
     */
    public int getEventCount() {
        return eventHistory.size();
    }

    /**
     * Adds an auto-approval rule for matching tool permissions.
     *
     * @param toolName the tool name to match
     * @param fieldName the input field to match against, or null for tool-name-only
     * @param pattern the regex pattern string
     * @return the created rule
     * @throws PatternSyntaxException if the pattern is invalid
     */
    public AutoApprovalRule addAutoApprovalRule(String toolName, String fieldName,
                                                 String pattern) {
        Pattern compiled = (pattern != null && !pattern.isBlank())
                ? Pattern.compile(pattern) : null;
        AutoApprovalRule rule = new AutoApprovalRule(
                UUID.randomUUID().toString(), toolName, fieldName,
                pattern, compiled, Instant.now());
        autoApprovalRules.add(rule);
        LOG.infof("Added auto-approval rule %s for %s (field=%s, pattern=%s)",
                rule.id(), toolName, fieldName, pattern);
        return rule;
    }

    /**
     * Removes an auto-approval rule by ID.
     *
     * @param ruleId the rule identifier
     * @return true if the rule was found and removed
     */
    public boolean removeAutoApprovalRule(String ruleId) {
        return autoApprovalRules.removeIf(r -> r.id().equals(ruleId));
    }

    /**
     * Returns all active auto-approval rules.
     *
     * @return unmodifiable list of rules
     */
    public List<AutoApprovalRule> getAutoApprovalRules() {
        return List.copyOf(autoApprovalRules);
    }

    /**
     * Returns whether Allow All mode is active for this session.
     *
     * @return true if all permissions are auto-approved
     */
    public boolean isAllowAll() {
        return allowAll;
    }

    /**
     * Enables or disables Allow All mode for this session.
     *
     * @param allowAll true to auto-approve all permissions
     */
    public void setAllowAll(boolean allowAll) {
        this.allowAll = allowAll;
    }

    public boolean isSubagentAllowAll(String subagentToolUseId) {
        return subagentAllowAll.contains(subagentToolUseId);
    }

    public void setSubagentAllowAll(String subagentToolUseId, boolean enabled) {
        if (enabled) {
            subagentAllowAll.add(subagentToolUseId);
        } else {
            subagentAllowAll.remove(subagentToolUseId);
        }
    }

    /**
     * Checks whether a tool permission request matches any auto-approval rule.
     *
     * @param toolName the tool name from the permission request
     * @param toolInput the tool input from the permission request
     * @return true if a matching rule was found
     */
    public boolean checkAutoApproval(String toolName, JsonNode toolInput) {
        for (AutoApprovalRule rule : autoApprovalRules) {
            if (!rule.toolName().equals(toolName)) {
                continue;
            }
            if (rule.fieldName() == null || rule.compiledPattern() == null) {
                return true;
            }
            String fieldValue = toolInput != null
                    ? toolInput.path(rule.fieldName()).asString(null) : null;
            if (fieldValue != null && rule.compiledPattern().matcher(fieldValue).find()) {
                return true;
            }
        }
        return false;
    }

    void handleDriverEvent(SseEvent event) {
        if ("subagent_started".equals(event.type())) {
            String taskId = event.data().path("taskId").asString("");
            String toolUseId = event.data().path("toolUseId").asString("");
            if (!taskId.isEmpty() && !toolUseId.isEmpty()) {
                subagentTaskToToolUseId.put(taskId, toolUseId);
            }
        }
        if ("turn_complete".equals(event.type())) {
            accumulateCost(event);
            event = withSessionCost(event);
        } else if ("conversation_reset".equals(event.type())) {
            synchronized (costLock) {
                costBaselineUsd += costSegmentMaxUsd;
                costSegmentMaxUsd = 0;
            }
        }
        synchronized (eventLock) {
            if ("conversation_reset".equals(event.type())) {
                eventHistory.clear();
            }
            eventHistory.add(event);
            lastActivityAt = Instant.now();
            for (Consumer<SseEvent> listener : listeners) {
                try {
                    listener.accept(event);
                } catch (Exception e) {
                    LOG.warnf(e, "SSE listener error in session %s", id);
                }
            }
        }
    }

    void handlePermissionEvent(SseEvent event) {
        if (handleAutoApproval(event)) {
            return;
        }
        handleDriverEvent(event);
    }

    private boolean handleAutoApproval(SseEvent event) {
        if (!"permission_request".equals(event.type())) {
            return false;
        }
        String toolName = event.data().path("toolName").asString("");
        JsonNode toolInput = event.data().path("toolInput");
        String requestId = event.data().path("requestId").asString("");

        // Allow All short-circuit: auto-approve everything except AskUserQuestion,
        // which requires the user to provide answers rather than just approval.
        if (allowAll && !"AskUserQuestion".equals(toolName)) {
            LOG.infof("Auto-approving %s (allow-all) in session %s", toolName, id);
            try {
                addEvent(markAutoApproved(event));
                respondToPermission(requestId, true, toolInput);
            } catch (IOException e) {
                LOG.warnf(e, "Failed to auto-approve %s in session %s", toolName, id);
                return false;
            }
            return true;
        }

        // Subagent-scoped allow-all: check subagentToolUseId directly,
        // or resolve agentId (taskId) to toolUseId via the mapping
        String subagentId = event.data().path("subagentToolUseId").asString("");
        if (subagentId.isEmpty()) {
            String agentId = event.data().path("agentId").asString("");
            if (!agentId.isEmpty()) {
                subagentId = subagentTaskToToolUseId.getOrDefault(agentId, "");
            }
        }
        if (!subagentId.isEmpty() && subagentAllowAll.contains(subagentId)
                && !"AskUserQuestion".equals(toolName)) {
            LOG.infof("Auto-approving %s (subagent allow-all for %s) in session %s",
                    toolName, subagentId, id);
            try {
                addEvent(markAutoApproved(event));
                respondToPermission(requestId, true, toolInput);
            } catch (IOException e) {
                LOG.warnf(e, "Failed to auto-approve %s in session %s", toolName, id);
                return false;
            }
            return true;
        }

        if (!checkAutoApproval(toolName, toolInput)) {
            return false;
        }
        LOG.infof("Auto-approving %s (rule matched) in session %s", toolName, id);
        try {
            respondToPermission(requestId, true, toolInput);
        } catch (IOException e) {
            LOG.warnf(e, "Failed to auto-approve %s in session %s", toolName, id);
            return false;
        }
        return true;
    }

    /**
     * Returns a copy of the given permission request event flagged with {@code autoApproved: true}, so that
     * clients can tell it apart from a request that is actually waiting on the user (e.g. to avoid sending a
     * browser notification for it).
     *
     * @param event the permission request event
     * @return the flagged event, or the original event when its data is not a JSON object
     */
    static SseEvent markAutoApproved(SseEvent event) {
        if (!(event.data() instanceof ObjectNode objectData)) {
            return event;
        }
        ObjectNode flagged = objectData.deepCopy();
        flagged.put("autoApproved", true);
        return new SseEvent(event.type(), flagged);
    }

    /**
     * Accumulates usage from a {@code turn_complete} event. Tokens, duration and turn count are per-turn and
     * are summed. {@code costUsd} is the cumulative session cost (Claude's {@code total_cost_usd}; the
     * OpenCode normalizer matches it), so the running maximum within the current conversation segment is
     * recorded instead of a sum; a {@code conversation_reset} folds that maximum into a baseline.
     */
    private void accumulateCost(SseEvent event) {
        double turnCost = event.data().path("costUsd").asDouble(0);
        synchronized (costLock) {
            costSegmentMaxUsd = Math.max(costSegmentMaxUsd, turnCost);
        }
        totalInputTokens.addAndGet(event.data().path("inputTokens").asLong(0));
        totalOutputTokens.addAndGet(event.data().path("outputTokens").asLong(0));
        totalDurationMs.addAndGet(event.data().path("durationMs").asLong(0));
        turnCount.incrementAndGet();
    }

    /**
     * Returns a copy of a {@code turn_complete} event with a {@code sessionCostUsd} field holding the session's
     * total cost, including spend from conversation segments before any {@code conversation_reset}. The
     * engine-reported {@code costUsd} is left unchanged.
     *
     * @param event the turn_complete event
     * @return the event with {@code sessionCostUsd} added
     */
    private SseEvent withSessionCost(SseEvent event) {
        ObjectNode data = event.data() instanceof ObjectNode obj
                ? obj.deepCopy()
                : tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        data.put("sessionCostUsd", getTotalCostUsd());
        return new SseEvent(event.type(), data);
    }

}
