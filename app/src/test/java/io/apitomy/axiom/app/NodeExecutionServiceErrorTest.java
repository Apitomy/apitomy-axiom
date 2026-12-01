package io.apitomy.axiom.app;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests how {@link NodeExecutionService} reports failures to record a node action's result.
 */
class NodeExecutionServiceErrorTest {

    @Test
    void rootCauseMessageSkipsWrapperMessages() {
        Exception root = new IllegalStateException("Value too long for column SUMMARY");
        Exception wrapper = new RuntimeException("Error invoking subclass method",
                new Exception("Transaction rolled back", root));
        assertEquals("Value too long for column SUMMARY", NodeExecutionService.rootCauseMessage(wrapper));
    }

    @Test
    void rootCauseMessageFallsBackToClassName() {
        assertEquals(IllegalStateException.class.getName(),
                NodeExecutionService.rootCauseMessage(new IllegalStateException()));
    }

    @Test
    void recordingFailureKeepsActionOutput() {
        String text = NodeExecutionService.recordingFailure("boom", "gh exited with code 1: rate limited");
        assertTrue(text.contains("could not record the action result: boom"));
        assertTrue(text.contains("gh exited with code 1: rate limited"));
        assertEquals("Node execution error: could not record the action result: boom",
                NodeExecutionService.recordingFailure("boom", null));
    }
}
