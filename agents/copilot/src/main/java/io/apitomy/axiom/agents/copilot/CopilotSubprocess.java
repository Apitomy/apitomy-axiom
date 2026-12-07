package io.apitomy.axiom.agents.copilot;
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
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Manages a GitHub Copilot CLI ({@code copilot}) subprocess. Handles launching
 * the process, reading NDJSON streaming output (one JSON object per line,
 * {@code --output-format json}), extracting the final answer, and enforcing
 * timeouts.
 */
public class CopilotSubprocess {

    private static final Logger LOG = Logger.getLogger(CopilotSubprocess.class);
    private static final ObjectMapper MAPPER = new JsonMapper();

    private final List<String> command;
    private final java.io.File workingDirectory;
    private final Map<String, String> environment;
    private final Duration timeout;

    private volatile Process process;

    // Accumulated from the NDJSON event stream during execution
    private volatile String lastAssistantMessage;
    private volatile Long lastOutputTokens;
    private volatile String resultSessionId;
    private volatile int resultExitCode = -1;
    private volatile boolean sawResultEvent;
    private volatile String streamModel;

    private volatile boolean cancelled;

    /** Execution log; appended from the stdout and stderr reader threads, so guarded by itself. */
    private final StringBuilder log = new StringBuilder();

    /**
     * Creates a new subprocess wrapper.
     *
     * @param command          the command line arguments
     * @param workingDirectory the working directory for the process, or null
     * @param environment      additional environment variables
     * @param timeout          maximum execution duration
     */
    public CopilotSubprocess(List<String> command, java.io.File workingDirectory,
                              Map<String, String> environment, Duration timeout) {
        this.command = command;
        this.workingDirectory = workingDirectory;
        this.environment = environment;
        this.timeout = timeout;
    }

