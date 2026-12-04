package io.apitomy.axiom.app;

import io.apitomy.axiom.core.entities.TaskEntity;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;

/**
 * Turns exceptions into useful task failure details: a specific one-line reason and an execution log that
 * keeps the full stack trace, so a failed task can always be diagnosed from its execution log rather than
 * only from the server console.
 */
final class FailureDiagnostics {

    private FailureDiagnostics() {
    }

    /**
     * Returns the message of the innermost cause, skipping wrappers such as ArC's
     * "Error invoking subclass method" or {@code CompletionException} that carry no useful detail. When the
     * innermost cause has no message, its class name is returned instead.
     *
     * @param error the exception, may be {@code null}
     * @return the most specific description available
     */
    static String rootCauseMessage(Throwable error) {
        if (error == null) {
            return "Unknown error";
        }
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() != null ? root.getMessage() : root.getClass().getName();
    }

    /**
     * Renders an exception's full stack trace, including its causes.
     *
     * @param error the exception
     * @return the stack trace text
     */
    static String stackTrace(Throwable error) {
        StringWriter trace = new StringWriter();
        error.printStackTrace(new PrintWriter(trace));
        return trace.toString();
    }

    /**
     * Appends a failure reason, and the stack trace of the error that caused it, to a task's execution log.
     *
     * @param existingLog the current execution log, may be {@code null}
     * @param reason      the failure reason
     * @param error       the exception behind the failure, or {@code null} when there is none
     * @return the updated execution log
     */
    static String appendFailure(String existingLog, String reason, Throwable error) {
        StringBuilder entry = new StringBuilder(reason);
        if (error != null) {
            entry.append("\n\n").append(sectionHeader("Stack Trace")).append("\n")
                    .append(stackTrace(error).strip());
        }
        if (existingLog == null || existingLog.isBlank()) {
            return entry.toString();
        }
        return existingLog + "\n\n" + entry;
    }

    /**
     * Builds the execution log for a script or node task whose execution threw before the action produced
     * a result.
     *
     * @param title       the log title, e.g. {@code Node Execution Log}
     * @param task        the failed task
     * @param sourceLabel the label of the source section, e.g. {@code Code}
     * @param source      the action's source, or {@code null} if unavailable
     * @param prefix      the reason prefix, e.g. {@code Node execution error}
     * @param error       the exception that aborted execution
     * @param startTime   when execution started
     * @param durationMs  how long execution ran before failing
     * @return the execution log
     */
    static String failureLog(String title, TaskEntity task, String sourceLabel, String source, String prefix,
                             Throwable error, Instant startTime, long durationMs) {
        String stderr = prefix + ": " + rootCauseMessage(error) + "\n\n"
                + "Inputs:\n" + (task.input == null || task.input.isBlank() ? "(none)" : task.input) + "\n\n"
                + "Stack trace:\n" + stackTrace(error);
        return ScriptExecutionService.buildExecutionLog(title, task, sourceLabel,
                source == null || source.isBlank() ? "(not available)" : source, null, null, stderr, -1,
                startTime, durationMs);
    }

    private static String sectionHeader(String label) {
        String head = "── " + label + " ";
        return head + "─".repeat(Math.max(0, 63 - head.length()));
    }
}
