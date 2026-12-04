package io.apitomy.axiom.app;

import io.apitomy.axiom.core.entities.TaskEntity;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link FailureDiagnostics}, which turns exceptions into task failure reasons and execution logs.
 */
class FailureDiagnosticsTest {

    @Test
    void rootCauseMessageSkipsWrapperMessages() {
        Exception root = new IllegalStateException("Value too long for column SUMMARY");
        Exception wrapper = new RuntimeException("Error invoking subclass method",
                new Exception("Transaction rolled back", root));
        assertEquals("Value too long for column SUMMARY", FailureDiagnostics.rootCauseMessage(wrapper));
    }

    @Test
    void rootCauseMessageNamesMessagelessRootCause() {
        Exception wrapper = new RuntimeException("Error invoking subclass method", new NullPointerException());
        assertEquals(NullPointerException.class.getName(), FailureDiagnostics.rootCauseMessage(wrapper));
    }

    @Test
    void rootCauseMessageFallsBackToClassName() {
        assertEquals(IllegalStateException.class.getName(),
                FailureDiagnostics.rootCauseMessage(new IllegalStateException()));
    }

    @Test
    void rootCauseMessageHandlesNull() {
        assertEquals("Unknown error", FailureDiagnostics.rootCauseMessage(null));
    }

    @Test
    void stackTraceIncludesCauses() {
        String trace = FailureDiagnostics.stackTrace(
                new CompletionException(new IllegalStateException("agent crashed")));
        assertTrue(trace.contains("java.util.concurrent.CompletionException"));
        assertTrue(trace.contains("Caused by: java.lang.IllegalStateException: agent crashed"));
        assertTrue(trace.contains("at io.apitomy.axiom.app.FailureDiagnosticsTest"));
    }

    @Test
    void appendFailureAddsReasonAndStackTraceToExistingLog() {
        String log = FailureDiagnostics.appendFailure("agent output so far", "Task setup failed: boom",
                new IllegalStateException("boom"));
        assertTrue(log.startsWith("agent output so far\n\n"));
        assertTrue(log.contains("Task setup failed: boom"));
        assertTrue(log.contains("── Stack Trace"));
        assertTrue(log.contains("java.lang.IllegalStateException: boom"));
    }

    @Test
    void appendFailureWithoutErrorAddsOnlyReason() {
        assertEquals("Missing required input(s): x", FailureDiagnostics.appendFailure(null,
                "Missing required input(s): x", null));
        assertEquals("log\n\nreason", FailureDiagnostics.appendFailure("log", "reason", null));
    }

    @Test
    void failureLogIncludesInputsSourceAndStackTrace() {
        TaskEntity task = new TaskEntity();
        task.id = 6581L;
        task.subjectId = 875L;
        task.actionType = "resolve-maven-dependency-changes";
        task.input = "{\"prNumber\":\"11611\"}";
        Exception wrapper = new RuntimeException("Error invoking subclass method",
                new IllegalStateException("git clone failed"));

        String log = FailureDiagnostics.failureLog("Node Execution Log", task, "Code",
                "export async function run() {}", "Node execution error", wrapper,
                Instant.parse("2026-12-03T18:48:56Z"), 7000L);

        assertTrue(log.contains("Node Execution Log"));
        assertTrue(log.contains("#6581"));
        assertTrue(log.contains("FAILED"));
        assertTrue(log.contains("Node execution error: git clone failed"));
        assertTrue(log.contains("{\"prNumber\":\"11611\"}"));
        assertTrue(log.contains("export async function run() {}"));
        assertTrue(log.contains("java.lang.RuntimeException: Error invoking subclass method"));
        assertTrue(log.contains("Caused by: java.lang.IllegalStateException: git clone failed"));
    }

    @Test
    void failureLogToleratesMissingSourceAndInputs() {
        TaskEntity task = new TaskEntity();
        task.id = 1L;
        task.subjectId = 2L;
        task.actionType = "x";
        String log = FailureDiagnostics.failureLog("Script Execution Log", task, "Script Template", null,
                "Script execution error", new IllegalStateException("boom"), Instant.now(), 0L);
        assertTrue(log.contains("(not available)"));
        assertTrue(log.contains("Inputs:\n(none)"));
        assertTrue(log.contains("Script execution error: boom"));
        assertFalse(log.contains("null"));
    }
}