    /**
     * Launches the subprocess and returns a future that completes with the result.
     *
     * @return a future containing the parsed Copilot result
     */
    public CompletableFuture<CopilotResult> execute() {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return doExecute();
            } catch (Exception e) {
                LOG.errorf(e, "Copilot CLI subprocess failed");
                return CopilotResult.failed("Subprocess error: " + e.getMessage(), -1);
            }
        });
    }

    /**
     * Kills the running subprocess, if any.
     */
    public void kill() {
        cancelled = true;
        Process current = process;
        if (current != null && current.isAlive()) {
            LOG.warn("Killing Copilot CLI subprocess");
            destroyProcessTree();
        }
    }

    private CopilotResult doExecute() throws IOException, InterruptedException {
        Instant startTime = Instant.now();
        LOG.infof("Launching Copilot CLI");

        appendLog("=== Command ===\n" + String.join(" ",
                command.stream().map(a -> a.contains(" ") ? "\"" + a + "\"" : a).toList())
                + "\n\n=== Execution ===\n");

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
            LOG.warn("Copilot CLI subprocess cancelled before start, killing");
            destroyProcessTree();
        }

        StringBuilder stderrContent = new StringBuilder();

        CompletableFuture<Void> stdoutFuture = CompletableFuture.runAsync(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    logStreamEvent(line);
                }
            } catch (IOException e) {
                LOG.warnf("Error reading Copilot CLI stdout: %s", e.getMessage());
            }
        });

        CompletableFuture<Void> stderrFuture = CompletableFuture.runAsync(() -> {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    stderrContent.append(line).append("\n");
                    LOG.debugf("Copilot CLI stderr: %s", line);
                    appendLog(timestamp() + " [stderr] " + line + "\n");
                }
            } catch (IOException e) {
                LOG.warnf("Error reading Copilot CLI stderr: %s", e.getMessage());
            }
        });

        boolean completed = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!completed) {
            LOG.warnf("Copilot CLI subprocess timed out after %s", timeout);
            destroyProcessTree();
            appendLog("\n=== Timed Out ===\n");
            return new CopilotResult("Process timed out after " + timeout,
                    null, null, null, null, 124, logText(), streamModel);
        }

        destroyProcessTree();

        joinWithTimeout(stdoutFuture, "stdout");
        joinWithTimeout(stderrFuture, "stderr");

        int exitCode = process.exitValue();
        LOG.tracef("Copilot CLI subprocess exited with code %d", exitCode);

        Duration duration = Duration.between(startTime, Instant.now());

        if (exitCode != 0) {
            String error = stderrContent.toString().trim();
            if (error.isEmpty()) {
                error = lastAssistantMessage != null ? lastAssistantMessage
                        : "Process exited with code " + exitCode;
            }
            appendLog("\n=== Failed (exit " + exitCode + ") ===\n");
            return new CopilotResult(error, resultSessionId, null, null, lastOutputTokens,
                    exitCode, logText(), streamModel);
        }

        String result = lastAssistantMessage != null ? lastAssistantMessage : "";
        // If the process reported success but a "result" event carried a
        // non-zero exit code, prefer that as the authoritative status.
        int finalExitCode = sawResultEvent && resultExitCode >= 0 ? resultExitCode : exitCode;

        appendLog("\n=== Completed ===\nStatus: " + (finalExitCode == 0 ? "Completed" : "Failed")
                + "\nDuration: " + duration.toSeconds() + "s\n");

        return new CopilotResult(result, resultSessionId, null, null, lastOutputTokens,
                finalExitCode, logText(), streamModel);
    }

    /**
     * Parses an NDJSON event line from the Copilot CLI stream and accumulates
     * diagnostic information plus the final answer text.
     */
    private void logStreamEvent(String line) {
        if (line == null || line.isBlank()) {
            return;
        }
        try {
            JsonNode node = MAPPER.readTree(line);
            String type = node.path("type").asString("");

            switch (type) {
                case "assistant.message" -> {
                    JsonNode data = node.path("data");
                    String content = data.path("content").asString(null);
                    if (content != null) {
                        lastAssistantMessage = content;
                        String preview = content.length() > 150
                                ? content.substring(0, 147) + "..." : content;
                        LOG.tracef("  [copilot] Message: %s", preview);
                        appendLog(timestamp() + " Message: " + content + "\n");
                    }
                    if (data.has("outputTokens")) {
                        lastOutputTokens = data.get("outputTokens").asLong();
                    }
                }
                case "session.tool_call", "tool.call" -> {
                    JsonNode data = node.path("data");
                    String toolName = data.path("name").asString(data.path("toolName").asString("?"));
                    LOG.tracef("  [copilot] Tool call: %s", toolName);
                    appendLog(timestamp() + " Tool call: " + toolName + "\n");
                }
                case "result" -> {
                    // Unlike other event types, "result" carries exitCode and
                    // sessionId at the top level rather than under "data".
                    sawResultEvent = true;
                    resultExitCode = node.path("exitCode").asInt(0);
                    resultSessionId = node.path("sessionId").asString(null);
                    LOG.tracef("  [copilot] Result: exitCode=%d, sessionId=%s",
                            resultExitCode, resultSessionId);
                    appendLog(timestamp() + " Result: exitCode=" + resultExitCode + "\n");
                }
                case "session.info" -> {
                    String message = node.path("data").path("message").asString(null);
                    if (message != null) {
                        LOG.tracef("  [copilot] Info: %s", message);
                    }
                }
                case "assistant.usage" -> {
                    JsonNode data = node.path("data");
                    String model = data.path("model").asString(null);
                    if (model != null && !model.isBlank()) {
                        streamModel = model;
                        LOG.tracef("  [copilot] Model: %s", model);
                    }
                }
                default -> LOG.tracef("  [copilot] Stream event type: %s", type);
            }
        } catch (Exception e) {
            LOG.tracef("  [copilot] Raw: %s",
                    line.substring(0, Math.min(line.length(), 200)));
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

    private void joinWithTimeout(CompletableFuture<Void> future, String name) {
        try {
            future.get(30, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            LOG.warnf("%s reader did not finish within 30s after process exit, cancelling", name);
            future.cancel(true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
        } catch (ExecutionException e) {
            LOG.warnf(e.getCause(), "Error in %s reader", name);
        }
    }

    /**
     * Appends one complete entry to the execution log atomically.
     *
     * @param entry the text to append
     */
    private void appendLog(String entry) {
        synchronized (log) {
            log.append(entry);
        }
    }

    /**
     * Returns a snapshot of the execution log.
     *
     * @return the log text so far
     */
    private String logText() {
        synchronized (log) {
            return log.toString();
        }
    }

    private String timestamp() {
        return "[" + LocalTime.now(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("HH:mm:ss")) + "]";
    }
}
