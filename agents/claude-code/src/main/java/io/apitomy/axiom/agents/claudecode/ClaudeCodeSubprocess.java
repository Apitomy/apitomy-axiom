package io.apitomy.axiom.agents.claudecode;
import tools.jackson.databind.json.JsonMapper;
import io.apitomy.axiom.agents.spi.process.BoundedProcessRunner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Manages a Claude Code CLI subprocess. Handles launching the process,
 * reading NDJSON streaming output, parsing the final result, and
 * enforcing timeouts.
 */
public class ClaudeCodeSubprocess {

    private static final Logger LOG = Logger.getLogger(ClaudeCodeSubprocess.class);
    private static final ObjectMapper MAPPER = new JsonMapper();

    private final List<String> command;
    private final java.io.File workingDirectory;
    private final Map<String, String> environment;
    private final Duration timeout;
    private final Consumer<String> streamListener;
    private final ExecutionLogBuilder logBuilder;

    /**
     * How long to wait, after the process exits, for the readers to drain what
     * is left in the pipes (at most one pipe buffer, typically 64KB, each).
     * That takes milliseconds; the bound only matters when a leftover
     * descendant keeps a pipe open, which would otherwise delay completion.
     */
    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(5);

    private volatile Process process;
    private volatile boolean cancelled;

    private volatile Double streamCostUsd;
    private volatile Long streamInputTokens;
    private volatile Long streamOutputTokens;
    private volatile String streamSessionId;
    private volatile String streamModel;

    /**
     * Creates a new subprocess wrapper.
     *
     * @param command the command line arguments
     * @param workingDirectory the working directory for the process (may be null)
     * @param environment additional environment variables
     * @param timeout maximum execution duration
     * @param streamListener callback for streaming output lines (may be null)
     * @param logBuilder accumulator for the execution log
     */
    public ClaudeCodeSubprocess(List<String> command, java.io.File workingDirectory,
                                 Map<String, String> environment,
                                 Duration timeout, Consumer<String> streamListener,
                                 ExecutionLogBuilder logBuilder) {
        this.command = command;
        this.workingDirectory = workingDirectory;
        this.environment = environment;
        this.timeout = timeout;
        this.streamListener = streamListener;
        this.logBuilder = logBuilder;
    }

