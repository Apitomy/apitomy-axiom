package io.apitomy.axiom.core.entities;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link ActivityLogEntity#truncateSummary(String)}.
 */
class ActivityLogEntityTest {

    @Test
    void keepsShortAndNullSummaries() {
        assertNull(ActivityLogEntity.truncateSummary(null));
        assertEquals("Workflow failed", ActivityLogEntity.truncateSummary("Workflow failed"));
        String exact = "x".repeat(ActivityLogEntity.SUMMARY_MAX_LENGTH);
        assertEquals(exact, ActivityLogEntity.truncateSummary(exact));
    }

    @Test
    void truncatesLongSummariesToColumnLength() {
        String summary = "Workflow failed: " + "e".repeat(2000);
        String truncated = ActivityLogEntity.truncateSummary(summary);
        assertEquals(ActivityLogEntity.SUMMARY_MAX_LENGTH, truncated.length());
        assertTrue(truncated.startsWith("Workflow failed: "));
        assertTrue(truncated.endsWith("..."));
    }
}