    /**
     * Launches the subprocess and returns a future that completes with the result.
     *
     * @return a future containing the parsed Claude Code result
     */
    public CompletableFuture<ClaudeCodeResult> execute() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return doExecute();
            } catch (Exception e) {
                LOG.errorf(e, "Claude Code subprocess failed");
                logBuilder.stderr("Subprocess error: " + e.getMessage());
                logBuilder.footer("Failed", null, null, null, null);
                return ClaudeCodeResult.failed(
                        "Subprocess error: " + e.getMessage(), -1, logBuilder.build());
            }
        }, task -> Thread.ofVirtual().name("claude-code-subprocess").start(task));
    }

    /**
     * Kills the running subprocess, if any.
     */
    public void kill() {
        cancelled = true;
        Process current = process;
        if (current != null && current.isAlive()) {
            LOG.warn("Killing Claude Code subprocess");
            destroyProcessTree();
        }
    }

    private ClaudeCodeResult doExecute() throws IOException, InterruptedException {
        Instant startTime = Instant.now();

        LOG.infof("Launching Claude Code");
        for (int i = 0; i < command.size(); i++) {
            String arg = command.get(i);
            if ("--tools".equals(arg) || "--allowedTools".equals(arg)
                    || "--disallowedTools".equals(arg) || "--permission-mode".equals(arg)) {
                String value = (i + 1 < command.size()) ? command.get(i + 1) : "?";
                LOG.tracef("  [cmd] %s %s", arg, value);
            }
        }

        logBuilder.command(command);

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.redirectErrorStream(false);

        if (workingDirectory != null) {
            pb.directory(workingDirectory);
        }

        if (environment != null) {
            pb.environment().putAll(environment);
        }

        // stdin stays a pipe that start() closes at once: end-of-input on
        // every OS (there is no /dev/null on Windows).
        process = BoundedProcessRunner.start(pb);
        if (cancelled) {
            // kill() arrived before the process existed: honour it now.
            LOG.warn("Claude Code subprocess cancelled before start, killing");
            destroyProcessTree();
        }

        StringBuilder lastResultLine = new StringBuilder();
        StringBuilder stderrContent = new StringBuilder();

        CompletableFuture<Void> stdoutFuture = startReader("stdout", () -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    lastResultLine.setLength(0);
                    lastResultLine.append(line);

                    if (streamListener != null) {
                        streamListener.accept(line);
                    }

                    logStreamEvent(line);
                }
            } catch (IOException e) {
                LOG.warnf("Error reading Claude Code stdout: %s", e.getMessage());
            }
        });

        CompletableFuture<Void> stderrFuture = startReader("stderr", () -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    stderrContent.append(line).append("\n");
                    LOG.debugf("Claude Code stderr: %s", line);
                    logBuilder.stderr(line);
                }
            } catch (IOException e) {
                LOG.warnf("Error reading Claude Code stderr: %s", e.getMessage());
            }
        });

        boolean completed = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!completed) {
            LOG.warnf("Claude Code subprocess timed out after %s", timeout);
            destroyProcessTree();
            logBuilder.footer("Timed Out", null, null, null,
                    Duration.between(startTime, Instant.now()));
            return new ClaudeCodeResult("Process timed out after " + timeout,
                    null, null, null, null, 124, logBuilder.build(), streamModel);
        }

        // Drain what is still in the pipes before cleaning up: destroying the
        // process closes its streams and would cut the readers off mid-output.
        if (!awaitReaders(DRAIN_TIMEOUT, stdoutFuture, stderrFuture)) {
            LOG.warnf("Claude Code output not drained within %s after exit (a leftover process "
                    + "may hold the pipe open), closing streams", DRAIN_TIMEOUT);
            destroyProcessTree();
            awaitReaders(DRAIN_TIMEOUT, stdoutFuture, stderrFuture);
        } else {
            destroyProcessTree();
        }

        int exitCode = process.exitValue();
        LOG.tracef("Claude Code subprocess exited with code %d", exitCode);

        if (exitCode != 0) {
            String error = stderrContent.toString().trim();
            if (error.isEmpty()) {
                error = "Process exited with code " + exitCode;
            }
            logBuilder.footer("Failed (exit " + exitCode + ")", null, null, null,
                    Duration.between(startTime, Instant.now()));
            return new ClaudeCodeResult(error, null, null, null, null,
                    exitCode, logBuilder.build(), streamModel);
        }

        ClaudeCodeResult result = parseResult(lastResultLine.toString(), exitCode);

        String finalResult = result.result();
        String finalSessionId = result.sessionId() != null ? result.sessionId() : streamSessionId;
        Double finalCostUsd = result.totalCostUsd() != null ? result.totalCostUsd() : streamCostUsd;
        Long finalInputTokens = result.inputTokens() != null ? result.inputTokens() : streamInputTokens;
        Long finalOutputTokens = result.outputTokens() != null ? result.outputTokens() : streamOutputTokens;

        logBuilder.footer(result.isSuccess() ? "Completed" : "Failed",
                finalCostUsd, finalInputTokens, finalOutputTokens,
                Duration.between(startTime, Instant.now()));
        return new ClaudeCodeResult(finalResult, finalSessionId,
                finalCostUsd, finalInputTokens, finalOutputTokens,
                result.exitCode(), logBuilder.build(), streamModel);
    }

    private ClaudeCodeResult parseResult(String jsonLine, int exitCode) {
        if (jsonLine == null || jsonLine.isEmpty()) {
            return ClaudeCodeResult.failed("No output from Claude Code", exitCode);
        }

        try {
            JsonNode root = MAPPER.readTree(jsonLine);

            String result;
            JsonNode structuredOutput = root.path("structured_output");
            if (!structuredOutput.isMissingNode() && !structuredOutput.isNull()) {
                result = MAPPER.writeValueAsString(structuredOutput);
            } else {
                result = root.path("result").asString(null);
            }
            String sessionId = root.path("session_id").asString(null);

            Double costUsd = null;
            if (root.has("total_cost_usd")) {
                costUsd = root.get("total_cost_usd").asDouble();
            }

            Long inputTokens = null;
            Long outputTokens = null;
            JsonNode usage = root.path("usage");
            if (!usage.isMissingNode()) {
                if (usage.has("input_tokens")) {
                    inputTokens = usage.get("input_tokens").asLong();
                }
                if (usage.has("output_tokens")) {
                    outputTokens = usage.get("output_tokens").asLong();
                }
            }

            return new ClaudeCodeResult(result, sessionId, costUsd, inputTokens,
                    outputTokens, exitCode, null, null);
        } catch (Exception e) {
            LOG.warnf(e, "Failed to parse Claude Code output as JSON: %s",
                    jsonLine.substring(0, Math.min(jsonLine.length(), 200)));
            return new ClaudeCodeResult(jsonLine, null, null, null, null, exitCode, null, null);
        }
    }

    /**
     * Terminates the CLI and every process it started, deepest first, so
     * none is re-parented out of reach; survivors are killed forcibly after
     * a short grace period.
     */
    private void destroyProcessTree() {
        BoundedProcessRunner.killTree(process);
    }

    /**
     * Runs a stream reader on its own thread, so it can never be starved by a
     * busy or small shared pool while the process blocks on a full pipe.
     */
    private static CompletableFuture<Void> startReader(String name, Runnable reader) {
        return CompletableFuture.runAsync(reader,
                task -> Thread.ofVirtual().name("claude-code-" + name + "-reader").start(task));
    }

    /**
     * Waits for the stream readers to reach end of stream.
     *
     * @return {@code true} if both finished within the timeout
     */
    private static boolean awaitReaders(Duration wait, CompletableFuture<Void> stdout,
                                        CompletableFuture<Void> stderr) {
        try {
            CompletableFuture.allOf(stdout, stderr).get(wait.toMillis(), TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException e) {
            LOG.warnf(e.getCause(), "Error in Claude Code stream reader");
            return true;
        }
    }

    /**
     * Returns the model reported by the Claude Code stream, or {@code null} if none was seen yet.
     *
     * @return the reported model ID, or null
     */
    String getStreamModel() {
        return streamModel;
    }

    /**
     * Parses one stream-json line, recording log entries and reported metadata.
     *
     * @param line the raw stream-json line
     */
    void logStreamEvent(String line) {
        try {
            JsonNode node = MAPPER.readTree(line);
            String type = node.path("type").asString("");

            switch (type) {
                case "assistant" -> {
                    if (streamModel == null) {
                        String messageModel = node.path("message").path("model").asString(null);
                        if (messageModel != null && !messageModel.isBlank()) {
                            streamModel = messageModel;
                        }
                    }
                    JsonNode content = node.path("message").path("content");
                    if (content.isArray()) {
                        for (JsonNode block : content) {
                            String blockType = block.path("type").asString("");
                            if ("tool_use".equals(blockType)) {
                                String toolName = block.path("name").asString("?");
                                String input = block.path("input").toString();
                                String inputPreview = input.length() > 150
                                        ? input.substring(0, 147) + "..."
                                        : input;
                                LOG.tracef("  [claude] Tool call: %s — %s", toolName, inputPreview);
                                logBuilder.toolCall(toolName, input);
                            } else if ("text".equals(blockType)) {
                                String text = block.path("text").asString("");
                                if (!text.isBlank()) {
                                    String preview = text.length() > 120
                                            ? text.substring(0, 117) + "..."
                                            : text;
                                    LOG.tracef("  [claude] Text: %s", preview);
                                    logBuilder.text(text);
                                }
                            }
                        }
                    }
                }
                case "result" -> {
                    String subtype = node.path("subtype").asString("");
                    double cost = node.path("total_cost_usd").asDouble(0);
                    int turns = node.path("num_turns").asInt(0);
                    long durationMs = node.path("duration_ms").asLong(0);
                    LOG.tracef("  [claude] Result: %s (turns=%d, cost=$%.4f, duration=%dms)",
                            subtype, turns, cost, durationMs);
                    logBuilder.result(subtype, turns, cost, durationMs);

                    if (cost > 0) {
                        streamCostUsd = cost;
                    }
                    if (node.has("session_id")) {
                        streamSessionId = node.path("session_id").asString(null);
                    }
                    JsonNode resultUsage = node.path("usage");
                    if (!resultUsage.isMissingNode()) {
                        if (resultUsage.has("input_tokens")) {
                            streamInputTokens = resultUsage.get("input_tokens").asLong();
                        }
                        if (resultUsage.has("output_tokens")) {
                            streamOutputTokens = resultUsage.get("output_tokens").asLong();
                        }
                    }
                    if (streamInputTokens == null && node.has("input_tokens")) {
                        streamInputTokens = node.get("input_tokens").asLong();
                    }
                    if (streamOutputTokens == null && node.has("output_tokens")) {
                        streamOutputTokens = node.get("output_tokens").asLong();
                    }
                }
                case "tool_result" -> {
                    String toolName = node.path("name").asString("");
                    boolean isError = node.path("is_error").asBoolean(false);
                    if (isError) {
                        String errorContent = node.path("content").asString(
                                node.path("content").toString());
                        String errorPreview = errorContent.length() > 200
                                ? errorContent.substring(0, 197) + "..."
                                : errorContent;
                        LOG.warnf("  [claude] Tool failed: %s — %s", toolName, errorPreview);
                        logBuilder.toolResult(toolName, true, errorPreview);
                    } else {
                        LOG.tracef("  [claude] Tool completed: %s", toolName);
                        logBuilder.toolResult(toolName, false, null);
                    }
                }
                case "system" -> {
                    String subtype = node.path("subtype").asString("");
                    if ("init".equals(subtype)) {
                        String model = node.path("model").asString(null);
                        if (model != null && !model.isBlank()) {
                            streamModel = model;
                            LOG.tracef("  [claude] Model: %s", model);
                        }
                    }
                }
                default -> LOG.tracef("  [claude] Stream event type: %s", type);
            }
        } catch (Exception e) {
            LOG.tracef("  [claude] Raw: %s",
                    line.substring(0, Math.min(line.length(), 200)));
        }
    }
}
